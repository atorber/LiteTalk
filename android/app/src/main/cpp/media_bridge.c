// Read-only media JNI. The host MUST hold RustSession.lifetime.read for the
// ENTIRE synchronous call. A nonzero session value is a borrowed Rust pointer,
// not a validated handle. Never accept it from intents, storage or untrusted UI.
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <pthread.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <limits.h>
#include "bridge_common.h"

extern XMFileTransfer *xm_file_transfer_new(void);
extern void xm_file_transfer_cancel(const XMFileTransfer *);
extern uint64_t xm_file_transfer_progress(const XMFileTransfer *);
extern void xm_file_transfer_free(XMFileTransfer *);
extern uint64_t xm_original_picture_offer(const uint8_t *, size_t);
extern uint64_t xm_media_prefetch_reservation(const uint8_t *, size_t);
extern uint8_t xm_forward_source_eligible(const uint8_t *, size_t);
extern XMNativeReply xm_session_fetch_file_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_file_into_bounded(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *, uint64_t);
extern XMNativeReply xm_session_fetch_video_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_original_picture_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_moments_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_favorite_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_channels_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_picture_preview(const XMNativeSession *, const uint8_t *, size_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_voice(const XMNativeSession *, const uint8_t *, size_t, const XMFileTransfer *);

/* Moments streaming preparation (mirrors iOS SpecializedOperations.stream).
 * prepare freezes a one-shot media capability on the account queue; the job then
 * downloads into a private file WITHOUT holding a session pointer, so a big video
 * no longer needs its bytes resident on the Kotlin heap. */
typedef struct XMMomentsMediaJob XMMomentsMediaJob;
extern XMMomentsMediaJob *xm_session_prepare_moments_media(
    const XMNativeSession *, const uint8_t *, size_t, XMNativeReply *failure);
extern XMNativeReply xm_moments_media_job_into(
    const XMMomentsMediaJob *, int32_t fd, const XMFileTransfer *transfer);
extern void xm_moments_media_job_free(XMMomentsMediaJob *);

#define MEDIA_JNI(ret, name) JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_MediaNative_##name
#define MEDIA_CONTROL_MAX (2 * 1024 * 1024)
#define MEDIA_PREVIEW_MAX (2 * 1024 * 1024)
#define MEDIA_VOICE_MAX (16 * 1024 * 1024)
#define MEDIA_SLOTS 64
// IDs are never pointers and never reused, including after close. One download
// per transfer; cancel/progress can run concurrently, free cannot race a borrow.
// `borrows` counts repeatable holders (the video stream reads its signal once per
// window), `busy` marks the single one-shot fetch, and `used` forbids a second one.
typedef struct { jlong id; XMFileTransfer *pointer; int busy; int closing; int used; int borrows; } MediaSlot;
static pthread_mutex_t media_lock = PTHREAD_MUTEX_INITIALIZER;
static MediaSlot media_slots[MEDIA_SLOTS];
static jlong media_next_id = 1;
static MediaSlot *media_find(jlong id) {
    if (id <= 0) return NULL;
    for (size_t i = 0; i < MEDIA_SLOTS; ++i)
        if (media_slots[i].id == id) return &media_slots[i];
    return NULL;
}
static void media_clear(MediaSlot *slot) {
    xm_file_transfer_free(slot->pointer);
    *slot = (MediaSlot){0};
}

/* A slot may be freed only once nothing holds it: no fetch in flight, no borrow. */
static int media_idle(const MediaSlot *slot) {
    return !slot->busy && slot->borrows == 0;
}
MEDIA_JNI(jlong, transferNew)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    jlong id = 0;
    pthread_mutex_lock(&media_lock);
    if (media_next_id > 0 && media_next_id < INT64_MAX) {
        for (size_t i = 0; i < MEDIA_SLOTS; ++i) {
            if (media_slots[i].id != 0) continue;
            XMFileTransfer *pointer = xm_file_transfer_new();
            if (pointer != NULL) {
                id = media_next_id++;
                media_slots[i] = (MediaSlot){id, pointer, 0, 0, 0, 0};
            }
            break;
        }
    }
    pthread_mutex_unlock(&media_lock);
    return id;
}
MEDIA_JNI(void, transferCancel)(JNIEnv *env, jclass cls, jlong id) {
    (void)env; (void)cls;
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL) xm_file_transfer_cancel(slot->pointer);
    pthread_mutex_unlock(&media_lock);
}
MEDIA_JNI(jlong, transferProgress)(JNIEnv *env, jclass cls, jlong id) {
    (void)env; (void)cls;
    uint64_t value = 0;
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL) value = xm_file_transfer_progress(slot->pointer);
    pthread_mutex_unlock(&media_lock);
    // Preserve all u64 bits (the stage occupies the high byte).
    return (jlong)value;
}
MEDIA_JNI(void, transferClose)(JNIEnv *env, jclass cls, jlong id) {
    (void)env; (void)cls;
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL) {
        xm_file_transfer_cancel(slot->pointer);
        slot->closing = 1;
        if (media_idle(slot)) media_clear(slot);
    }
    pthread_mutex_unlock(&media_lock);
}
static XMFileTransfer *media_acquire(jlong id) {
    XMFileTransfer *pointer = NULL;
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL && !slot->busy && !slot->closing && !slot->used) {
        slot->busy = 1;
        slot->used = 1;
        pointer = slot->pointer;
    }
    pthread_mutex_unlock(&media_lock);
    return pointer;
}
static void media_release(jlong id) {
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL) {
        slot->busy = 0;
        if (slot->closing && media_idle(slot)) media_clear(slot);
    }
    pthread_mutex_unlock(&media_lock);
}
/* Repeatable, refcounted hold for handles that keep one signal across many calls.
 * Unlike media_acquire it does not consume the slot, so a stream may read window
 * after window with the same signal. A closing slot is refused, and the pointer is
 * only freed once the last borrow is gone. */
