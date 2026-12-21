package dev.agentwechat.litetalk.moments

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.util.Locale

/**
 * 发表时的平台报告上下文（Rust PublishPlatformContext，moments.rs:95-138，deny_unknown_fields）。
 *
 * Rust 对每个字段都有 iOS 风格的兜底值（Darwin / arm64 / iPhone），Android 侧必须传入真实值，
 * 否则平台报告会把设备描述成 iPhone。字段名即 serde camelCase；多传未声明键会让整包 invalid_request。
 */
internal object MomentsPlatformContext {

    fun build(context: Context, nowSeconds: Long): JSONObject {
        val locale = Locale.getDefault()
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_META_DATA)
        }.getOrNull()
        val version = packageInfo?.versionName?.takeIf { it.isNotBlank() } ?: "0.1.0"
        val label = runCatching {
            context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "LiteTalk"
        val firstInstall = packageInfo?.firstInstallTime?.let { it / 1000 }?.takeIf { it > 0 } ?: nowSeconds
        val boot = (nowSeconds - SystemClock.elapsedRealtime() / 1000).coerceAtLeast(0)
        return JSONObject()
            .put("osVersion", Build.VERSION.RELEASE ?: "")
            .put("osBuild", (Build.DISPLAY ?: Build.ID) ?: "")
            .put("hwModel", Build.MODEL ?: "")
            .put("hwMachine", Build.DEVICE ?: "")
            .put("hwNcpu", Runtime.getRuntime().availableProcessors())
            .put("hostName", Build.MODEL ?: "")
            .put("language", locale.language ?: "zh")
            .put("country", locale.country ?: "CN")
            .put("bundleId", context.packageName)
            .put("bundleName", label)
            .put("bundleVersion", version)
            .put("appSupportPath", context.filesDir?.parentFile?.absolutePath ?: "")
            .put("firstInstallTime", firstInstall)
            .put("bootTimeSec", boot)
            .put("kernelSysname", "Linux")
            .put("kernelNodename", (Build.DEVICE ?: "android") + ".local")
            .put("kernelRelease", System.getProperty("os.version") ?: "")
            .put("kernelVersion", "Linux version " + (System.getProperty("os.version") ?: ""))
            .put("kernelMachine", Build.SUPPORTED_ABIS.firstOrNull() ?: "aarch64")
    }
}
