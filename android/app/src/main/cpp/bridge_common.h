#ifndef LITETALK_BRIDGE_COMMON_H
#define LITETALK_BRIDGE_COMMON_H

#include <jni.h>
#include <stddef.h>
#include <stdint.h>

typedef struct XMNativeSession XMNativeSession;
typedef struct XMFileTransfer XMFileTransfer;

typedef struct {
    const uint8_t *bytes;
    size_t len;
} XMNativeReply;

extern void xm_session_reply_free(XMNativeReply reply);

/* Shared bounded, thread-safe XMFileTransfer slot registry owned by media_bridge.c. */
XMFileTransfer *xm_transfer_slot_acquire(jlong id);
void xm_transfer_slot_release(jlong id);

static inline jbyteArray xm_reply_to_jbyte_array(
    JNIEnv *env, XMNativeReply reply, size_t max_bytes
) {
    jbyteArray out = NULL;
    if (reply.bytes != NULL && reply.len > 0 && reply.len <= max_bytes) {
        out = (*env)->NewByteArray(env, (jsize)reply.len);
        if (out != NULL) {
            (*env)->SetByteArrayRegion(env, out, 0, (jsize)reply.len, (const jbyte *)reply.bytes);
        }
    }
    xm_session_reply_free(reply);
    return out;
}

#endif /* LITETALK_BRIDGE_COMMON_H */
