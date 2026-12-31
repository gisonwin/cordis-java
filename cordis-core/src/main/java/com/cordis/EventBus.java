package com.cordis;

import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 事件总线：事件沿 Context 树向上传播，监听器按事件名与可选类型注册。
 * 支持 prepend 顺序与 global（跨 isolate 边界接收）选项；
 * 注册与退订通过 ConcurrentHashMap.compute 原子化，遍历使用写时复制列表；
 * 每次注册分配独立的身份令牌，退订句柄只撤销自己对应的那一次注册。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
final class EventBus {

    /** 每次注册的身份令牌（按引用比较）。 */
    private static final class Registration<T> {
        final T handler;
        final EventOptions options;

        Registration(T handler, EventOptions options) {
            this.handler = handler;
            this.options = options;
        }
    }

    private final Map<String, CopyOnWriteArrayList<Registration<Consumer<Object>>>> listeners =
            new ConcurrentHashMap<>();
    /** 有返回值的 handler（waterfall/bail/serial 使用） */
    private final Map<String, CopyOnWriteArrayList<Registration<Function<Object, Object>>>> reducers =
            new ConcurrentHashMap<>();

    private final Map<String, CopyOnWriteArrayList<Registration<TypedListener>>> typedListeners =
            new ConcurrentHashMap<>();

    record TypedListener(Class<?> type, Consumer<Object> handler) {
    }

    /** 在当前作用域注册监听，返回退订句柄 */
    Runnable on(String event, Consumer<Object> handler) {
        return on(event, handler, EventOptions.DEFAULT);
    }

    /** 在当前作用域注册监听，返回退订句柄 */
    Runnable on(String event, Consumer<Object> handler, EventOptions options) {
        return subscribe(listeners, event, handler, options);
    }

    /** 注册有返回值的 handler，返回退订句柄 */
    Runnable onReduce(String event, Function<Object, Object> handler) {
        return onReduce(event, handler, EventOptions.DEFAULT);
    }

    /** 注册有返回值的 handler，返回退订句柄 */
    Runnable onReduce(String event, Function<Object, Object> handler, EventOptions options) {
        return subscribe(reducers, event, handler, options);
    }

    /** 注册类型化监听，返回退订句柄 */
    Runnable onTyped(String event, Class<?> messageType, Consumer<Object> handler) {
        return onTyped(event, messageType, handler, EventOptions.DEFAULT);
    }

    /** 注册类型化监听，返回退订句柄 */
    Runnable onTyped(String event, Class<?> messageType, Consumer<Object> handler,
                     EventOptions options) {
        return subscribe(typedListeners, event, new TypedListener(messageType, handler), options);
    }

    List<Function<Object, Object>> reducers(String event) {
        return reducers(event, false);
    }

    List<Function<Object, Object>> reducers(String event, boolean globalOnly) {
        return reducers(event, globalOnly, null);
    }

    List<Function<Object, Object>> reducers(String event, boolean globalOnly, Context source) {
        List<Registration<Function<Object, Object>>> hs = reducers.get(event);
        if (hs == null) {
            return List.of();
        }
        List<Function<Object, Object>> result = new ArrayList<>(hs.size());
        for (Registration<Function<Object, Object>> h : hs) {
            if (!accepts(h, globalOnly, source)) {
                continue;
            }
            result.add(h.handler);
        }
        return List.copyOf(result);
    }

    /** 返回事件监听器快照（用于异步分发） */
    List<Consumer<Object>> listeners(String event, boolean globalOnly) {
        return listeners(event, globalOnly, null);
    }

    List<Consumer<Object>> listeners(String event, boolean globalOnly, Context source) {
        List<Registration<Consumer<Object>>> hs = listeners.get(event);
        if (hs == null) {
            return List.of();
        }
        List<Consumer<Object>> result = new ArrayList<>(hs.size());
        for (Registration<Consumer<Object>> h : hs) {
            if (!accepts(h, globalOnly, source)) {
                continue;
            }
            result.add(h.handler);
        }
        return List.copyOf(result);
    }

