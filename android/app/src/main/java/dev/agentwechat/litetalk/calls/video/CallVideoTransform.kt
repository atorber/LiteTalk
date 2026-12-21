package dev.agentwechat.litetalk.calls.video

/**
 * 视频 Surface 的「等比铺满（center-crop）」变换矩阵（3×3，Android Matrix.setValues 的行优先布局）。
 *
 * TextureView 默认把解码缓冲拉伸到整个视图；这里在默认拉伸之上再加一次线性变换：
 * 先按 [videoWidth]×[videoHeight] 的真实宽高比取 cover 缩放，再绕视图中心旋转 0/90/180/270°，
 * 最后可选水平镜像（本机前置预览）。纯 float 运算，宿主 JUnit 可直接断言。
 */
internal object CallVideoTransform {
    /** 不做任何缩放的 3×3 单位矩阵。 */
    fun identity(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /**
     * @param viewWidth  视图宽（px）
     * @param viewHeight 视图高（px）
     * @param videoWidth 解码宽（px，旋转前）
     * @param videoHeight 解码高（px，旋转前）
     * @param rotationDegrees 帧的 orientation 换算出的顺时针旋转角度（0/90/180/270）
     * @param mirror 是否在输出上再水平镜像（前置本机预览）
     */
    fun cover(
        viewWidth: Float,
        viewHeight: Float,
        videoWidth: Float,
        videoHeight: Float,
        rotationDegrees: Int,
        mirror: Boolean,
    ): FloatArray {
        if (!viewWidth.isFinite() || !viewHeight.isFinite() || !videoWidth.isFinite() || !videoHeight.isFinite()) {
            return identity()
        }
        if (viewWidth <= 0f || viewHeight <= 0f || videoWidth <= 0f || videoHeight <= 0f) return identity()
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val quarter = rotation == 90 || rotation == 270
        // 旋转 90° 后屏幕上的素材宽高对调，cover 所需的缩放随之改变。
        val scale = if (quarter) {
            maxOf(viewWidth / videoHeight, viewHeight / videoWidth)
        } else {
            maxOf(viewWidth / videoWidth, viewHeight / videoHeight)
        }
        // 默认拉伸已经把视频铺成 viewWidth×viewHeight；把它修正回真实宽高比。
        val sx = scale * videoWidth / viewWidth
        val sy = scale * videoHeight / viewHeight
        val cos: Float
        val sin: Float
        when (rotation) {
            0 -> { cos = 1f; sin = 0f }
            90 -> { cos = 0f; sin = 1f }
            180 -> { cos = -1f; sin = 0f }
            270 -> { cos = 0f; sin = -1f }
            else -> {
                val rad = Math.toRadians(rotation.toDouble())
                cos = Math.cos(rad).toFloat()
                sin = Math.sin(rad).toFloat()
            }
        }
        val flip = if (mirror) -1f else 1f
        val a = flip * cos * sx
        val b = flip * -sin * sy
        val c = flip * sin * sx
        val d = flip * cos * sy
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val tx = cx - (a * cx + b * cy)
        val ty = cy - (c * cx + d * cy)
        return floatArrayOf(a, b, tx, c, d, ty, 0f, 0f, 1f)
    }

    /** 纯数学版点映射，供测试与核对（与 Android Matrix 的 setValues 语义一致）。 */
    fun map(matrix: FloatArray, x: Float, y: Float): FloatingPoint =
        FloatingPoint(matrix[0] * x + matrix[1] * y + matrix[2], matrix[3] * x + matrix[4] * y + matrix[5])

    /** 把解码帧 orientation 字段（1 = 顺时针 90°）换成角度。 */
    fun orientationDegrees(orientation: Int): Int = if (orientation == 1) 90 else 0

    /**
     * 本机预览旋转（顺时针角度）：
     *  - 后置：传感器方向 − 屏幕旋转；
     *  - 前置：传感器方向 + 屏幕旋转（相机 HAL 的镜像约定），再配合 [mirror] 水平翻转。
     * Camera2 的预览是直接来自相机的 buffer，屏幕旋转 90° 时两个方向的结果不同。
     */
    fun previewRotationDegrees(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        front: Boolean = false,
    ): Int {
        val raw = if (front) sensorOrientation + displayRotationDegrees
        else sensorOrientation - displayRotationDegrees
        val value = raw % 360
        return if (value < 0) value + 360 else value
    }
}
