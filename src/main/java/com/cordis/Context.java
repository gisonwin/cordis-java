package com.cordis;

import com.cordis.effect.Effect;
import com.cordis.effect.EffectStack;
import com.cordis.dispatch.DispatchConfig;
import com.cordis.dispatch.DispatchExecutor;
import com.cordis.exception.CordisException;
import com.cordis.exception.ServiceNotFoundException;
import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Context：作用域树 + 服务注册/解析 + 事件传播 + 副作用归属。
 *
 * <p>空间维度的核心：父 Context 提供的服务子可见；子提供的私有服务父与兄弟不可见。</p>
 * <p>响应式 Coeffect：服务注册/移除会向上冒泡通知，驱动依赖它的插件自动激活或撤销。</p>
 * <p>并发策略：ReentrantLock 保护 children/lifecycle 与注册代次；服务表用 ConcurrentHashMap，
 * 解析路径无锁读取（高并发下不被单一锁串行化）；锁外执行 effect undo 与通知。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class Context implements AutoCloseable {

    private final Context parent;
    private final List<Context> children = new ArrayList<>();

    private final Map<String, Object> services = new ConcurrentHashMap<>();
    /** 服务名 → 注册 effect */
    private final Map<String, Effect> serviceEffects = new LinkedHashMap<>();
    private final EffectStack effects = new EffectStack();
    private final EventBus eventBus = new EventBus();
    private final String name;
    private final ReentrantLock lock = new ReentrantLock();


    private final CopyOnWriteArrayList<ServiceListener> serviceListeners = new CopyOnWriteArrayList<>();


    private final CopyOnWriteArrayList<Runnable> readyHooks = new CopyOnWriteArrayList<>();

    /** isolate 标记（构造时确定） */
    private volatile boolean isolated;

    /** group 标签（构造时确定） */
    private volatile String groupTag;

    /** parallel 分发线程池，随 Context 回收 */
    private volatile DispatchExecutor dispatcher;

    /** 插件依赖注入的服务定位回退；后安装者优先，关闭时只移除自己 */
    private final CopyOnWriteArrayList<ServiceLocator> serviceLocators = new CopyOnWriteArrayList<>();


    private static final long DEFAULT_DISPATCH_TIMEOUT_MS = 30_000;

    private volatile boolean disposed;


    /**
     * 服务可用性监听器。
     *
     * <p>并发 provide/withdraw 时通知在锁外发出，可用/不可用事件可能交错到达；
     * 监听器如需强一致状态，应以 {@link Context#resolveOptional(String)} 实时复核。</p>
     */
    public interface ServiceListener {
        void onAvailable(String serviceName);

        default void onUnavailable(String serviceName) {
        }
    }

    /** 服务解析不到时的回退定位器 */
    @FunctionalInterface
    interface ServiceLocator {

        Object locate(String serviceName);
    }


    public Context() {
        this(null, "root");
    }

    private Context(Context parent, String name) {
        this(parent, name, false, null);
    }

    private Context(Context parent, String name, boolean isolated, String groupTag) {
        this.parent = parent;
        this.name = name;
        this.isolated = isolated;
        this.groupTag = groupTag;
    }

    public String name() {
        return name;
    }

    public Context parent() {
        return parent;
    }

    public boolean isRoot() {
        return parent == null;
    }

    public boolean isDisposed() {
        return disposed;
    }


    public Context derive(String childName) {
        return deriveWith(childName, false, null);
    }

    /** 创建不继承父服务的隔离子 Context */
    public Context isolate(String childName) {
        return deriveWith(childName, true, null);
    }

    /** 按分组标签派生子 Context */
    public Context group(String childName, String groupTag) {
        return deriveWith(childName, false, groupTag);
    }

    /** 在父锁内构造并发布子 Context，避免暴露未初始化的隔离/分组状态。 */
    private Context deriveWith(String childName, boolean isolated, String groupTag) {
        lock.lock();
        try {
            checkAlive();
            Context child = new Context(this, childName, isolated, groupTag);
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /** 返回与分组标签匹配的子 Context 列表 */
    public List<Context> intersect(String groupTag) {
        lock.lock();
        try {
            List<Context> result = new ArrayList<>();
            for (Context child : children) {
                // null 只匹配无标签作用域
                if (Objects.equals(groupTag, child.groupTag)) {
                    result.add(child);
                }
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    public String groupTag() {
        return groupTag;
    }


    public Context onServiceChange(ServiceListener listener) {
        lock.lock();
        try {
            checkAlive();
            serviceListeners.add(listener);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注销服务可用性监听器 */
    public Context offServiceChange(ServiceListener listener) {
        serviceListeners.remove(listener);
        return this;
    }

    /** 提供服务并通知可用 */
    public <T> Context provide(String serviceName, T instance) {
        checkAlive();
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(instance, "instance");
        Effect registration;
        Effect previous;
        // 代次校验：undo 只撤销当前生效的注册
        Effect[] self = new Effect[1];
        lock.lock();
        try {
            checkAlive();
            // 同名服务重复提供时先移除旧注册
            previous = serviceEffects.remove(serviceName);
            services.put(serviceName, instance);
            // 服务注册作为 effect 随 Context 回收
            // 使用代次而非实例身份校验，同实例重复 provide 安全
            registration = effects.push(name, "provide:" + serviceName,
                    () -> unprovideIfCurrent(serviceName, self[0]));
            self[0] = registration;
            serviceEffects.put(serviceName, registration);
        } finally {
            lock.unlock();
        }
        if (previous != null) {
            effects.remove(previous);
            previous.dispose();
        }
        notifyAvailable(serviceName);
        return this;
    }

    /** 按服务名撤销并通知不可用 */
    public Context withdraw(String serviceName) {
        Effect registration;
        lock.lock();
        try {
            registration = serviceEffects.get(serviceName);
        } finally {
            lock.unlock();
        }
        if (registration != null) {
            effects.remove(registration);
            registration.dispose();
        }
        return this;
    }

    /** 删除仍生效的注册并通知不可用 */
    private void unprovideIfCurrent(String serviceName, Effect registration) {
        if (registration == null) {
            return;
        }
        lock.lock();
        try {
            // 校验与移除在同一临界区完成
            if (serviceEffects.get(serviceName) != registration) {
                return;
            }
            services.remove(serviceName);
            serviceEffects.remove(serviceName);
        } finally {
            lock.unlock();
        }
        notifyUnavailable(serviceName);
    }

    private void notifyAvailable(String serviceName) {
        Throwable failure = null;
        for (ServiceListener listener : serviceListeners) {
            try {
                listener.onAvailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        if (parent != null) {
            try {
                parent.notifyAvailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }

    private void notifyUnavailable(String serviceName) {
        Throwable failure = null;
        for (ServiceListener listener : serviceListeners) {
            try {
                listener.onUnavailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        if (parent != null) {
            try {
                parent.notifyUnavailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }

    /** 沿 parent 链解析服务 */
    @SuppressWarnings("unchecked")
    public <T> T resolve(String serviceName) {
        Object instance = resolveRaw(serviceName);
        if (instance == null) {
            throw new ServiceNotFoundException(serviceName);
        }
        return (T) instance;
    }

    public Optional<Object> resolveOptional(String serviceName) {
        return Optional.ofNullable(resolveRaw(serviceName));
    }

    @SuppressWarnings("resource")
    private Object resolveRaw(String serviceName) {
        for (Context c = this; c != null; c = c.parent) {
            // 解析热路径无锁读取
            Object local = c.services.get(serviceName);
            if (local != null) {
                return local;
            }
            // 后安装者优先；多个 Resolver 共存时互不覆盖
            for (ServiceLocator locator : c.serviceLocators) {
                Object located;
                try {
                    located = locator.locate(serviceName);
                } catch (RuntimeException ignored) {
                    // 单个定位器异常不阻断后续定位器与父链解析
                    continue;
                }
                if (located != null) {
                    return located;
                }
            }
            // isolate 边界：本作用域自身可见，停止向父作用域查找
            if (c.isolated) {
                break;
            }
        }
        return null;
    }

    /** 安装服务定位器（后安装者优先） */
    Context useServiceLocator(ServiceLocator locator) {
        serviceLocators.add(0, locator);
        return this;
    }

    /** 移除指定定位器（仅移除自己） */
    Context clearServiceLocator(ServiceLocator locator) {
        serviceLocators.remove(locator);
        return this;
    }

    /** 读取本作用域自身的服务（不回退父链/定位器），供定位器检索插件上下文；无锁读 */
    Object localService(String serviceName) {
        return services.get(serviceName);
    }

    /** 插件 effect 的 owner 命名空间 */
    private static String pluginOwner(String pluginName) {
        return "plugin:" + pluginName;
    }

    /** 撤销插件的注册 effect（其 undo 释放子 Context） */
    void disposePluginEffect(String pluginName) {
        effects.disposeOwner(pluginOwner(pluginName));
    }

    /** 注册可逆副作用，存活检查与入栈原子完成 */
    public Context effect(String description, AutoCloseable undo) {
        lock.lock();
        try {
            checkAlive();
            effects.push(name, description, undo);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注册事件监听（自动作为 effect） */
    public Context on(String event, Consumer<Object> handler) {
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.on(event, handler);
            effects.push(name, "on:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 沿 parent 链冒泡发射事件 */
    @SuppressWarnings("resource")
    public Context emit(String event, Object payload) {
        checkAlive();
        Throwable failure = null;
        for (Context c = this; c != null; c = c.parent) {
            try {
                c.eventBus.emitLocal(event, payload);
            } catch (Throwable t) {
                // 单个监听器失败不阻断其余监听器
                failure = Failures.merge(failure, t);
            }
            if (c.isolated) {
                break;
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 注册带返回值的 handler */
    public Context onReduce(String event, java.util.function.Function<Object, Object> handler) {
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.onReduce(event, handler);
            effects.push(name, "onReduce:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 收集从当前作用域到根的 reducer */
    @SuppressWarnings("resource")
    private List<java.util.function.Function<Object, Object>> reducers(String event) {
        List<java.util.function.Function<Object, Object>> all = new ArrayList<>();
        for (Context c = this; c != null; c = c.parent) {
            all.addAll(c.eventBus.reducers(event));
            if (c.isolated) {
                break;
            }
        }
        return all;
    }

    /** serial：顺序调用所有 handler，返回结果列表 */
    public List<Object> dispatchSerial(String event, Object payload) {
        checkAlive();
        return EventDispatch.serial(reducers(event), payload);
    }

    /** parallel：并行调用所有 handler，返回结果列表（默认 30s 超时） */
    public List<Object> dispatchParallel(String event, Object payload) {
        return dispatchParallel(event, payload, DEFAULT_DISPATCH_TIMEOUT_MS);
    }

    /** parallel：并行调用，可指定超时（毫秒） */
    public List<Object> dispatchParallel(String event, Object payload, long timeoutMs) {
        checkAlive();
        List<java.util.function.Function<Object, Object>> handlers = reducers(event);
        if (handlers.isEmpty()) {
            // 无 handler 时不创建线程池
            return List.of();
        }
        return EventDispatch.parallel(handlers, payload, dispatcherOrCreate(), timeoutMs);
    }

    /** 懒加载线程池，随 Context dispose 关闭 */
    private DispatchExecutor dispatcherOrCreate() {
        DispatchExecutor d = dispatcher;
        if (d == null) {
            lock.lock();
            try {
                // 存活检查与入栈在同一把锁内，避免线程池注册与 dispose 交错
                checkAlive();
                if (dispatcher == null) {
                    dispatcher = new DispatchExecutor(DispatchConfig.defaults());
                    effects.push(name, "dispatch-executor", dispatcher::close);
                }
                d = dispatcher;
            } finally {
                lock.unlock();
            }
        }
        // dispose 后不再分发
        if (disposed) {
            throw new CordisException("Context is disposed: " + name);
        }
        return d;
    }

    /** 供测试/监控读取当前执行器（未触发 parallel 时为 null） */
    public DispatchExecutor dispatcher() {
        return dispatcher;
    }

    /** waterfall：流水线，上一结果作为下一输入 */
    public Object dispatchWaterfall(String event, Object initial) {
        checkAlive();
        return EventDispatch.waterfall(reducers(event), initial);
    }

    /** bail：第一个返回非 null 的 handler 短路 */
    public Object dispatchBail(String event, Object payload) {
        checkAlive();
        return EventDispatch.bail(reducers(event), payload);
    }

    /** 一次性事件监听：首次触发后自动退订（并发 emit 下也只触发一次），并释放注册 effect */
    public Context once(String event, Consumer<Object> handler) {
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable[] unsub = new Runnable[1];
        Effect[] self = new Effect[1];
        lock.lock();
        try {
            checkAlive();
            unsub[0] = eventBus.on(event, payload -> {
                if (!fired.compareAndSet(false, true)) {
                    return;
                }
                try {
                    handler.accept(payload);
                } finally {
                    if (unsub[0] != null) {
                        unsub[0].run();
                    }
                    // 触发后立即释放注册 effect
                    if (self[0] != null) {
                        effects.remove(self[0]);
                    }
                }
            });
            self[0] = effects.push(name, "once:" + event, unsub[0]::run);
            if (fired.get()) {
                // 并发触发可能早于退订句柄入栈，此时补做退订与释放
                unsub[0].run();
                effects.remove(self[0]);
            }
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注册类型化监听；声明父类型的监听器可接收子类型消息 */
    public <M> Context onTyped(String event, Class<M> messageType, java.util.function.Consumer<M> handler) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(messageType, "messageType");
        Objects.requireNonNull(handler, "handler");
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.onTyped(event, messageType,
                    payload -> handler.accept(messageType.cast(payload)));
            effects.push(name, "onTyped:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 发射类型化事件 */
    @SuppressWarnings("resource")
    public <M> Context emitTyped(String event, M message) {
        checkAlive();
        Objects.requireNonNull(message, "message");
        Throwable failure = null;
        for (Context c = this; c != null; c = c.parent) {
            try {
                c.eventBus.emitTypedLocal(event, message);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
            if (c.isolated) {
                break;
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** ready 阶段钩子：依赖全部就绪后执行（由 PluginResolver 触发） */
    public Context onReady(Runnable hook) {
        lock.lock();
        try {
            checkAlive();
            readyHooks.add(hook);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 触发一次 ready 钩子；单个 hook 失败不阻断其余 */
    public Context fireReady() {
        List<Runnable> batch;
        lock.lock();
        try {
            checkAlive();
            batch = new ArrayList<>(readyHooks);
            readyHooks.clear();
        } finally {
            lock.unlock();
        }
        Throwable failure = null;
        for (Runnable hook : batch) {
            try {
                // dispose 与 hook 并发时逐个复核存活状态
                checkAlive();
                hook.run();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 加载插件：派生 Context → apply → ready，并通过 effect 关联子 Context 生命周期。 */
    public Context plugin(Plugin plugin) {
        return plugin(plugin, true);
    }

    /** 加载插件；fireReady 决定 apply 后是否立即触发 ready。 */
    Context plugin(Plugin plugin, boolean fireReady) {
        checkAlive();
        Objects.requireNonNull(plugin, "plugin");
        String pluginName = Objects.requireNonNull(plugin.name(), "plugin.name");
        Context child;
        Effect registration;
        lock.lock();
        try {
            checkAlive();
            child = new Context(this, pluginName);
            children.add(child);
            // 占位 effect 用于取消正在 apply/ready 的加载
            registration = effects.push(pluginOwner(pluginName), "plugin:" + pluginName, child::dispose);
        } finally {
            lock.unlock();
        }
        try {
            plugin.apply(child);
            if (fireReady) {
                child.fireReady();
            }
        } catch (Throwable t) {
            effects.remove(registration);
            try {
                child.dispose();
            } catch (Throwable disposeFailure) {
                t.addSuppressed(disposeFailure);
            }
            if (t instanceof RuntimeException re) {
                throw new CordisException("Failed to apply plugin: " + pluginName, re);
            }
            // 子 Context 已回收，原始 Error 直接穿透
            if (t instanceof Error err) {
                throw err;
            }
            throw new CordisException("Failed to apply plugin: " + pluginName, t);
        }
        return child;
    }

    /** 按 owner 卸载插件并释放子 Context */
    public void unload(String pluginName) {
        checkAlive();
        effects.disposeOwner(pluginOwner(pluginName));
    }

    public EffectStack effects() {
        return effects;
    }

    public List<Context> children() {
        lock.lock();
        try {
            return List.copyOf(children);
        } finally {
            lock.unlock();
        }
    }

    /** 级联回收子树并撤销自身 effect */
    public void dispose() {
        List<Context> snapshot;
        lock.lock();
        try {
            if (disposed) {
                return;
            }
            disposed = true;
            snapshot = new ArrayList<>(children);
            children.clear();
        } finally {
            lock.unlock();
        }
        // 先释放自身锁再持父锁，避免死锁
        if (parent != null) {
            parent.detachChild(this);
        }
        // 子树与自身 effect 独立回收，失败聚合抛出
        Throwable failure = null;
        for (Context child : snapshot) {
            try {
                child.dispose();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        try {
            effects.disposeAll();
        } catch (Throwable t) {
            failure = Failures.merge(failure, t);
        }
        Failures.rethrow(failure);
    }

    /** 从 children 中移除已回收的子 Context */
    private void detachChild(Context child) {
        lock.lock();
        try {
            children.remove(child);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        dispose();
    }

    private void checkAlive() {
        if (disposed) {
            throw new CordisException("Context is disposed: " + name);
        }
    }
}
