package com.yzj.client

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

object DeviceInfo {
    fun snapshot(context: Context): JSONObject = JSONObject().apply {
        put("capturedAt", System.currentTimeMillis())
        put("timeZone", TimeZone.getDefault().id)
        put("locale", Locale.getDefault().toLanguageTag())
        put("uptimeMs", android.os.SystemClock.elapsedRealtime())

        put("device", JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("brand", Build.BRAND)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("product", Build.PRODUCT)
            put("board", Build.BOARD)
            put("hardware", Build.HARDWARE)
            put("bootloader", Build.BOOTLOADER)
            put("display", Build.DISPLAY)
            put("buildId", Build.ID)
            put("fingerprint", Build.FINGERPRINT)
            put("type", Build.TYPE)
            put("tags", Build.TAGS)
            put("host", Build.HOST)
            put("user", Build.USER)
            put("abi", Build.CPU_ABI)
            put("abi2", Build.CPU_ABI2)
            put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                put("socManufacturer", Build.SOC_MANUFACTURER)
                put("socModel", Build.SOC_MODEL)
            }
        })

        put("android", JSONObject().apply {
            put("release", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("codename", Build.VERSION.CODENAME)
            put("incremental", Build.VERSION.INCREMENTAL)
            put("securityPatch", Build.VERSION.SECURITY_PATCH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                put("baseOs", Build.VERSION.BASE_OS)
                put("previewSdkInt", Build.VERSION.PREVIEW_SDK_INT)
            }
        })

        put("app", appInfo(context))
        put("runtime", JSONObject().apply {
            put("processName", processName())
            put("pid", Process.myPid())
            put("uid", Process.myUid())
            put("javaVmName", System.getProperty("java.vm.name").orEmpty())
            put("javaVmVersion", System.getProperty("java.vm.version").orEmpty())
            put("runtimeName", System.getProperty("java.runtime.name").orEmpty())
            put("runtimeVersion", System.getProperty("java.runtime.version").orEmpty())
            put("osArch", System.getProperty("os.arch").orEmpty())
            put("availableProcessors", Runtime.getRuntime().availableProcessors())
            put("maxMemory", Runtime.getRuntime().maxMemory())
            put("totalMemory", Runtime.getRuntime().totalMemory())
            put("freeMemory", Runtime.getRuntime().freeMemory())
        })

        put("webView", JSONObject().apply {
            val pkg = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            put("packageName", pkg?.packageName.orEmpty())
            put("versionName", pkg?.versionName.orEmpty())
            if (pkg != null) put("versionCode", pkg.longVersionCodeCompat())
        })

        val metrics = context.resources.displayMetrics
        val config = context.resources.configuration
        put("display", JSONObject().apply {
            put("widthPx", metrics.widthPixels)
            put("heightPx", metrics.heightPixels)
            put("density", metrics.density)
            put("densityDpi", metrics.densityDpi)
            put("scaledDensity", metrics.scaledDensity)
            put("xdpi", metrics.xdpi)
            put("ydpi", metrics.ydpi)
            put("screenWidthDp", config.screenWidthDp)
            put("screenHeightDp", config.screenHeightDp)
            put("smallestScreenWidthDp", config.smallestScreenWidthDp)
            put("orientation", config.orientation)
            put("fontScale", config.fontScale)
        })

        put("memory", JSONObject().apply {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            put("totalBytes", mi.totalMem)
            put("availableBytes", mi.availMem)
            put("thresholdBytes", mi.threshold)
            put("lowMemory", mi.lowMemory)
            put("appHeapLimit", am.memoryClass * 1024L * 1024L)
            put("largeHeap", am.largeMemoryClass * 1024L * 1024L)
        })

        put("storage", JSONObject().apply {
            val data = StatFs(context.filesDir.absolutePath)
            put("dataTotalBytes", data.totalBytes)
            put("dataAvailableBytes", data.availableBytes)
            put("dataState", Environment.getDataDirectory().absolutePath)
            val ext = context.getExternalFilesDir(null)
            if (ext != null) {
                val stat = StatFs(ext.absolutePath)
                put("externalFilesPath", ext.absolutePath)
                put("externalTotalBytes", stat.totalBytes)
                put("externalAvailableBytes", stat.availableBytes)
            }
        })

        put("network", networkInfo(context))
        put("systemProperties", JSONObject().apply {
            SYS_PROPS.forEach { key -> put(key, systemProperty(key)) }
        })
        put("emulatorIndicators", JSONObject().apply {
            val fp = Build.FINGERPRINT.lowercase(Locale.ROOT)
            val model = Build.MODEL.lowercase(Locale.ROOT)
            put("qemuProperty", systemProperty("ro.kernel.qemu") == "1")
            put("genericFingerprint", fp.contains("generic") || fp.contains("emulator"))
            put("genericModel", model.contains("sdk") || model.contains("emulator") ||
                model.contains("mumu"))
        })
    }

    fun text(context: Context): String = snapshot(context).toString(2)

    private fun appInfo(context: Context): JSONObject {
        val pm = context.packageManager
        val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        val ai = context.applicationInfo
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                pm.getInstallSourceInfo(context.packageName).installingPackageName
            }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(context.packageName)
        }
        return JSONObject().apply {
            put("packageName", context.packageName)
            put("versionName", pkg.versionName.orEmpty())
            put("versionCode", pkg.longVersionCodeCompat())
            put("targetSdk", ai.targetSdkVersion)
            put("minSdk", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ai.minSdkVersion else 26)
            put("firstInstallTime", pkg.firstInstallTime)
            put("lastUpdateTime", pkg.lastUpdateTime)
            put("installer", installer.orEmpty())
            put("dataDir", ai.dataDir)
            put("nativeLibraryDir", ai.nativeLibraryDir.orEmpty())
        }
    }

    private fun networkInfo(context: Context): JSONObject {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        return JSONObject().apply {
            put("active", caps != null)
            put("internetValidated", caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            ) == true)
            put("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
            put("cellular", caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
            put("ethernet", caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true)
            put("vpn", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            put("downstreamKbps", caps?.linkDownstreamBandwidthKbps ?: 0)
            put("upstreamKbps", caps?.linkUpstreamBandwidthKbps ?: 0)
        }
    }

    private fun processName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()?.let { return it }
        }
        return "pid-${Process.myPid()}"
    }

    private fun systemProperty(key: String): String = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        get.invoke(null, key) as? String ?: ""
    }.getOrDefault("")

    private fun PackageInfo.longVersionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            longVersionCode
        } else {
            @Suppress("DEPRECATION")
            versionCode.toLong()
        }

    private val SYS_PROPS = listOf(
        "ro.kernel.qemu", "ro.hardware", "ro.product.cpu.abilist",
        "ro.build.version.emui", "ro.miui.ui.version.name",
        "ro.build.version.opporom", "ro.vivo.os.version",
        "ro.build.version.oneui", "ro.build.version.realmeui",
        "persist.sys.timezone", "ro.debuggable"
    )
}
