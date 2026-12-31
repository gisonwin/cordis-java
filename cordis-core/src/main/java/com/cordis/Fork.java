package com.cordis;

import com.cordis.effect.Effect;
import com.cordis.exception.CordisException;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fork：独立的插件生命周期句柄。
 *
 * <p>与按插件名管理的直接加载不同，Fork 以对象身份（唯一 owner）持有自己的子作用域与 effect，
 * 因此同一插件可以多次 fork 为多个互不干扰的实例，每个实例可独立 {@link #update(Plugin)} 或
 * {@link #dispose()}。父作用域 dispose 时所有 Fork 随之级联回收。</p>
 */
public final class Fork implements AutoCloseable {

    private static final java.util.concurrent.atomic.AtomicLong SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    private final Context parent;
    private final String owner;
    private final Context context;
    private final Effect registration;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile Plugin plugin;
    private volatile boolean disposed;
    private volatile boolean active;

    private Fork(Context parent, Plugin plugin) {
        this.parent = parent;
        this.owner = "fork#" + SEQ.incrementAndGet();
        this.plugin = plugin;
        this.context = parent.newForkScope(plugin);
        this.registration = parent.addOwnedEffect(owner, "fork:" + plugin.name(), context::dispose);
    }

    static Fork create(Context parent, Plugin plugin) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(plugin.name(), "plugin.name");
        return new Fork(parent, plugin);
    }

    /** 同步应用插件；失败时回收子作用域并抛出 */
    Fork applySync() {
        try {
            plugin.apply(context);
            context.fireReady();
            active = true;
            return this;
        } catch (Throwable t) {
            cleanupFailedStart();
            throw wrapFailure(t, plugin.name());
        }
    }

    /** 异步应用插件：调用 applyAsync 并等待完成，失败时回收子作用域 */
    CompletableFuture<Fork> applyAsync() {
        CompletionStage<Void> stage;
        try {
            stage = Objects.requireNonNull(plugin.applyAsync(context), "applyAsync stage");
        } catch (Throwable t) {
            cleanupFailedStart();
            return failedFuture(wrapFailure(t, plugin.name()));
        }
        return stage.thenApply(v -> {
            try {
                context.fireReady();
                active = true;
                return this;
            } catch (Throwable t) {
                cleanupFailedStart();
                throw wrapFailure(t, plugin.name());
            }
        }).whenComplete((fork, error) -> {
            if (error != null) {
                cleanupFailedStart();
            }
        }).toCompletableFuture();
    }

    private void cleanupFailedStart() {
        active = false;
        try {
            parent.effects().remove(registration);
        } catch (Throwable ignored) {
            // 栈已随父作用域回收
        }
        try {
            registration.dispose();
        } catch (Throwable ignored) {
            // 回收失败不覆盖原始应用失败
        }
    }

    private static <T> CompletableFuture<T> failedFuture(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    /** 所属父作用域 */
    public Context parent() {
        return parent;
    }

    /** 当前插件实例 */
    public Plugin plugin() {
        return plugin;
    }

    /** Fork 的独立子作用域（update 时保持同一 Context 身份） */
    public Context context() {
        return context;
    }

    public boolean isDisposed() {
        return disposed;
    }

    /** 是否成功应用且未被撤销 */
    public boolean isActive() {
        return active && !disposed;
    }

    /**
     * 原地更新插件实现：撤销旧实现的 effect 并在同一子作用域重新 apply；失败时尝试恢复旧实现。
     */
    public Fork update(Plugin replacement) {
        Objects.requireNonNull(replacement, "replacement");
        Objects.requireNonNull(replacement.name(), "replacement.name");
        lock.lock();
        try {
            if (disposed) {
                throw new CordisException("Fork is disposed");
            }
            Plugin previous = plugin;
            try {
                applyReplacement(replacement);
                return this;
            } catch (Throwable t) {
                try {
                    applyReplacement(previous);
                } catch (Throwable restoreFailure) {
                    t.addSuppressed(restoreFailure);
                    active = false;
                }
                throw wrapFailure(t, previous.name());
            }
        } finally {
            lock.unlock();
        }
    }

    /** 异步执行 {@link #update(Plugin)} */
    public CompletableFuture<Fork> updateAsync(Plugin replacement) {
        return CompletableFuture.supplyAsync(() -> update(replacement));
    }

    private void applyReplacement(Plugin target) {
        context.resetPluginScope();
        context.setDeclaredInject(target.inject());
        context.setBoundPlugin(target);
        try {
            target.apply(context);
            context.fireReady();
            plugin = target;
            active = true;
        } catch (Throwable t) {
            active = false;
            try {
                context.resetPluginScope();
            } catch (Throwable cleanup) {
                t.addSuppressed(cleanup);
            }
            throw t;
        }
    }

    /** 释放本 Fork 的子作用域与全部 effect；幂等 */
    public void dispose() {
        lock.lock();
        try {
            if (disposed) {
                return;
            }
            disposed = true;
            active = false;
            try {
                parent.effects().remove(registration);
            } catch (Throwable ignored) {
                // 父作用域已回收
            }
            registration.dispose();
        } finally {
            lock.unlock();
        }
    }

    /** 异步释放，便于与其他 CompletionStage 组合 */
    public CompletableFuture<Void> disposeAsync() {
        return CompletableFuture.runAsync(this::dispose);
    }

    @Override
    public void close() {
        dispose();
    }

    private static RuntimeException wrapFailure(Throwable t, String pluginName) {
        if (t instanceof RuntimeException re) {
            return new CordisException("Failed to apply plugin: " + pluginName, re);
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new CordisException("Failed to apply plugin: " + pluginName, t);
    }
}
