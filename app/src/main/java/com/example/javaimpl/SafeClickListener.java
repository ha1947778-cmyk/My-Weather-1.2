package com.example.javaimpl;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production Java SafeClickListener guarding against ANRs, main-thread blocking, and double-taps:
 * - Enforces 450ms debounce between taps
 * - Immediately toggles a non-blocking loading state
 * - Offloads background tasks onto a dedicated ExecutorService
 * - Checks Activity (!isFinishing() / !isDestroyed()) & LifecycleOwner before updating UI
 */
public final class SafeClickListener implements View.OnClickListener {

    public static final long DEFAULT_DEBOUNCE_MS = 450L;

    public interface OnSafeClickCallback {
        void onSafeClick(@NonNull View view);
    }

    public interface LoadingListener {
        void onLoadingChanged(boolean isLoading);
    }

    public interface UiResultCallback<T> {
        void onResult(@Nullable T result);
        void onError(@NonNull Throwable error);
    }

    private static final ExecutorService BACKGROUND_EXECUTOR = Executors.newCachedThreadPool();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private final long debounceMs;
    private final OnSafeClickCallback clickCallback;
    @Nullable
    private final WeakReference<LifecycleOwner> lifecycleOwnerRef;
    @Nullable
    private final LoadingListener loadingListener;
    private long lastClickElapsedMs = 0L;

    public SafeClickListener(@NonNull OnSafeClickCallback clickCallback) {
        this(DEFAULT_DEBOUNCE_MS, null, null, clickCallback);
    }

    public SafeClickListener(
            long debounceMs,
            @Nullable LifecycleOwner lifecycleOwner,
            @Nullable LoadingListener loadingListener,
            @NonNull OnSafeClickCallback clickCallback
    ) {
        this.debounceMs = Math.max(0L, debounceMs);
        this.lifecycleOwnerRef = lifecycleOwner != null ? new WeakReference<>(lifecycleOwner) : null;
        this.loadingListener = loadingListener;
        this.clickCallback = clickCallback;
    }

    @Override
    public void onClick(@Nullable View v) {
        if (v == null) return;
        final long now = SystemClock.elapsedRealtime();
        if (now - lastClickElapsedMs < debounceMs) {
            return;
        }
        LifecycleOwner owner = lifecycleOwnerRef != null ? lifecycleOwnerRef.get() : null;
        if (!isUiAlive(v.getContext(), owner)) {
            return;
        }
        lastClickElapsedMs = now;
        try {
            clickCallback.onSafeClick(v);
        } catch (Throwable t) {
            if (loadingListener != null && isUiAlive(v.getContext(), owner)) {
                loadingListener.onLoadingChanged(false);
            }
        }
    }

    /**
     * Attaches an asynchronous click listener backed by ExecutorService + CompletableFuture.
     */
    public static <T> void attachAsync(
            @NonNull View targetView,
            @Nullable LifecycleOwner lifecycleOwner,
            @Nullable LoadingListener loadingListener,
            @NonNull Callable<T> backgroundTask,
            @NonNull UiResultCallback<T> uiCallback
    ) {
        final AtomicBoolean inFlight = new AtomicBoolean(false);
        final WeakReference<View> viewRef = new WeakReference<>(targetView);
        final WeakReference<LifecycleOwner> ownerRef =
                lifecycleOwner != null ? new WeakReference<>(lifecycleOwner) : null;

        targetView.setOnClickListener(new SafeClickListener(
                DEFAULT_DEBOUNCE_MS,
                lifecycleOwner,
                loadingListener,
                view -> {
                    if (!inFlight.compareAndSet(false, true)) {
                        return;
                    }
                    if (loadingListener != null) {
                        loadingListener.onLoadingChanged(true);
                    }
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            return backgroundTask.call();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, BACKGROUND_EXECUTOR).whenComplete((result, throwable) ->
                            MAIN_HANDLER.post(() -> {
                                inFlight.set(false);
                                View v = viewRef.get();
                                LifecycleOwner owner = ownerRef != null ? ownerRef.get() : null;
                                if (v == null || !isUiAlive(v.getContext(), owner)) {
                                    return;
                                }
                                try {
                                    if (loadingListener != null) {
                                        loadingListener.onLoadingChanged(false);
                                    }
                                    if (throwable != null) {
                                        Throwable cause = throwable.getCause() != null
                                                ? throwable.getCause()
                                                : throwable;
                                        uiCallback.onError(cause);
                                    } else {
                                        uiCallback.onResult(result);
                                    }
                                } catch (Throwable uiErr) {
                                    uiCallback.onError(uiErr);
                                }
                            })
                    );
                }
        ));
    }

    public static boolean isUiAlive(@Nullable Context context, @Nullable LifecycleOwner owner) {
        if (context == null) return false;
        if (owner != null && owner.getLifecycle().getCurrentState() == Lifecycle.State.DESTROYED) {
            return false;
        }
        Activity activity = findActivity(context);
        return activity == null || (!activity.isFinishing() && !activity.isDestroyed());
    }

    @Nullable
    private static Activity findActivity(@Nullable Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }
}
