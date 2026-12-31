package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对象级 EventEmitter 测试：隔离、生命周期清理、prepend/filter、typed、异步、bailAsync、cascade。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class EventEmitterTest {

    @Test
    void emitterIsObjectScopedAndListenersFollowSubscriberLifecycle() {
        Context root = new Context();
        EventEmitter first = new EventEmitter(root);
        EventEmitter second = new EventEmitter(root);
        List<String> log = new ArrayList<>();
        first.on("evt", payload -> log.add("first"));
        second.on("evt", payload -> log.add("second"));
        first.emit("evt", "x");
        assertEquals(List.of("first"), log, "对象级事件互不串联");

        Context subscriber = root.derive("subscriber");
        first.on(subscriber, "evt", payload -> log.add("subscriber"));
        first.emit("evt", "y");
        assertEquals(List.of("first", "first", "subscriber"), log);
        subscriber.dispose();
        first.emit("evt", "z");
        assertEquals(List.of("first", "first", "subscriber", "first"),
                log, "订阅者 Context 释放后监听自动注销");

        first.close();
        assertThrows(CordisException.class, () -> first.emit("evt", "closed"));
        assertFalse(log.contains("closed"));
        root.dispose();
    }

    @Test
    void closeReleasesOwnerEffectSlot() {
        Context root = new Context();
        EventEmitter emitter = new EventEmitter(root);
        assertEquals(1, root.effects().size());
        emitter.close();
        assertEquals(0, root.effects().size(), "手动 close 应移除 owner Context 上的清理 effect");
        root.dispose();
    }

    @Test
    void ownerContextDisposalClosesEmitter() {
        Context root = new Context();
        EventEmitter emitter = root.emitter();
        List<String> log = new ArrayList<>();
        emitter.on("evt", payload -> log.add(payload.toString()));
        // 另一 Context 订阅监听，owner 释放时也应清理
        Context subscriber = root.derive("sub");
        emitter.on(subscriber, "evt", payload -> log.add("sub:" + payload));
        root.dispose();
        assertTrue(subscriber.isDisposed());
        assertThrows(CordisException.class, () -> emitter.emit("evt", "after"));
        assertTrue(log.isEmpty());
    }

    @Test
    void prependOnceTypedAndListenerErrorsRouteToOwnerErrorChannel() {
        Context root = new Context();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        root.onError(errors::add);
        EventEmitter emitter = new EventEmitter(root);
        List<String> order = new ArrayList<>();
        emitter.on("evt", payload -> order.add("normal1"));
        emitter.on("evt", payload -> order.add("prepend"), new EventOptions(true, false));
        emitter.on("evt", payload -> order.add("normal2"));
        emitter.emit("evt", "x");
        assertEquals(List.of("prepend", "normal1", "normal2"), order);

        List<String> once = new ArrayList<>();
        emitter.once("once", payload -> once.add(payload.toString()));
        emitter.emit("once", "a");
        emitter.emit("once", "b");
        assertEquals(List.of("a"), once);

        List<String> typed = new ArrayList<>();
        emitter.onTyped("typed", CharSequence.class, msg -> typed.add("seq:" + msg));
        emitter.onTyped("typed", String.class, msg -> typed.add("str:" + msg));
        emitter.emitTyped("typed", "hello");
        emitter.emitTyped("typed", 42);
        assertEquals(List.of("seq:hello", "str:hello"), typed);

        List<String> afterFailure = new ArrayList<>();
        emitter.on("bad", payload -> {
            throw new IllegalStateException("emitter-boom");
        });
        emitter.on("bad", payload -> afterFailure.add("ran"));
        assertThrows(IllegalStateException.class, () -> emitter.emit("bad", "x"));
        assertEquals(List.of("ran"), afterFailure, "单个监听器失败不阻断其余");
        assertTrue(errors.stream().anyMatch(e -> e.getMessage() != null
                && e.getMessage().contains("emitter-boom")), errors.toString());
        root.dispose();
    }

    @Test
    void filterUsesEmitSourceContextForEmitterAndGlobalEvents() {
        Context root = new Context();
        EventEmitter emitter = new EventEmitter(root);
        Context allowed = root.derive("allowed");
        Context denied = root.derive("denied");
        List<String> seen = new ArrayList<>();
        emitter.on("filtered", payload -> seen.add("filtered"),
                new EventOptions(false, false).withFilter(ctx -> ctx == allowed));
        emitter.emit(denied, "filtered", "x");
        assertEquals(List.of(), seen);
        emitter.emit(allowed, "filtered", "y");
        assertEquals(List.of("filtered"), seen);

        root.on("global", payload -> seen.add("root-filtered"),
                new EventOptions(false, false).withFilter(ctx -> ctx == allowed));
        root.emit("global", "root-source");
        denied.emit("global", "denied-source");
        allowed.emit("global", "allowed-source");
        assertEquals(List.of("filtered", "root-filtered"), seen);
        root.dispose();
    }

    @Test
    void asyncEmitAndBailAsync() throws Exception {
        Context root = new Context();
        EventEmitter emitter = new EventEmitter(root);
        CountDownLatch both = new CountDownLatch(2);
        List<String> ran = new CopyOnWriteArrayList<>();
        emitter.on("async", payload -> {
            both.countDown();
            try {
                both.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.add("a");
        });
        emitter.on("async", payload -> {
            both.countDown();
            try {
                both.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.add("b");
        });
        emitter.emitAsync("async", "x").get(2, TimeUnit.SECONDS);
        assertTrue(ran.containsAll(List.of("a", "b")), ran.toString());

        emitter.on("fail", payload -> {
            throw new IllegalStateException("async-boom");
        });
        CompletableFuture<Void> failed = emitter.emitAsync("fail", "x");
        CompletionException thrown = assertThrows(CompletionException.class, failed::join);
        assertTrue(thrown.getCause().getMessage().contains("async-boom"),
                thrown.getCause().getMessage());

        emitter.onReduce("bail", payload -> null);
        emitter.onReduce("bail", payload -> "answer:" + payload);
        assertEquals("answer:x", emitter.bail("bail", "x"));
        assertEquals("answer:y", emitter.bailAsync("bail", "y").get(2, TimeUnit.SECONDS));

        emitter.onReduce("bail-fail", payload -> {
            throw new IllegalStateException("reduce-boom");
        });
        CompletableFuture<Object> failedBail = emitter.bailAsync("bail-fail", "x");
        CompletionException bailError = assertThrows(CompletionException.class, failedBail::join);
        assertTrue(bailError.getCause().getMessage().contains("reduce-boom"));
        root.dispose();
    }

    @Test
    void bailAsyncReturnsFailedFutureWhenExecutorRejected() {
        Context root = new Context();
        EventEmitter emitter = new EventEmitter(root);
        emitter.onReduce("q", payload -> "ok");
        root.executor().shutdownNow();
        CompletableFuture<Object> future = emitter.bailAsync("q", "x");
        CompletionException thrown = assertThrows(CompletionException.class, future::join);
        assertTrue(thrown.getCause() instanceof java.util.concurrent.RejectedExecutionException,
                String.valueOf(thrown.getCause()));
        root.dispose();
    }

    @Test
    void cascadeNextChainSupportsWrappingShortCircuitAndPrependFilter() {
        Context root = new Context();
        EventEmitter emitter = new EventEmitter(root);
        Context allowed = root.derive("allowed");
        Context denied = root.derive("denied");

        emitter.onCascade("chain", (payload, next) -> "A(" + next.get() + ")");
        emitter.onCascade("chain", (payload, next) -> next.get() + "-B");
        emitter.onCascade("chain", (payload, next) -> "P(" + next.get() + ")",
                new EventOptions(true, false));
        assertEquals("P(A(x-T-B))",
                emitter.cascade("chain", "x", () -> "x-T"));
        assertEquals("P(A(x-T-B))",
                emitter.cascade(allowed, "chain", "x", () -> "x-T"));

        EventEmitter shortCircuit = new EventEmitter(root);
        shortCircuit.onCascade("c", (payload, next) -> "STOP");
        shortCircuit.onCascade("c", (payload, next) -> "never");
        assertEquals("STOP", shortCircuit.cascade("c", "x", () -> "terminal"));

        EventEmitter doubleNext = new EventEmitter(root);
        doubleNext.onCascade("c", (payload, next) -> {
            next.get();
            return next.get();
        });
        assertThrows(CordisException.class,
                () -> doubleNext.cascade("c", "x", () -> "terminal"));

        EventEmitter filtered = new EventEmitter(root);
        List<String> seen = new ArrayList<>();
        filtered.onCascade("f", (payload, next) -> {
            seen.add("cascade");
            return next.get();
        }, new EventOptions(false, false).withFilter(ctx -> ctx == allowed));
        filtered.cascade(denied, "f", "x", () -> "T");
        assertEquals(List.of(), seen);
        filtered.cascade(allowed, "f", "x", () -> "T");
        assertEquals(List.of("cascade"), seen);
        root.dispose();
    }
}