    /** 返回匹配消息类型的监听器快照（用于异步类型化分发） */
    List<Consumer<Object>> typedListeners(String event, Object message, boolean globalOnly) {
        return typedListeners(event, message, globalOnly, null);
    }

    List<Consumer<Object>> typedListeners(String event, Object message, boolean globalOnly,
                                          Context source) {
        List<Registration<TypedListener>> hs = typedListeners.get(event);
        if (hs == null) {
            return List.of();
        }
        List<Consumer<Object>> result = new ArrayList<>(hs.size());
        for (Registration<TypedListener> h : hs) {
            if (!accepts(h, globalOnly, source)) {
                continue;
            }
            TypedListener listener = h.handler;
            if (listener.type().isInstance(message)) {
                result.add(listener.handler());
            }
        }
        return List.copyOf(result);
    }

    private static boolean accepts(Registration<?> registration, boolean globalOnly,
                                   Context source) {
        return registration.options.accepts(source, globalOnly);
    }

    void emitLocal(String event, Object payload) {
        emitLocal(event, payload, false, null, null);
    }

    void emitLocal(String event, Object payload, boolean globalOnly) {
        emitLocal(event, payload, globalOnly, null, null);
    }

    void emitLocal(String event, Object payload, boolean globalOnly,
                   Consumer<Throwable> errorSink) {
        emitLocal(event, payload, globalOnly, null, errorSink);
    }

    void emitLocal(String event, Object payload, boolean globalOnly, Context source,
                   Consumer<Throwable> errorSink) {
        List<Registration<Consumer<Object>>> hs = listeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (Registration<Consumer<Object>> h : hs) {
            try {
                if (!accepts(h, globalOnly, source)) {
                    continue;
                }
                h.handler.accept(payload);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
                if (errorSink != null) {
                    errorSink.accept(t);
                }
            }
        }
        Failures.rethrow(failure);
    }

    void emitTypedLocal(String event, Object message) {
        emitTypedLocal(event, message, false, null, null);
    }

    void emitTypedLocal(String event, Object message, boolean globalOnly) {
        emitTypedLocal(event, message, globalOnly, null, null);
    }

    void emitTypedLocal(String event, Object message, boolean globalOnly,
                        Consumer<Throwable> errorSink) {
        emitTypedLocal(event, message, globalOnly, null, errorSink);
    }

    void emitTypedLocal(String event, Object message, boolean globalOnly, Context source,
                        Consumer<Throwable> errorSink) {
        List<Registration<TypedListener>> hs = typedListeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (Registration<TypedListener> h : hs) {
            try {
                if (!accepts(h, globalOnly, source)) {
                    continue;
                }
                TypedListener listener = h.handler;
                if (listener.type().isInstance(message)) {
                    listener.handler().accept(message);
                }
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
                if (errorSink != null) {
                    errorSink.accept(t);
                }
            }
        }
        Failures.rethrow(failure);
    }

    /** 注册 handler 并返回只撤销本次注册的句柄；prepend 插入同事件列表头部。 */
    private static <T> Runnable subscribe(Map<String, CopyOnWriteArrayList<Registration<T>>> registry,
                                          String event, T handler, EventOptions options) {
        EventOptions effective = options == null ? EventOptions.DEFAULT : options;
        Registration<T> reg = new Registration<>(handler, effective);
        registry.compute(event, (k, list) -> {
            CopyOnWriteArrayList<Registration<T>> target =
                    list == null ? new CopyOnWriteArrayList<>() : list;
            if (effective.prepend()) {
                target.add(0, reg);
            } else {
                target.add(reg);
            }
            return target;
        });
        return () -> registry.computeIfPresent(event, (k, list) -> {
            list.remove(reg);
            return list.isEmpty() ? null : list;
        });
    }
}
