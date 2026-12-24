package com.cordis;

import com.cordis.util.Failures;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 事件总线：事件沿 Context 树向上传播，监听器按事件名与可选类型注册。
 * 注册与退订通过 ConcurrentHashMap.compute 原子化，遍历使用写时复制列表；
 * 每次注册分配独立的身份令牌，退订句柄只撤销自己对应的那一次注册。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
final class EventBus {

    /** 每次注册的身份令牌（按引用比较）。 */
    private static final class Registration<T> {
        final T handler;

        Registration(T handler) {
            this.handler = handler;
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
        return subscribe(listeners, event, handler);
    }

    /** 注册有返回值的 handler，返回退订句柄 */
    Runnable onReduce(String event, Function<Object, Object> handler) {
        return subscribe(reducers, event, handler);
    }

    /** 注册类型化监听，返回退订句柄 */
    Runnable onTyped(String event, Class<?> messageType, Consumer<Object> handler) {
        return subscribe(typedListeners, event, new TypedListener(messageType, handler));
    }

    List<Function<Object, Object>> reducers(String event) {
        List<Registration<Function<Object, Object>>> hs = reducers.get(event);
        if (hs == null) {
            return List.of();
        }
        List<Function<Object, Object>> result = new java.util.ArrayList<>(hs.size());
        for (Registration<Function<Object, Object>> h : hs) {
            result.add(h.handler);
        }
        return List.copyOf(result);
    }

    void emitLocal(String event, Object payload) {
        List<Registration<Consumer<Object>>> hs = listeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (Registration<Consumer<Object>> h : hs) {
            try {
                h.handler.accept(payload);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }

    void emitTypedLocal(String event, Object message) {
        List<Registration<TypedListener>> hs = typedListeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (Registration<TypedListener> h : hs) {
            TypedListener listener = h.handler;
            if (listener.type().isInstance(message)) {
                try {
                    listener.handler().accept(message);
                } catch (Throwable t) {
                    failure = Failures.merge(failure, t);
                }
            }
        }
        Failures.rethrow(failure);
    }

    /** 注册 handler 并返回只撤销本次注册的句柄。 */
    private static <T> Runnable subscribe(Map<String, CopyOnWriteArrayList<Registration<T>>> registry,
                                          String event, T handler) {
        Registration<T> reg = new Registration<>(handler);
        registry.compute(event, (k, list) -> {
            CopyOnWriteArrayList<Registration<T>> target = list == null ? new CopyOnWriteArrayList<>() : list;
            target.add(reg);
            return target;
        });
        return () -> registry.computeIfPresent(event, (k, list) -> {
            list.remove(reg);
            return list.isEmpty() ? null : list;
        });
    }
}
