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
#include <pthread.h>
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
extern size_t xm_contact_search_initials(const uint8_t *input, size_t len,
                                         uint8_t *output, size_t capacity);

typedef struct XMNativeSession XMNativeSession;
typedef struct { const uint8_t *bytes; size_t len; } XMNativeReply;
extern XMNativeReply xm_session_prepare_direct_discovery(void);
// Local foreground signal only. The callback must not reenter the bridge, and the
// context must stay live until a matching removal (null callback) or revocation
// returns. Rust holds its wake mutex across both, so removal waits out a callback.
typedef void (*XMForegroundWake)(void *context);
extern uint8_t xm_session_set_push_wake(const XMNativeSession *handle, uint64_t generation,
                                        XMForegroundWake callback, void *context);
extern XMNativeReply xm_session_prepare_direct_profile(const uint8_t *, size_t);
extern uint8_t xm_session_is_direct_profile(const uint8_t *, size_t);
extern size_t xm_reproject_deferred(const uint8_t *input, size_t input_len,
                                    const uint8_t *account, size_t account_len,
                                    uint8_t *output, size_t capacity);
extern XMNativeSession *xm_session_new_for_direct_discovery(
    const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeSession *xm_session_new_with_direct_route(
    const uint8_t *, size_t, const uint8_t *, size_t, const uint8_t *, size_t);
extern XMNativeReply xm_session_call(const XMNativeSession *, const uint8_t *, size_t);
extern void xm_session_reply_free(XMNativeReply);
extern void xm_session_cancel(XMNativeSession *);
extern void xm_session_free(XMNativeSession *);
extern uint64_t xm_session_push_foreground(const XMNativeSession *, uint8_t);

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

// Resolve only the compiled bootstrap names for an account. No login, no vault,
// no WeChat endpoint: it is the same call iOS makes before a direct-route attempt.
XM_JNI(jbyteArray, prepareDirectProfile)(JNIEnv *env, jclass clazz, jstring account) {
  (void)clazz;
  if (account == NULL) return NULL;
  const char *utf8 = (*env)->GetStringUTFChars(env, account, NULL);
  if (utf8 == NULL) return NULL;
  size_t len = strlen(utf8);
  jbyteArray out = NULL;
  if (len > 0 && len <= 128) {
    out = session_reply(env, xm_session_prepare_direct_profile((const uint8_t *)utf8, len));
  }
  (*env)->ReleaseStringUTFChars(env, account, utf8);
  return out;
}

// Validate a stored bootstrap profile without opening the network or the vault.
XM_JNI(jboolean, isDirectProfile)(JNIEnv *env, jclass clazz, jbyteArray profile) {
  (void)clazz;
  if (profile == NULL) return JNI_FALSE;
  jsize count = (*env)->GetArrayLength(env, profile);
  if (count <= 0 || count > 16 * 1024) return JNI_FALSE;
  uint8_t *bytes = (uint8_t *)malloc((size_t)count);
  if (bytes == NULL) return JNI_FALSE;
  (*env)->GetByteArrayRegion(env, profile, 0, count, (jbyte *)bytes);
  uint8_t ok = 0;
  if (!(*env)->ExceptionCheck(env)) ok = xm_session_is_direct_profile(bytes, (size_t)count);
  free(bytes);
  return ok ? JNI_TRUE : JNI_FALSE;
}

// Reproject this account's stored authenticated commands with no network access.
// The reply can be up to 3 MiB, so the buffer grows to what Rust reports it needs
// (same bounded retry shape as previewPicture) instead of guessing a capacity.
XM_JNI(jbyteArray, reprojectDeferred)(JNIEnv *env, jclass clazz,
                                      jbyteArray commands, jstring account) {
  (void)clazz;
  if (commands == NULL || account == NULL) return NULL;
  jsize count = (*env)->GetArrayLength(env, commands);
  if (count <= 0 || count > 3 * 1024 * 1024) return NULL;
  const char *name = (*env)->GetStringUTFChars(env, account, NULL);
  if (name == NULL) return NULL;
  size_t name_len = strlen(name);
  if (name_len == 0 || name_len > 512) {
    (*env)->ReleaseStringUTFChars(env, account, name);
    return NULL;
  }
  uint8_t *bytes = (uint8_t *)malloc((size_t)count);
  if (bytes == NULL) {
    (*env)->ReleaseStringUTFChars(env, account, name);
    return NULL;
  }
  (*env)->GetByteArrayRegion(env, commands, 0, count, (jbyte *)bytes);
  jbyteArray out = NULL;
  if (!(*env)->ExceptionCheck(env)) {
    uint8_t *buffer = NULL;
    size_t capacity = 64 * 1024;
    for (int attempt = 0; attempt < 6; ++attempt) {
      uint8_t *next = (uint8_t *)realloc(buffer, capacity);
      if (next == NULL) {
        free(buffer);
        buffer = NULL;
        break;
      }
      buffer = next;
      size_t need = xm_reproject_deferred(bytes, (size_t)count,
                                          (const uint8_t *)name, name_len,
                                          buffer, capacity);
      if (need == 0) break;
      if (need <= capacity) {
        out = (*env)->NewByteArray(env, (jsize)need);
        if (out != NULL) {
          (*env)->SetByteArrayRegion(env, out, 0, (jsize)need, (const jbyte *)buffer);
        }
        break;
      }
      if (need > 3 * 1024 * 1024) break;
      capacity = need;
    }
    free(buffer);
  }
  free(bytes);
  (*env)->ReleaseStringUTFChars(env, account, name);
  return out;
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

// ---------------------------------------------------------------- platform hooks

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

/// Compact Chinese pinyin initials (via Rust `xm_contact_search_initials`), stripping the leading bucket byte.
XM_JNI(jstring, contactSearchInitials)(JNIEnv *env, jclass clazz, jstring input) {
  (void)clazz;
  if (input == NULL) return NULL;
  const char *utf8 = (*env)->GetStringUTFChars(env, input, NULL);
  if (utf8 == NULL) return NULL;
  size_t len = strlen(utf8);
  jstring out = NULL;
  if (len > 0 && len <= 512) {
    uint8_t buf[520];
    size_t need = xm_contact_search_initials((const uint8_t *)utf8, len, buf, sizeof(buf) - 1);
    if (need > 1 && need < sizeof(buf)) {
      buf[need] = '\0';
      out = (*env)->NewStringUTF(env, (const char *)(buf + 1));
    }
  }
  (*env)->ReleaseStringUTFChars(env, input, utf8);
  return out;
}
// ------------------------------------------------- push wake signal

// One live wake registration per session. Rust keeps only one wake slot per
// foreground scope and refuses a second context while it is occupied, so this
// registry exists to remember WHICH context to hand back on removal: Rust clears
// the slot only when the removal carries the same context pointer.
#define XM_WAKE_SLOTS 8

typedef struct {
  const XMNativeSession *session;
  uint64_t generation;
  jobject listener;  // global ref, NULL when the slot is free
  jmethodID signal;
} XMWakeSlot;

static XMWakeSlot g_wake[XM_WAKE_SLOTS];
// Protects every read/modify of g_wake across sessions and Java threads.
// wake_trampoline itself stays lock-free: Rust holds its wake mutex across the
// callback and the matching removal, so DeleteGlobalRef below cannot race it.
static pthread_mutex_t g_wake_mutex = PTHREAD_MUTEX_INITIALIZER;

// Caller must hold g_wake_mutex.
static void wake_release(JNIEnv *env, XMWakeSlot *slot, int unregister) {
  if (slot->listener == NULL) return;
  if (unregister && slot->session != NULL) {
    // A stale generation simply returns zero here and leaves nothing to clear:
    // that scope was already revoked, which cleared its wake slot.
    xm_session_set_push_wake(slot->session, slot->generation, NULL, (void *)slot);
  }
  (*env)->DeleteGlobalRef(env, slot->listener);
  slot->session = NULL;
  slot->generation = 0;
  slot->listener = NULL;
  slot->signal = NULL;
}

// Runs on a Rust worker thread. It only forwards a signal to Kotlin and never
// calls back into the bridge, which the Rust side forbids while it holds its lock.
static void wake_trampoline(void *context) {
  XMWakeSlot *slot = (XMWakeSlot *)context;
  if (slot == NULL || slot->listener == NULL) return;
  JNIEnv *env = attach_env();
  if (env == NULL) return;
  (*env)->CallVoidMethod(env, slot->listener, slot->signal);
  if ((*env)->ExceptionCheck(env)) {
    // A throwing listener must not poison the push worker.
    (*env)->ExceptionClear(env);
  }
}

XM_JNI(jboolean, setPushWake)(JNIEnv *env, jclass clazz, jlong handle,
                              jlong generation, jobject listener) {
  (void)clazz;
  const XMNativeSession *session = (const XMNativeSession *)(intptr_t)handle;
  if (session == NULL) return JNI_FALSE;
  jboolean result = JNI_FALSE;
  pthread_mutex_lock(&g_wake_mutex);

  XMWakeSlot *existing = NULL;
  XMWakeSlot *free_slot = NULL;
  for (size_t i = 0; i < XM_WAKE_SLOTS; ++i) {
    if (g_wake[i].listener != NULL && g_wake[i].session == session) {
      existing = &g_wake[i];
    } else if (g_wake[i].listener == NULL && free_slot == NULL) {
      free_slot = &g_wake[i];
    }
  }

  if (listener == NULL) {
    if (existing != NULL) {
      wake_release(env, existing, 1);
      result = JNI_TRUE;
    }
    pthread_mutex_unlock(&g_wake_mutex);
    return result;
  }

  // Rust refuses to overwrite an occupied wake slot, so drop our own first.
  // If every slot is busy, reuse the one we just released.
  if (existing != NULL) {
    if (free_slot == NULL) free_slot = existing;
    wake_release(env, existing, 1);
  }
  if (free_slot == NULL) {
    pthread_mutex_unlock(&g_wake_mutex);
    return JNI_FALSE;
  }

  jclass listener_class = (*env)->GetObjectClass(env, listener);
  if (listener_class == NULL) {
    pthread_mutex_unlock(&g_wake_mutex);
    return JNI_FALSE;
  }
  jmethodID signal = (*env)->GetMethodID(env, listener_class, "onPushWake", "()V");
  (*env)->DeleteLocalRef(env, listener_class);
  if (signal == NULL) {
    (*env)->ExceptionClear(env);
    pthread_mutex_unlock(&g_wake_mutex);
    return JNI_FALSE;
  }
  jobject global = (*env)->NewGlobalRef(env, listener);
  if (global == NULL) {
    pthread_mutex_unlock(&g_wake_mutex);
    return JNI_FALSE;
  }

  free_slot->session = session;
  free_slot->generation = (uint64_t)generation;
  free_slot->listener = global;
  free_slot->signal = signal;
  uint8_t ok = xm_session_set_push_wake(session, (uint64_t)generation,
                                       wake_trampoline, (void *)free_slot);
  if (!ok) {
    // Refused: keep no global ref alive for a slot Rust never accepted.
    (*env)->DeleteGlobalRef(env, global);
    free_slot->session = NULL;
    free_slot->generation = 0;
    free_slot->listener = NULL;
    free_slot->signal = NULL;
    pthread_mutex_unlock(&g_wake_mutex);
    return JNI_FALSE;
  }
  pthread_mutex_unlock(&g_wake_mutex);
  return JNI_TRUE;
}

// Release every wake context bound to a session. Called from RustSession.close
// BEFORE the native session is freed, while the handle is still valid: a wake
// context must never outlive the session whose scope it belongs to.
XM_JNI(void, releasePushWake)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)clazz;
  if (handle == 0) return;
  const XMNativeSession *session = (const XMNativeSession *)(intptr_t)handle;
  pthread_mutex_lock(&g_wake_mutex);
  for (size_t i = 0; i < XM_WAKE_SLOTS; ++i) {
    if (g_wake[i].listener != NULL && g_wake[i].session == session) {
      wake_release(env, &g_wake[i], 1);
    }
  }
  pthread_mutex_unlock(&g_wake_mutex);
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
