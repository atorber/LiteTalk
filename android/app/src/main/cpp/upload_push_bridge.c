/*
 * JNI bridge for Batch 1-3 native capabilities:
 * - Chat media uploads (picture, original picture, video, original video, voice PCM, file, sticker)
 * - Moments publish & Cloud Favorite Note/Media upload
 * - Sticker fetch / library / pack download / creation / built-in stickers & SILK/WAV voice codec
 * - Passive push keep-alive & direct route refresh / probe / coverage
 *
 * Every function matches the exact C ABI exported by libxiaomei_protocol_bridge.a
 * (verified against ios/App/ProtocolBridge.h).
 */

#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct XMNativeSession XMNativeSession;
typedef struct XMFileTransfer XMFileTransfer;
typedef struct {
    const uint8_t *bytes;
    size_t len;
} XMNativeReply;

/* Reply free & transfer control */
extern void xm_session_reply_free(XMNativeReply reply);
extern XMFileTransfer *xm_file_transfer_new(void);
extern void xm_file_transfer_cancel(const XMFileTransfer *transfer);
extern uint64_t xm_file_transfer_progress(const XMFileTransfer *transfer);
extern void xm_file_transfer_free(XMFileTransfer *transfer);

/* Media uploads */
extern XMNativeReply xm_session_send_picture(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *jpeg, size_t jpeg_len);
extern XMNativeReply xm_session_send_original_picture(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *jpeg, size_t jpeg_len, int32_t source_fd,
    int32_t journal_fd, const XMFileTransfer *transfer);
extern XMNativeReply xm_session_send_video(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *movie, size_t movie_len,
    const uint8_t *poster, size_t poster_len);
extern XMNativeReply xm_session_send_original_video(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *movie, size_t movie_len, const uint8_t *poster,
    size_t poster_len, int32_t source_fd, int32_t journal_fd,
    const XMFileTransfer *transfer);
extern XMNativeReply xm_session_send_voice(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *pcm, size_t pcm_len);
extern XMNativeReply xm_session_send_file(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *contents, size_t contents_len);
extern XMNativeReply xm_session_send_file_from_fd(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    int32_t source_fd, int32_t journal_fd, const XMFileTransfer *transfer);
extern XMNativeReply xm_session_send_sticker(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *gif, size_t gif_len);

/* Moments publish & Cloud Favorite upload */
extern XMNativeReply xm_session_publish_moment(
    const XMNativeSession *session, const uint8_t *control, size_t len,
    const uint8_t *const *media_ptrs, const size_t *media_lens,
    size_t media_count, const XMFileTransfer *transfer);
extern XMNativeReply xm_session_favorite_upload(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const int32_t *fds, size_t count, const XMFileTransfer *transfer);

/* Sticker & Voice local/session helpers */
extern uint8_t xm_is_silk_prefix(const uint8_t *input, size_t len);
extern XMNativeReply xm_voice_pcm_wav(const uint8_t *input, size_t len);
extern XMNativeReply xm_decode_imported_silk(const uint8_t *input, size_t len);
extern uint8_t xm_sticker_can_send(const uint8_t *input, size_t len);
extern XMNativeReply xm_sticker_still_preview(const uint8_t *input, size_t len);
extern XMNativeReply xm_make_sticker(
    const uint8_t *options, size_t options_len,
    const uint8_t *source, size_t source_len);
extern size_t xm_builtin_sticker(uint8_t index, uint8_t *output, size_t capacity);
extern XMNativeReply xm_session_fetch_sticker(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const XMFileTransfer *transfer, uint8_t *status,
    uint8_t *trace, size_t trace_len);
extern XMNativeReply xm_session_library_sticker(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    uint8_t *status, uint8_t *trace, size_t trace_len);
extern XMNativeReply xm_session_download_sticker_pack(
    const XMNativeSession *session, const uint8_t *input, size_t len);
extern XMNativeReply xm_session_save_prepared_sticker(
    const XMNativeSession *session, const uint8_t *input, size_t len,
    const uint8_t *gif, size_t gif_len);

/* Passive push keep-alive */
extern uint8_t xm_session_enter_passive_push_ex(
    const XMNativeSession *session, uint64_t generation, uint8_t allow_reconnect);
extern uint8_t xm_session_resume_passive_push(
    const XMNativeSession *session, uint64_t generation);
extern uint8_t xm_session_set_push_network_path(
    const XMNativeSession *session, uint64_t generation, uint8_t path);
extern uint64_t xm_session_take_push_events(
    const XMNativeSession *session, uint64_t generation);
extern uint8_t xm_session_update_push_cursor(
    const XMNativeSession *session, uint64_t generation,
    const uint8_t *cursor, size_t len);
