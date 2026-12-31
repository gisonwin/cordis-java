package com.cordis.effect;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可逆副作用：注册时给出 undo（同步或异步），撤销时幂等执行一次。
 * owner 用于按来源独立撤销；CAS 保证并发 dispose 下 undo 只执行一次。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class Effect {

    private final String owner;
    private final String description;
    private final AutoCloseable undo;
    private final AsyncEffect asyncUndo;
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    public Effect(String owner, String description, AutoCloseable undo) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.description = description;
        this.undo = Objects.requireNonNull(undo, "undo");
        this.asyncUndo = null;
    }

    private Effect(String owner, String description, AsyncEffect asyncUndo) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.description = description;
        this.undo = null;
        this.asyncUndo = Objects.requireNonNull(asyncUndo, "asyncUndo");
    }

    /** 创建异步撤销 effect；dispose 时等待 closeAsync 完成 */
    public static Effect async(String owner, String description, AsyncEffect undo) {
        return new Effect(owner, description, undo);
    }

    public String owner() {
        return owner;
    }

    public String description() {
        return description;
    }

    public boolean disposed() {
        return disposed.get();
    }

    /** 执行一次撤销（并发幂等）；异步 undo 会阻塞等待完成 */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (asyncUndo != null) {
                CompletableFuture<Void> future = asyncUndo.closeAsync();
                if (future != null) {
                    future.join();
                }
            } else {
                undo.close();
            }
        } catch (Throwable e) {
            Throwable cause = (e instanceof CompletionException && e.getCause() != null)
                    ? e.getCause() : e;
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to dispose effect [" + description + "]", cause);
        }
    }

    /** 执行一次撤销并返回完成信号（并发幂等） */
    public CompletableFuture<Void> disposeAsync() {
        if (!disposed.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            if (asyncUndo != null) {
                CompletableFuture<Void> future = asyncUndo.closeAsync();
                return future == null ? CompletableFuture.completedFuture(null) : future;
            }
            undo.close();
            return CompletableFuture.completedFuture(null);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
