// JNI surface for the shared Rust protocol bridge.
//
// The Rust crate already exports a stable C ABI (see ios/App/ProtocolBridge.h,
// 106 `xm_*` functions). Rather than rewrap it in a Rust `jni` crate, this
// translation unit uses the NDK's <jni.h> directly and keeps the FFI contract
// in one place that both platforms can review side by side.
//
// Direction matters for the two halves:
//   Kotlin → native : the XM_JNI wrappers below.
//   native → Kotlin : `xm_decode_wxgf_still`, which the Rust core calls while
//                     decoding a WXGF (HEVC) still, and the four `xm_vault_*`
//                     functions behind the Android Keystore vault.
// iOS answers the first from VideoToolbox and the second from the Keychain.

#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

extern uint8_t xm_loopback_check(void);
extern uint32_t xm_text_client_id(const uint8_t *, size_t);
extern size_t xm_demo_picture(uint8_t *output, size_t capacity);
extern size_t xm_demo_file(uint8_t *output, size_t capacity);
extern size_t xm_demo_video(uint8_t *output, size_t capacity);
extern size_t xm_demo_voice(uint8_t *output, size_t capacity);
extern size_t xm_builtin_sticker(uint8_t index, uint8_t *output, size_t capacity);
extern size_t xm_preview_picture(const uint8_t *input, size_t input_len,
                                 uint8_t *output, size_t capacity);

