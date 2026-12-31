package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异步 effect、作用域任务/取消令牌、分发超时与取消测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class AsyncEffectAndTaskTest {

    @Test
    void asyncEffectIsAwaitedOnDisposeInLifoOrder() throws Exception {
        Context root = new Context();
        List<String> log = new ArrayList<>();
        CountDownLatch release = new CountDownLatch(1);
        root.effect("sync-1", () -> log.add("sync-1"));
        root.effectAsync("async-2", () -> CompletableFuture.runAsync(() -> {
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.add("async-2");
        }));
        root.effect("sync-3", () -> log.add("sync-3"));

        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        releaser.start();

        root.dispose();
        assertEquals(List.of("sync-3", "async-2", "sync-1"), log,
                "异步 effect 必须等待完成并保持 LIFO 顺序");
        releaser.join(2_000);
        assertTrue(root.isDisposed());
    }

    @Test
    void taskRunsOnScopedExecutorAndTracksCompletion() throws Exception {
        Context root = new Context();
        ExecutorService executor = root.executor();
        assertNotNull(executor);
        CompletableFuture<Integer> future = root.task(() -> 42);
        assertEquals(42, future.get(2, TimeUnit.SECONDS));

        CompletableFuture<String> async = root.taskAsync(
                () -> CompletableFuture.supplyAsync(() -> "async-ok", root.executor()));
        assertEquals("async-ok", async.get(2, TimeUnit.SECONDS));

        root.dispose();
        assertTrue(executor.isShutdown(), "dispose 应关闭作用域任务执行器");
        assertThrows(CordisException.class, () -> root.task(() -> 1));
    }

    @Test
    void disposeCancelsTokenAndWaitsOrCancelsActiveTasks() throws Exception {
        Context root = new Context();
        root.taskTerminationTimeout(150);
        CancelToken token = root.cancelToken();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        token.onCancel(cancelled::countDown);
        CompletableFuture<String> graceful = root.taskAsync(() -> CompletableFuture.supplyAsync(() -> {
            started.countDown();
            try {
                token.cancelled().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                return "error";
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "stopped";
        }, root.executor()));

        // 一个忽略取消/不响应中断的任务，验证超时后强制取消且 dispose 有界
        CompletableFuture<String> stubborn = root.task(() -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
            return "late";
        });

        assertTrue(started.await(2, TimeUnit.SECONDS));
        long begin = System.nanoTime();
        root.dispose();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);

        assertTrue(token.isCancelled());
        assertTrue(elapsedMs < 2_000, "dispose 等待任务应有界，实际 " + elapsedMs + "ms");
        assertTrue(graceful.isDone(), "响应取消的任务应完成或取消");
        assertTrue(stubborn.isCancelled() || stubborn.isDone());
        assertTrue(root.cancelToken().isCancelled());
    }

    @Test
    void dispatchSerialTimeoutCancelsSlowHandler() {
        Context root = new Context();
        AtomicBoolean interrupted = new AtomicBoolean();
        root.onReduce("slow", payload -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return "done";
        });
        long begin = System.nanoTime();
        CordisException timeout = assertThrows(CordisException.class,
                () -> root.dispatchSerial("slow", "x", 60L));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        assertTrue(timeout.getMessage().contains("timed out"), timeout.getMessage());
        assertTrue(elapsedMs < 1_000, "超时应及时中止慢 handler，实际 " + elapsedMs + "ms");
        root.dispose();
    }

    @Test
    void dispatchWaterfallAndBailRespectCancellationToken() throws Exception {
        Context root = new Context();
        root.onReduce("chain", payload -> payload + ":1");
        root.onReduce("chain", payload -> payload + ":2");
        assertEquals("x:1:2", root.dispatchWaterfall("chain", "x", 2_000));
        assertEquals(List.of("a:1", "a:2"), root.dispatchSerial("chain", "a", 2_000));
        assertEquals("a:1", root.dispatchBail("chain", "a", 2_000L));

        CancelToken token = new CancelToken();
        token.cancel();
        CordisException cancelledSerial = assertThrows(CordisException.class,
                () -> root.dispatchSerial("chain", "a", 2_000, token));
        assertTrue(cancelledSerial.getMessage().contains("cancelled"), cancelledSerial.getMessage());
        CordisException cancelledWaterfall = assertThrows(CordisException.class,
                () -> root.dispatchWaterfall("chain", "a", 2_000, token));
        assertTrue(cancelledWaterfall.getMessage().contains("cancelled"));
        CordisException cancelledBail = assertThrows(CordisException.class,
                () -> root.dispatchBail("chain", "a", 2_000, token));
        assertTrue(cancelledBail.getMessage().contains("cancelled"));

        // 运行中取消：慢 handler 被中断并返回 cancelled
        CancelToken mid = new CancelToken();
        AtomicReference<Throwable> caught = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        root.onReduce("mid", payload -> {
            entered.countDown();
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "late";
        });
        Thread worker = new Thread(() -> {
            try {
                root.dispatchWaterfall("mid", "x", 5_000, mid);
            } catch (Throwable t) {
                caught.set(t);
            }
        });
        worker.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        mid.cancel();
        worker.join(2_000);
        assertFalse(worker.isAlive());
        assertNotNull(caught.get());
        assertTrue(caught.get().getMessage().contains("cancelled"), caught.get().getMessage());
        root.dispose();
    }

    @Test
    void dispatchTimeoutStillIsolatesHandlerFailuresWithinBudget() {
        Context root = new Context();
        root.onReduce("evt", payload -> {
            throw new IllegalStateException("handler-boom");
        });
        root.onReduce("evt", payload -> "ok");
        CordisException failure = assertThrows(CordisException.class,
                () -> root.dispatchSerial("evt", "x", 2_000));
        assertTrue(failure.getMessage().contains("Dispatch handler #0 failed"), failure.getMessage());
        assertThrows(CordisException.class, () -> root.dispatchBail("evt", "x", 2_000));
        root.dispose();
    }
}
