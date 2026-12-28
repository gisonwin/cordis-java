package com.cordis;

import com.cordis.dispatch.DispatchExecutor;
import com.cordis.exception.CordisException;
import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 事件分发模式：serial、parallel、waterfall、bail。
 * 单个 handler 失败不阻断其余 handler，分发结束后将失败按序号聚合为 {@link CordisException}；
 * 若出现 {@link Error}，则原样透传并优先作为主异常，其余失败作为 suppressed。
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

    /** serial（带超时与取消）：timeoutMs <= 0 表示不限时；取消/超时立即中止 */
    static List<Object> serial(List<Function<Object, Object>> handlers, Object payload,
                               DispatchExecutor executor, long timeoutMs, CancelToken token) {
        List<Object> results = new ArrayList<>(handlers.size());
        long deadline = deadline(timeoutMs);
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            checkAbort(token, deadline, timeoutMs);
            long remaining = remainingMs(deadline, timeoutMs);
            final Function<Object, Object> handler = handlers.get(i);
            try {
                Object result = executor.invoke(() -> handler.apply(payload), remaining, token);
                checkAbort(token, deadline, timeoutMs);
                results.add(result);
            } catch (Throwable t) {
                if (isAborted(token, deadline) || isDispatchAbort(t)) {
                    throw abortException(t, token, deadline, timeoutMs);
                }
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return results;
    }

    /** waterfall（带超时与取消）：每个 handler 在调度线程池执行，支持中止 */
    static Object waterfall(List<Function<Object, Object>> handlers, Object initial,
                            DispatchExecutor executor, long timeoutMs, CancelToken token) {
        Object current = initial;
        long deadline = deadline(timeoutMs);
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            checkAbort(token, deadline, timeoutMs);
            long remaining = remainingMs(deadline, timeoutMs);
            final int index = i;
            final Object input = current;
            try {
                current = executor.invoke(() -> handlers.get(index).apply(input), remaining, token);
                checkAbort(token, deadline, timeoutMs);
            } catch (Throwable t) {
                if (isAborted(token, deadline) || isDispatchAbort(t)) {
                    throw abortException(t, token, deadline, timeoutMs);
                }
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return current;
    }

    /** bail（带超时与取消）：首非 null 结果短路，支持超时/取消中止 */
    static Object bail(List<Function<Object, Object>> handlers, Object payload,
                       DispatchExecutor executor, long timeoutMs, CancelToken token) {
        Object result = null;
        long deadline = deadline(timeoutMs);
        Throwable failure = null;
        for (int i = 0; i < handlers.size(); i++) {
            checkAbort(token, deadline, timeoutMs);
            long remaining = remainingMs(deadline, timeoutMs);
            final Function<Object, Object> handler = handlers.get(i);
            try {
                Object candidate = executor.invoke(() -> handler.apply(payload), remaining, token);
                checkAbort(token, deadline, timeoutMs);
                if (candidate != null) {
                    result = candidate;
                    break;
                }
            } catch (Throwable t) {
                if (isAborted(token, deadline) || isDispatchAbort(t)) {
                    throw abortException(t, token, deadline, timeoutMs);
                }
                failure = accumulate(failure, i, t);
            }
        }
        if (failure != null) {
            throwAs(failure);
        }
        return result;
    }

    private static long deadline(long timeoutMs) {
        return timeoutMs > 0L
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                : Long.MAX_VALUE;
    }

    private static long remainingMs(long deadline, long timeoutMs) {
        if (deadline == Long.MAX_VALUE) {
            return 0L;
        }
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new CordisException("Dispatch timed out after " + timeoutMs + " ms");
        }
        long ms = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
        return ms <= 0 ? 1L : ms;
    }

    private static void checkAbort(CancelToken token, long deadline, long timeoutMs) {
        if (token != null && token.isCancelled()) {
            throw new CordisException("Dispatch cancelled");
        }
        if (deadline != Long.MAX_VALUE && System.nanoTime() >= deadline) {
            throw new CordisException("Dispatch timed out after " + timeoutMs + " ms");
        }
    }

    private static boolean isAborted(CancelToken token, long deadline) {
        return (token != null && token.isCancelled())
                || (deadline != Long.MAX_VALUE && System.nanoTime() >= deadline);
    }

    private static boolean isDispatchAbort(Throwable t) {
        if (!(t instanceof CordisException ce) || ce.getMessage() == null) {
            return false;
        }
        String message = ce.getMessage();
        return message.startsWith("Dispatch timed out")
                || message.startsWith("Dispatch cancelled")
                || message.startsWith("Dispatch interrupted");
    }

    private static CordisException abortException(Throwable t, CancelToken token,
                                                   long deadline, long timeoutMs) {
        if (token != null && token.isCancelled()) {
            if (t instanceof CordisException ce && ce.getMessage() != null
                    && ce.getMessage().startsWith("Dispatch cancelled")) {
                return ce;
            }
            return new CordisException("Dispatch cancelled", t);
        }
        if (t instanceof CordisException ce && ce.getMessage() != null
                && ce.getMessage().startsWith("Dispatch timed out")) {
            return ce;
        }
        if (deadline != Long.MAX_VALUE && System.nanoTime() >= deadline) {
            return new CordisException("Dispatch timed out after " + timeoutMs + " ms", t);
        }
        if (t instanceof CordisException ce && ce.getMessage() != null
                && ce.getMessage().startsWith("Dispatch interrupted")) {
            return ce;
        }
        return new CordisException("Dispatch aborted", t);
    }

    /** 聚合失败：Error 优先作为主异常，其余包装为 CordisException 并作为 suppressed。 */
    private static Throwable accumulate(Throwable first, int index, Throwable failure) {
        Throwable wrapped = failure instanceof Error
                ? failure
                : new CordisException("Dispatch handler #" + index + " failed",
                        failure instanceof CordisException ce && ce.getCause() != null
                                ? ce.getCause()
                                : failure);
        return Failures.merge(first, wrapped);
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