typedef struct XMNativeSession XMNativeSession;
typedef struct { const uint8_t *bytes; size_t len; } XMNativeReply;
extern XMNativeReply xm_session_prepare_direct_discovery(void);
extern XMNativeSession *xm_session_new_for_direct_discovery(
    const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeSession *xm_session_new_with_direct_route(
    const uint8_t *, size_t, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_call(const XMNativeSession *, const uint8_t *, size_t);
extern void xm_session_reply_free(XMNativeReply);
extern void xm_session_cancel(XMNativeSession *);
extern void xm_session_free(XMNativeSession *);
extern uint64_t xm_session_push_foreground(const XMNativeSession *, uint8_t);
extern XMNativeReply xm_session_refresh_direct_profile(const uint8_t *, size_t);
extern uint32_t xm_session_direct_route_coverage(const uint8_t *, size_t);
extern uint8_t xm_session_direct_profiles_match(const uint8_t *, size_t,
                                                 const uint8_t *, size_t);
extern XMNativeReply xm_session_probe_direct_routes(const uint8_t *, size_t);

typedef struct XMFileTransfer XMFileTransfer;
extern XMFileTransfer *xm_file_transfer_new(void);
extern void xm_file_transfer_cancel(const XMFileTransfer *);
extern uint64_t xm_file_transfer_progress(const XMFileTransfer *);
extern void xm_file_transfer_free(XMFileTransfer *);
extern XMNativeReply xm_session_publish_moment(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *const *,
    const size_t *, size_t, const XMFileTransfer *);
extern XMNativeReply xm_session_send_picture(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_send_file(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_send_video(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t,
    const uint8_t *, size_t);
extern XMNativeReply xm_session_send_voice(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_send_sticker(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_library_sticker(
    const XMNativeSession *, const uint8_t *, size_t, uint8_t *, uint8_t *, size_t);
extern XMNativeReply xm_session_save_prepared_sticker(
    const XMNativeSession *, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_make_sticker(const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_sticker_still_preview(const uint8_t *, size_t);
extern uint8_t xm_sticker_can_send(const uint8_t *, size_t);
extern XMNativeReply xm_session_favorite_upload(const XMNativeSession *, const uint8_t *,
                                            size_t, const int32_t *, size_t,
                                            const XMFileTransfer *);

// Call ports. The device half of audio/video is owned by Kotlin: every port is
// taken once from the exact foreground call and freed by the same handle.
typedef struct XMCallAudioPort XMCallAudioPort;
typedef struct XMCallVideoPort XMCallVideoPort;
typedef struct {
  uint8_t *bytes;
  size_t len;
  uint32_t timestamp_ms;
  uint8_t codec;
  uint8_t orientation;
  uint8_t flags;
} XMCallVideoFrame;
extern XMCallAudioPort *xm_session_take_call_audio(
    const XMNativeSession *, uint64_t, const uint8_t *, size_t);
extern uint8_t xm_call_audio_render(const XMCallAudioPort *, int16_t *, size_t);
extern uint8_t xm_call_audio_capture(const XMCallAudioPort *, uint32_t,
                                     const int16_t *, size_t);
extern uint8_t xm_call_audio_active(const XMCallAudioPort *);
extern uint32_t xm_call_audio_capture_generation(const XMCallAudioPort *);
extern uint8_t xm_call_audio_set_muted(const XMCallAudioPort *, uint8_t);
extern void xm_call_audio_stop(const XMCallAudioPort *);
extern void xm_call_audio_free(XMCallAudioPort *);
extern XMCallVideoPort *xm_session_take_call_video(
    const XMNativeSession *, uint64_t, const uint8_t *, size_t);
extern XMCallVideoFrame xm_call_video_pop(const XMCallVideoPort *);
extern void xm_call_video_frame_free(XMCallVideoFrame);
extern uint8_t xm_call_video_active(const XMCallVideoPort *);
extern uint8_t xm_call_video_set_watching(const XMCallVideoPort *, uint8_t);
extern void xm_call_video_request_keyframe(const XMCallVideoPort *);
extern void xm_call_video_resync(const XMCallVideoPort *);
extern void xm_call_video_free(XMCallVideoPort *);
extern uint8_t xm_call_video_camera_codec(const XMCallVideoPort *);
extern uint8_t xm_call_video_camera_request(const XMCallVideoPort *, uint8_t,
                                            uint8_t, uint8_t);
extern uint8_t xm_call_video_camera_status(const XMCallVideoPort *);
extern uint32_t xm_call_video_camera_generation(const XMCallVideoPort *);
extern uint8_t xm_call_video_camera_keyframe(const XMCallVideoPort *, uint32_t);
extern uint64_t xm_call_video_camera_sent_packets(const XMCallVideoPort *);
extern uint8_t xm_call_video_camera_frame(const XMCallVideoPort *, uint32_t,
                                           uint32_t, const uint8_t *, size_t);

#define XM_JNI(ret, name) \
  JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_XmNative_##name

XM_JNI(jlong, sessionForeground)(JNIEnv *env, jclass clazz, jlong handle, jboolean active) {
  (void)env;
  (void)clazz;
  return (jlong)xm_session_push_foreground((const XMNativeSession *)(intptr_t)handle, active ? 1 : 0);
}

XM_JNI(jlong, textClientId)(JNIEnv *env, jclass clazz, jbyteArray operation) {
  (void)clazz;
  if (operation == NULL || (*env)->GetArrayLength(env, operation) != 36) return 0;
  uint8_t bytes[36];
  (*env)->GetByteArrayRegion(env, operation, 0, 36, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) return 0;
  return (jlong)xm_text_client_id(bytes, sizeof(bytes));
}

// Every Rust reply is released even if allocation or the Java copy fails.
static jbyteArray session_reply(JNIEnv *env, XMNativeReply reply) {
  jbyteArray result = NULL;
  if (reply.bytes != NULL && reply.len > 0 && reply.len <= 2 * 1024 * 1024) {
    result = (*env)->NewByteArray(env, (jsize)reply.len);
    if (result != NULL) {
      (*env)->SetByteArrayRegion(env, result, 0, (jsize)reply.len,
                                 (const jbyte *)reply.bytes);
    }
  }
  xm_session_reply_free(reply);
  return result;
}

XM_JNI(jbyteArray, prepareDiscovery)(JNIEnv *env, jclass clazz) {
  (void)clazz;
  return session_reply(env, xm_session_prepare_direct_discovery());
}

XM_JNI(jlong, sessionNewDiscovery)(JNIEnv *env, jclass clazz,
                                  jbyteArray profile, jbyteArray installation) {
  (void)clazz;
  if (profile == NULL || installation == NULL ||
      (*env)->GetArrayLength(env, installation) != 16) return 0;
  jsize count = (*env)->GetArrayLength(env, profile);
  if (count <= 0 || count > 16384) return 0;
  uint8_t *bytes = malloc((size_t)count);
  if (bytes == NULL) return 0;
  uint8_t id[16];
  (*env)->GetByteArrayRegion(env, profile, 0, count, (jbyte *)bytes);
  (*env)->GetByteArrayRegion(env, installation, 0, 16, (jbyte *)id);
  XMNativeSession *session = NULL;
  if (!(*env)->ExceptionCheck(env))
    session = xm_session_new_for_direct_discovery(bytes, (size_t)count, id, 16);
  free(bytes);
  return (jlong)(intptr_t)session;
}

// Saved-route session: the route may be refreshed, but the vault binding must
// keep pointing at the slot the accepted credentials were written to.
XM_JNI(jlong, sessionNewDirectRoute)(JNIEnv *env, jclass clazz, jbyteArray route,
                                     jbyteArray vault, jbyteArray installation) {
  (void)clazz;
  if (route == NULL || vault == NULL || installation == NULL ||
      (*env)->GetArrayLength(env, installation) != 16) return 0;
  jsize route_len = (*env)->GetArrayLength(env, route);
  jsize vault_len = (*env)->GetArrayLength(env, vault);
  if (route_len <= 0 || route_len > 16384 || vault_len <= 0 || vault_len > 16384) return 0;
  uint8_t *route_bytes = malloc((size_t)route_len);
  uint8_t *vault_bytes = malloc((size_t)vault_len);
  if (route_bytes == NULL || vault_bytes == NULL) {
    free(route_bytes);
    free(vault_bytes);
    return 0;
  }
  uint8_t id[16];
  (*env)->GetByteArrayRegion(env, route, 0, route_len, (jbyte *)route_bytes);
  (*env)->GetByteArrayRegion(env, vault, 0, vault_len, (jbyte *)vault_bytes);
  (*env)->GetByteArrayRegion(env, installation, 0, 16, (jbyte *)id);
  XMNativeSession *session = NULL;
  if (!(*env)->ExceptionCheck(env))
    session = xm_session_new_with_direct_route(route_bytes, (size_t)route_len,
                                               vault_bytes, (size_t)vault_len, id, 16);
  free(route_bytes);
  free(vault_bytes);
  return (jlong)(intptr_t)session;
}

/// Copy one bounded profile buffer; NULL when the array is missing or oversized.
static uint8_t *profile_bytes(JNIEnv *env, jbyteArray array, size_t *len) {
  if (array == NULL) return NULL;
  jsize size = (*env)->GetArrayLength(env, array);
  if (size <= 0 || size > 16384) return NULL;
  uint8_t *bytes = malloc((size_t)size);
  if (bytes == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, array, 0, size, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) {
    free(bytes);
    return NULL;
  }
  *len = (size_t)size;
  return bytes;
}

/// Re-resolve the bootstrap addresses of a stored route; the reply is a
/// direct_profile envelope or a problem, exactly like prepareDiscovery.
XM_JNI(jbyteArray, refreshDirectProfile)(JNIEnv *env, jclass clazz, jbyteArray route) {
  (void)clazz;
  size_t len = 0;
  uint8_t *bytes = profile_bytes(env, route, &len);
  if (bytes == NULL) return NULL;
  XMNativeReply reply = xm_session_refresh_direct_profile(bytes, len);
  free(bytes);
  return session_reply(env, reply);
}

/// XM_DIRECT_ROUTE_* bits; 0 means the profile could not be decoded.
XM_JNI(jint, directRouteCoverage)(JNIEnv *env, jclass clazz, jbyteArray route) {
  (void)clazz;
  size_t len = 0;
  uint8_t *bytes = profile_bytes(env, route, &len);
  if (bytes == NULL) return 0;
  uint32_t coverage = xm_session_direct_route_coverage(bytes, len);
  free(bytes);
  return (jint)coverage;
}

/// 1 when [route] and [vault] describe the same enrollment (account, label,
/// bootstrap hosts, device identity), 0 otherwise.
XM_JNI(jboolean, directProfilesMatch)(JNIEnv *env, jclass clazz, jbyteArray route,
                                      jbyteArray vault) {
  (void)clazz;
  size_t route_len = 0, vault_len = 0;
  uint8_t *route_bytes = profile_bytes(env, route, &route_len);
  uint8_t *vault_bytes = profile_bytes(env, vault, &vault_len);
  if (route_bytes == NULL || vault_bytes == NULL) {
    free(route_bytes);
    free(vault_bytes);
    return JNI_FALSE;
  }
  uint8_t matches = xm_session_direct_profiles_match(route_bytes, route_len, vault_bytes, vault_len);
  free(route_bytes);
  free(vault_bytes);
  return matches ? JNI_TRUE : JNI_FALSE;
}

/// One short and one long bootstrap connect-and-close; no login, no data.
XM_JNI(jbyteArray, probeDirectRoutes)(JNIEnv *env, jclass clazz, jbyteArray route) {
  (void)clazz;
  size_t len = 0;
  uint8_t *bytes = profile_bytes(env, route, &len);
  if (bytes == NULL) return NULL;
  XMNativeReply reply = xm_session_probe_direct_routes(bytes, len);
  free(bytes);
  return session_reply(env, reply);
}

XM_JNI(jbyteArray, sessionCall)(JNIEnv *env, jclass clazz, jlong handle,
                               jbyteArray request) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize count = (*env)->GetArrayLength(env, request);
  if (count <= 0 || count > 2 * 1024 * 1024) return NULL;
  uint8_t *bytes = malloc((size_t)count);
  if (bytes == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, request, 0, count, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) { free(bytes); return NULL; }
  XMNativeReply reply = xm_session_call((const XMNativeSession *)(intptr_t)handle,
                                       bytes, (size_t)count);
  free(bytes);
  return session_reply(env, reply);
}

XM_JNI(void, sessionCancel)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env; (void)clazz;
  if (handle != 0) xm_session_cancel((XMNativeSession *)(intptr_t)handle);
}

XM_JNI(void, sessionFree)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env; (void)clazz;
  if (handle != 0) xm_session_free((XMNativeSession *)(intptr_t)handle);
}

#define MAX_PUBLISH_ITEMS 9
#define MAX_PUBLISH_ITEM_BYTES (16 * 1024 * 1024)
#define MAX_PUBLISH_TOTAL_BYTES (64 * 1024 * 1024)

// Publish one Moments post with 0..9 prepared binary payloads (JPEGs, or
// [mp4, poster JPEG] for a video). The Rust side re-checks every bound; these
// checks only keep a bad call from allocating before the ABI sees it.
XM_JNI(jbyteArray, publishMoment)(JNIEnv *env, jclass clazz, jlong handle,
                                 jbyteArray request, jobjectArray media,
                                 jlong transfer) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;

  jsize count = (*env)->GetArrayLength(env, request);
  if (count <= 0 || count > 2 * 1024 * 1024) return NULL;
  jsize media_count = (media == NULL) ? 0 : (*env)->GetArrayLength(env, media);
  if (media_count < 0 || media_count > MAX_PUBLISH_ITEMS) return NULL;

  uint8_t *control = (uint8_t *)malloc((size_t)count);
  if (control == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, request, 0, count, (jbyte *)control);
  if ((*env)->ExceptionCheck(env)) { free(control); return NULL; }

  uint8_t **blobs = NULL;
  size_t *lens = NULL;
  const uint8_t **ptrs = NULL;
  size_t total = 0;
  int ok = 1;
  if (media_count > 0) {
    blobs = (uint8_t **)calloc((size_t)media_count, sizeof(uint8_t *));
    lens = (size_t *)calloc((size_t)media_count, sizeof(size_t));
    ptrs = (const uint8_t **)calloc((size_t)media_count, sizeof(uint8_t *));
    if (blobs == NULL || lens == NULL || ptrs == NULL) ok = 0;
    for (jsize i = 0; ok && i < media_count; ++i) {
      jbyteArray item = (jbyteArray)(*env)->GetObjectArrayElement(env, media, i);
      if ((*env)->ExceptionCheck(env)) { ok = 0; break; }
      if (item == NULL) { ok = 0; break; }
      jsize len = (*env)->GetArrayLength(env, item);
      if (len <= 0 || len > MAX_PUBLISH_ITEM_BYTES ||
          total + (size_t)len > (size_t)MAX_PUBLISH_TOTAL_BYTES) {
        (*env)->DeleteLocalRef(env, item);
        ok = 0;
        break;
      }
      uint8_t *bytes = (uint8_t *)malloc((size_t)len);
      if (bytes == NULL) {
        (*env)->DeleteLocalRef(env, item);
        ok = 0;
        break;
      }
      (*env)->GetByteArrayRegion(env, item, 0, len, (jbyte *)bytes);
      (*env)->DeleteLocalRef(env, item);
      if ((*env)->ExceptionCheck(env)) { free(bytes); ok = 0; break; }
      blobs[i] = bytes;
      lens[i] = (size_t)len;
      ptrs[i] = bytes;
      total += (size_t)len;
    }
  }

  jbyteArray out = NULL;
  if (ok) {
    XMNativeReply reply = xm_session_publish_moment(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)count,
        ptrs, lens, (size_t)media_count,
        (const XMFileTransfer *)(intptr_t)transfer);
    out = session_reply(env, reply);
  }
  if (blobs != NULL) {
    for (jsize i = 0; i < media_count; ++i) free(blobs[i]);
  }
  free(blobs);
  free(lens);
  free(ptrs);
  free(control);
  return out;
}

/// Copy one Java byte array into a malloc'd buffer; NULL on failure.
static uint8_t *take_bytes(JNIEnv *env, jbyteArray array, jsize *out_len) {
  if (array == NULL) return NULL;
  jsize len = (*env)->GetArrayLength(env, array);
  if (len <= 0) {
    uint8_t *empty = (uint8_t *)malloc(1);
    if (empty != NULL) empty[0] = 0;
    *out_len = 0;
    return empty;  // Distinguish "empty" from "allocation failure".
  }
  uint8_t *bytes = (uint8_t *)malloc((size_t)len);
  if (bytes == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, array, 0, len, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) {
    free(bytes);
    return NULL;
  }
  *out_len = len;
  return bytes;
}

// ---- binary media submissions (picture/file/video/voice/sticker) ----

XM_JNI(jbyteArray, sendPicture)(JNIEnv *env, jclass clazz, jlong handle,
                               jbyteArray request, jbyteArray jpeg) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *control = take_bytes(env, request, &control_len);
  jsize jpeg_len = 0;
  uint8_t *jpeg_bytes = jpeg == NULL ? NULL : take_bytes(env, jpeg, &jpeg_len);
  jbyteArray out = NULL;
  if (control != NULL && jpeg_bytes != NULL) {
    XMNativeReply reply = xm_session_send_picture(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)control_len,
        jpeg_bytes, (size_t)jpeg_len);
    out = session_reply(env, reply);
  }
  free(control);
  free(jpeg_bytes);
  return out;
}

XM_JNI(jbyteArray, sendFile)(JNIEnv *env, jclass clazz, jlong handle,
                           jbyteArray request, jbyteArray file) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *control = take_bytes(env, request, &control_len);
  jsize file_len = 0;
  uint8_t *file_bytes = file == NULL ? NULL : take_bytes(env, file, &file_len);
  jbyteArray out = NULL;
  if (control != NULL && file_bytes != NULL) {
    XMNativeReply reply = xm_session_send_file(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)control_len,
        file_bytes, (size_t)file_len);
    out = session_reply(env, reply);
  }
  free(control);
  free(file_bytes);
  return out;
}

