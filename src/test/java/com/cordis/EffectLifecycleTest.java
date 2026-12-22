package com.cordis;

import com.cordis.effect.Effect;
import com.cordis.effect.EffectStack;
import com.cordis.util.Failures;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EffectStack 生命周期、并发幂等与失败隔离测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EffectLifecycleTest {

    @Test
    void effectDisposeIsIdempotentUnderConcurrency() throws Exception {
        AtomicInteger undos = new AtomicInteger();
        Effect effect = new Effect("o", "d", () -> undos.incrementAndGet());
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        effect.dispose();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, undos.get(), "Effect.dispose 必须在并发下仍严格一次");
    }

    @Test
    void disposeAllContinuesAfterFailingUndo() {
        EffectStack stack = new EffectStack();
        List<String> log = new ArrayList<>();
        stack.push("p", "a", () -> log.add("a"));
        stack.push("p", "bad", () -> {
            log.add("bad");
            throw new IllegalStateException("boom");
        });
        stack.push("p", "c", () -> log.add("c"));

        try {
            stack.disposeAll();
        } catch (RuntimeException ignored) {
            // 允许聚合抛出异常
        }
        assertEquals(List.of("c", "bad", "a"), log);
        assertTrue(stack.isEmpty());
    }

    @Test
    void failureAggregationPrefersError() {
        Throwable merged = Failures.merge(new IllegalStateException("runtime"),
                new AssertionError("error"));
        assertTrue(merged instanceof AssertionError);
        assertEquals(1, merged.getSuppressed().length);
    }
}