static XMFileTransfer *media_borrow(jlong id) {
    XMFileTransfer *pointer = NULL;
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL && !slot->closing && slot->pointer != NULL) {
        slot->borrows++;
        pointer = slot->pointer;
    }
    pthread_mutex_unlock(&media_lock);
    return pointer;
}
static void media_unborrow(jlong id) {
    pthread_mutex_lock(&media_lock);
    MediaSlot *slot = media_find(id);
    if (slot != NULL && slot->borrows > 0) {
        slot->borrows--;
        if (slot->closing && media_idle(slot)) media_clear(slot);
    }
    pthread_mutex_unlock(&media_lock);
}
XMFileTransfer *xm_transfer_slot_acquire(jlong id) {
    return media_acquire(id);
}
void xm_transfer_slot_release(jlong id) {
    media_release(id);
}
XMFileTransfer *xm_transfer_slot_borrow(jlong id) {
    return media_borrow(id);
}
void xm_transfer_slot_unborrow(jlong id) {
    media_unborrow(id);
}
static uint8_t *media_control(JNIEnv *env, jbyteArray input, size_t *len) {
    if (input == NULL) return NULL;
    jsize count = (*env)->GetArrayLength(env, input);
    if (count <= 0 || count > MEDIA_CONTROL_MAX) return NULL;
    uint8_t *bytes = malloc((size_t)count);
    if (bytes == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, input, 0, count, (jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) { free(bytes); return NULL; }
    *len = (size_t)count;
    return bytes;
}
static jbyteArray media_reply(JNIEnv *env, XMNativeReply reply, size_t maximum) {
    jbyteArray result = NULL;
    if (reply.bytes != NULL && reply.len > 0 && reply.len <= maximum) {
        result = (*env)->NewByteArray(env, (jsize)reply.len);
        if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0,
            (jsize)reply.len, (const jbyte *)reply.bytes);
    }
    xm_session_reply_free(reply);
    return result;
}
// dup protects the numeric descriptor from close/reuse after admission. It does
// not isolate its file offset or competing writes: the host owns that contract.
static int media_destination(jint fd) {
    if (fd < 0) return -1;
    int copy = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (copy < 0) return -1;
    struct stat st;
    int flags = fcntl(copy, F_GETFL);
    if (flags < 0 || (flags & O_ACCMODE) != O_RDWR || (flags & O_APPEND) ||
        fstat(copy, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size != 0 ||
        st.st_nlink != 1 || (st.st_mode & 0077) != 0 || st.st_uid != geteuid() ||
        lseek(copy, 0, SEEK_CUR) != 0) {
        close(copy);
        return -1;
    }
    return copy;
}
// kind: 0 attachment, 1 video, 2 original picture, 3 moments, 4 favorite, 5 channels.
// Returns a JSON receipt/error, never the file itself. Null is bridge rejection/allocation failure, NOT success.
MEDIA_JNI(jbyteArray, fetchInto)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer, jint kind) {
    (void)cls;
    if (session == 0 || kind < 0 || kind > 5) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); close(copy); return NULL; }
    const XMNativeSession *owner = (const XMNativeSession *)(intptr_t)session;
    XMNativeReply reply;
    switch (kind) {
        case 0: reply = xm_session_fetch_file_into(owner, bytes, len, copy, signal); break;
        case 1: reply = xm_session_fetch_video_into(owner, bytes, len, copy, signal); break;
        case 2: reply = xm_session_fetch_original_picture_into(owner, bytes, len, copy, signal); break;
        case 3: reply = xm_session_fetch_moments_into(owner, bytes, len, copy, signal); break;
        case 4: reply = xm_session_fetch_favorite_into(owner, bytes, len, copy, signal); break;
        default: reply = xm_session_fetch_channels_into(owner, bytes, len, copy, signal); break;
    }
    free(bytes);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}