XM_JNI(jbyteArray, sendVideo)(JNIEnv *env, jclass clazz, jlong handle,
                             jbyteArray request, jbyteArray movie,
                             jbyteArray poster) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *control = take_bytes(env, request, &control_len);
  jsize movie_len = 0;
  uint8_t *movie_bytes = movie == NULL ? NULL : take_bytes(env, movie, &movie_len);
  jsize poster_len = 0;
  uint8_t *poster_bytes = poster == NULL ? NULL : take_bytes(env, poster, &poster_len);
  jbyteArray out = NULL;
  if (control != NULL && movie_bytes != NULL && poster_bytes != NULL) {
    XMNativeReply reply = xm_session_send_video(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)control_len,
        movie_bytes, (size_t)movie_len, poster_bytes, (size_t)poster_len);
    out = session_reply(env, reply);
  }
  free(control);
  free(movie_bytes);
  free(poster_bytes);
  return out;
}

XM_JNI(jbyteArray, sendVoice)(JNIEnv *env, jclass clazz, jlong handle,
                            jbyteArray request, jbyteArray pcm) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *control = take_bytes(env, request, &control_len);
  jsize pcm_len = 0;
  uint8_t *pcm_bytes = pcm == NULL ? NULL : take_bytes(env, pcm, &pcm_len);
  jbyteArray out = NULL;
  if (control != NULL && pcm_bytes != NULL) {
    XMNativeReply reply = xm_session_send_voice(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)control_len,
        pcm_bytes, (size_t)pcm_len);
    out = session_reply(env, reply);
  }
  free(control);
  free(pcm_bytes);
  return out;
}

