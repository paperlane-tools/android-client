package com.yzj.client

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object LogDialog {
    fun showApp(activity: Activity, onExport: () -> Unit) {
        show(activity, "App 运行日志",
            DiagnosticsExporter.appPreview(activity), onExport)
    }

    fun showInstance(activity: Activity, slot: Int, onExport: () -> Unit) {
        show(activity, "实例 ${slot + 1} 日志",
            DiagnosticsExporter.instancePreview(activity, slot), onExport)
    }

    private fun show(activity: Activity, title: String, text: String,
                     onExport: () -> Unit) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(activity, 14), Ui.dp(activity, 10),
                Ui.dp(activity, 14), Ui.dp(activity, 8))
        }
        root.addView(Ui.text(activity,
            "日志已自动隐藏 token、Cookie 和 API Key。", 11, Ui.MUTED))
        val scroll = ScrollView(activity).apply {
            background = Ui.rounded(activity, Color.WHITE, Ui.STROKE, 10)
        }
        val body = TextView(activity).apply {
            this.text = text
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            movementMethod = ScrollingMovementMethod()
            setPadding(Ui.dp(activity, 10), Ui.dp(activity, 9),
                Ui.dp(activity, 10), Ui.dp(activity, 12))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(activity, 470)
        ).apply { topMargin = Ui.dp(activity, 8) })

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("导出诊断包") { _, _ -> onExport() }
            .setNeutralButton("刷新") { _, _ -> show(activity, title,
                if (title.startsWith("实例 ")) {
                    val slot = title.removePrefix("实例 ").takeWhile(Char::isDigit)
                        .toIntOrNull()?.minus(1) ?: 0
                    DiagnosticsExporter.instancePreview(activity, slot)
                } else DiagnosticsExporter.appPreview(activity), onExport)
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