MEDIA_JNI(jbyteArray, fetchFileBounded)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer, jlong maximum) {
    (void)cls;
    if (session == 0 || maximum <= 0 || maximum > 32 * 1024 * 1024) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); close(copy); return NULL; }
    XMNativeReply reply = xm_session_fetch_file_into_bounded(
        (const XMNativeSession *)(intptr_t)session, bytes, len, copy, signal, (uint64_t)maximum);
    free(bytes);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}
// kind: 0 picture JSON preview, 1 voice bytes/error envelope. The upper bound
// limits JNI copying; shared Rust additionally enforces authenticated reservations.
MEDIA_JNI(jbyteArray, fetchPreview)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jlong transfer, jint kind, jint maximum) {
    (void)cls;
    size_t cap = kind == 0 ? MEDIA_PREVIEW_MAX : MEDIA_VOICE_MAX;
    if (session == 0 || kind < 0 || kind > 1 || maximum <= 0 || (size_t)maximum > cap) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); return NULL; }
    const XMNativeSession *owner = (const XMNativeSession *)(intptr_t)session;
    XMNativeReply reply = kind == 0
        ? xm_session_fetch_picture_preview(owner, bytes, len, signal)
        : xm_session_fetch_voice(owner, bytes, len, signal);
    free(bytes);
    media_release(transfer);
    return media_reply(env, reply, (size_t)maximum);
}
MEDIA_JNI(jlong, offer)(JNIEnv *env, jclass cls, jbyteArray control, jboolean original) {
    (void)cls;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    if (bytes == NULL) return 0;
    uint64_t value = original ? xm_original_picture_offer(bytes, len)
        : xm_media_prefetch_reservation(bytes, len);
    free(bytes);
    return (jlong)value;
}
MEDIA_JNI(jboolean, forwardSourceEligible)(JNIEnv *env, jclass cls, jbyteArray control) {
    (void)cls;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    if (bytes == NULL) return JNI_FALSE;
    uint8_t ok = xm_forward_source_eligible(bytes, len);
    free(bytes);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/* --- Moments streaming preparation ---
 *
 * prepareMomentsMedia returns a job handle, or 0 with [failure] holding the Rust
 * refusal envelope (1..4096 bytes) when admission itself was refused. The host
 * MUST free that envelope's bytes exactly once: this function does it for the
 * Kotlin side by copying into the out array and freeing the native reply, so the
 * host never sees a borrowed pointer.
 *
 * momentsMediaJobInto consumes the job into an empty, exclusively owned private
 * file and returns a small JSON receipt. The job permits ONE invocation; the host
 * frees it afterwards with momentsMediaJobFree. A job that is never consumed must
 * still be freed, otherwise its frozen source and account lease leak.
 */
MEDIA_JNI(jlong, prepareMomentsMedia)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jbyteArray failure_out, jintArray failure_len_out) {
    (void)cls;
    if (failure_len_out != NULL && (*env)->GetArrayLength(env, failure_len_out) > 0) {
        jint zero = 0;
        (*env)->SetIntArrayRegion(env, failure_len_out, 0, 1, &zero);
    }
    if (session == 0) return 0;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    if (bytes == NULL) return 0;
    XMNativeReply failure = {NULL, 0};
    XMMomentsMediaJob *job = xm_session_prepare_moments_media(
        (const XMNativeSession *)(intptr_t)session, bytes, len, &failure);
    free(bytes);
    /* Copy a refusal out for the host, then release the native reply either way.
     * The length is reported separately because the JSON envelope contains no
     * terminator the host could scan for. */
    if (failure_out != NULL && failure.bytes != NULL && failure.len > 0 &&
        failure.len <= 4096 && (*env)->GetArrayLength(env, failure_out) >= (jsize)failure.len) {
        (*env)->SetByteArrayRegion(env, failure_out, 0, (jsize)failure.len,
                                   (const jbyte *)failure.bytes);
        if (failure_len_out != NULL && (*env)->GetArrayLength(env, failure_len_out) > 0) {
            jint written = (jint)failure.len;
            (*env)->SetIntArrayRegion(env, failure_len_out, 0, 1, &written);
        }
    }
    xm_session_reply_free(failure);
    return (jlong)(intptr_t)job;
}

MEDIA_JNI(jbyteArray, momentsMediaJobInto)(JNIEnv *env, jclass cls, jlong job,
    jint fd, jlong transfer) {
    (void)cls;
    if (job == 0) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    XMFileTransfer *signal = media_acquire(transfer);
    if (signal == NULL) {
        close(copy);
        return NULL;
    }
    XMNativeReply reply = xm_moments_media_job_into(
        (const XMMomentsMediaJob *)(intptr_t)job, copy, signal);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}

MEDIA_JNI(void, momentsMediaJobFree)(JNIEnv *env, jclass cls, jlong job) {
    (void)env;
    (void)cls;
    if (job != 0) xm_moments_media_job_free((XMMomentsMediaJob *)(intptr_t)job);
}
