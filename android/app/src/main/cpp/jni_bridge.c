// JNI surface for the shared Rust protocol bridge.
//
// The Rust crate already exports a stable C ABI (see ios/App/ProtocolBridge.h,
// 106 `xm_*` functions). Rather than rewrap it in a Rust `jni` crate, this
// translation unit uses the NDK's <jni.h> directly and keeps the FFI contract
// in one place that both platforms can review side by side.

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

extern uint8_t xm_loopback_check(void);
extern size_t xm_demo_picture(uint8_t *output, size_t capacity);
extern size_t xm_demo_file(uint8_t *output, size_t capacity);
extern size_t xm_demo_video(uint8_t *output, size_t capacity);
extern size_t xm_demo_voice(uint8_t *output, size_t capacity);
extern size_t xm_builtin_sticker(uint8_t index, uint8_t *output, size_t capacity);

#define XM_JNI(ret, name) \
  JNIEXPORT ret JNICALL Java_dev_agentwechat_litetalk_native_XmNative_##name

/// 0 failed, 1 loopback transport reachable. Safe off the UI thread.
XM_JNI(jint, loopbackCheck)(JNIEnv *env, jclass clazz) {
  (void)env;
  (void)clazz;
  return (jint)xm_loopback_check();
}

/// Synthetic still returned as raw bytes; no network or account access.
static jbyteArray copy_out(JNIEnv *env, size_t (*fill)(uint8_t *, size_t)) {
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