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

/* Shared bounded, thread-safe XMFileTransfer slot registry owned by media_bridge.c.
 * acquire/release is ONE-SHOT per slot: a slot admits a single fetch, which is what
 * every download ABI needs. borrow/unborrow is REPEATABLE and refcounted; it exists
 * for handles that keep one signal live across many calls (the video stream reads
 * its signal on every window). Both refuse a closing slot and free it only once the
 * last holder is gone. */
XMFileTransfer *xm_transfer_slot_acquire(jlong id);
void xm_transfer_slot_release(jlong id);
XMFileTransfer *xm_transfer_slot_borrow(jlong id);
void xm_transfer_slot_unborrow(jlong id);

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
