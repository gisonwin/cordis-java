package com.cordis;

import com.cordis.effect.Effect;
import com.cordis.exception.CordisException;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 反应式注入作用域：当声明的依赖服务全部可用时执行回调，任一依赖可用性或实例身份变化时
 * 先按 LIFO 撤销上一次回调产生的全部 effect 与子作用域，再以新的依赖快照重跑回调。
 *
 * <p>依赖未齐时保持 pending；依赖再次缺失时撤销当前作用域。{@link #dispose()} 后停止重跑并清理。</p>
 */
public final class Injection implements AutoCloseable {

    private final Context owner;
    private final List<String> dependencies;
    private final Consumer<Context> callback;
    private final Context.ServiceListener listener;
    private final Effect lifecycleEffect;
    private final ReentrantLock gate = new ReentrantLock();

    private volatile Context scope;
    private volatile boolean disposed;
    private volatile Throwable lastFailure;
    private volatile long generation;

    private Object[] signature;
    private boolean running;
    private boolean pending;

    Injection(Context owner, List<String> dependencies, Consumer<Context> callback) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.dependencies = List.copyOf(Objects.requireNonNull(dependencies, "dependencies"));
        this.callback = Objects.requireNonNull(callback, "callback");
        this.listener = new Context.ServiceListener() {
            @Override
            public void onAvailable(String serviceName) {
                reconcileIfRelevant(serviceName);
            }

            @Override
            public void onUnavailable(String serviceName) {
                reconcileIfRelevant(serviceName);
            }
        };
        owner.rootContext().onServiceChange(listener);
        this.lifecycleEffect = owner.addEffect("inject:" + dependencies, this::disposeInternal);
        try {
            reconcile(true);
        } catch (Throwable t) {
            disposeInternal();
            throw t;
        }
    }

    /** 当前生效的注入子作用域；依赖未满足或已停止时为 null */
    public Context scope() {
        return scope;
    }

    /** 已成功重跑的次数（首次满足依赖为第 1 次） */
    public long generation() {
        return generation;
    }

    /** 最近一次回调失败的错误；无失败时为 null */
    public Throwable lastFailure() {
        return lastFailure;
    }

    public boolean isDisposed() {
        return disposed;
    }

    public List<String> dependencies() {
        return dependencies;
    }

    private void reconcileIfRelevant(String serviceName) {
        if (dependencies.contains(serviceName)) {
            reconcile(false);
        }
    }

    private boolean dependenciesReady() {
        for (String dependency : dependencies) {
            if (owner.resolveRawUnchecked(dependency) == null) {
                return false;
            }
        }
        return true;
    }

    private Object[] snapshotSignature() {
        Object[] found = new Object[dependencies.size()];
        for (int i = 0; i < found.length; i++) {
            found[i] = owner.resolveRawUnchecked(dependencies.get(i));
        }
        return found;
    }

    private static boolean sameIdentity(Object[] left, Object[] right) {
        if (left == null || right == null || left.length != right.length) {
            return false;
        }
        for (int i = 0; i < left.length; i++) {
            if (left[i] != right[i]) {
                return false;
            }
        }
        return true;
    }

    private void reconcile(boolean propagateErrors) {
        gate.lock();
        try {
            if (disposed) {
                return;
            }
            if (running) {
                pending = true;
                return;
            }
            running = true;
            try {
                do {
                    pending = false;
                    if (disposed) {
                        return;
                    }
                    if (!dependenciesReady()) {
                        disposeCurrentScope();
                        signature = null;
                        continue;
                    }
                    Object[] nextSignature = snapshotSignature();
                    if (scope != null && !scope.isDisposed() && sameIdentity(signature, nextSignature)) {
                        continue;
                    }
                    disposeCurrentScope();
                    if (disposed) {
                        return;
                    }
                    Context nextScope = owner.newInjectionScope(dependencies);
                    scope = nextScope;
                    signature = nextSignature;
                    try {
                        callback.accept(nextScope);
                        lastFailure = null;
                        generation++;
                    } catch (Throwable t) {
                        lastFailure = t;
                        disposeCurrentScope();
                        signature = null;
                        if (propagateErrors) {
                            if (t instanceof RuntimeException re) {
                                throw re;
                            }
                            if (t instanceof Error err) {
                                throw err;
                            }
                            throw new CordisException("Injected callback failed: " + dependencies, t);
                        }
                        owner.reportError(t);
                    }
                } while (pending && !disposed);
            } finally {
                running = false;
            }
        } finally {
            gate.unlock();
        }
    }

    private void disposeCurrentScope() {
        Context current = scope;
        if (current != null) {
            scope = null;
            try {
                current.dispose();
            } catch (Throwable t) {
                owner.reportError(t);
            }
        }
    }

    public void dispose() {
        disposeInternal();
    }

    @Override
    public void close() {
        disposeInternal();
    }

    private void disposeInternal() {
        gate.lock();
        try {
            if (disposed) {
                return;
            }
            disposed = true;
            owner.rootContext().offServiceChange(listener);
            owner.removeEffect(lifecycleEffect);
            disposeCurrentScope();
            signature = null;
        } finally {
            gate.unlock();
        }
    }
}
