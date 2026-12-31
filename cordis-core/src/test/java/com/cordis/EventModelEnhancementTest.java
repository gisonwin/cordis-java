package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件模型增强测试：prepend/global 选项、跨 isolate 的 global 监听、异步 emit、错误通道。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EventModelEnhancementTest {

    @Test
    void prependInsertsListenerBeforeExisting() {
        Context root = new Context();
        List<String> order = new ArrayList<>();
        root.on("evt", payload -> order.add("normal-1"));
        root.on("evt", payload -> order.add("normal-2"));
        root.on("evt", payload -> order.add("prepend-0"), new EventOptions(true, false));
        root.emit("evt", "x");
        assertEquals(List.of("prepend-0", "normal-1", "normal-2"), order);
        root.dispose();
    }

    @Test
    void globalListenerReceivesAcrossIsolateBoundaryWhileNormalDoesNot() {
        Context root = new Context();
        List<String> seen = new ArrayList<>();
        root.on("evt", payload -> seen.add("root-normal"));
        root.on("evt", payload -> seen.add("root-global"), new EventOptions(false, true));
        root.onReduce("evt", payload -> "root-reduce");
        root.onReduce("evt", payload -> "root-reduce-global", new EventOptions(false, true));

        Context isolated = root.isolate("iso");
        isolated.on("evt", payload -> seen.add("iso-normal"));
        isolated.emit("evt", "x");

        assertEquals(List.of("iso-normal", "root-global"), seen,
                "普通监听不得跨 isolate，global 监听应继续向上接收");
        List<Object> results = isolated.dispatchSerial("evt", "x");
        assertEquals(List.of("root-reduce-global"), results,
                "dispatch 在 isolate 内只收集本作用域与祖先 global reducer");

        // 普通 emit 仍向上冒泡到未隔离祖先
        Context normalChild = root.derive("child");
        seen.clear();
        normalChild.emit("evt", "y");
        assertEquals(List.of("root-normal", "root-global"), seen);
        root.dispose();
    }

    @Test
    void emitAsyncRunsListenersConcurrentlyAndAggregatesFailures() throws Exception {
        Context root = new Context();
        CountDownLatch both = new CountDownLatch(2);
        AtomicInteger concurrentMax = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();
        root.onError(errors::add);
        root.on("async", payload -> {
            int now = active.incrementAndGet();
            concurrentMax.accumulateAndGet(now, Math::max);
            both.countDown();
            try {
                both.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            active.decrementAndGet();
        });
        root.on("async", payload -> {
            int now = active.incrementAndGet();
            concurrentMax.accumulateAndGet(now, Math::max);
            both.countDown();
            try {
                both.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            active.decrementAndGet();
        });
        root.emitAsync("async", "x").get(2, TimeUnit.SECONDS);
        assertTrue(concurrentMax.get() >= 2, "异步 emit 应并发执行监听器");

        List<String> ran = new ArrayList<>();
        root.on("fail", payload -> {
            throw new IllegalStateException("boom");
        });
        root.on("fail", payload -> ran.add("second"));
        CompletableFuture<Void> failed = root.emitAsync("fail", "x");
        CompletionException thrown = assertThrows(CompletionException.class,
                () -> failed.join());
        assertTrue(thrown.getCause().getMessage().contains("boom"),
                thrown.getCause().getMessage());
        assertTrue(ran.contains("second"), "单个异步监听失败不应阻断其余监听");
        assertTrue(errors.stream().anyMatch(e -> "boom".equals(e.getMessage())),
                "异步监听失败应进入统一错误通道");

        // 多个异步监听失败：每个失败都分别进入错误通道，future 异常聚合
        List<String> multiErrors = new ArrayList<>();
        root.onError(err -> multiErrors.add(String.valueOf(err.getMessage())));
        root.on("multi", payload -> {
            throw new IllegalStateException("one");
        });
        root.on("multi", payload -> {
            throw new IllegalStateException("two");
        });
        assertThrows(CompletionException.class, () -> root.emitAsync("multi", "x").join());
        assertTrue(multiErrors.contains("one") && multiErrors.contains("two"),
                multiErrors.toString());
        root.dispose();
    }

    @Test
    void emitAsyncTypedFiltersByTypeAndPropagatesGlobal() throws Exception {
        Context root = new Context();
        List<String> seen = new ArrayList<>();
        root.onTyped("typed", Object.class, msg -> seen.add("root-object"));
        root.onTyped("typed", String.class, msg -> seen.add("root-string"), new EventOptions(false, true));
        Context iso = root.isolate("iso");
        iso.onTyped("typed", String.class, msg -> seen.add("iso-string"));

        CompletableFuture<Void> future = iso.emitAsyncTyped("typed", "hello");
        future.get(2, TimeUnit.SECONDS);
        assertTrue(seen.contains("iso-string"));
        assertFalse(seen.contains("root-object"), "非 global 的祖先监听不得跨 isolate");
        assertTrue(seen.contains("root-string"));
        root.dispose();
    }

    @Test
    void synchronousListenerFailuresRouteToErrorChannelAndStillThrow() {
        Context root = new Context();
        List<Throwable> errors = new ArrayList<>();
        root.onError(errors::add);
        Context child = root.derive("child");
        child.on("boom", payload -> {
            throw new IllegalStateException("sync-boom");
        });
        assertThrows(RuntimeException.class, () -> child.emit("boom", null));
        assertTrue(errors.stream().anyMatch(e -> e instanceof IllegalStateException
                && "sync-boom".equals(e.getMessage())), errors.toString());

        // 错误监听器自身异常不影响 emit/emitAsync
        root.onError(err -> {
            throw new IllegalStateException("error-listener-boom");
        });
        child.on("ok", payload -> {
        });
        child.emit("ok", null);

        // dispatch reducer 失败同样进入错误通道
        child.onReduce("disp", payload -> {
            throw new IllegalStateException("dispatch-boom");
        });
        assertThrows(CordisException.class, () -> child.dispatchSerial("disp", null));
        assertTrue(errors.stream().anyMatch(e -> e.getMessage() != null
                && e.getMessage().contains("Dispatch handler #0 failed")), errors.toString());
        root.dispose();
    }
}
