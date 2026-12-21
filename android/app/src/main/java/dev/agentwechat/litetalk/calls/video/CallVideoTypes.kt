package dev.agentwechat.litetalk.calls.video

import dev.agentwechat.litetalk.i18n.tr

/**
 * 与 Rust `VideoWireCodec` 对齐的线上 codec 编号（同 iOS `CallVideoFrame.Codec`）。
 * 这两个值来自协议，不能改。
 */
internal object CallVideoCodec {
    const val H264 = 9
    const val HEVC = 15

    /** 与 `XmNative.CALL_FRAME_SAMPLES` 之外的另一条边界：单帧最多 512 KiB。 */
    const val MAX_FRAME_BYTES = 512 * 1024

    fun isValid(codec: Int): Boolean = codec == H264 || codec == HEVC

    fun mime(codec: Int): String? = when (codec) {
        H264 -> "video/avc"
        HEVC -> "video/hevc"
        else -> null
    }

    fun wireName(codec: Int): String = when (codec) {
        HEVC -> "hevc"
        H264 -> "h264"
        else -> "unknown"
    }
}

/** `xm_call_video_pop` 的 flags 位。 */
internal object CallVideoFlags {
    const val KEYFRAME = 1
    const val CONFIG = 2
    const val RESET = 4
}

/**
 * 本机摄像头的上行状态，数值与 `xm_call_video_camera_status` 一致：
 * 0 不可用、1 未开启、2 等待对端接受、3 已开启、4 启动失败。
 */
internal enum class CallCameraStatus(val wire: Int) {
    UNAVAILABLE(0),
    OFF(1),
    WAITING(2),
    ON(3),
    FAILED(4);

    val title: String
        get() = when (this) {
            UNAVAILABLE -> tr("本机镜头不可用")
            OFF -> tr("镜头未开启")
            WAITING -> tr("正在开启本机镜头")
            ON -> tr("摄像头开启")
            FAILED -> tr("本机镜头启动失败")
        }

    /** 用户可否点这个状态按钮：只有完全不可用时禁用。 */
    val canToggle: Boolean get() = this != UNAVAILABLE

    /** 用户意图是「开」。等待中再点一次即取消。 */
    val wantsOn: Boolean get() = this == ON || this == WAITING

    companion object {
        fun of(wire: Int): CallCameraStatus = entries.firstOrNull { it.wire == wire } ?: UNAVAILABLE
    }
}

/**
 * 一份「本机管线亲眼看到」的诊断快照，字段语义与 iOS `CallVideoDiagnostic` 相同。
 * 它不代表对端已收到或画面已显示。
 */
internal data class CallVideoDiagnostic(
    val camera: CallCameraStatus = CallCameraStatus.UNAVAILABLE,
    val uplink: Uplink? = null,
    val downlinkSubmitted: Int = 0,
    val downlinkRejected: Int = 0,
    val downlinkPresent: Boolean = false,
    val selectedGroupStream: Boolean = false,
) {
    data class Uplink(
        val codec: Int,
        val captured: Int,
        val encoded: Int,
        val queued: Int,
        val packets: Long,
    )

    fun report(build: String): String {
        val validBuild = build.isNotEmpty() && build.length <= 24 &&
            build.all { it == '.' || it in '0'..'9' }
        val lines = ArrayList<String>(5)
        lines += "XiaoeMei call video diagnostic v1"
        lines += "build=" + (if (validBuild) build else "unknown")
        lines += "camera=" + camera.name.lowercase()
        val up = uplink
        if (up != null) {
            lines += "uplink.codec=" + CallVideoCodec.wireName(up.codec) +
                " captured=" + up.captured + " encoded=" + up.encoded +
                " queued=" + up.queued + " udp_packets=" + up.packets
        } else {
            lines += "uplink=unavailable"
        }
        val stream = if (selectedGroupStream) "selected_group" else "direct"
        if (downlinkPresent) {
            lines += "downlink.stream=" + stream + " renderer_submitted=" + downlinkSubmitted +
                " renderer_rejected=" + downlinkRejected
        } else {
            lines += "downlink.stream=" + stream + " status=unavailable"
        }
        return lines.joinToString("\n")
    }
}

/** 直播画面当前应该盖在视频上的状态文案；null 表示已经有画面可看。 */
internal fun callVideoStagePlaceholder(
    conference: Boolean,
    remotePaused: Boolean,
    hasVideo: Boolean,
    unavailable: Boolean = false,
): String? {
    if (remotePaused) {
        return if (conference) tr("已暂停接收群视频") else tr("已暂停接收对方视频")
    }
    if (hasVideo) return null
    if (conference) {
        if (unavailable) return tr("部分视频不可用，仍可语音通话")
        return tr("暂无成员开启摄像头")
    }
    return tr("等待对方视频…")
}
