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
 * 注册与退订通过 ConcurrentHashMap.compute 原子化，遍历使用写时复制列表。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
final class EventBus {

    private final Map<String, CopyOnWriteArrayList<Consumer<Object>>> listeners = new ConcurrentHashMap<>();
    /** 有返回值的 handler（waterfall/bail/serial 使用） */
    private final Map<String, CopyOnWriteArrayList<Function<Object, Object>>> reducers = new ConcurrentHashMap<>();

    private final Map<String, CopyOnWriteArrayList<TypedListener>> typedListeners = new ConcurrentHashMap<>();


    record TypedListener(Class<?> type, Consumer<Object> handler) {
    }

    /** 在当前作用域注册监听，返回退订句柄 */
    Runnable on(String event, Consumer<Object> handler) {
        add(listeners, event, handler);
        return unsubscribe(listeners, event, handler);
    }

    /** 注册有返回值的 handler，返回退订句柄 */
    Runnable onReduce(String event, Function<Object, Object> handler) {
        add(reducers, event, handler);
        return unsubscribe(reducers, event, handler);
    }

    /** 注册类型化监听，返回退订句柄 */
    Runnable onTyped(String event, Class<?> messageType, Consumer<Object> handler) {
        TypedListener listener = new TypedListener(messageType, handler);
        add(typedListeners, event, listener);
        return unsubscribe(typedListeners, event, listener);
    }


    List<Function<Object, Object>> reducers(String event) {
        List<Function<Object, Object>> hs = reducers.get(event);
        return hs == null ? List.of() : List.copyOf(hs);
    }


    void emitLocal(String event, Object payload) {
        List<Consumer<Object>> hs = listeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (Consumer<Object> h : hs) {
            try {
                h.accept(payload);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }


    void emitTypedLocal(String event, Object message) {
        List<TypedListener> hs = typedListeners.get(event);
        if (hs == null) {
            return;
        }
        Throwable failure = null;
        for (TypedListener h : hs) {
            if (h.type().isInstance(message)) {
                try {
                    h.handler().accept(message);
                } catch (Throwable t) {
                    failure = Failures.merge(failure, t);
                }
            }
        }
        Failures.rethrow(failure);
    }

    /** 插入与建表在同一 compute 内完成 */
    private static <T> void add(Map<String, CopyOnWriteArrayList<T>> registry, String event, T handler) {
        registry.compute(event, (k, list) -> {
            CopyOnWriteArrayList<T> target = list == null ? new CopyOnWriteArrayList<>() : list;
            target.add(handler);
            return target;
        });
    }

    /** 删除与空表回收在同一 compute 内完成 */
    private static <T> Runnable unsubscribe(Map<String, CopyOnWriteArrayList<T>> registry,
                                            String event, T handler) {
        return () -> registry.computeIfPresent(event, (k, list) -> {
            list.remove(handler);
            return list.isEmpty() ? null : list;
        });
    }
}
