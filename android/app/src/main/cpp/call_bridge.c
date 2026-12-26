// JNI bindings for real-time VoIP audio/video ports, PiP suspension,
// MiniProgram package handoff, video streaming, and forwarded session calls.
//
// Mirrors ios/App/ProtocolBridge.h so Android links the exact same Rust
// `xiaomei-protocol-bridge` static library without adding Rust JNI deps.

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "bridge_common.h"

extern XMNativeReply xm_session_call_forwarded(const XMNativeSession *session,
                                               const uint8_t *input, size_t len);
extern uint8_t xm_session_suspend_for_call_pip(const XMNativeSession *session,
                                               uint64_t generation,
                                               const uint8_t *id, size_t len);

// --- MiniProgram package handoff across session reconnects ---
typedef struct XMMiniProgramPackage XMMiniProgramPackage;
extern XMMiniProgramPackage *xm_session_take_miniprogram(const XMNativeSession *session,
                                                         const uint8_t *id, size_t len);
extern uint8_t xm_session_restore_miniprogram(const XMNativeSession *session,
                                              uint64_t generation,
                                              const XMMiniProgramPackage *package);
extern void xm_miniprogram_package_free(XMMiniProgramPackage *package);

// --- Real-time call audio port (16 kHz mono PCM16, 320 samples / 20 ms) ---
typedef struct XMCallAudioPort XMCallAudioPort;
extern XMCallAudioPort *xm_session_take_call_audio(const XMNativeSession *session,
                                                   uint64_t generation,
                                                   const uint8_t *id, size_t len);
extern uint8_t xm_call_audio_render(const XMCallAudioPort *port, int16_t *output, size_t count);
extern uint8_t xm_call_audio_capture(const XMCallAudioPort *port, uint32_t generation,
                                     const int16_t *input, size_t count);
extern uint8_t xm_call_audio_active(const XMCallAudioPort *port);
extern uint32_t xm_call_audio_capture_generation(const XMCallAudioPort *port);
extern uint8_t xm_call_audio_set_muted(const XMCallAudioPort *port, uint8_t muted);
extern void xm_call_audio_stop(const XMCallAudioPort *port);
extern void xm_call_audio_free(XMCallAudioPort *port);
extern XMCallAudioPort *xm_call_audio_preview_new(void);

typedef struct XMCallVideoPort XMCallVideoPort;

// --- Conference multi-party video roster (receive-only tracks) ---
typedef struct XMConferenceVideo XMConferenceVideo;
extern XMConferenceVideo *xm_session_take_conference_video(const XMNativeSession *session,
                                                           uint64_t generation,
                                                           const uint8_t *id, size_t len);
extern size_t xm_conference_video_tracks(const XMConferenceVideo *grid, uint32_t *out, size_t capacity);
extern uint8_t xm_conference_video_set_watching(const XMConferenceVideo *grid, uint32_t ticket);
extern size_t xm_conference_video_identity(const XMConferenceVideo *grid, uint32_t ticket,
                                           uint8_t *out, size_t capacity);
extern XMCallVideoPort *xm_conference_video_port(const XMConferenceVideo *grid, uint32_t ticket);
extern uint8_t xm_conference_video_failed(const XMConferenceVideo *grid);
extern void xm_conference_video_free(XMConferenceVideo *grid);

// --- Real-time call video port (Annex-B H.264/HEVC frames) ---
typedef struct {
  uint8_t *bytes;
  size_t len;
  uint32_t timestamp_ms;
  uint8_t codec;
  uint8_t orientation;
  uint8_t flags;
} XMCallVideoFrame;

extern XMCallVideoPort *xm_session_take_call_video(const XMNativeSession *session,
                                                   uint64_t generation,
                                                   const uint8_t *id, size_t len);
extern XMCallVideoFrame xm_call_video_pop(const XMCallVideoPort *port);
extern uint8_t xm_call_video_active(const XMCallVideoPort *port);
extern uint8_t xm_call_video_set_watching(const XMCallVideoPort *port, uint8_t watching);
extern void xm_call_video_request_keyframe(const XMCallVideoPort *port);
extern void xm_call_video_resync(const XMCallVideoPort *port);
extern void xm_call_video_frame_free(XMCallVideoFrame frame);
extern void xm_call_video_free(XMCallVideoPort *port);
extern uint8_t xm_call_video_camera_codec(const XMCallVideoPort *port);
extern uint8_t xm_call_video_camera_request(const XMCallVideoPort *port,
                                            uint8_t enabled, uint8_t mic, uint8_t mic_only);
