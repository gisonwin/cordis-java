package com.cordis;

import com.cordis.exception.CordisException;
import com.cordis.effect.Effect;
import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 对象级事件发射器（服务/Fiber/组件自身事件）：与 Context 全局事件总线分离，支持
 * prepend/global/filter、once、类型化事件、异步 emitAsync/bailAsync 与 cascade next 链。
 *
 * <p>监听器绑定到订阅者 Context 的 effect 上，上下文卸载/重置时自动注销；
 * emitter 自身关闭或所属 Context 回收时移除其全部监听。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class EventEmitter implements AutoCloseable {

    private final Context owner;
    private final EventBus bus = new EventBus();
    private final Map<String, CopyOnWriteArrayList<CascadeRegistration>> cascadeHooks =
            new ConcurrentHashMap<>();
    private final Set<Runnable> subscriptions = ConcurrentHashMap.newKeySet();
    private final Effect ownerEffect;
    private volatile boolean closed;

    private static final class CascadeRegistration {
        final CascadeHook hook;
        final EventOptions options;
        volatile boolean removed;

        CascadeRegistration(CascadeHook hook, EventOptions options) {
            this.hook = hook;
            this.options = options;
        }
    }

    public EventEmitter(Context owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.ownerEffect = owner.addEffect("event-emitter", this::close);
    }

    private void checkOpen() {
        if (closed) {
            throw new CordisException("EventEmitter is closed");
        }
    }

    private static EventOptions effective(EventOptions options) {
        return options == null ? EventOptions.DEFAULT : options;
    }

    /** 绑定监听器到订阅者 Context effect，返回可用于提前退订的句柄 */
    private Runnable register(Context subscriber, String description, Runnable rawUnregister) {
        AtomicBoolean active = new AtomicBoolean(true);
        Runnable[] handle = new Runnable[1];
        Effect[] effectRef = new Effect[1];
        Runnable wrapped = () -> {
            if (active.compareAndSet(true, false)) {
                rawUnregister.run();
                if (effectRef[0] != null) {
                    subscriber.removeEffect(effectRef[0]);
                }
                if (handle[0] != null) {
                    subscriptions.remove(handle[0]);
                }
            }
        };
        handle[0] = wrapped;
        try {
            effectRef[0] = subscriber.addEffect(description, wrapped::run);
        } catch (Throwable t) {
            rawUnregister.run();
            throw t;
        }
        subscriptions.add(wrapped);
        return wrapped;
    }

    public EventEmitter on(String event, Consumer<Object> listener) {
        return on(owner, event, listener, EventOptions.DEFAULT);
    }

    public EventEmitter on(String event, Consumer<Object> listener, EventOptions options) {
        return on(owner, event, listener, options);
    }

    public EventEmitter on(Context subscriber, String event, Consumer<Object> listener) {
        return on(subscriber, event, listener, EventOptions.DEFAULT);
    }

    public EventEmitter on(Context subscriber, String event, Consumer<Object> listener,
                           EventOptions options) {
        checkOpen();
        Objects.requireNonNull(subscriber, "subscriber");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(listener, "listener");
        Runnable raw = bus.on(event, listener, effective(options));
        register(subscriber, "emitter.on:" + event, raw);
        return this;
    }

    public <M> EventEmitter onTyped(String event, Class<M> messageType,
                                    Consumer<M> listener) {
        return onTyped(owner, event, messageType, listener, EventOptions.DEFAULT);
    }

    public <M> EventEmitter onTyped(String event, Class<M> messageType,
                                    Consumer<M> listener, EventOptions options) {
        return onTyped(owner, event, messageType, listener, options);
    }

    public <M> EventEmitter onTyped(Context subscriber, String event, Class<M> messageType,
                                   Consumer<M> listener, EventOptions options) {
        checkOpen();
        Objects.requireNonNull(subscriber, "subscriber");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(messageType, "messageType");
        Objects.requireNonNull(listener, "listener");
        Consumer<Object> wrapped = payload -> listener.accept(messageType.cast(payload));
        Runnable raw = bus.onTyped(event, messageType, wrapped, effective(options));
        register(subscriber, "emitter.onTyped:" + event, raw);
        return this;
    }

    public EventEmitter once(String event, Consumer<Object> listener) {
        return once(owner, event, listener, EventOptions.DEFAULT);
    }

    public EventEmitter once(String event, Consumer<Object> listener, EventOptions options) {
        return once(owner, event, listener, options);
    }

    public EventEmitter once(Context subscriber, String event, Consumer<Object> listener,
                             EventOptions options) {
        checkOpen();
        Objects.requireNonNull(subscriber, "subscriber");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(listener, "listener");
        AtomicBoolean fired = new AtomicBoolean(false);
        Runnable[] handle = new Runnable[1];
        Consumer<Object> wrapper = payload -> {
            if (!fired.compareAndSet(false, true)) {
                return;
            }
            try {
                listener.accept(payload);
            } finally {
                if (handle[0] != null) {
                    handle[0].run();
                }
            }
        };
        Runnable raw = bus.on(event, wrapper, effective(options));
        handle[0] = register(subscriber, "emitter.once:" + event, raw);
        if (fired.get()) {
            handle[0].run();
        }
        return this;
    }

    public EventEmitter onReduce(String event, Function<Object, Object> handler) {
        return onReduce(owner, event, handler, EventOptions.DEFAULT);
    }

    public EventEmitter onReduce(String event, Function<Object, Object> handler,
                                 EventOptions options) {
        return onReduce(owner, event, handler, options);
    }

    public EventEmitter onReduce(Context subscriber, String event,
                                 Function<Object, Object> handler, EventOptions options) {
        checkOpen();
        Objects.requireNonNull(subscriber, "subscriber");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(handler, "handler");
        Runnable raw = bus.onReduce(event, handler, effective(options));
        register(subscriber, "emitter.onReduce:" + event, raw);
        return this;
    }

    public EventEmitter onCascade(String event, CascadeHook hook) {
        return onCascade(owner, event, hook, EventOptions.DEFAULT);
    }

    public EventEmitter onCascade(String event, CascadeHook hook, EventOptions options) {
        return onCascade(owner, event, hook, options);
    }

    public EventEmitter onCascade(Context subscriber, String event, CascadeHook hook,
                                  EventOptions options) {
        checkOpen();
        Objects.requireNonNull(subscriber, "subscriber");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(hook, "hook");
        EventOptions effective = effective(options);
        CascadeRegistration registration = new CascadeRegistration(hook, effective);
        cascadeHooks.compute(event, (key, list) -> {
            CopyOnWriteArrayList<CascadeRegistration> target =
                    list == null ? new CopyOnWriteArrayList<>() : list;
            if (effective.prepend()) {
                target.add(0, registration);
            } else {
                target.add(registration);
            }
            return target;
        });
        Runnable raw = () -> {
            registration.removed = true;
            cascadeHooks.computeIfPresent(event, (key, list) -> {
                list.remove(registration);
                return list.isEmpty() ? null : list;
            });
        };
        register(subscriber, "emitter.cascade:" + event, raw);
        return this;
    }

    public EventEmitter emit(String event, Object payload) {
        return emit(owner, event, payload);
    }

    public EventEmitter emit(Context source, String event, Object payload) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        bus.emitLocal(event, payload, false, source, owner::reportError);
        return this;
    }

    public <M> EventEmitter emitTyped(String event, M message) {
        return emitTyped(owner, event, message);
    }

    public <M> EventEmitter emitTyped(Context source, String event, M message) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        bus.emitTypedLocal(event, message, false, source, owner::reportError);
        return this;
    }

    public CompletableFuture<Void> emitAsync(String event, Object payload) {
        return emitAsync(owner, event, payload);
    }

    public CompletableFuture<Void> emitAsync(Context source, String event, Object payload) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        return runAsync(bus.listeners(event, false, source), payload);
    }

    public <M> CompletableFuture<Void> emitAsyncTyped(String event, M message) {
        return emitAsyncTyped(owner, event, message);
    }

    public <M> CompletableFuture<Void> emitAsyncTyped(Context source, String event, M message) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        return runAsync(bus.typedListeners(event, message, false, source), message);
    }

    private CompletableFuture<Void> runAsync(List<Consumer<Object>> handlers, Object payload) {
        if (handlers.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        ExecutorService executor;
        try {
            executor = owner.executor();
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
        List<CompletableFuture<Throwable>> captures = new ArrayList<>(handlers.size());
        for (Consumer<Object> handler : handlers) {
            try {
                captures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        handler.accept(payload);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }, executor));
            } catch (Throwable t) {
                captures.add(CompletableFuture.completedFuture(t));
            }
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture<?>[] all = captures.toArray(new CompletableFuture<?>[0]);
        CompletableFuture.allOf(all).whenComplete((v, err) -> {
            Throwable failure = null;
            for (CompletableFuture<Throwable> capture : captures) {
                Throwable handlerFailure = capture.join();
                if (handlerFailure != null) {
                    owner.reportError(handlerFailure);
                    failure = Failures.merge(failure, handlerFailure);
                }
            }
            if (err != null) {
                owner.reportError(err);
                failure = Failures.merge(failure, err);
            }
            if (failure != null) {
                result.completeExceptionally(failure);
            } else {
                result.complete(null);
            }
        });
        return result;
    }

    public Object bail(String event, Object payload) {
        return bail(owner, event, payload);
    }

    public Object bail(Context source, String event, Object payload) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        for (Function<Object, Object> handler : bus.reducers(event, false, source)) {
            try {
                Object result = handler.apply(payload);
                if (result != null) {
                    return result;
                }
            } catch (RuntimeException | Error e) {
                owner.reportError(e);
                throw e;
            }
        }
        return null;
    }

    public CompletableFuture<Object> bailAsync(String event, Object payload) {
        return bailAsync(owner, event, payload);
    }

    public CompletableFuture<Object> bailAsync(Context source, String event, Object payload) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        List<Function<Object, Object>> reducers = new ArrayList<>(
                bus.reducers(event, false, source));
        if (reducers.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        ExecutorService executor;
        try {
            executor = owner.executor();
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    for (Function<Object, Object> handler : reducers) {
                        Object result = handler.apply(payload);
                        if (result != null) {
                            return result;
                        }
                    }
                    return null;
                } catch (RuntimeException | Error e) {
                    owner.reportError(e);
                    throw e;
                }
            }, executor);
        } catch (Throwable t) {
            owner.reportError(t);
            return CompletableFuture.failedFuture(t);
        }
    }

    /**
     * 级联分发：监听器按注册顺序最外层包裹，调用 next.get() 进入下一层，最终调用 terminal。
     * 监听器不调用 next 即短路后续链。
     */
    public Object cascade(String event, Object payload, Supplier<Object> terminal) {
        return cascade(owner, event, payload, terminal);
    }

    public Object cascade(Context source, String event, Object payload,
                          Supplier<Object> terminal) {
        checkOpen();
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(terminal, "terminal");
        List<CascadeRegistration> hooks = new ArrayList<>();
        List<CascadeRegistration> registered = cascadeHooks.get(event);
        if (registered != null) {
            for (CascadeRegistration candidate : registered) {
                if (!candidate.removed && candidate.options.accepts(source, false)) {
                    hooks.add(candidate);
                }
            }
        }
        return dispatchCascade(hooks, 0, event, payload, terminal);
    }

    private Object dispatchCascade(List<CascadeRegistration> hooks, int start,
                                   String event, Object payload, Supplier<Object> terminal) {
        int index = start;
        while (index < hooks.size() && hooks.get(index).removed) {
            index++;
        }
        if (index >= hooks.size()) {
            return terminal.get();
        }
        CascadeRegistration registration = hooks.get(index);
        final int currentIndex = index;
        AtomicBoolean called = new AtomicBoolean(false);
        Supplier<Object> next = () -> {
            if (!called.compareAndSet(false, true)) {
                throw new CordisException("next() called multiple times in cascade: " + event);
            }
            return dispatchCascade(hooks, currentIndex + 1, event, payload, terminal);
        };
        try {
            return registration.hook.handle(payload, next);
        } catch (RuntimeException | Error e) {
            owner.reportError(e);
            throw e;
        }
    }

    /** 移除当前发射器注册的全部监听器与级联钩子；幂等 */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (Runnable subscription : List.copyOf(subscriptions)) {
            try {
                subscription.run();
            } catch (Throwable ignored) {
                // 退订异常不阻断关闭
            }
        }
        subscriptions.clear();
        cascadeHooks.clear();
        try {
            owner.removeEffect(ownerEffect);
        } catch (Throwable ignored) {
            // Context 正在释放等情况下移除失败无害
        }
    }
}
