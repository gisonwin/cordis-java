package com.cordis;

import com.cordis.dispatch.DispatchExecutor;
import com.cordis.exception.CordisException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 事件分发模式：serial、parallel、waterfall、bail。
 * 单个 handler 失败不阻断其余 handler，分发结束后将失败按序号聚合为 {@link CordisException}。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
final class EventDispatch {

    private EventDispatch() {
    }


    static List<Object> serial(List<Function<Object, Object>> handlers, Object payload) {
        List<Object> results = new ArrayList<>(handlers.size());
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            try {
                results.add(handlers.get(i).apply(payload));
            } catch (Throwable t) {
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return results;
    }

    /** 并行调用，由传入的 DispatchExecutor 提供线程。 */
    static List<Object> parallel(List<Function<Object, Object>> handlers, Object payload,
                                 DispatchExecutor executor, long timeout) {
        if (handlers.isEmpty()) {
            return List.of();
        }
        List<Callable<Object>> tasks = new ArrayList<>(handlers.size());
        for (Function<Object, Object> h : handlers) {
            tasks.add(() -> h.apply(payload));
        }
        return executor.invokeAll(tasks, timeout, TimeUnit.MILLISECONDS);
    }

    /** 流水线：上一结果作为下一输入，失败时保持当前值继续 */
    static Object waterfall(List<Function<Object, Object>> handlers, Object initial) {
        Object current = initial;
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            try {
                current = handlers.get(i).apply(current);
            } catch (Throwable t) {
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return current;
    }

    /** 第一个非 null 结果短路；存在失败时仍聚合抛出。 */
    static Object bail(List<Function<Object, Object>> handlers, Object payload) {
        Object result = null;
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            try {
                Object r = handlers.get(i).apply(payload);
                if (r != null) {
                    result = r;
                    break;
                }
            } catch (Throwable t) {
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return result;
    }

    /** 聚合失败：保留首因类型，后续失败作为 suppressed。 */
    private static Throwable accumulate(Throwable first, int index, Throwable failure) {
        CordisException wrapped = failure instanceof CordisException ce
                ? new CordisException("Dispatch handler #" + index + " failed",
                        ce.getCause() != null ? ce.getCause() : ce)
                : new CordisException("Dispatch handler #" + index + " failed", failure);
        if (first == null) {
            // Error 直接穿透；RuntimeException 包装为 CordisException
            if (failure instanceof Error) {
                failure.addSuppressed(wrapped);
                return failure;
            }
            return wrapped;
        }
        first.addSuppressed(wrapped);
        return first;
    }

    /** 根据 Throwable 类型重新抛出：RuntimeException/Error 直接抛，受检异常包装 */
    private static void throwAs(Throwable t) {
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new CordisException(t.getMessage(), t);
    }
}
