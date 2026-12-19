package com.cordis.dispatch;

import com.cordis.exception.CordisException;
import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 生产级事件分发执行器：有界线程池 + 命名 daemon 线程 + 优雅关闭。
 *
 * <p>线程可复用、并发度有上限、任务队列有界，生命周期由 Context 的 effect 统一回收。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class DispatchExecutor implements AutoCloseable {

    private final DispatchConfig config;
    private final ThreadPoolExecutor pool;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger threadSeq = new AtomicInteger(1);
    /** 本执行器的 worker 线程（用于识别「在池内调用自身」的嵌套/自等待场景） */
    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();

    public DispatchExecutor() {
        this(DispatchConfig.defaults());
    }

    public DispatchExecutor(DispatchConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        ThreadFactory factory = r -> {
            Thread t = new Thread(() -> {
                try {
                    r.run();
                } finally {
                                workers.remove(Thread.currentThread());
                }
            }, config.threadNamePrefix() + threadSeq.getAndIncrement());
            t.setDaemon(config.daemon());
            workers.add(t);
            return t;
        };
        this.pool = new ThreadPoolExecutor(
                config.corePoolSize(),
                config.maxPoolSize(),
                config.keepAliveSeconds(), TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.queueCapacity()),
                factory,
                new CordisRejectionPolicy());
    }

    /**
     * 并行执行一组任务，保持结果顺序与任务顺序一致，带超时。
     *
     * <p>若在自身 worker 线程内被调用（handler 嵌套分发），改为内联串行执行：
     * 否则核心线程会全部阻塞在等待自己提交的任务上，形成线程饥饿直到超时。</p>
     *
     * @param tasks   任务列表
     * @param timeout 超时时长（内联执行时忽略：任务直接在调用线程完成）
     * @param unit    超时单位
     * @return 与 tasks 顺序一致的结果列表
     */
    public <T> List<T> invokeAll(List<Callable<T>> tasks, long timeout, TimeUnit unit) {
        checkOpen();
        if (tasks.isEmpty()) {
            return List.of();
        }
        if (isWorkerThread()) {
            return invokeInline(tasks);
        }
        long timeoutNanos = unit.toNanos(timeout);
        long deadline = System.nanoTime() + timeoutNanos;
        List<FutureTask<T>> futures = new ArrayList<>(tasks.size());
        try {
            for (Callable<T> task : tasks) {
                if (System.nanoTime() >= deadline) {
                    throw new TimeoutException();
                }
                FutureTask<T> future = new FutureTask<>(task);
                futures.add(future);
                try {
                    pool.execute(future);
                } catch (RejectedExecutionException e) {
                    String state = pool.isShutdown() ? "closed" : "saturated";
                    throw new CordisException("DispatchExecutor is " + state, e);
                }
            }
        } catch (RuntimeException e) {
            cancelAll(futures);
            throw e;
        } catch (TimeoutException e) {
            cancelAll(futures);
            throw new CordisException("Dispatch timed out after " + timeout + " " + unit
                    + " while submitting tasks", e);
        }

        List<T> results = new ArrayList<>(futures.size());
        RuntimeException failure = null;
        for (int i = 0; i < futures.size(); i++) {
            FutureTask<T> future = futures.get(i);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                cancelAll(futures);
                throw new CordisException("Dispatch task #" + i + " timed out after "
                        + timeout + " " + unit);
            }
            try {
                results.add(future.get(remaining, TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                cancelAll(futures);
                throw new CordisException("Dispatch task #" + i + " timed out after "
                        + timeout + " " + unit, e);
            } catch (ExecutionException e) {
                results.add(null);
                if (failure == null) {
                    failure = new CordisException("Dispatch task #" + i + " failed", e.getCause());
                } else {
                    failure.addSuppressed(new CordisException("Dispatch task #" + i + " failed",
                            e.getCause()));
                }
            } catch (InterruptedException e) {
                cancelAll(futures);
                Thread.currentThread().interrupt();
                throw new CordisException("Dispatch interrupted while collecting results", e);
            }
        }
        if (failure != null) {
            throw failure;
        }
        return results;
    }

    /**
     * 当前线程是否为本执行器的 worker。
     *
     * <p>用于避免「池内线程等待自己」的两类停滞：嵌套分发饥饿、worker 内关闭自身等待终止。</p>
     */
    public boolean isWorkerThread() {
        return workers.contains(Thread.currentThread());
    }

    /**
     * 在调用线程内串行执行任务（嵌套分发降级路径），保持与并行路径一致的 best-effort 语义：
     * 单个 task 失败不阻断其余，所有失败聚合后抛出。
     */
    private <T> List<T> invokeInline(List<Callable<T>> tasks) {
        List<T> results = new ArrayList<>(tasks.size());
        Throwable failure = null;
        for (int i = 0; i < tasks.size(); i++) {
            try {
                results.add(tasks.get(i).call());
            } catch (Throwable t) {
                        results.add(null);
                Throwable wrapped = Failures.normalize(t, "Dispatch task #" + i + " failed");
                if (!(wrapped instanceof CordisException) && !(wrapped instanceof Error)) {
                    wrapped = new CordisException("Dispatch task #" + i + " failed", wrapped);
                }
                failure = Failures.merge(failure, wrapped);
            }
        }
        Failures.rethrow(failure);
        return results;
    }

    private static <T> void cancelAll(List<FutureTask<T>> futures) {
        for (FutureTask<T> future : futures) {
            future.cancel(true);
        }
    }

    public int poolSize() {
        return pool.getPoolSize();
    }

    public int activeCount() {
        return pool.getActiveCount();
    }

    public long completedTaskCount() {
        return pool.getCompletedTaskCount();
    }

    public DispatchConfig config() {
        return config;
    }

    private void checkOpen() {
        if (closed.get()) {
            throw new CordisException("DispatchExecutor is closed");
        }
    }

    /**
     * 饱和快速失败 + 关闭快速失败。
     *
     * <p>不能在提交线程代跑任务：{@code invokeAll} 的 timeout 无法约束同步代跑，
     * 会在队列饱和时失效。拒绝时由 {@code invokeAll} 取消已提交任务并统一包装异常。</p>
     */
    private static final class CordisRejectionPolicy implements RejectedExecutionHandler {
        @Override
        public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
            if (executor.isShutdown()) {
                throw new RejectedExecutionException("DispatchExecutor is closed");
            }
            throw new RejectedExecutionException("DispatchExecutor queue is saturated");
        }
    }

    /** 优雅关闭：停止接收新任务，等待在途任务完成后回收线程 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (isWorkerThread()) {
            // worker 内关闭时不等待自身终止
            pool.shutdown();
            return;
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(config.awaitTerminationSeconds(), TimeUnit.SECONDS)) {
                pool.shutdownNow();
                if (!pool.awaitTermination(config.awaitTerminationSeconds(), TimeUnit.SECONDS)) {
                    throw new CordisException("DispatchExecutor did not terminate");
                }
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
