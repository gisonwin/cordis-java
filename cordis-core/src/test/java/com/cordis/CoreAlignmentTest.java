package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreAlignmentTest {

    @Test
    void internalErrorEventBubblesFromFailingListener() {
        Context root = new Context();
        try {
            List<Throwable> seen = new ArrayList<>();
            root.on(Context.INTERNAL_ERROR_EVENT, e -> seen.add((Throwable) e));

            Context child = root.derive("child");
            child.on("x", payload -> {
                throw new IllegalStateException("boom");
            });

            assertThrows(IllegalStateException.class, () -> child.emit("x", null));
            assertFalse(seen.isEmpty());
            assertEquals("boom", seen.get(0).getMessage());
        } finally {
            root.dispose();
        }
    }

    @Test
    void serviceKeyAndRefTrackReplacementByIdentity() {
        Context root = new Context();
        try {
            ServiceKey<String> db = ServiceKey.of("db", String.class);
            root.provide(db, "v1");

            ServiceRef<String> ref = root.access(db);
            assertTrue(ref.present());
            assertEquals("v1", ref.get());
            assertEquals("v1", root.resolve(db));
            long initialVersion = ref.version();

            List<Object> seen = new ArrayList<>();
            ref.onChange(r -> seen.add(r.getOptional().orElse(null)));

            root.provide(db, "v2");
            assertEquals("v2", ref.get());
            assertEquals(List.of("v2"), seen);
            assertTrue(ref.version() > initialVersion);

            root.withdraw(db);
            assertFalse(ref.present());
            assertEquals(2, seen.size());
            assertEquals(Optional.empty(), ref.getOptional());

            root.provide(db, "v3");
            assertEquals("v3", ref.get());
            assertEquals(3, seen.size());

            ref.close();
            int seenAfterClose = seen.size();
            root.provide(db, "v4");
            assertEquals(seenAfterClose, seen.size());
            assertTrue(ref.isClosed());
        } finally {
            root.dispose();
        }
    }

    @Test
    void serviceRefAutoClosesWithOwnerContext() {
        Context root = new Context();
        try {
            ServiceKey<String> key = ServiceKey.of("svc", String.class);
            root.provide(key, "a");
            Context child = root.derive("child");
            ServiceRef<String> ref = child.access(key);
            assertTrue(ref.present());

            List<String> seen = new ArrayList<>();
            ref.onChange(r -> seen.add(r.getOptional().map(String::valueOf).orElse("none")));
            child.dispose();
            assertTrue(ref.isClosed());

            root.provide(key, "b");
            assertTrue(seen.isEmpty());
        } finally {
            root.dispose();
        }
    }

    @Test
    void reactiveInjectRerunsAndCleansUpOnDependencyChanges() {
        Context root = new Context();
        try {
            List<String> log = new ArrayList<>();
            Injection injection = root.inject(List.of("db"), ctx -> {
                String value = ctx.resolve("db");
                log.add("mount:" + value);
                ctx.effect("cleanup", () -> log.add("cleanup:" + value));
            });

            // 依赖未满足时保持 pending
            assertEquals(null, injection.scope());
            assertTrue(log.isEmpty());

            root.provide("db", "v1");
            assertTrue(injection.scope() != null);
            assertEquals("v1", injection.scope().resolve("db"));
            assertEquals(1, injection.generation());
            assertEquals(List.of("mount:v1"), log);

            // 服务替换：旧回调 effect 先撤销，再以新实例重跑
            root.provide("db", "v2");
            assertEquals(2, injection.generation());
            assertEquals("v2", injection.scope().resolve("db"));
            assertEquals(List.of("mount:v1", "cleanup:v1", "mount:v2"), log);

            // 依赖消失：撤销当前作用域
            root.withdraw("db");
            assertEquals(null, injection.scope());
            assertEquals(List.of("mount:v1", "cleanup:v1", "mount:v2", "cleanup:v2"), log);

            // 显式停止后不再重跑
            injection.dispose();
            root.provide("db", "v3");
            assertEquals(null, injection.scope());
            assertEquals(List.of("mount:v1", "cleanup:v1", "mount:v2", "cleanup:v2"), log);
        } finally {
            root.dispose();
        }
    }

    @Test
    void reactiveInjectWaitsForAllDependenciesAndRecovers() {
        Context root = new Context();
        try {
            List<String> log = new ArrayList<>();
            Injection injection = root.inject(List.of("a", "b"), ctx -> {
                String a = ctx.resolve("a");
                String b = ctx.resolve("b");
                log.add(a + "+" + b);
                ctx.effect("undo", () -> log.add("undo:" + a));
            });

            root.provide("a", "A1");
            assertTrue(log.isEmpty());
            assertEquals(null, injection.scope());

            root.provide("b", "B1");
            assertEquals(List.of("A1+B1"), log);
            assertTrue(injection.scope() != null);

            root.withdraw("a");
            assertEquals(List.of("A1+B1", "undo:A1"), log);
            assertEquals(null, injection.scope());

            root.provide("a", "A2");
            assertEquals(List.of("A1+B1", "undo:A1", "A2+B1"), log);
            assertEquals(2, injection.generation());
        } finally {
            root.dispose();
        }
    }

    private static final class ValuePlugin implements Plugin {
        final String id;
        final String value;
        final List<String> log;

        ValuePlugin(String id, String value, List<String> log) {
            this.id = id;
            this.value = value;
            this.log = log;
        }

        @Override
        public String name() {
            return "value";
        }

        @Override
        public List<String> provides() {
            return List.of("value");
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("value", value);
            ctx.effect("undo", () -> log.add("dispose:" + id));
        }
    }

    @Test
    void forksAreIndependentInstancesKeyedByIdentity() {
        List<String> log = new ArrayList<>();
        Context root = new Context();
        try {
            Fork first = root.fork(new ValuePlugin("first", "v1", log));
            Fork second = root.fork(new ValuePlugin("second", "v2", log));

            assertEquals(2, root.children().size());
            assertEquals("v1", first.context().resolve("value"));
            assertEquals("v2", second.context().resolve("value"));
            assertTrue(first.isActive());
            assertTrue(second.isActive());

            first.dispose();
            assertTrue(first.isDisposed());
            assertFalse(first.isActive());
            assertEquals(List.of("dispose:first"), log);
            assertTrue(second.isActive());
            assertEquals("v2", second.context().resolve("value"));
            assertEquals(1, root.children().size());

            // 更新复用 Context 身份并替换实现
            Context identity = second.context();
            second.update(new ValuePlugin("second-v2", "v2-new", log));
            assertSame(identity, second.context());
            assertEquals("v2-new", second.context().resolve("value"));
            assertEquals(List.of("dispose:first", "dispose:second"), log);
        } finally {
            root.dispose();
        }
        assertEquals(List.of("dispose:first", "dispose:second", "dispose:second-v2"), log);
    }

    @Test
    void forkUpdateFailureRestoresPreviousPlugin() {
        Context root = new Context();
        try {
            List<String> log = new ArrayList<>();
            Fork fork = root.fork(new ValuePlugin("old", "old-value", log));

            Plugin broken = new Plugin() {
                @Override
                public String name() {
                    return "broken";
                }

                @Override
                public void apply(Context ctx) {
                    ctx.effect("partial", () -> log.add("dispose:partial"));
                    throw new IllegalStateException("boom");
                }
            };

            assertThrows(CordisException.class, () -> fork.update(broken));
            assertTrue(fork.isActive());
            assertEquals("old-value", fork.context().resolve("value"));
            assertTrue(log.contains("dispose:partial"));
            assertEquals(1, root.children().size());
        } finally {
            root.dispose();
        }
    }

    @Test
    void forkAsyncWaitsForApplyAsyncAndCleansUpOnFailure() throws Exception {
        Context root = new Context();
        try {
            CompletableFuture<Void> gate = new CompletableFuture<>();
            AtomicBoolean cleaned = new AtomicBoolean();
            Plugin asyncPlugin = new Plugin() {
                @Override
                public String name() {
                    return "async";
                }

                @Override
                public List<String> provides() {
                    return List.of("async-service");
                }

                @Override
                public void apply(Context ctx) {
                    // 仅异步路径使用
                }

                @Override
                public CompletionStage<Void> applyAsync(Context ctx) {
                    return gate.thenRun(() -> {
                        ctx.provide("async-service", "ready");
                        ctx.effect("cleanup", () -> cleaned.set(true));
                    });
                }
            };

            CompletableFuture<Fork> future = root.forkAsync(asyncPlugin);
            assertFalse(future.isDone());
            assertEquals(1, root.children().size());

            gate.complete(null);
            Fork fork = future.get();
            assertTrue(fork.isActive());
            assertEquals("ready", fork.context().resolve("async-service"));

            fork.disposeAsync().get();
            assertTrue(fork.isDisposed());
            assertTrue(cleaned.get());
            assertTrue(root.children().isEmpty());

            Plugin failing = new Plugin() {
                @Override
                public String name() {
                    return "failing";
                }

                @Override
                public void apply(Context ctx) {
                }

                @Override
                public CompletionStage<Void> applyAsync(Context ctx) {
                    return CompletableFuture.failedFuture(new IllegalStateException("async boom"));
                }
            };

            CompletableFuture<Fork> failed = root.forkAsync(failing);
            assertThrows(ExecutionException.class, failed::get);
            assertTrue(root.children().isEmpty());
        } finally {
            root.dispose();
        }
    }
}
