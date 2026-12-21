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

typedef struct XMNativeSession XMNativeSession;
typedef struct XMFileTransfer XMFileTransfer;
typedef struct { const uint8_t *bytes; size_t len; } XMNativeReply;
extern XMFileTransfer *xm_file_transfer_new(void);
extern void xm_file_transfer_cancel(const XMFileTransfer *);
extern uint64_t xm_file_transfer_progress(const XMFileTransfer *);
extern void xm_file_transfer_free(XMFileTransfer *);
extern void xm_session_reply_free(XMNativeReply);
extern uint64_t xm_original_picture_offer(const uint8_t *, size_t);
extern uint64_t xm_media_prefetch_reservation(const uint8_t *, size_t);
extern uint8_t xm_forward_source_eligible(const uint8_t *, size_t);
extern XMNativeReply xm_session_fetch_file_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_file_into_bounded(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *, uint64_t);
extern XMNativeReply xm_session_fetch_video_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_original_picture_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_picture_preview(const XMNativeSession *, const uint8_t *, size_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_voice(const XMNativeSession *, const uint8_t *, size_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_favorite_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
// Prepared Moments jobs stay usable for one invocation only; this legacy wrapper
// prepares on the caller thread and consumes the slot immediately.
extern XMNativeReply xm_session_fetch_moments_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);
extern XMNativeReply xm_session_fetch_channels_into(const XMNativeSession *, const uint8_t *, size_t, int32_t, const XMFileTransfer *);

#define MEDIA_JNI(ret, name) JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_MediaNative_##name
#define MEDIA_CONTROL_MAX (2 * 1024 * 1024)
#define MEDIA_PREVIEW_MAX (2 * 1024 * 1024)
#define MEDIA_VOICE_MAX (16 * 1024 * 1024)
#define MEDIA_SLOTS 64
// IDs are never pointers and never reused, including after close. One download
// per transfer; cancel/progress can run concurrently, free cannot race a borrow.
typedef struct { jlong id; XMFileTransfer *pointer; int busy; int closing; int used; } MediaSlot;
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
                media_slots[i] = (MediaSlot){id, pointer, 0, 0, 0};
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
        if (!slot->busy) media_clear(slot);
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
        if (slot->closing) media_clear(slot);
    }
    pthread_mutex_unlock(&media_lock);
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
// kind: 0 attachment, 1 video, 2 original picture. Returns a JSON receipt/error,
// never the file itself. Null is bridge rejection/allocation failure, NOT success.
MEDIA_JNI(jbyteArray, fetchInto)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer, jint kind) {
    (void)cls;
    if (session == 0 || kind < 0 || kind > 2) return NULL;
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
        default: reply = xm_session_fetch_original_picture_into(owner, bytes, len, copy, signal); break;
    }
    free(bytes);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}
// Cloud favorite asset: control is {generation, account, selection} (Rust caps it at
// 4096 bytes) and the reply is a verifiedFile receipt or a problem envelope, never
// the file itself. Null is bridge rejection, NOT a successful download.
MEDIA_JNI(jbyteArray, fetchFavoriteInto)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer) {
    (void)cls;
    if (session == 0) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); close(copy); return NULL; }
    XMNativeReply reply = xm_session_fetch_favorite_into(
        (const XMNativeSession *)(intptr_t)session, bytes, len, copy, signal);
    free(bytes);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}
// Moments media: control is {account, generation, post, version, index, preview,
// comment_index?, comment_kind?}. Rust resolves the source from the authenticated
// post snapshot, so the host never supplies URLs or keys. The reply is a
// verifiedFile receipt plus momentsMediaKind, or an error envelope; the file
// itself is written through the duplicated descriptor. Null is bridge rejection.
MEDIA_JNI(jbyteArray, fetchMomentsInto)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer) {
    (void)cls;
    if (session == 0) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); close(copy); return NULL; }
    XMNativeReply reply = xm_session_fetch_moments_into(
        (const XMNativeSession *)(intptr_t)session, bytes, len, copy, signal);
    free(bytes);
    close(copy);
    media_release(transfer);
    return media_reply(env, reply, 4096);
}
// Channels video: control is {thread, server_id, packet} (base64). Rust resolves
// the signed URL from the account's message snapshot; the reply is a verifiedFile
// receipt (byteCount, sha256) or an error envelope. Never returns the file itself.
MEDIA_JNI(jbyteArray, fetchChannelsInto)(JNIEnv *env, jclass cls, jlong session,
    jbyteArray control, jint fd, jlong transfer) {
    (void)cls;
    if (session == 0) return NULL;
    int copy = media_destination(fd);
    if (copy < 0) return NULL;
    size_t len = 0;
    uint8_t *bytes = media_control(env, control, &len);
    XMFileTransfer *signal = bytes != NULL ? media_acquire(transfer) : NULL;
    if (signal == NULL) { free(bytes); close(copy); return NULL; }
    XMNativeReply reply = xm_session_fetch_channels_into(
        (const XMNativeSession *)(intptr_t)session, bytes, len, copy, signal);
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
