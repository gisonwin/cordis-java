package com.cordis;

import com.cordis.dispatch.DispatchConfig;
import com.cordis.dispatch.DispatchExecutor;
import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 线程池事件分发与超时清理测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class DispatchPoolTest {

    @Test
    void parallelUsesBoundedReusablePool() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 32));
        try {
            // 任务在多个工作线程并发执行，集合必须线程安全，否则会误报线程数
            Set<String> workerThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
            List<Callable<String>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int n = i;
                tasks.add(() -> {
                    workerThreads.add(Thread.currentThread().getName());
                    return "r" + n;
                });
            }
            List<String> results = executor.invokeAll(tasks, 5, TimeUnit.SECONDS);
            assertEquals(20, results.size());
            assertEquals("r0", results.get(0));
            assertEquals("r19", results.get(19));
            // 队列足够容纳全部任务，验证线程池有界复用（饱和路径由独立测试覆盖）
            workerThreads.removeIf(name -> !name.startsWith("cordis-dispatch-"));
            assertTrue(workerThreads.size() <= 2, "线程池应为有界复用: " + workerThreads);
        } finally {
            executor.close();
        }
    }

    @Test
    void parallelPropagatesHandlerFailure() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 8));
        try {
            List<Callable<Object>> tasks = List.of(
                    () -> "ok",
                    () -> { throw new IllegalStateException("boom"); });
            CordisException ex = assertThrows(CordisException.class,
                    () -> executor.invokeAll(tasks, 5, TimeUnit.SECONDS));
            assertTrue(ex.getMessage().contains("#1"));
            assertEquals("boom", ex.getCause().getMessage());
        } finally {
            executor.close();
        }
    }

    @Test
    void timeoutCancelsRemainingTasks() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 8));
        try {
            List<Callable<Object>> tasks = List.of(
                    () -> { Thread.sleep(2000); return "slow"; });
            assertThrows(CordisException.class,
                    () -> executor.invokeAll(tasks, 50, TimeUnit.MILLISECONDS));
        } finally {
            executor.close();
        }
    }

    @Test
    void closedExecutorRejectsSubmit() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(1, 1, 4));
        executor.close();
        assertThrows(CordisException.class,
                () -> executor.invokeAll(List.of(() -> "x"), 1, TimeUnit.SECONDS));
    }

    @Test
    void contextReusesAndClosesExecutor() {
        Context root = new Context();
        root.onReduce("e", p -> p);
        root.onReduce("e", p -> p);
        assertEquals(2, root.dispatchParallel("e", "v").size());
        DispatchExecutor d = root.dispatcher();
        assertNotNull(d);
        assertEquals(d, root.dispatcher());

        root.dispose();
        assertThrows(CordisException.class,
                () -> d.invokeAll(List.of(() -> "x"), 1, TimeUnit.SECONDS),
                "Context dispose 应关闭其执行器");
    }

    @Test
    void disposeFromHandlerDoesNotStall() {
        Context root = new Context();
        root.onReduce("e", p -> {
            root.dispose();
            return "ok";
        });
        long start = System.nanoTime();
        List<Object> results = root.dispatchParallel("e", "v");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(List.of("ok"), results);
        assertTrue(root.isDisposed());
        assertTrue(elapsedMs < 5000,
                "worker 内 dispose 不得等待自身线程池终止，实际耗时 " + elapsedMs + "ms");
    }

    @Test
    void nestedParallelDispatchDoesNotStarve() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 16));
        try {
            List<Callable<String>> outer = List.of(
                    () -> String.join(",", executor.invokeAll(
                            List.of(() -> "a", () -> "b"), 500, TimeUnit.MILLISECONDS)),
                    () -> String.join(",", executor.invokeAll(
                            List.of(() -> "c", () -> "d"), 500, TimeUnit.MILLISECONDS)));
            assertEquals(List.of("a,b", "c,d"), executor.invokeAll(outer, 5, TimeUnit.SECONDS));
        } finally {
            executor.close();
        }
    }

    @Test
    void concurrentCloseWrapsException() throws Exception {
        for (int round = 0; round < 20; round++) {
            DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(1, 1, 4));
            Thread closer = new Thread(executor::close);
            closer.start();
            for (int i = 0; i < 200; i++) {
                try {
                    executor.invokeAll(List.of(() -> "x"), 1, TimeUnit.SECONDS);
                } catch (CordisException expected) {
                    // 关闭窗口内统一为 CordisException，不应泄漏 RejectedExecutionException
                }
            }
            closer.join();
            executor.close();
        }
    }

    @Test
    void emptyParallelDispatchDoesNotCreatePool() {
        Context root = new Context();
        assertTrue(root.dispatchParallel("no-handler", "v").isEmpty());
        assertNull(root.dispatcher());
        root.dispose();
    }

    @Test
    void shutdownWindowFailsFast() throws Exception {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(1, 1, 1));
        Field poolField = DispatchExecutor.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) poolField.get(executor);
        // 模拟 checkOpen() 通过后、提交之前发生的 close()：底层池已 shutdown
        pool.shutdown();

        long start = System.nanoTime();
        CordisException ex = assertThrows(CordisException.class,
                () -> executor.invokeAll(List.of(() -> "x"), 30_000, TimeUnit.MILLISECONDS));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        executor.close();

        assertTrue(elapsedMs < 5000, "关闭窗口应快速失败，不能等满超时，实际 " + elapsedMs + "ms");
        assertTrue(ex.getMessage().contains("closed"),
                "应报告已关闭而不是误报超时: " + ex.getMessage());
    }

    @Test
    void saturatedFailsFast() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(1, 1, 1));
        CountDownLatch firstStarted = new CountDownLatch(1);
        List<Callable<String>> tasks = List.of(
                () -> {
                    firstStarted.countDown();
                    Thread.sleep(200);
                    return "first";
                },
                () -> "queued",
                () -> {
                    try {
                        firstStarted.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    Thread.sleep(400);
                    return "caller-run";
                });
        try {
            long start = System.nanoTime();
            // 饱和会立即拒绝，不需要靠短超时触发
            CordisException ex = assertThrows(CordisException.class,
                    () -> executor.invokeAll(tasks, 5, TimeUnit.SECONDS));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

            assertTrue(elapsedMs < 5000,
                    "队列饱和必须快速失败，不能由提交线程代跑导致超时失效，实际 " + elapsedMs + "ms");
            assertTrue(ex.getMessage().contains("saturated"),
                    "应明确报告队列饱和而不是误报超时: " + ex.getMessage());
        } finally {
            executor.close();
        }
    }

    @Test
    void idleWorkersAreReleased() throws Exception {
        DispatchExecutor executor =
                new DispatchExecutor(new DispatchConfig(1, 2, 1, 1, 2, true, "cordis-dispatch-"));
        try {
            Field poolField = DispatchExecutor.class.getDeclaredField("pool");
            poolField.setAccessible(true);
            ThreadPoolExecutor pool = (ThreadPoolExecutor) poolField.get(executor);
            Field workersField = DispatchExecutor.class.getDeclaredField("workers");
            workersField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<Thread> workers = (Set<Thread>) workersField.get(executor);

            CountDownLatch release = new CountDownLatch(1);
            Runnable blocking = () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            // core=1, queue=1：第 3 个任务才会扩容出非核心线程
            pool.execute(blocking);
            pool.execute(() -> { });
            pool.execute(blocking);
            Thread.sleep(200);
            release.countDown();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while ((pool.getPoolSize() > 1 || workers.size() > 1)
                    && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(1, pool.getPoolSize());
            assertEquals(1, workers.size(), "worker set retains terminated thread");
        } finally {
            executor.close();
        }
    }

    /** invokeInline（嵌套分发降级路径）必须是 best-effort：一个 task 失败不阻断其余 */
    @Test
    void inlineRunsAllTasksAndAggregates() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 16));
        AtomicInteger executedCount = new AtomicInteger();
        try {
            // 外层 invokeAll 用 2 个 worker 线程，其中一个 worker 内触发嵌套分发
            List<Callable<String>> outer = List.of(
                    () -> {
                        // 这个 worker 内调用 invokeAll，走 invokeInline 路径
                        CordisException ex = assertThrows(CordisException.class,
                                () -> executor.invokeAll(List.of(
                                        () -> { executedCount.incrementAndGet(); return "a"; },
                                        () -> { throw new RuntimeException("boom-1"); },
                                        () -> { executedCount.incrementAndGet(); return "c"; },
                                        () -> { throw new RuntimeException("boom-2"); },
                                        () -> { executedCount.incrementAndGet(); return "e"; }
                                ), 500, TimeUnit.MILLISECONDS));
                        // 全部 5 个 task 都必须执行过
                        assertEquals(3, executedCount.get());
                        // 异常是聚合的：2 个失败 → 1 主异常 + 1 suppressed
                        assertEquals(2, countChain(ex),
                                "invokeInline 必须聚合所有失败为单个 CordisException + suppressed");
                        return "ok";
                    },
                    () -> "b"
            );
            executor.invokeAll(outer, 2, TimeUnit.SECONDS);
        } finally {
            executor.close();
        }
    }

    private static int countChain(Throwable t) {
        int n = 1;
        for (Throwable s : t.getSuppressed()) {
            n += countChain(s);
        }
        return n;
    }

    @Test
    void dispatcherCreationAfterDispose() throws Exception {
        Context ctx = new Context();
        Method create = Context.class.getDeclaredMethod("dispatcherOrCreate");
        create.setAccessible(true);
        ctx.dispose();
        InvocationTargetException e = assertThrows(InvocationTargetException.class,
                () -> create.invoke(ctx));
        assertTrue(e.getCause() instanceof CordisException, String.valueOf(e.getCause()));
    }

    @Test
    void inlineDispatchErrorDoesNotSkipTasks() {
        DispatchExecutor executor = new DispatchExecutor();
        AtomicBoolean secondRan = new AtomicBoolean();
        try {
            executor.invokeAll(List.of(() -> {
                assertThrows(AssertionError.class, () -> executor.invokeAll(List.of(
                        () -> {
                            throw new AssertionError("task-boom");
                        },
                        () -> {
                            secondRan.set(true);
                            return null;
                        }), 2, TimeUnit.SECONDS));
                return null;
            }), 5, TimeUnit.SECONDS);
            assertTrue(secondRan.get(), "嵌套分发的 Error 不能跳过后续任务");
        } finally {
            executor.close();
        }
    }

    /** 并行路径与内联路径一致：Error 原样透传，其余 task 失败作为 suppressed */
    @Test
    void parallelDispatchPreservesError() {
        DispatchExecutor executor = new DispatchExecutor(DispatchConfig.small(2, 2, 8));
        AtomicBoolean lastRan = new AtomicBoolean();
        try {
            AssertionError thrown = assertThrows(AssertionError.class,
                    () -> executor.invokeAll(List.of(
                            () -> { throw new IllegalStateException("biz"); },
                            () -> { throw new AssertionError("fatal"); },
                            () -> { lastRan.set(true); return "ok"; }
                    ), 2, TimeUnit.SECONDS));
            assertEquals("fatal", thrown.getMessage());
            assertTrue(lastRan.get(), "单个 task 抛 Error 不得阻断其余 task");
            assertEquals(1, thrown.getSuppressed().length,
                    "非 Error 失败应聚合为 suppressed");
        } finally {
            executor.close();
        }
    }
}