XM_JNI(jbyteArray, sendSticker)(JNIEnv *env, jclass clazz, jlong handle,
                              jbyteArray request, jbyteArray gif) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *control = take_bytes(env, request, &control_len);
  jsize gif_len = 0;
  uint8_t *gif_bytes = gif == NULL ? NULL : take_bytes(env, gif, &gif_len);
  jbyteArray out = NULL;
  if (control != NULL && gif_bytes != NULL) {
    XMNativeReply reply = xm_session_send_sticker(
        (const XMNativeSession *)(intptr_t)handle, control, (size_t)control_len,
        gif_bytes, (size_t)gif_len);
    out = session_reply(env, reply);
  }
  free(control);
  free(gif_bytes);
  return out;
}

XM_JNI(jlong, transferNew)(JNIEnv *env, jclass clazz) {
  (void)env; (void)clazz;
  return (jlong)(intptr_t)xm_file_transfer_new();
}

// ---- sticker library / sticker maker ----

// Sticker originals, stills and prepared GIFs are raw media replies that can
// exceed the 2 MiB control-reply ceiling; copy up to the declared limit and
// always release the Rust reply.
static jbyteArray bytes_reply(JNIEnv *env, XMNativeReply reply, size_t limit) {
  jbyteArray result = NULL;
  if (reply.bytes != NULL && reply.len > 0 && reply.len <= limit) {
    result = (*env)->NewByteArray(env, (jsize)reply.len);
    if (result != NULL) {
      (*env)->SetByteArrayRegion(env, result, 0, (jsize)reply.len,
                                 (const jbyte *)reply.bytes);
    }
  }
  xm_session_reply_free(reply);
  return result;
}

#define XM_STICKER_MAX_DOWNLOAD ((size_t)16 * 1024 * 1024)
#define XM_STICKER_MAX_GIF ((size_t)1024 * 1024)

// Local draft check with the same limits as chat send and Saved; no session.
XM_JNI(jboolean, stickerCanSend)(JNIEnv *env, jclass clazz, jbyteArray input) {
  (void)clazz;
  jsize len = 0;
  uint8_t *bytes = take_bytes(env, input, &len);
  if (bytes == NULL) return JNI_FALSE;
  uint8_t allowed = xm_sticker_can_send(bytes, (size_t)len);
  free(bytes);
  return allowed ? JNI_TRUE : JNI_FALSE;
}

// Bounded still for display only; never substitute it for the original.
XM_JNI(jbyteArray, stickerStillPreview)(JNIEnv *env, jclass clazz, jbyteArray input) {
  (void)clazz;
  jsize len = 0;
  uint8_t *bytes = take_bytes(env, input, &len);
  if (bytes == NULL) return NULL;
  XMNativeReply reply = xm_sticker_still_preview(bytes, (size_t)len);
  free(bytes);
  return bytes_reply(env, reply, XM_STICKER_MAX_DOWNLOAD);
}

