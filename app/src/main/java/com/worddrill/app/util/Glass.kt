package com.worddrill.app.util

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.annotation.RequiresApi

/**
 * 「液态玻璃」的模糊部分。
 *
 * Android 12（API 31）才有跨窗口背景模糊：弹层/弹窗的窗口后面能透出被模糊的页面，
 * 配合半透明的玻璃底色才有真正的磨砂感。低版本没有这个能力，就直接用半透明底色兜底
 * （视觉上是「薄玻璃」，只是不模糊），不影响可读性。
 */
object Glass {

    private const val RADIUS = 22

    /** 给弹窗窗口加上背后模糊；不支持就安静跳过。 */
    fun applyBlur(window: Window?) {
        if (window == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurOn31(window)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun blurOn31(window: Window) {
        runCatching {
            val manager = window.context.getSystemService(WindowManager::class.java)
            if (manager == null || !manager.isCrossWindowBlurEnabled) return

            window.setBackgroundBlurRadius(RADIUS)
            val attributes = window.attributes
            attributes.blurBehindRadius = RADIUS
            window.attributes = attributes
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
    }
}