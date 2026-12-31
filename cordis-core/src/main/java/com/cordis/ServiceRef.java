package com.cordis;

import com.cordis.effect.Effect;
import com.cordis.exception.ServiceNotFoundException;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 类型化服务访问器：惰性解析目标服务，并在绑定上下文内监听服务可用性/实例变化。
 *
 * <p>每次 {@link #get()} 都基于当前作用域重新解析，因此不会持有过期实例；
 * 服务被替换、撤销或重新提供时，本地版本号递增并通知 {@link #onChange(Consumer)} 监听器。
 * 访问器作为绑定上下文的 effect 注册，上下文 dispose 时自动注销根监听。</p>
 *
 * @param <T> 服务实例类型
 */
public final class ServiceRef<T> implements AutoCloseable {

    private final Context source;
    private final ServiceKey<T> key;
    private final CopyOnWriteArrayList<Consumer<ServiceRef<T>>> listeners = new CopyOnWriteArrayList<>();
    private final Effect lifecycleEffect;
    private final Context.ServiceListener serviceListener;
    private final Object monitor = new Object();

    private volatile Object lastInstance;
    private volatile boolean lastPresent;
    private volatile boolean closed;
    private volatile long version;

    ServiceRef(Context source, ServiceKey<T> key) {
        this.source = Objects.requireNonNull(source, "source");
        this.key = Objects.requireNonNull(key, "key");
        this.serviceListener = new Context.ServiceListener() {
            @Override
            public void onAvailable(String serviceName) {
                refreshIfMatches(serviceName);
            }

            @Override
            public void onUnavailable(String serviceName) {
                refreshIfMatches(serviceName);
            }
        };
        // 先读取初始状态，再安装监听，随后补一次刷新以覆盖安装窗口内的变更
        Object initial = source.resolveRawUnchecked(key.name());
        this.lastInstance = initial;
        this.lastPresent = initial != null;
        source.rootContext().onServiceChange(serviceListener);
        this.lifecycleEffect = source.addEffect("service-ref:" + key.name(), this::closeInternal);
        refreshIfMatches(key.name());
    }

    /** 解析当前服务实例；不可用时抛 {@link ServiceNotFoundException} */
    public T get() {
        Optional<T> value = getOptional();
        return value.orElseThrow(() -> new ServiceNotFoundException(key.name()));
    }

    /** 解析当前服务实例；不可用或类型不匹配时返回空 */
    public Optional<T> getOptional() {
        if (closed) {
            return Optional.empty();
        }
        Object instance = source.resolveRawUnchecked(key.name());
        if (instance == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(key.cast(instance));
        } catch (ClassCastException e) {
            source.reportError(e);
            return Optional.empty();
        }
    }

    public boolean present() {
        return getOptional().isPresent();
    }

    /** 访问器本地变化版本号（每次可用性或实例身份变化递增） */
    public long version() {
        return version;
    }

    public ServiceKey<T> key() {
        return key;
    }

    public boolean isClosed() {
        return closed;
    }

    /** 注册变化监听器：可用性变化或服务实例身份变化时触发，返回当前访问器便于链式调用 */
    public ServiceRef<T> onChange(Consumer<ServiceRef<T>> listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        return this;
    }

    /** 注销变化监听器 */
    public ServiceRef<T> offChange(Consumer<ServiceRef<T>> listener) {
        listeners.remove(listener);
        return this;
    }

    private void refreshIfMatches(String serviceName) {
        if (closed || !key.name().equals(serviceName)) {
            return;
        }
        synchronized (monitor) {
            if (closed) {
                return;
            }
            Object resolved = source.resolveRawUnchecked(key.name());
            if (resolved != null) {
                try {
                    // 仅做类型校验，实际类型不匹配时视为不可用并上报
                    key.cast(resolved);
                } catch (ClassCastException e) {
                    source.reportError(e);
                    resolved = null;
                }
            }
            boolean present = resolved != null;
            if (present == lastPresent && resolved == lastInstance) {
                return;
            }
            lastPresent = present;
            lastInstance = resolved;
            version++;
            for (Consumer<ServiceRef<T>> listener : listeners) {
                try {
                    listener.accept(this);
                } catch (Throwable t) {
                    source.reportError(t);
                }
            }
        }
    }

    @Override
    public void close() {
        closeInternal();
    }

    private void closeInternal() {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            closed = true;
        }
        source.rootContext().offServiceChange(serviceListener);
        source.removeEffect(lifecycleEffect);
        listeners.clear();
    }
}