// Verified original of a known Saved item or added-pack entry. status_out
// receives one ReadError byte (0 means success); trace is not requested.
XM_JNI(jbyteArray, librarySticker)(JNIEnv *env, jclass clazz, jlong handle,
                                  jbyteArray control, jbyteArray status_out) {
  (void)clazz;
  if (handle == 0 || control == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *bytes = take_bytes(env, control, &control_len);
  if (bytes == NULL) return NULL;
  uint8_t status = 0;
  XMNativeReply reply = xm_session_library_sticker(
      (const XMNativeSession *)(intptr_t)handle, bytes, (size_t)control_len,
      &status, NULL, 0);
  free(bytes);
  jbyteArray out = bytes_reply(env, reply, XM_STICKER_MAX_DOWNLOAD);
  if (status_out != NULL && (*env)->GetArrayLength(env, status_out) >= 1) {
    (*env)->SetByteArrayRegion(env, status_out, 0, 1, (const jbyte *)&status);
  }
  return out;
}

// Local still/GIF to sticker transform; no session and no I/O.
XM_JNI(jbyteArray, makeSticker)(JNIEnv *env, jclass clazz, jbyteArray control,
                               jbyteArray source) {
  (void)clazz;
  if (control == NULL || source == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *options = take_bytes(env, control, &control_len);
  jsize source_len = 0;
  uint8_t *bytes = take_bytes(env, source, &source_len);
  jbyteArray out = NULL;
  if (options != NULL && bytes != NULL) {
    out = bytes_reply(env,
                        xm_make_sticker(options, (size_t)control_len, bytes,
                                        (size_t)source_len),
                        XM_STICKER_MAX_GIF);
  }
  free(options);
  free(bytes);
  return out;
}

// Upload an explicit prepared GIF for Saved; this never sends it to a chat.
XM_JNI(jbyteArray, savePreparedSticker)(JNIEnv *env, jclass clazz, jlong handle,
                                       jbyteArray control, jbyteArray gif) {
  (void)clazz;
  if (handle == 0 || control == NULL || gif == NULL) return NULL;
  jsize control_len = 0;
  uint8_t *bytes = take_bytes(env, control, &control_len);
  jsize gif_len = 0;
  uint8_t *gif_bytes = take_bytes(env, gif, &gif_len);
  jbyteArray out = NULL;
  if (bytes != NULL && gif_bytes != NULL) {
    out = session_reply(env, xm_session_save_prepared_sticker(
                            (const XMNativeSession *)(intptr_t)handle, bytes,
                            (size_t)control_len, gif_bytes, (size_t)gif_len));
  }
  free(bytes);
  free(gif_bytes);
  return out;
}

XM_JNI(void, transferCancel)(JNIEnv *env, jclass clazz, jlong transfer) {
  (void)env; (void)clazz;
  if (transfer != 0) xm_file_transfer_cancel((const XMFileTransfer *)(intptr_t)transfer);
}

XM_JNI(jlong, transferProgress)(JNIEnv *env, jclass clazz, jlong transfer) {
  (void)env; (void)clazz;
  if (transfer == 0) return 0;
  return (jlong)xm_file_transfer_progress((const XMFileTransfer *)(intptr_t)transfer);
}

XM_JNI(void, transferFree)(JNIEnv *env, jclass clazz, jlong transfer) {
  (void)env; (void)clazz;
  if (transfer != 0) xm_file_transfer_free((XMFileTransfer *)(intptr_t)transfer);
}

// ---------------------------------------------------------------- platform hooks

// Cloud note create/edit: control is favorite_notes::Request JSON (Rust caps it at
// 1 MiB) and fds carry note media (none in this revision). A live transfer is
// mandatory; Rust answers not_submitted when the request or lease is unusable.
#define XM_FAVORITE_UPLOAD_MAX ((size_t)1024 * 1024)
#define XM_FAVORITE_UPLOAD_FILES 60

XM_JNI(jbyteArray, favoriteUpload)(JNIEnv *env, jclass clazz, jlong handle,
                                   jbyteArray request, jintArray fds,
                                   jlong transfer) {
  (void)clazz;
  if (handle == 0 || request == NULL || transfer == 0) return NULL;
  jsize request_len = 0;
  uint8_t *bytes = take_bytes(env, request, &request_len);
  if (bytes == NULL) return NULL;
  if ((size_t)request_len > XM_FAVORITE_UPLOAD_MAX) {
    free(bytes);
    return NULL;
  }
  jsize count = fds == NULL ? 0 : (*env)->GetArrayLength(env, fds);
  if (count < 0 || count > XM_FAVORITE_UPLOAD_FILES) {
    free(bytes);
    return NULL;
  }
  int32_t *descriptors = NULL;
  if (count > 0) {
    descriptors = (int32_t *)malloc(sizeof(int32_t) * (size_t)count);
    if (descriptors == NULL) {
      free(bytes);
      return NULL;
    }
    (*env)->GetIntArrayRegion(env, fds, 0, count, (jint *)descriptors);
  }
  XMNativeReply reply = xm_session_favorite_upload(
      (const XMNativeSession *)(intptr_t)handle, bytes, (size_t)request_len,
      descriptors, (size_t)count,
      (const XMFileTransfer *)(intptr_t)transfer);
  free(descriptors);
  free(bytes);
  return session_reply(env, reply);
}

// ---------------------------------------------------------------- call ports

#define XM_CALL_FRAME_SAMPLES 320
#define XM_CALL_VIDEO_MAX_BYTES ((size_t)512 * 1024)

// A call id is 64 lowercase hex characters; anything else can never open a port.
static uint8_t *call_id_copy(JNIEnv *env, jbyteArray id, size_t *out_len) {
  if (id == NULL) return NULL;
  jsize len = (*env)->GetArrayLength(env, id);
  if (len <= 0 || (size_t)len > 64) return NULL;
  uint8_t *bytes = (uint8_t *)malloc((size_t)len);
  if (bytes == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, id, 0, len, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) {
    free(bytes);
    return NULL;
  }
  *out_len = (size_t)len;
  return bytes;
}

XM_JNI(jlong, takeCallAudio)(JNIEnv *env, jclass clazz, jlong handle,
                             jlong generation, jbyteArray id) {
  (void)clazz;
  if (handle == 0) return 0;
  size_t len = 0;
  uint8_t *bytes = call_id_copy(env, id, &len);
  if (bytes == NULL) return 0;
  XMCallAudioPort *port = xm_session_take_call_audio(
      (const XMNativeSession *)(intptr_t)handle, (uint64_t)generation, bytes, len);
  free(bytes);
  return (jlong)(intptr_t)port;
}

XM_JNI(jlong, takeCallVideo)(JNIEnv *env, jclass clazz, jlong handle,
                             jlong generation, jbyteArray id) {
  (void)clazz;
  if (handle == 0) return 0;
  size_t len = 0;
  uint8_t *bytes = call_id_copy(env, id, &len);
  if (bytes == NULL) return 0;
  XMCallVideoPort *port = xm_session_take_call_video(
      (const XMNativeSession *)(intptr_t)handle, (uint64_t)generation, bytes, len);
  free(bytes);
  return (jlong)(intptr_t)port;
}

// The device renders exactly one 20 ms frame; a partial buffer is a caller bug.
XM_JNI(jboolean, callAudioRender)(JNIEnv *env, jclass clazz, jlong port,
                                  jshortArray pcm) {
  (void)clazz;
  if (port == 0 || pcm == NULL) return JNI_FALSE;
  if ((*env)->GetArrayLength(env, pcm) != XM_CALL_FRAME_SAMPLES) return JNI_FALSE;
  int16_t frame[XM_CALL_FRAME_SAMPLES];
  if (!xm_call_audio_render((const XMCallAudioPort *)(intptr_t)port, frame,
                            XM_CALL_FRAME_SAMPLES)) {
    return JNI_FALSE;
  }
  (*env)->SetShortArrayRegion(env, pcm, 0, XM_CALL_FRAME_SAMPLES,
                              (const jshort *)frame);
  return (*env)->ExceptionCheck(env) ? JNI_FALSE : JNI_TRUE;
}

XM_JNI(jboolean, callAudioCapture)(JNIEnv *env, jclass clazz, jlong port,
                                   jint generation, jshortArray pcm) {
  (void)clazz;
  if (port == 0 || pcm == NULL || generation <= 0) return JNI_FALSE;
  if ((*env)->GetArrayLength(env, pcm) != XM_CALL_FRAME_SAMPLES) return JNI_FALSE;
  int16_t frame[XM_CALL_FRAME_SAMPLES];
  (*env)->GetShortArrayRegion(env, pcm, 0, XM_CALL_FRAME_SAMPLES,
                              (jshort *)frame);
  if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
  return xm_call_audio_capture((const XMCallAudioPort *)(intptr_t)port,
                               (uint32_t)generation, frame,
                               XM_CALL_FRAME_SAMPLES)
             ? JNI_TRUE
             : JNI_FALSE;
}

XM_JNI(jboolean, callAudioActive)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  return port != 0 && xm_call_audio_active((const XMCallAudioPort *)(intptr_t)port);
}

XM_JNI(jint, callAudioCaptureGeneration)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_audio_capture_generation(
      (const XMCallAudioPort *)(intptr_t)port);
}

XM_JNI(jboolean, callAudioSetMuted)(JNIEnv *env, jclass clazz, jlong port,
                                    jboolean muted) {
  (void)env; (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_audio_set_muted((const XMCallAudioPort *)(intptr_t)port,
                                 muted ? 1 : 0)
             ? JNI_TRUE
             : JNI_FALSE;
}

XM_JNI(void, callAudioStop)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port != 0) xm_call_audio_stop((const XMCallAudioPort *)(intptr_t)port);
}

XM_JNI(void, callAudioFree)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port != 0) xm_call_audio_free((XMCallAudioPort *)(intptr_t)port);
}

// meta = [timestampMs, codec, orientation, flags]; the frame bytes are copied
// before the Rust frame is released, so a slow reader never leaks a frame.
XM_JNI(jbyteArray, callVideoPop)(JNIEnv *env, jclass clazz, jlong port,
                                 jlongArray meta) {
  (void)clazz;
  if (port == 0) return NULL;
  XMCallVideoFrame frame = xm_call_video_pop((const XMCallVideoPort *)(intptr_t)port);
  jbyteArray out = NULL;
  if (frame.bytes != NULL && frame.len > 0 && frame.len <= XM_CALL_VIDEO_MAX_BYTES) {
    out = (*env)->NewByteArray(env, (jsize)frame.len);
    if (out != NULL) {
      (*env)->SetByteArrayRegion(env, out, 0, (jsize)frame.len,
                                 (const jbyte *)frame.bytes);
    }
  }
  if (meta != NULL && (*env)->GetArrayLength(env, meta) >= 4) {
    jlong values[4];
    values[0] = (jlong)frame.timestamp_ms;
    values[1] = (jlong)frame.codec;
    values[2] = (jlong)frame.orientation;
    values[3] = (jlong)frame.flags;
    (*env)->SetLongArrayRegion(env, meta, 0, 4, (const jlong *)values);
  }
  xm_call_video_frame_free(frame);
  return out;
}

