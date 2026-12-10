package com.example.javaimpl;

import android.view.View;
import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * Java WindowInsets utility applying system status bar and display cutout padding cleanly
 * via ViewCompat.setOnApplyWindowInsetsListener so headers never overlap the Android status bar.
 */
public final class WindowInsetsUtil {

    private WindowInsetsUtil() {
    }

    public static void applyStatusBarTopPadding(@NonNull View targetView) {
        applyStatusBarTopPadding(targetView, 0, false);
    }

    public static void applyStatusBarTopPadding(
            @NonNull View targetView,
            int extraTopPx,
            boolean consumeTopInset
    ) {
        final int baseLeft = targetView.getPaddingLeft();
        final int baseTop = targetView.getPaddingTop();
        final int baseRight = targetView.getPaddingRight();
        final int baseBottom = targetView.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(targetView, (view, windowInsets) -> {
            int mask = WindowInsetsCompat.Type.statusBars()
                    | WindowInsetsCompat.Type.displayCutout();
            Insets insets = windowInsets.getInsets(mask);
            view.setPadding(
                    baseLeft + insets.left,
                    baseTop + insets.top + extraTopPx,
                    baseRight + insets.right,
                    baseBottom
            );
            return consumeTopInset ? WindowInsetsCompat.CONSUMED : windowInsets;
        });
        requestApplyInsetsWhenAttached(targetView);
    }

    public static void applySystemBarPadding(
            @NonNull View targetView,
            boolean applyTop,
            boolean applyBottom
    ) {
        final int baseLeft = targetView.getPaddingLeft();
        final int baseTop = targetView.getPaddingTop();
        final int baseRight = targetView.getPaddingRight();
        final int baseBottom = targetView.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(targetView, (view, windowInsets) -> {
            int mask = WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout();
            Insets insets = windowInsets.getInsets(mask);
            view.setPadding(
                    baseLeft + insets.left,
                    baseTop + (applyTop ? insets.top : 0),
                    baseRight + insets.right,
                    baseBottom + (applyBottom ? insets.bottom : 0)
            );
            return windowInsets;
        });
        requestApplyInsetsWhenAttached(targetView);
    }

    private static void requestApplyInsetsWhenAttached(@NonNull View view) {
        if (view.isAttachedToWindow()) {
            ViewCompat.requestApplyInsets(view);
        } else {
            view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                    v.removeOnAttachStateChangeListener(this);
                    ViewCompat.requestApplyInsets(v);
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                }
            });
        }
    }
}
