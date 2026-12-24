package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** serial、parallel、waterfall、bail 四种事件分发模式测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EventDispatchModesTest {

    @Test
    void serialRunsHandlersInOrder() {
        Context root = new Context();
        StringBuilder order = new StringBuilder();
        root.onReduce("e", p -> { order.append("1"); return "r1"; });
        root.onReduce("e", p -> { order.append("2"); return "r2"; });

        List<Object> results = root.dispatchSerial("e", "x");

        assertEquals("12", order.toString());
        assertEquals(List.of("r1", "r2"), results);
    }

    @Test
    void parallelRunsAllHandlers() {
        Context root = new Context();
        AtomicInteger count = new AtomicInteger();
        for (int i = 0; i < 8; i++) {
            root.onReduce("e", p -> {
                count.incrementAndGet();
                return p;
            });
        }

        List<Object> results = root.dispatchParallel("e", "v");

        assertEquals(8, count.get());
        assertEquals(8, results.size());
        assertTrue(results.stream().allMatch("v"::equals));
    }

    @Test
    void waterfallChainsResults() {
        Context root = new Context();
        root.onReduce("e", p -> (Integer) p + 1);
        root.onReduce("e", p -> (Integer) p * 2);
        root.onReduce("e", p -> (Integer) p - 3);

        Object result = root.dispatchWaterfall("e", 5);

        assertEquals(9, result); // (5+1)*2-3 = 12-3 = 9
    }

    @Test
    void bailStopsAtFirstNonNull() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> { calls.incrementAndGet(); return null; });
        root.onReduce("e", p -> { calls.incrementAndGet(); return "FOUND"; });
        root.onReduce("e", p -> { calls.incrementAndGet(); return "NEVER"; });

        Object result = root.dispatchBail("e", "x");

        assertEquals("FOUND", result);
        assertEquals(2, calls.get());
    }

    @Test
    void serialIsolatesFailingHandler() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> {
            calls.incrementAndGet();
            return "a";
        });
        root.onReduce("e", p -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        });
        root.onReduce("e", p -> {
            calls.incrementAndGet();
            return "c";
        });

        CordisException ex = assertThrows(CordisException.class, () -> root.dispatchSerial("e", "x"));

        assertEquals(3, calls.get());
        assertTrue(ex.getMessage().contains("#1"), "应保留失败 handler 的序号: " + ex.getMessage());
        assertEquals("boom", ex.getCause().getMessage());
    }

    @Test
    void waterfallKeepsGoingWhenHandlerFails() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> (Integer) p + 1);
        root.onReduce("e", p -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        });
        root.onReduce("e", p -> {
            calls.incrementAndGet();
            return (Integer) p * 2;
        });

        CordisException ex = assertThrows(CordisException.class, () -> root.dispatchWaterfall("e", 5));

        assertEquals(2, calls.get());
        assertTrue(ex.getMessage().contains("#1"));
    }

    @Test
    void bailSkipsFailingHandlerAndReportsFailure() {
        Context root = new Context();
        root.onReduce("e", p -> {
            throw new IllegalStateException("boom");
        });
        root.onReduce("e", p -> "FOUND");

        CordisException ex = assertThrows(CordisException.class, () -> root.dispatchBail("e", "x"));

        assertTrue(ex.getMessage().contains("#0"), "失败 handler 应聚合上报: " + ex.getMessage());
    }

    /** serial 模式：handler 抛 Error（非 RuntimeException）时，后续 handler 仍应执行（best-effort） */
    @Test
    void serialContinuesPastError() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> { calls.incrementAndGet(); return "a"; });
        root.onReduce("e", p -> { calls.incrementAndGet(); throw new StackOverflowError("boom"); });
        root.onReduce("e", p -> { calls.incrementAndGet(); return "c"; });

        StackOverflowError thrown = assertThrows(StackOverflowError.class,
                () -> root.dispatchSerial("e", "x"));
        assertEquals("boom", thrown.getMessage());
        assertEquals(3, calls.get(), "handler 抛 Error 不得阻断后续 handler 执行");
    }

    /** waterfall 模式同上：Error 穿透不应阻断后续级 */
    @Test
    void waterfallContinuesPastError() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> { calls.incrementAndGet(); return (Integer) p + 1; });
        root.onReduce("e", p -> { calls.incrementAndGet(); throw new StackOverflowError("boom"); });
        root.onReduce("e", p -> { calls.incrementAndGet(); return (Integer) p * 2; });

        StackOverflowError thrown = assertThrows(StackOverflowError.class,
                () -> root.dispatchWaterfall("e", 5));
        assertEquals("boom", thrown.getMessage());
        assertEquals(3, calls.get(), "handler 抛 Error 不得阻断后续级执行");
    }

    /** bail 模式同上：Error 穿透不应阻断后续 handler 尝试（短路逻辑仍生效） */
    @Test
    void bailContinuesPastError() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> { calls.incrementAndGet(); throw new StackOverflowError("boom"); });
        root.onReduce("e", p -> { calls.incrementAndGet(); return "FOUND"; });

        StackOverflowError thrown = assertThrows(StackOverflowError.class,
                () -> root.dispatchBail("e", "x"));
        assertEquals("boom", thrown.getMessage());
        assertEquals(2, calls.get(), "handler 抛 Error 不得阻断后续 handler 尝试");
    }

    /** parallel 模式应与 serial/waterfall/bail 一致：Error 原样透传并优先作为主异常 */
    @Test
    void parallelPropagatesError() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger();
        root.onReduce("e", p -> { calls.incrementAndGet(); throw new IllegalStateException("biz"); });
        root.onReduce("e", p -> { calls.incrementAndGet(); throw new StackOverflowError("boom"); });
        root.onReduce("e", p -> { calls.incrementAndGet(); return "ok"; });

        StackOverflowError thrown = assertThrows(StackOverflowError.class,
                () -> root.dispatchParallel("e", "x"));
        assertEquals("boom", thrown.getMessage());
        assertEquals(3, calls.get(), "单个 handler 失败不得阻断其余 handler");
        assertTrue(thrown.getSuppressed().length >= 1, "其余失败应保留为 suppressed");
    }
}
