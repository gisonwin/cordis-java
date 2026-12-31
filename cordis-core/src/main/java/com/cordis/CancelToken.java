package com.cordis;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;

/**
 * 取消令牌：随 Context 代际存在，dispose 或插件作用域重置时触发取消。
 * 任务与异步分发可通过 {@link #isCancelled()} / {@link #onCancel(Runnable)} 感知取消。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class CancelToken {

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Void> future = new CompletableFuture<>();

    public boolean isCancelled() {
        return cancelled.get();
    }

    /** 取消完成信号，供 CompletableFuture 组合 */
    public CompletableFuture<Void> cancelled() {
        return future;
    }

    /**
     * 注册取消回调；若已取消则立即执行。返回注销句柄（取消后无需再调用）。
     */
    public Runnable onCancel(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        if (cancelled.get()) {
            runSafely(callback);
            return () -> {
            };
        }
        listeners.add(callback);
        if (cancelled.get() && listeners.remove(callback)) {
            runSafely(callback);
        }
        return () -> listeners.remove(callback);
    }

    /** 触发取消（幂等）；回调异常被忽略，不阻断其余回调 */
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) {
            return;
        }
        for (Runnable listener : listeners) {
            listeners.remove(listener);
            runSafely(listener);
        }
        future.complete(null);
    }

    private static void runSafely(Runnable callback) {
        try {
            callback.run();
        } catch (Throwable ignored) {
            // 取消回调异常不影响取消流程
        }
    }
}