extern uint8_t xm_call_video_camera_status(const XMCallVideoPort *port);
extern uint32_t xm_call_video_camera_generation(const XMCallVideoPort *port);
extern uint8_t xm_call_video_camera_keyframe(const XMCallVideoPort *port, uint32_t generation);
extern uint64_t xm_call_video_camera_sent_packets(const XMCallVideoPort *port);
extern uint8_t xm_call_video_camera_frame(const XMCallVideoPort *port, uint32_t generation,
                                          uint32_t capture_ms, const uint8_t *bytes, size_t len);

// --- Video stream (foreground preview / streaming read) ---
typedef struct XMVideoStream XMVideoStream;
extern XMVideoStream *xm_session_open_video_stream(const XMNativeSession *owner,
                                                   const uint8_t *input, size_t len,
                                                   const XMFileTransfer *signal);
// Same open, but writes a sanitized stage:detail reason into err_buf instead of
// failing silently. err_len receives the byte count; both may be null.
extern XMVideoStream *xm_session_open_video_stream_detail(const XMNativeSession *owner,
                                                          const uint8_t *input, size_t len,
                                                          const XMFileTransfer *signal,
                                                          uint8_t *err_buf, size_t err_cap,
                                                          size_t *err_len);
extern uint64_t xm_video_stream_length(const XMVideoStream *stream);
extern uint8_t xm_video_stream_format(const XMVideoStream *stream);
extern size_t xm_video_stream_read(const XMVideoStream *stream, uint64_t offset,
                                   uint8_t *output, size_t len, const XMFileTransfer *signal);
extern void xm_video_stream_free(XMVideoStream *stream);

#define CALL_JNI(ret, name) \
  JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_CallNative_##name

// Forwarded session call (up to 16 MiB reply for mini-program assets / web payloads).
CALL_JNI(jbyteArray, sessionCallForwarded)(JNIEnv *env, jclass clazz,
                                           jlong handle, jbyteArray request) {
  (void)clazz;
  if (handle == 0 || request == NULL) return NULL;
  jsize count = (*env)->GetArrayLength(env, request);
  if (count <= 0 || count > 4 * 1024 * 1024) return NULL;
  uint8_t *bytes = (uint8_t *)malloc((size_t)count);
  if (bytes == NULL) return NULL;
  (*env)->GetByteArrayRegion(env, request, 0, count, (jbyte *)bytes);
  if ((*env)->ExceptionCheck(env)) {
    free(bytes);
    return NULL;
  }
  XMNativeReply reply = xm_session_call_forwarded(
      (const XMNativeSession *)(uintptr_t)handle, bytes, (size_t)count);
  free(bytes);
  return xm_reply_to_jbyte_array(env, reply, 16 * 1024 * 1024);
}

CALL_JNI(jboolean, suspendForCallPip)(JNIEnv *env, jclass clazz,
                                      jlong session, jlong generation, jbyteArray callId) {
  (void)clazz;
  if (session == 0 || callId == NULL) return JNI_FALSE;
  jsize len = (*env)->GetArrayLength(env, callId);
  if (len <= 0 || len > 512) return JNI_FALSE;
  uint8_t buf[512];
  (*env)->GetByteArrayRegion(env, callId, 0, len, (jbyte *)buf);
  if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
  uint8_t ok = xm_session_suspend_for_call_pip(
      (const XMNativeSession *)(intptr_t)session, (uint64_t)generation, buf, (size_t)len);
  return ok ? JNI_TRUE : JNI_FALSE;
}

// --- MiniProgram package transfer ---

CALL_JNI(jlong, takeMiniProgram)(JNIEnv *env, jclass clazz, jlong session, jbyteArray id) {
  (void)clazz;
  if (session == 0 || id == NULL) return 0;
  jsize len = (*env)->GetArrayLength(env, id);
  if (len <= 0 || len > 512) return 0;
  uint8_t buf[512];
  (*env)->GetByteArrayRegion(env, id, 0, len, (jbyte *)buf);
  if ((*env)->ExceptionCheck(env)) return 0;
  XMMiniProgramPackage *pkg = xm_session_take_miniprogram(
      (const XMNativeSession *)(intptr_t)session, buf, (size_t)len);
  return (jlong)(intptr_t)pkg;
}

