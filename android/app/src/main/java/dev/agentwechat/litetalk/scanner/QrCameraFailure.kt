package dev.agentwechat.litetalk.scanner

import dev.agentwechat.litetalk.i18n.tr

/**
 * 相机启动 / 运行失败的可读原因（纯逻辑，不依赖 android.*）。
 *
 * [QrCameraController] 把 camera2 的异常与错误码映射到这里，页面直接展示 [message]。
 */
internal sealed interface QrCameraFailure {
    /** 给用户看的说明文案。 */
    val message: String

    /** 设备没有可用摄像头。 */
    object NoCamera : QrCameraFailure {
        override val message: String get() = tr("未找到可用的摄像头，无法扫码。")
    }

    /** 相机不支持 YUV_420_888 分析输出。 */
    object UnsupportedFormat : QrCameraFailure {
        override val message: String get() = tr("当前设备的相机不支持扫码所需的取景格式。")
    }

    /** 运行时相机权限被拒绝。 */
    object PermissionDenied : QrCameraFailure {
        override val message: String get() = tr("未获得相机权限，请在系统设置中允许访问相机后重试。")
    }

    /** 相机被系统策略禁用。 */
    object Disabled : QrCameraFailure {
        override val message: String get() = tr("相机已被系统禁用，无法扫码。")
    }

    /** 相机正被其它应用占用。 */
    object InUse : QrCameraFailure {
        override val message: String get() = tr("相机正被其他应用占用，请关闭后重试。")
    }

    /** 其它异常；[detail] 是平台给的原始描述（可能为空）。 */
    data class Unexpected(val detail: String?) : QrCameraFailure {
        override val message: String
            get() = detail?.takeIf { it.isNotBlank() }
                ?.let { tr("相机启动失败：{0}", it) }
                ?: tr("相机启动失败，请重试。")
    }
}