XM_JNI(jboolean, callVideoActive)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  return port != 0 && xm_call_video_active((const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(jboolean, callVideoSetWatching)(JNIEnv *env, jclass clazz, jlong port,
                                       jboolean watching) {
  (void)env; (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_set_watching((const XMCallVideoPort *)(intptr_t)port,
                                    watching ? 1 : 0)
             ? JNI_TRUE
             : JNI_FALSE;
}

XM_JNI(void, callVideoRequestKeyframe)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port != 0) xm_call_video_request_keyframe((const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(void, callVideoResync)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port != 0) xm_call_video_resync((const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(void, callVideoFree)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port != 0) xm_call_video_free((XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(jint, callVideoCameraCodec)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_codec((const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(jboolean, callVideoCameraRequest)(JNIEnv *env, jclass clazz, jlong port,
                                         jboolean enabled, jboolean mic,
                                         jboolean micOnly) {
  (void)env; (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_camera_request((const XMCallVideoPort *)(intptr_t)port,
                                      enabled ? 1 : 0, mic ? 1 : 0,
                                      micOnly ? 1 : 0)
             ? JNI_TRUE
             : JNI_FALSE;
}

XM_JNI(jint, callVideoCameraStatus)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_status((const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(jint, callVideoCameraGeneration)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_generation(
      (const XMCallVideoPort *)(intptr_t)port);
}

XM_JNI(jboolean, callVideoCameraNeedKeyframe)(JNIEnv *env, jclass clazz,
                                              jlong port, jint generation) {
  (void)env; (void)clazz;
  if (port == 0 || generation <= 0) return JNI_FALSE;
  return xm_call_video_camera_keyframe((const XMCallVideoPort *)(intptr_t)port,
                                       (uint32_t)generation)
             ? JNI_TRUE
             : JNI_FALSE;
}

XM_JNI(jlong, callVideoCameraSentPackets)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env; (void)clazz;
  if (port == 0) return 0;
  return (jlong)xm_call_video_camera_sent_packets(
      (const XMCallVideoPort *)(intptr_t)port);
}

// One encoded camera access unit. The encoder runs in Kotlin; Rust only packetizes.
XM_JNI(jboolean, callVideoCameraFrame)(JNIEnv *env, jclass clazz, jlong port,
                                       jint generation, jint captureMs,
                                       jbyteArray bytes) {
  (void)clazz;
  if (port == 0 || bytes == NULL || generation <= 0) return JNI_FALSE;
  jsize len = (*env)->GetArrayLength(env, bytes);
  if (len <= 0 || (size_t)len > XM_CALL_VIDEO_MAX_BYTES) return JNI_FALSE;
  uint8_t *copy = (uint8_t *)malloc((size_t)len);
  if (copy == NULL) return JNI_FALSE;
  (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)copy);
  if ((*env)->ExceptionCheck(env)) {
    free(copy);
    return JNI_FALSE;
  }
  uint8_t sent = xm_call_video_camera_frame(
      (const XMCallVideoPort *)(intptr_t)port, (uint32_t)generation,
      (uint32_t)captureMs, copy, (size_t)len);
  free(copy);
  return sent ? JNI_TRUE : JNI_FALSE;
}

// Kept alive by the VM; NULL means the Kotlin class could not be bound and the
// hook reports "unsupported" instead of crashing.
static JavaVM *g_vm = NULL;
static jclass g_still_class = NULL;
static jmethodID g_still_decode = NULL;
static jclass g_vault_class = NULL;
static jmethodID g_vault_status = NULL;
static jmethodID g_vault_load = NULL;
static jmethodID g_vault_save = NULL;
static jmethodID g_vault_delete = NULL;

static int bind_hooks(JNIEnv *env) {
  jclass still = (*env)->FindClass(
      env, "dev/agentwechat/litetalk/media/WxgfStillDecoder");
  if (still != NULL) {
    g_still_class = (jclass)(*env)->NewGlobalRef(env, still);
    (*env)->DeleteLocalRef(env, still);
    if (g_still_class != NULL) {
      g_still_decode = (*env)->GetStaticMethodID(
          env, g_still_class, "decodeStill", "([[B[BIIII)[B");
    }
    if (g_still_decode == NULL && g_still_class != NULL) {
      (*env)->DeleteGlobalRef(env, g_still_class);
      g_still_class = NULL;
    }
  }
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
  }

  jclass vault = (*env)->FindClass(
      env, "dev/agentwechat/litetalk/security/AndroidKeystoreVault");
  if (vault != NULL) {
    g_vault_class = (jclass)(*env)->NewGlobalRef(env, vault);
    (*env)->DeleteLocalRef(env, vault);
    if (g_vault_class != NULL) {
      g_vault_status = (*env)->GetStaticMethodID(env, g_vault_class, "status", "([B)I");
      g_vault_load = (*env)->GetStaticMethodID(env, g_vault_class, "load", "([B)[B");
      g_vault_save = (*env)->GetStaticMethodID(env, g_vault_class, "save", "([B[B)I");
      g_vault_delete = (*env)->GetStaticMethodID(env, g_vault_class, "delete", "([B)I");
      if (g_vault_status == NULL || g_vault_load == NULL || g_vault_save == NULL ||
          g_vault_delete == NULL) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteGlobalRef(env, g_vault_class);
        g_vault_class = NULL;
      }
    }
  }
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
  }
  return g_still_class != NULL || g_vault_class != NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  (void)reserved;
  g_vm = vm;
  JNIEnv *env = NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
    g_vm = NULL;
    return JNI_VERSION_1_6;
  }
  bind_hooks(env);
  return JNI_VERSION_1_6;
}

/// Called from a Rust worker thread; attaches it as a daemon on first use.
static JNIEnv *attach_env(void) {
  if (g_vm == NULL) {
    return NULL;
  }
  JNIEnv *env = NULL;
  jint status = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
  if (status == JNI_EDETACHED) {
    if ((*g_vm)->AttachCurrentThreadAsDaemon(g_vm, &env, NULL) != JNI_OK) {
      return NULL;
    }
  } else if (status != JNI_OK) {
    return NULL;
  }
  return env;
}

/// Same canvas arithmetic as `decode_wxgf` in rust/crates/protocol-bridge/src/
/// pictures.rs; the Rust side rejects output outside these bounds.
static void possible_canvas(uint32_t w, uint32_t h, uint32_t *out_w, uint32_t *out_h) {
  const double longest = w > h ? (double)w : (double)h;
  const double shortest = (w < h ? (double)w : (double)h) < 1.0
                              ? 1.0
                              : (double)(w < h ? w : h);
  double max_long = 1440.0, max_short = 1440.0;
  if (longest > shortest * 2.0) {
    max_long = 4096.0;
  }
  double scale = max_long / longest;
  if (max_short / shortest < scale) scale = max_short / shortest;
  if (scale > 1.0) scale = 1.0;
  double est = ((double)w * scale) * ((double)h * scale);
  if (est > 4500000.0) scale *= sqrt(4500000.0 / est);
  double pw = ceil((double)w * scale);
  double ph = ceil((double)h * scale);
  if (pw < 1.0) pw = 1.0;
  if (ph < 1.0) ph = 1.0;
  if (pw > max_long) pw = max_long;
  if (ph > max_long) ph = max_long;
  *out_w = (uint32_t)pw;
  *out_h = (uint32_t)ph;
}

/// Contract shared with iOS (see `decode_wxgf` in rust/crates/protocol-bridge):
/// `sets`/`sizes` describe the VPS/SPS/PPS NAL units, `sample` carries the
/// slice NAL units length-prefixed with a big-endian u32. Returns 1 and fills
/// `rgb` as tightly packed RGB888 together with the decoded dimensions.
int32_t xm_decode_wxgf_still(const uint8_t *const *sets, const size_t *sizes,
                             size_t set_count, const uint8_t *sample,
                             size_t sample_size, uint32_t width, uint32_t height,
                             uint8_t *rgb, size_t capacity, uint32_t *out_width,
                             uint32_t *out_height) {
  if (out_width != NULL) *out_width = 0;
  if (out_height != NULL) *out_height = 0;
  if (g_still_class == NULL || g_still_decode == NULL || rgb == NULL ||
      sets == NULL || sizes == NULL || sample == NULL || sample_size == 0 ||
      width == 0 || height == 0) {
    return 0;
  }
  JNIEnv *env = attach_env();
  if (env == NULL) {
    return 0;
  }

  jclass byte_array = (*env)->FindClass(env, "[B");
  if (byte_array == NULL) {
    (*env)->ExceptionClear(env);
    return 0;
  }
  jobjectArray j_sets = (*env)->NewObjectArray(env, (jsize)set_count, byte_array, NULL);
  if (j_sets == NULL) {
    (*env)->DeleteLocalRef(env, byte_array);
    (*env)->ExceptionClear(env);
    return 0;
  }
  for (size_t i = 0; i < set_count; ++i) {
    if (sets[i] == NULL || sizes[i] == 0) continue;
    jbyteArray nal = (*env)->NewByteArray(env, (jsize)sizes[i]);
    if (nal == NULL) continue;
    (*env)->SetByteArrayRegion(env, nal, 0, (jsize)sizes[i], (const jbyte *)sets[i]);
    (*env)->SetObjectArrayElement(env, j_sets, (jsize)i, nal);
    (*env)->DeleteLocalRef(env, nal);
  }
  jbyteArray j_sample = (*env)->NewByteArray(env, (jsize)sample_size);
  if (j_sample == NULL) {
    (*env)->DeleteLocalRef(env, j_sets);
    (*env)->DeleteLocalRef(env, byte_array);
    (*env)->ExceptionClear(env);
    return 0;
  }
  (*env)->SetByteArrayRegion(env, j_sample, 0, (jsize)sample_size, (const jbyte *)sample);

  uint32_t max_w = 0, max_h = 0;
  possible_canvas(width, height, &max_w, &max_h);

  // Kotlin returns 8-byte big-endian (width, height) followed by RGB888.
  jobject decoded = (*env)->CallStaticObjectMethod(
      env, g_still_class, g_still_decode, j_sets, j_sample, (jint)width,
      (jint)height, (jint)max_w, (jint)max_h);

  int32_t ok = 0;
  if (decoded != NULL && !(*env)->ExceptionCheck(env)) {
    jsize len = (*env)->GetArrayLength(env, (jbyteArray)decoded);
    if (len >= 8) {
      uint8_t header[8];
      (*env)->GetByteArrayRegion(env, (jbyteArray)decoded, 0, 8, (jbyte *)header);
      uint32_t w = ((uint32_t)header[0] << 24) | ((uint32_t)header[1] << 16) |
                   ((uint32_t)header[2] << 8) | (uint32_t)header[3];
      uint32_t h = ((uint32_t)header[4] << 24) | ((uint32_t)header[5] << 16) |
                   ((uint32_t)header[6] << 8) | (uint32_t)header[7];
      size_t rgb_len = (size_t)len - 8;
      if (w >= 1 && h >= 1 && w <= max_w && h <= max_h &&
          (size_t)w * (size_t)h * 3 == rgb_len && rgb_len <= capacity) {
        (*env)->GetByteArrayRegion(env, (jbyteArray)decoded, 8, (jsize)rgb_len,
                                   (jbyte *)rgb);
        if (out_width != NULL) *out_width = w;
        if (out_height != NULL) *out_height = h;
        ok = 1;
      }
    }
    (*env)->DeleteLocalRef(env, decoded);
  }
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    ok = 0;
  }
  (*env)->DeleteLocalRef(env, j_sample);
  (*env)->DeleteLocalRef(env, j_sets);
  (*env)->DeleteLocalRef(env, byte_array);
  return ok;
}

// ------------------------------------------------------------- vault hook (JNI)

static jbyteArray slot_bytes(JNIEnv *env, const uint8_t *slot) {
  jbyteArray out = (*env)->NewByteArray(env, 64);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, 64, (const jbyte *)slot);
  }
  return out;
}

// The vault codes are the ones `session_vault.rs` maps: 0 ok, -25300 missing,
// -26275 invalid/corrupt, anything else unavailable.
int32_t xm_vault_status(const uint8_t *slot) {
  if (g_vault_class == NULL || g_vault_status == NULL || slot == NULL) return -1;
  JNIEnv *env = attach_env();
  if (env == NULL) return -1;
  jbyteArray s = slot_bytes(env, slot);
  if (s == NULL) {
    (*env)->ExceptionClear(env);
    return -1;
  }
  jint result = (*env)->CallStaticIntMethod(env, g_vault_class, g_vault_status, s);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    result = -1;
  }
  (*env)->DeleteLocalRef(env, s);
  return (int32_t)result;
}