CALL_JNI(jint, restoreMiniProgram)(JNIEnv *env, jclass clazz,
                                   jlong session, jlong generation, jlong packageHandle) {
  (void)env;
  (void)clazz;
  if (session == 0 || packageHandle == 0) return 2;
  return (jint)xm_session_restore_miniprogram(
      (const XMNativeSession *)(intptr_t)session,
      (uint64_t)generation,
      (const XMMiniProgramPackage *)(intptr_t)packageHandle);
}

CALL_JNI(void, freeMiniProgram)(JNIEnv *env, jclass clazz, jlong packageHandle) {
  (void)env;
  (void)clazz;
  if (packageHandle != 0) {
    xm_miniprogram_package_free((XMMiniProgramPackage *)(intptr_t)packageHandle);
  }
}

// --- Audio port ---

CALL_JNI(jlong, takeCallAudio)(JNIEnv *env, jclass clazz,
                               jlong session, jlong generation, jbyteArray callId) {
  (void)clazz;
  if (session == 0 || callId == NULL) return 0;
  jsize len = (*env)->GetArrayLength(env, callId);
  if (len <= 0 || len > 512) return 0;
  uint8_t buf[512];
  (*env)->GetByteArrayRegion(env, callId, 0, len, (jbyte *)buf);
  if ((*env)->ExceptionCheck(env)) return 0;
  XMCallAudioPort *port = xm_session_take_call_audio(
      (const XMNativeSession *)(intptr_t)session, (uint64_t)generation, buf, (size_t)len);
  return (jlong)(intptr_t)port;
}

CALL_JNI(jboolean, audioRender)(JNIEnv *env, jclass clazz, jlong port, jshortArray outPcm) {
  (void)clazz;
  if (port == 0 || outPcm == NULL) return JNI_FALSE;
  jsize count = (*env)->GetArrayLength(env, outPcm);
  if (count <= 0 || count > 4096) return JNI_FALSE;
  int16_t buf[4096];
  uint8_t ok = xm_call_audio_render((const XMCallAudioPort *)(intptr_t)port, buf, (size_t)count);
  if (ok) {
    (*env)->SetShortArrayRegion(env, outPcm, 0, count, (const jshort *)buf);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
  }
  return ok ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jboolean, audioCapture)(JNIEnv *env, jclass clazz,
                                 jlong port, jint captureGen, jshortArray inPcm) {
  (void)clazz;
  if (port == 0 || inPcm == NULL) return JNI_FALSE;
  jsize count = (*env)->GetArrayLength(env, inPcm);
  if (count <= 0 || count > 4096) return JNI_FALSE;
  int16_t buf[4096];
  (*env)->GetShortArrayRegion(env, inPcm, 0, count, (jshort *)buf);
  if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
  uint8_t ok = xm_call_audio_capture(
      (const XMCallAudioPort *)(intptr_t)port, (uint32_t)captureGen, buf, (size_t)count);
  return ok ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jboolean, audioActive)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_audio_active((const XMCallAudioPort *)(intptr_t)port) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jint, audioCaptureGeneration)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_audio_capture_generation((const XMCallAudioPort *)(intptr_t)port);
}

CALL_JNI(jboolean, audioSetMuted)(JNIEnv *env, jclass clazz, jlong port, jboolean muted) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_audio_set_muted(
      (const XMCallAudioPort *)(intptr_t)port, muted ? 1 : 0) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(void, audioStop)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port != 0) xm_call_audio_stop((const XMCallAudioPort *)(intptr_t)port);
}

CALL_JNI(void, audioFree)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port != 0) xm_call_audio_free((XMCallAudioPort *)(intptr_t)port);
}

// --- Video port ---

CALL_JNI(jlong, takeCallVideo)(JNIEnv *env, jclass clazz,
                               jlong session, jlong generation, jbyteArray callId) {
  (void)clazz;
  if (session == 0 || callId == NULL) return 0;
  jsize len = (*env)->GetArrayLength(env, callId);
  if (len <= 0 || len > 512) return 0;
  uint8_t buf[512];
  (*env)->GetByteArrayRegion(env, callId, 0, len, (jbyte *)buf);
  if ((*env)->ExceptionCheck(env)) return 0;
  XMCallVideoPort *port = xm_session_take_call_video(
      (const XMNativeSession *)(intptr_t)session, (uint64_t)generation, buf, (size_t)len);
  return (jlong)(intptr_t)port;
}