extern uint8_t xm_session_set_scene_parked(
    const XMNativeSession *session, uint8_t parked);
extern void xm_session_drain_push(const XMNativeSession *session);

/* Direct route management */
extern XMNativeReply xm_session_refresh_direct_profile(const uint8_t *input, size_t len);
extern XMNativeReply xm_session_probe_direct_routes(const uint8_t *input, size_t len);
extern uint32_t xm_session_direct_route_coverage(const uint8_t *input, size_t len);
extern uint8_t xm_session_direct_profiles_match(
    const uint8_t *route, size_t route_len,
    const uint8_t *vault, size_t vault_len);

#define MAX_NATIVE_REPLY_BYTES (64U * 1024U * 1024U)
#define MAX_MOMENT_MEDIA 9

static jbyteArray reply_to_jbyte_array(JNIEnv *env, XMNativeReply reply) {
    if (!reply.bytes || reply.len == 0 || reply.len > MAX_NATIVE_REPLY_BYTES) {
        xm_session_reply_free(reply);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)reply.len);
    if (out != NULL) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)reply.len, (const jbyte *)reply.bytes);
    }
    xm_session_reply_free(reply);
    return out;
}

static bool borrow_bytes(JNIEnv *env, jbyteArray arr, jbyte **ptr_out, size_t *len_out) {
    if (arr == NULL) return false;
    jsize n = (*env)->GetArrayLength(env, arr);
    if (n < 0) return false;
    if (n == 0) {
        *ptr_out = NULL;
        *len_out = 0;
        return true;
    }
    jbyte *p = (*env)->GetByteArrayElements(env, arr, NULL);
    if (p == NULL) return false;
    *ptr_out = p;
    *len_out = (size_t)n;
    return true;
}

static void release_bytes(JNIEnv *env, jbyteArray arr, jbyte *ptr) {
    if (arr != NULL && ptr != NULL) {
        (*env)->ReleaseByteArrayElements(env, arr, ptr, JNI_ABORT);
    }
}

#define UP_JNI(ret, name) \
    JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_UploadPushNative_##name

/* ---------- Transfer handle helpers ---------- */

UP_JNI(jlong, transferNew)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)(uintptr_t)xm_file_transfer_new();
}

UP_JNI(void, transferCancel)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle != 0) xm_file_transfer_cancel((const XMFileTransfer *)(uintptr_t)handle);
}

UP_JNI(jlong, transferProgress)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle == 0) return 0;
    return (jlong)xm_file_transfer_progress((const XMFileTransfer *)(uintptr_t)handle);
}

UP_JNI(void, transferFree)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle != 0) xm_file_transfer_free((XMFileTransfer *)(uintptr_t)handle);
}

/* ---------- Chat Media Uploads ---------- */