int32_t xm_vault_load(const uint8_t *slot, uint8_t *output, size_t capacity,
                      size_t *written) {
  if (written != NULL) *written = 0;
  if (g_vault_class == NULL || g_vault_load == NULL || slot == NULL ||
      output == NULL || written == NULL) {
    return -1;
  }
  JNIEnv *env = attach_env();
  if (env == NULL) return -1;
  jbyteArray s = slot_bytes(env, slot);
  if (s == NULL) {
    (*env)->ExceptionClear(env);
    return -1;
  }
  jobject value = (*env)->CallStaticObjectMethod(env, g_vault_class, g_vault_load, s);
  (*env)->DeleteLocalRef(env, s);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    return -1;
  }
  if (value == NULL) return -25300;  // Missing
  jsize len = (*env)->GetArrayLength(env, (jbyteArray)value);
  int32_t result = 0;
  if (len <= 0 || (size_t)len > capacity) {
    result = -26275;  // Invalid
  } else {
    (*env)->GetByteArrayRegion(env, (jbyteArray)value, 0, len, (jbyte *)output);
    *written = (size_t)len;
  }
  (*env)->DeleteLocalRef(env, value);
  return result;
}

int32_t xm_vault_save(const uint8_t *slot, const uint8_t *value, size_t size) {
  if (g_vault_class == NULL || g_vault_save == NULL || slot == NULL || value == NULL) {
    return -1;
  }
  JNIEnv *env = attach_env();
  if (env == NULL) return -1;
  jbyteArray s = slot_bytes(env, slot);
  jbyteArray v = (*env)->NewByteArray(env, (jsize)size);
  if (s == NULL || v == NULL) {
    if (s != NULL) (*env)->DeleteLocalRef(env, s);
    if (v != NULL) (*env)->DeleteLocalRef(env, v);
    (*env)->ExceptionClear(env);
    return -1;
  }
  (*env)->SetByteArrayRegion(env, v, 0, (jsize)size, (const jbyte *)value);
  jint result = (*env)->CallStaticIntMethod(env, g_vault_class, g_vault_save, s, v);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    result = -1;
  }
  (*env)->DeleteLocalRef(env, v);
  (*env)->DeleteLocalRef(env, s);
  return (int32_t)result;
}

