package com.example.util

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * WindowInsets utility that keeps top app bars, Settings headers, and toolbars safely
 * below the Android system status bar & display cutout without double-padding or clipping.
 */
object WindowInsetsUtil {

    /**
     * Applies status bar + display cutout top padding to [targetView] via [ViewCompat.setOnApplyWindowInsetsListener].
     * Preserves the view's original top/left/right/bottom padding as baseline.
     */
    @JvmStatic
    fun applyStatusBarTopPadding(
        targetView: View,
        extraTopPx: Int = 0,
        consumeTopInset: Boolean = false
    ) {
        val baseLeft = targetView.paddingLeft
        val baseTop = targetView.paddingTop
        val baseRight = targetView.paddingRight
        val baseBottom = targetView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(targetView) { view, windowInsets ->
            val topMask = WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            val insets = windowInsets.getInsets(topMask)
            val resolvedTop = baseTop + insets.top + extraTopPx
            if (view.paddingLeft != baseLeft + insets.left ||
                view.paddingTop != resolvedTop ||
                view.paddingRight != baseRight + insets.right ||
                view.paddingBottom != baseBottom
            ) {
                view.setPadding(
                    baseLeft + insets.left,
                    resolvedTop,
                    baseRight + insets.right,
                    baseBottom
                )
            }
            if (consumeTopInset) WindowInsetsCompat.CONSUMED else windowInsets
        }
        requestInsetsWhenAttached(targetView)
    }

    /**
     * Applies full system bar insets (status bar + cutout top, navigation bar bottom) safely.
     */
    @JvmStatic
    fun applySystemBarPadding(
        targetView: View,
        applyTop: Boolean = true,
        applyBottom: Boolean = true
    ) {
        val baseLeft = targetView.paddingLeft
        val baseTop = targetView.paddingTop
        val baseRight = targetView.paddingRight
        val baseBottom = targetView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(targetView) { view, windowInsets ->
            val mask = WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout()
            val insets = windowInsets.getInsets(mask)
            view.setPadding(
                baseLeft + insets.left,
                baseTop + (if (applyTop) insets.top else 0),
                baseRight + insets.right,
                baseBottom + (if (applyBottom) insets.bottom else 0)
            )
            windowInsets
        }
        requestInsetsWhenAttached(targetView)
    }

    private fun requestInsetsWhenAttached(view: View) {
        if (view.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(view)
        } else {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(v)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }
}