UP_JNI(jbyteArray, sendPicture)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray jpeg
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !jpeg) return NULL;
    jbyte *c_ptr = NULL, *j_ptr = NULL;
    size_t c_len = 0, j_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, jpeg, &j_ptr, &j_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_picture(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)j_ptr, j_len);
    release_bytes(env, jpeg, j_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendOriginalPicture)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray jpeg,
    jint source_fd, jint journal_fd, jlong transfer_h
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control || !jpeg || !t) return NULL;
    jbyte *c_ptr = NULL, *j_ptr = NULL;
    size_t c_len = 0, j_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, jpeg, &j_ptr, &j_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_original_picture(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)j_ptr, j_len,
        (int32_t)source_fd, (int32_t)journal_fd, t);
    release_bytes(env, jpeg, j_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendVideo)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jbyteArray movie, jbyteArray poster
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !movie || !poster) return NULL;
    jbyte *c_ptr = NULL, *m_ptr = NULL, *p_ptr = NULL;
    size_t c_len = 0, m_len = 0, p_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, movie, &m_ptr, &m_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    if (!borrow_bytes(env, poster, &p_ptr, &p_len)) {
        release_bytes(env, movie, m_ptr);
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_video(
        s, (const uint8_t *)c_ptr, c_len,
        (const uint8_t *)m_ptr, m_len,
        (const uint8_t *)p_ptr, p_len);
    release_bytes(env, poster, p_ptr);
    release_bytes(env, movie, m_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendOriginalVideo)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jbyteArray movie, jbyteArray poster, jint source_fd, jint journal_fd, jlong transfer_h
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control || !movie || !poster || !t) return NULL;
    jbyte *c_ptr = NULL, *m_ptr = NULL, *p_ptr = NULL;
    size_t c_len = 0, m_len = 0, p_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, movie, &m_ptr, &m_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    if (!borrow_bytes(env, poster, &p_ptr, &p_len)) {
        release_bytes(env, movie, m_ptr);
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_original_video(
        s, (const uint8_t *)c_ptr, c_len,
        (const uint8_t *)m_ptr, m_len,
        (const uint8_t *)p_ptr, p_len,
        (int32_t)source_fd, (int32_t)journal_fd, t);
    release_bytes(env, poster, p_ptr);
    release_bytes(env, movie, m_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendVoice)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray pcm
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !pcm) return NULL;
    jbyte *c_ptr = NULL, *p_ptr = NULL;
    size_t c_len = 0, p_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, pcm, &p_ptr, &p_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_voice(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)p_ptr, p_len);
    release_bytes(env, pcm, p_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendFile)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray contents
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !contents) return NULL;
    jbyte *c_ptr = NULL, *f_ptr = NULL;
    size_t c_len = 0, f_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, contents, &f_ptr, &f_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_file(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)f_ptr, f_len);
    release_bytes(env, contents, f_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendFileFromFd)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jint source_fd, jint journal_fd, jlong transfer_h
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control || !t) return NULL;
    jbyte *c_ptr = NULL;
    size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    XMNativeReply reply = xm_session_send_file_from_fd(
        s, (const uint8_t *)c_ptr, c_len, (int32_t)source_fd, (int32_t)journal_fd, t);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, sendSticker)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray gif
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !gif) return NULL;
    jbyte *c_ptr = NULL, *g_ptr = NULL;
    size_t c_len = 0, g_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, gif, &g_ptr, &g_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_send_sticker(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)g_ptr, g_len);
    release_bytes(env, gif, g_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

/* ---------- Moments Publish & Cloud Favorite Upload ---------- */

UP_JNI(jbyteArray, publishMoment)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jobjectArray media_blobs, jlong transfer_h
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control) return NULL;
    jbyte *c_ptr = NULL;
    size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;

    size_t count = 0;
    jbyteArray arrs[MAX_MOMENT_MEDIA] = {0};
    jbyte *raw_ptrs[MAX_MOMENT_MEDIA] = {0};
    const uint8_t *ptrs[MAX_MOMENT_MEDIA] = {0};
    size_t lens[MAX_MOMENT_MEDIA] = {0};

    if (media_blobs != NULL) {
        jsize n = (*env)->GetArrayLength(env, media_blobs);
        if (n < 0 || n > MAX_MOMENT_MEDIA) {
            release_bytes(env, control, c_ptr);
            return NULL;
        }
        count = (size_t)n;
        for (size_t i = 0; i < count; i++) {
            arrs[i] = (jbyteArray)(*env)->GetObjectArrayElement(env, media_blobs, (jsize)i);
            if (!borrow_bytes(env, arrs[i], &raw_ptrs[i], &lens[i])) {
                for (size_t k = 0; k < i; k++) {
                    release_bytes(env, arrs[k], raw_ptrs[k]);
                    (*env)->DeleteLocalRef(env, arrs[k]);
                }
                if (arrs[i]) (*env)->DeleteLocalRef(env, arrs[i]);
                release_bytes(env, control, c_ptr);
                return NULL;
            }
            ptrs[i] = (const uint8_t *)raw_ptrs[i];
        }
    }

    XMNativeReply reply = xm_session_publish_moment(
        s, (const uint8_t *)c_ptr, c_len,
        count > 0 ? ptrs : NULL, count > 0 ? lens : NULL, count, t);

    for (size_t i = 0; i < count; i++) {
        release_bytes(env, arrs[i], raw_ptrs[i]);
        if (arrs[i]) (*env)->DeleteLocalRef(env, arrs[i]);
    }
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, favoriteUpload)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jintArray fds_arr, jlong transfer_h
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control || !t) return NULL;
    jbyte *c_ptr = NULL;
    size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;

    jint *fd_elems = NULL;
    size_t fd_count = 0;
    if (fds_arr != NULL) {
        jsize n = (*env)->GetArrayLength(env, fds_arr);
        if (n > 0) {
            fd_elems = (*env)->GetIntArrayElements(env, fds_arr, NULL);
            if (!fd_elems) {
                release_bytes(env, control, c_ptr);
                return NULL;
            }
            fd_count = (size_t)n;
        }
    }

    XMNativeReply reply = xm_session_favorite_upload(
        s, (const uint8_t *)c_ptr, c_len, (const int32_t *)fd_elems, fd_count, t);

    if (fd_elems != NULL) {
        (*env)->ReleaseIntArrayElements(env, fds_arr, fd_elems, JNI_ABORT);
    }
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