// Returns packed header [timestamp_ms(4 BE), codec(1), orientation(1), flags(1)] + Annex-B payload,
// or NULL when no frame is ready.
CALL_JNI(jbyteArray, videoPopFrame)(JNIEnv *env, jclass clazz, jlong port) {
  (void)clazz;
  if (port == 0) return NULL;
  XMCallVideoFrame frame = xm_call_video_pop((const XMCallVideoPort *)(intptr_t)port);
  jbyteArray result = NULL;
  if (frame.bytes != NULL && frame.len > 0 && frame.len <= 4 * 1024 * 1024) {
    jsize total = (jsize)(7 + frame.len);
    result = (*env)->NewByteArray(env, total);
    if (result != NULL) {
      uint8_t header[7];
      header[0] = (uint8_t)((frame.timestamp_ms >> 24) & 0xFF);
      header[1] = (uint8_t)((frame.timestamp_ms >> 16) & 0xFF);
      header[2] = (uint8_t)((frame.timestamp_ms >> 8) & 0xFF);
      header[3] = (uint8_t)(frame.timestamp_ms & 0xFF);
      header[4] = frame.codec;
      header[5] = frame.orientation;
      header[6] = frame.flags;
      (*env)->SetByteArrayRegion(env, result, 0, 7, (const jbyte *)header);
      (*env)->SetByteArrayRegion(env, result, 7, (jsize)frame.len, (const jbyte *)frame.bytes);
    }
  }
  xm_call_video_frame_free(frame);
  return result;
}