int32_t xm_vault_delete(const uint8_t *slot) {
  if (g_vault_class == NULL || g_vault_delete == NULL || slot == NULL) return -1;
  JNIEnv *env = attach_env();
  if (env == NULL) return -1;
  jbyteArray s = slot_bytes(env, slot);
  if (s == NULL) {
    (*env)->ExceptionClear(env);
    return -1;
  }
  jint result = (*env)->CallStaticIntMethod(env, g_vault_class, g_vault_delete, s);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    result = -1;
  }
  (*env)->DeleteLocalRef(env, s);
  return (int32_t)result;
}

// ------------------------------------------------------------------ Kotlin calls

/// 0 failed, 1 loopback transport reachable. Safe off the UI thread.
XM_JNI(jint, loopbackCheck)(JNIEnv *env, jclass clazz) {
  (void)env;
  (void)clazz;
  return (jint)xm_loopback_check();
}

typedef size_t (*fill_fn)(uint8_t *, size_t);

/// Grow-and-retry because the C ABI returns the required length on overflow.
static jbyteArray copy_out(JNIEnv *env, fill_fn fill) {
  uint8_t *buffer = NULL;
  size_t capacity = 4096;
  for (int attempt = 0; attempt < 4; ++attempt) {
    uint8_t *next = (uint8_t *)realloc(buffer, capacity);
    if (next == NULL) {
      free(buffer);
      return NULL;
    }
    buffer = next;
    size_t len = fill(buffer, capacity);
    if (len == 0) {
      jbyteArray empty = (*env)->NewByteArray(env, 0);
      free(buffer);
      return empty;
    }
    if (len <= capacity) {
      jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
      if (out != NULL && len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)buffer);
      }
      free(buffer);
      return out;
    }
    capacity = len;
  }
  free(buffer);
  return NULL;
}

static size_t fill_picture(uint8_t *out, size_t capacity) { return xm_demo_picture(out, capacity); }

XM_JNI(jbyteArray, demoPicture)(JNIEnv *env, jclass clazz) {
  (void)clazz;
  return copy_out(env, fill_picture);
}

/// Preview JPEG for arbitrary still bytes, WXGF included.
XM_JNI(jbyteArray, previewPicture)(JNIEnv *env, jclass clazz, jbyteArray input) {
  (void)clazz;
  if (input == NULL) {
    return NULL;
  }
  jsize len = (*env)->GetArrayLength(env, input);
  if (len <= 0) {
    return (*env)->NewByteArray(env, 0);
  }
  uint8_t *bytes = (uint8_t *)malloc((size_t)len);
  if (bytes == NULL) {
    return NULL;
  }
  (*env)->GetByteArrayRegion(env, input, 0, len, (jbyte *)bytes);
  uint8_t *buffer = NULL;
  size_t capacity = 4096;
  jbyteArray out = NULL;
  for (int attempt = 0; attempt < 4; ++attempt) {
    uint8_t *next = (uint8_t *)realloc(buffer, capacity);
    if (next == NULL) {
      free(buffer);
      buffer = NULL;
      break;
    }
    buffer = next;
    size_t need = xm_preview_picture(bytes, (size_t)len, buffer, capacity);
    if (need == 0) {
      out = (*env)->NewByteArray(env, 0);
      break;
    }
    if (need <= capacity) {
      out = (*env)->NewByteArray(env, (jsize)need);
      if (out != NULL) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)need, (const jbyte *)buffer);
      }
      break;
    }
    capacity = need;
  }
  free(buffer);
  free(bytes);
  return out;
}

/// Build tag so the UI can prove which native library it loaded.
XM_JNI(jstring, buildTarget)(JNIEnv *env, jclass clazz) {
  (void)clazz;
#if defined(__aarch64__)
  const char *abi = "aarch64";
#elif defined(__arm__)
  const char *abi = "arm";
#elif defined(__x86_64__)
  const char *abi = "x86_64";
#else
  const char *abi = "unknown";
#endif
  return (*env)->NewStringUTF(env, abi);
}
// ------------------------------------------------- vault wrappers (testing)

/// Thin Kotlin-facing views of the same `xm_vault_*` hooks the Rust core uses.
/// They exist so an instrumented test can prove the Android hook round trip
/// (status codes, ciphertext, per-slot isolation) without a logged-in session.
static jbyteArray fixed_slot(JNIEnv *env, jbyteArray slot) {
  if (slot == NULL || (*env)->GetArrayLength(env, slot) != 64) return NULL;
  return slot;
}

XM_JNI(jint, vaultStatus)(JNIEnv *env, jclass clazz, jbyteArray slot) {
  (void)clazz;
  jbyteArray s = fixed_slot(env, slot);
  if (s == NULL) return -1;
  jbyte raw[64];
  (*env)->GetByteArrayRegion(env, s, 0, 64, (jbyte *)raw);
  return (jint)xm_vault_status((const uint8_t *)raw);
}

XM_JNI(jint, vaultSave)(JNIEnv *env, jclass clazz, jbyteArray slot, jbyteArray value) {
  (void)clazz;
  jbyteArray s = fixed_slot(env, slot);
  if (s == NULL || value == NULL) return -1;
  jsize len = (*env)->GetArrayLength(env, value);
  jbyte *bytes = (jbyte *)malloc((size_t)(len > 0 ? len : 1));
  if (bytes == NULL) return -1;
  if (len > 0) (*env)->GetByteArrayRegion(env, value, 0, len, bytes);
  jbyte raw[64];
  (*env)->GetByteArrayRegion(env, s, 0, 64, (jbyte *)raw);
  jint result = (jint)xm_vault_save((const uint8_t *)raw, (const uint8_t *)bytes, (size_t)len);
  free(bytes);
  return result;
}

XM_JNI(jbyteArray, vaultLoad)(JNIEnv *env, jclass clazz, jbyteArray slot) {
  (void)clazz;
  jbyteArray s = fixed_slot(env, slot);
  if (s == NULL) return NULL;
  jbyte raw[64];
  (*env)->GetByteArrayRegion(env, s, 0, 64, (jbyte *)raw);
  uint8_t *buffer = (uint8_t *)malloc(512 * 1024);
  if (buffer == NULL) return NULL;
  size_t written = 0;
  jint status = (jint)xm_vault_load((const uint8_t *)raw, buffer, 512 * 1024, &written);
  jbyteArray out = NULL;
  if (status == 0 && written > 0) {
    out = (*env)->NewByteArray(env, (jsize)written);
    if (out != NULL) {
      (*env)->SetByteArrayRegion(env, out, 0, (jsize)written, (const jbyte *)buffer);
    }
  }
  free(buffer);
  return out;
}

XM_JNI(jint, vaultDelete)(JNIEnv *env, jclass clazz, jbyteArray slot) {
  (void)clazz;
  jbyteArray s = fixed_slot(env, slot);
  if (s == NULL) return -1;
  jbyte raw[64];
  (*env)->GetByteArrayRegion(env, s, 0, 64, (jbyte *)raw);
  return (jint)xm_vault_delete((const uint8_t *)raw);
}