/* ---------- Sticker & Voice Helpers ---------- */

UP_JNI(jboolean, isSilkPrefix)(JNIEnv *env, jclass cls, jbyteArray data) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, data, &ptr, &len)) return JNI_FALSE;
    uint8_t ok = xm_is_silk_prefix((const uint8_t *)ptr, len);
    release_bytes(env, data, ptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jbyteArray, voicePcmWav)(JNIEnv *env, jclass cls, jbyteArray pcm) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, pcm, &ptr, &len)) return NULL;
    XMNativeReply reply = xm_voice_pcm_wav((const uint8_t *)ptr, len);
    release_bytes(env, pcm, ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, decodeImportedSilk)(JNIEnv *env, jclass cls, jbyteArray silk) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, silk, &ptr, &len)) return NULL;
    XMNativeReply reply = xm_decode_imported_silk((const uint8_t *)ptr, len);
    release_bytes(env, silk, ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jboolean, stickerCanSend)(JNIEnv *env, jclass cls, jbyteArray data) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, data, &ptr, &len)) return JNI_FALSE;
    uint8_t ok = xm_sticker_can_send((const uint8_t *)ptr, len);
    release_bytes(env, data, ptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jbyteArray, stickerStillPreview)(JNIEnv *env, jclass cls, jbyteArray data) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, data, &ptr, &len)) return NULL;
    XMNativeReply reply = xm_sticker_still_preview((const uint8_t *)ptr, len);
    release_bytes(env, data, ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, makeSticker)(
    JNIEnv *env, jclass cls, jbyteArray options, jbyteArray source
) {
    (void)cls;
    jbyte *o_ptr = NULL, *s_ptr = NULL;
    size_t o_len = 0, s_len = 0;
    if (!borrow_bytes(env, options, &o_ptr, &o_len)) return NULL;
    if (!borrow_bytes(env, source, &s_ptr, &s_len)) {
        release_bytes(env, options, o_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_make_sticker(
        (const uint8_t *)o_ptr, o_len, (const uint8_t *)s_ptr, s_len);
    release_bytes(env, source, s_ptr);
    release_bytes(env, options, o_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, builtinSticker)(JNIEnv *env, jclass cls, jint index) {
    (void)cls;
    if (index < 0 || index > 255) return NULL;
    size_t cap = 64 * 1024;
    uint8_t *buf = (uint8_t *)malloc(cap);
    if (!buf) return NULL;
    size_t written = xm_builtin_sticker((uint8_t)index, buf, cap);
    jbyteArray out = NULL;
    if (written > 0 && written <= cap) {
        out = (*env)->NewByteArray(env, (jsize)written);
        if (out != NULL) {
            (*env)->SetByteArrayRegion(env, out, 0, (jsize)written, (const jbyte *)buf);
        }
    }
    free(buf);
    return out;
}

UP_JNI(jbyteArray, fetchSticker)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control,
    jlong transfer_h, jintArray status_out
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    const XMFileTransfer *t = (const XMFileTransfer *)(uintptr_t)transfer_h;
    if (!s || !control) return NULL;
    jbyte *c_ptr = NULL; size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    uint8_t status = 0;
    XMNativeReply reply = xm_session_fetch_sticker(
        s, (const uint8_t *)c_ptr, c_len, t, &status, NULL, 0);
    release_bytes(env, control, c_ptr);
    if (status_out != NULL && (*env)->GetArrayLength(env, status_out) > 0) {
        jint st = (jint)status;
        (*env)->SetIntArrayRegion(env, status_out, 0, 1, &st);
    }
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, librarySticker)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jintArray status_out
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control) return NULL;
    jbyte *c_ptr = NULL; size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    uint8_t status = 0;
    XMNativeReply reply = xm_session_library_sticker(
        s, (const uint8_t *)c_ptr, c_len, &status, NULL, 0);
    release_bytes(env, control, c_ptr);
    if (status_out != NULL && (*env)->GetArrayLength(env, status_out) > 0) {
        jint st = (jint)status;
        (*env)->SetIntArrayRegion(env, status_out, 0, 1, &st);
    }
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, downloadStickerPack)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control) return NULL;
    jbyte *c_ptr = NULL; size_t c_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    XMNativeReply reply = xm_session_download_sticker_pack(s, (const uint8_t *)c_ptr, c_len);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, savePreparedSticker)(
    JNIEnv *env, jclass cls, jlong session_h, jbyteArray control, jbyteArray gif
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !control || !gif) return NULL;
    jbyte *c_ptr = NULL, *g_ptr = NULL;
    size_t c_len = 0, g_len = 0;
    if (!borrow_bytes(env, control, &c_ptr, &c_len)) return NULL;
    if (!borrow_bytes(env, gif, &g_ptr, &g_len)) {
        release_bytes(env, control, c_ptr);
        return NULL;
    }
    XMNativeReply reply = xm_session_save_prepared_sticker(
        s, (const uint8_t *)c_ptr, c_len, (const uint8_t *)g_ptr, g_len);
    release_bytes(env, gif, g_ptr);
    release_bytes(env, control, c_ptr);
    return reply_to_jbyte_array(env, reply);
}