CALL_JNI(jboolean, videoActive)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_active((const XMCallVideoPort *)(intptr_t)port) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jboolean, videoSetWatching)(JNIEnv *env, jclass clazz, jlong port, jboolean watching) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_set_watching(
      (const XMCallVideoPort *)(intptr_t)port, watching ? 1 : 0) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(void, videoRequestKeyframe)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port != 0) xm_call_video_request_keyframe((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(void, videoResync)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port != 0) xm_call_video_resync((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(void, videoFree)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port != 0) xm_call_video_free((XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(jint, videoCameraCodec)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_codec((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(jboolean, videoCameraRequest)(JNIEnv *env, jclass clazz, jlong port,
                                       jboolean enabled, jboolean mic, jboolean micOnly) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_camera_request(
      (const XMCallVideoPort *)(intptr_t)port,
      enabled ? 1 : 0, mic ? 1 : 0, micOnly ? 1 : 0) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jint, videoCameraStatus)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_status((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(jint, videoCameraGeneration)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return 0;
  return (jint)xm_call_video_camera_generation((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(jboolean, videoCameraNeedsKeyframe)(JNIEnv *env, jclass clazz, jlong port, jint gen) {
  (void)env;
  (void)clazz;
  if (port == 0) return JNI_FALSE;
  return xm_call_video_camera_keyframe(
      (const XMCallVideoPort *)(intptr_t)port, (uint32_t)gen) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jlong, videoCameraSentPackets)(JNIEnv *env, jclass clazz, jlong port) {
  (void)env;
  (void)clazz;
  if (port == 0) return 0;
  return (jlong)xm_call_video_camera_sent_packets((const XMCallVideoPort *)(intptr_t)port);
}

CALL_JNI(jboolean, videoCameraSendFrame)(JNIEnv *env, jclass clazz, jlong port,
                                         jint gen, jint captureMs, jbyteArray data) {
  (void)clazz;
  if (port == 0 || data == NULL) return JNI_FALSE;
  jsize len = (*env)->GetArrayLength(env, data);
  if (len <= 0 || len > 2 * 1024 * 1024) return JNI_FALSE;
  uint8_t *buf = (uint8_t *)malloc((size_t)len);
  if (buf == NULL) return JNI_FALSE;
  (*env)->GetByteArrayRegion(env, data, 0, len, (jbyte *)buf);
  uint8_t ok = 0;
  if (!(*env)->ExceptionCheck(env)) {
    ok = xm_call_video_camera_frame(
        (const XMCallVideoPort *)(intptr_t)port,
        (uint32_t)gen, (uint32_t)captureMs, buf, (size_t)len);
  }
  free(buf);
  return ok ? JNI_TRUE : JNI_FALSE;
}

// --- Video stream ---

// Rust requires a live signal for BOTH open and every read: it never retains the
// pointer, it re-checks the flag on each call. Passing NULL here made every open
// fail with "signal: missing", so this now takes the host's Transfer slot and
// borrows it (repeatable, refcounted) rather than consuming the one-shot slot.
// [error_out] receives the sanitized stage:detail reason when open returns 0.
#define VIDEO_STREAM_ERROR_MAX 256

CALL_JNI(jlong, videoStreamOpen)(JNIEnv *env, jclass clazz, jlong session,
                                 jbyteArray control, jlong transfer, jbyteArray error_out) {
  (void)clazz;
  if (session == 0 || control == NULL) return 0;
  jsize len = (*env)->GetArrayLength(env, control);
  if (len <= 0 || len > 2 * 1024 * 1024) return 0;
  XMFileTransfer *signal = xm_transfer_slot_borrow(transfer);
  if (signal == NULL) return 0;
  uint8_t *buf = (uint8_t *)malloc((size_t)len);
  if (buf == NULL) {
    xm_transfer_slot_unborrow(transfer);
    return 0;
  }
  (*env)->GetByteArrayRegion(env, control, 0, len, (jbyte *)buf);
  uint8_t err[VIDEO_STREAM_ERROR_MAX];
  memset(err, 0, sizeof(err));
  size_t err_len = 0;
  XMVideoStream *stream = NULL;
  if (!(*env)->ExceptionCheck(env)) {
    stream = xm_session_open_video_stream_detail(
        (const XMNativeSession *)(intptr_t)session, buf, (size_t)len, signal,
        err, sizeof(err), &err_len);
  }
  free(buf);
  xm_transfer_slot_unborrow(transfer);
  if (error_out != NULL) {
    jsize capacity = (*env)->GetArrayLength(env, error_out);
    if (capacity > 0) {
      // Always clear the caller's buffer first, then copy the reason and append NUL.
      jbyte zeros[VIDEO_STREAM_ERROR_MAX];
      memset(zeros, 0, sizeof(zeros));
      jsize clear_len = capacity < VIDEO_STREAM_ERROR_MAX ? capacity : VIDEO_STREAM_ERROR_MAX;
      (*env)->SetByteArrayRegion(env, error_out, 0, clear_len, zeros);
      if (err_len > 0) {
        size_t copy_len = err_len;
        if (copy_len >= (size_t)capacity) copy_len = (size_t)capacity - 1;
        if (copy_len > 0) {
          (*env)->SetByteArrayRegion(env, error_out, 0, (jsize)copy_len, (const jbyte *)err);
        }
        jbyte terminator = 0;
        (*env)->SetByteArrayRegion(env, error_out, (jsize)copy_len, 1, &terminator);
      }
    }
  }
  return (jlong)(intptr_t)stream;
}

CALL_JNI(jlong, videoStreamLength)(JNIEnv *env, jclass clazz, jlong stream) {
  (void)env;
  (void)clazz;
  if (stream == 0) return 0;
  return (jlong)xm_video_stream_length((const XMVideoStream *)(intptr_t)stream);
}

CALL_JNI(jint, videoStreamFormat)(JNIEnv *env, jclass clazz, jlong stream) {
  (void)env;
  (void)clazz;
  if (stream == 0) return 0;
  return (jint)xm_video_stream_format((const XMVideoStream *)(intptr_t)stream);
}

CALL_JNI(jbyteArray, videoStreamRead)(JNIEnv *env, jclass clazz,
                                      jlong stream, jlong offset, jint length,
                                      jlong transfer) {
  (void)clazz;
  if (stream == 0 || offset < 0 || length <= 0 || length > 512 * 1024) return NULL;
  XMFileTransfer *signal = xm_transfer_slot_borrow(transfer);
  if (signal == NULL) return NULL;
  uint8_t *buf = (uint8_t *)malloc((size_t)length);
  if (buf == NULL) {
    xm_transfer_slot_unborrow(transfer);
    return NULL;
  }
  size_t got = xm_video_stream_read(
      (const XMVideoStream *)(intptr_t)stream, (uint64_t)offset, buf, (size_t)length, signal);
  jbyteArray out = NULL;
  if (got > 0 && got <= (size_t)length) {
    out = (*env)->NewByteArray(env, (jsize)got);
    if (out != NULL) {
      (*env)->SetByteArrayRegion(env, out, 0, (jsize)got, (const jbyte *)buf);
    }
  }
  free(buf);
  xm_transfer_slot_unborrow(transfer);
  return out;
}

CALL_JNI(void, videoStreamFree)(JNIEnv *env, jclass clazz, jlong stream) {
  (void)env;
  (void)clazz;
  if (stream != 0) xm_video_stream_free((XMVideoStream *)(intptr_t)stream);
}

// --- Audio loopback preview ---

CALL_JNI(jlong, createAudioPreview)(JNIEnv *env, jclass clazz) {
  (void)env;
  (void)clazz;
  XMCallAudioPort *port = xm_call_audio_preview_new();
  return (jlong)(intptr_t)port;
}

// --- Conference video roster ---

CALL_JNI(jlong, takeConferenceVideo)(JNIEnv *env, jclass clazz,
                                     jlong session, jlong generation, jbyteArray callId) {
  (void)clazz;
  if (session == 0 || callId == NULL) return 0;
  jsize len = (*env)->GetArrayLength(env, callId);
  if (len <= 0 || len > 512) return 0;
  uint8_t buf[512];
  (*env)->GetByteArrayRegion(env, callId, 0, len, (jbyte *)buf);
  if ((*env)->ExceptionCheck(env)) return 0;
  XMConferenceVideo *grid = xm_session_take_conference_video(
      (const XMNativeSession *)(intptr_t)session, (uint64_t)generation, buf, (size_t)len);
  return (jlong)(intptr_t)grid;
}

CALL_JNI(jintArray, conferenceVideoTracks)(JNIEnv *env, jclass clazz, jlong grid) {
  (void)clazz;
  if (grid == 0) return NULL;
  uint32_t tickets[32];
  size_t count = xm_conference_video_tracks(
      (const XMConferenceVideo *)(intptr_t)grid, tickets, 32);
  if (count > 32) count = 32;
  jintArray out = (*env)->NewIntArray(env, (jsize)count);
  if (out == NULL) return NULL;
  if (count > 0) {
    (*env)->SetIntArrayRegion(env, out, 0, (jsize)count, (const jint *)tickets);
  }
  return out;
}

CALL_JNI(jboolean, conferenceVideoSetWatching)(JNIEnv *env, jclass clazz,
                                               jlong grid, jint ticket) {
  (void)env;
  (void)clazz;
  if (grid == 0) return JNI_FALSE;
  uint8_t ok = xm_conference_video_set_watching(
      (const XMConferenceVideo *)(intptr_t)grid, (uint32_t)ticket);
  return ok ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(jbyteArray, conferenceVideoIdentity)(JNIEnv *env, jclass clazz,
                                              jlong grid, jint ticket) {
  (void)clazz;
  if (grid == 0) return NULL;
  uint8_t buf[512];
  size_t len = xm_conference_video_identity(
      (const XMConferenceVideo *)(intptr_t)grid, (uint32_t)ticket, buf, sizeof(buf));
  if (len == 0 || len > sizeof(buf)) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
  if (out == NULL) return NULL;
  (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)buf);
  return out;
}

CALL_JNI(jlong, conferenceVideoPort)(JNIEnv *env, jclass clazz, jlong grid, jint ticket) {
  (void)env;
  (void)clazz;
  if (grid == 0) return 0;
  XMCallVideoPort *port = xm_conference_video_port(
      (const XMConferenceVideo *)(intptr_t)grid, (uint32_t)ticket);
  return (jlong)(intptr_t)port;
}

CALL_JNI(jboolean, conferenceVideoFailed)(JNIEnv *env, jclass clazz, jlong grid) {
  (void)env;
  (void)clazz;
  if (grid == 0) return JNI_TRUE;
  return xm_conference_video_failed((const XMConferenceVideo *)(intptr_t)grid) ? JNI_TRUE : JNI_FALSE;
}

CALL_JNI(void, conferenceVideoFree)(JNIEnv *env, jclass clazz, jlong grid) {
  (void)env;
  (void)clazz;
  if (grid != 0) xm_conference_video_free((XMConferenceVideo *)(intptr_t)grid);
}
