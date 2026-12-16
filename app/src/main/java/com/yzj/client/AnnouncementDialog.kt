package com.yzj.client

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object AnnouncementDialog {
    private const val PREFS = "yzj_announcement"
    private const val KEY_SEEN_VERSION = "seen_version_code"

    fun maybeShow(activity: Activity) {
        val versionCode = versionCode(activity)
        val seen = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_SEEN_VERSION, 0)
        if (seen >= versionCode) return
        show(activity) {
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_SEEN_VERSION, versionCode).apply()
        }
    }

    fun show(activity: Activity, onDismiss: (() -> Unit)? = null) {
        val scroll = ScrollView(activity)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(activity, 18), Ui.dp(activity, 10),
                Ui.dp(activity, 18), Ui.dp(activity, 10))
        }
        val body = TextView(activity).apply {
            text = CONTENT.trimIndent()
            textSize = 13.5f
            setLineSpacing(0f, 1.25f)
            movementMethod = ScrollingMovementMethod()
        }
        box.addView(body)
        scroll.addView(box)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("更新公告 · v2.0.1")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .create()
        dialog.setOnDismissListener { onDismiss?.invoke() }
        dialog.show()
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            Ui.dp(activity, 560)
        )
    }

    private fun versionCode(context: Context): Int = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt()
        else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    }.getOrDefault(20004)

    private val CONTENT = """
        最近版本更新

        v1.0.3
        · 修复任务/资料快捷跳转导致登录态丢失。
        · 修复配置同步串配置和手机竖屏布局。

        v1.0.4
        · 新增 App、实例、WebView 和脚本日志。
        · 新增诊断压缩包与设备环境信息。

        v1.0.5
        · 共享题库迁移到 SQLite，电脑端使用 IndexedDB。

        v2.0.1
        · 修复部分 WiFi/热点屏蔽 UDP NTP 导致误报 cdk-502。
        · 新增 HTTPS 多源可信时间回退，校时恢复更及时。

        v2.0.0
        · 全新 V2 自动化流程，整合任务作答与资料自动浏览。
        · 支持单元测验（单元评价）功能。
        · 新增卡密激活与自动任务次数系统。

        提示：卡密只限制自动任务；未激活、没有网络或次数用完时，登录、配置、题库和人工操作仍可继续使用。
    """
}