/* ---------- Passive Push Keep-Alive ---------- */

UP_JNI(jboolean, enterPassivePush)(
    JNIEnv *env, jclass cls, jlong session_h, jlong generation, jboolean allow_reconnect
) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s) return JNI_FALSE;
    return xm_session_enter_passive_push_ex(s, (uint64_t)generation, allow_reconnect ? 1 : 0)
        ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jboolean, resumePassivePush)(
    JNIEnv *env, jclass cls, jlong session_h, jlong generation
) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s) return JNI_FALSE;
    return xm_session_resume_passive_push(s, (uint64_t)generation) ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jboolean, setPushNetworkPath)(
    JNIEnv *env, jclass cls, jlong session_h, jlong generation, jint path
) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || path < 0 || path > 2) return JNI_FALSE;
    return xm_session_set_push_network_path(s, (uint64_t)generation, (uint8_t)path)
        ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jlong, takePushEvents)(
    JNIEnv *env, jclass cls, jlong session_h, jlong generation
) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s) return 0;
    return (jlong)xm_session_take_push_events(s, (uint64_t)generation);
}

UP_JNI(jboolean, updatePushCursor)(
    JNIEnv *env, jclass cls, jlong session_h, jlong generation, jbyteArray cursor
) {
    (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s || !cursor) return JNI_FALSE;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, cursor, &ptr, &len)) return JNI_FALSE;
    uint8_t ok = xm_session_update_push_cursor(s, (uint64_t)generation, (const uint8_t *)ptr, len);
    release_bytes(env, cursor, ptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(jboolean, setSceneParked)(
    JNIEnv *env, jclass cls, jlong session_h, jboolean parked
) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (!s) return JNI_FALSE;
    return xm_session_set_scene_parked(s, parked ? 1 : 0) ? JNI_TRUE : JNI_FALSE;
}

UP_JNI(void, drainPush)(JNIEnv *env, jclass cls, jlong session_h) {
    (void)env; (void)cls;
    const XMNativeSession *s = (const XMNativeSession *)(uintptr_t)session_h;
    if (s) xm_session_drain_push(s);
}

/* ---------- Direct Route Diagnostics & Refresh ---------- */

UP_JNI(jbyteArray, refreshDirectProfile)(JNIEnv *env, jclass cls, jbyteArray profile) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, profile, &ptr, &len)) return NULL;
    XMNativeReply reply = xm_session_refresh_direct_profile((const uint8_t *)ptr, len);
    release_bytes(env, profile, ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jbyteArray, probeDirectRoutes)(JNIEnv *env, jclass cls, jbyteArray profile) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, profile, &ptr, &len)) return NULL;
    XMNativeReply reply = xm_session_probe_direct_routes((const uint8_t *)ptr, len);
    release_bytes(env, profile, ptr);
    return reply_to_jbyte_array(env, reply);
}

UP_JNI(jint, directRouteCoverage)(JNIEnv *env, jclass cls, jbyteArray profile) {
    (void)cls;
    jbyte *ptr = NULL; size_t len = 0;
    if (!borrow_bytes(env, profile, &ptr, &len)) return 0;
    uint32_t mask = xm_session_direct_route_coverage((const uint8_t *)ptr, len);
    release_bytes(env, profile, ptr);
    return (jint)mask;
}

UP_JNI(jboolean, directProfilesMatch)(
    JNIEnv *env, jclass cls, jbyteArray route, jbyteArray vault
) {
    (void)cls;
    jbyte *r_ptr = NULL, *v_ptr = NULL;
    size_t r_len = 0, v_len = 0;
    if (!borrow_bytes(env, route, &r_ptr, &r_len)) return JNI_FALSE;
    if (!borrow_bytes(env, vault, &v_ptr, &v_len)) {
        release_bytes(env, route, r_ptr);
        return JNI_FALSE;
    }
    uint8_t ok = xm_session_direct_profiles_match(
        (const uint8_t *)r_ptr, r_len, (const uint8_t *)v_ptr, v_len);
    release_bytes(env, vault, v_ptr);
    release_bytes(env, route, r_ptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}
