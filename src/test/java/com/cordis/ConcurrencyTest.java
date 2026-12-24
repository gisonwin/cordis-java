package com.cordis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 并发安全测试：多个线程同时 provide / resolve / effect / dispose 不崩溃、不泄漏。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ConcurrencyTest {

    @Test
    void concurrentProvideResolveIsSafe() throws Exception {
        Context root = new Context();
        int threads = 16;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            Context child = root.derive("t" + id + "-" + i);
                            child.provide("svc-" + id, "v" + i);
                            child.resolve("svc-" + id);
                        }
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, errors.get());
        assertEquals(threads * perThread, root.children().size());
    }

    @Test
    void concurrentEffectDisposeIsSafe() throws Exception {
        Context root = new Context();
        int threads = 8;
        int perThread = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger disposed = new AtomicInteger();
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());

        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < perThread; i++) {
                            root.effect("e", disposed::incrementAndGet);
                            if (i % 10 == 0) {
                                root.effects().disposeOwner("nonexistent");
                            }
                        }
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                });
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(failures.isEmpty(), "并发 effect 注册不应抛异常: " + failures);
        assertEquals(threads * perThread, root.effects().size());

        // 最终 dispose 应全部撤销
        root.dispose();
        assertEquals(threads * perThread, disposed.get());
    }

    @Test
    void concurrentSubscribeKeepsEvents() throws Exception {
        EventBus bus = new EventBus();
        int threads = 8;
        int loops = 300;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger lost = new AtomicInteger();

        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < loops; i++) {
                            java.util.concurrent.atomic.AtomicBoolean called =
                                    new java.util.concurrent.atomic.AtomicBoolean();
                            Runnable unsub = bus.on("churn", p -> called.set(true));
                            bus.emitLocal("churn", "x");
                            if (!called.get()) {
                                lost.incrementAndGet();
                            }
                            unsub.run();
                            unsub.run(); // 退订必须幂等
                        }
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
        assertEquals(0, lost.get(), "并发注册后的事件不得因退订清理竞争而丢失");
    }

    /** 同一 handler 重复注册时，退订句柄必须只撤销自己对应的那次注册 */
    @Test
    void unsubscribeIsPerRegistration() throws Exception {
        Context root = new Context();
        java.lang.reflect.Field field = Context.class.getDeclaredField("eventBus");
        field.setAccessible(true);
        EventBus bus = (EventBus) field.get(root);

        java.util.Set<EqualHandler> identitySeen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        EqualHandler first = new EqualHandler("same", identitySeen);
        EqualHandler second = new EqualHandler("same", identitySeen);
        assertEquals(first, second, "前置条件：两个 handler 实例值相等但不是同一对象");
        assertFalse(first == second);

        Runnable unsubFirst = bus.on("evt", first);
        Runnable unsubSecond = bus.on("evt", second);
        unsubFirst.run();
        root.emit("evt", "x");
        assertFalse(identitySeen.contains(first), "第一个注册应已退订");
        assertTrue(identitySeen.contains(second), "第二个注册不应被误删");

        identitySeen.clear();
        unsubSecond.run();
        root.emit("evt", "x");
        assertEquals(0, identitySeen.size(), "全部退订后不应再有监听触发");
    }

    private record EqualHandler(String tag, java.util.Set<EqualHandler> seen)
            implements java.util.function.Consumer<Object> {
        @Override
        public void accept(Object payload) {
            seen.add(this);
        }
    }

    @Test
    void concurrentDisposeKeepsEffects() throws Exception {
        for (int round = 0; round < 20; round++) {
            Context root = new Context();
            AtomicInteger registered = new AtomicInteger();
            AtomicInteger undone = new AtomicInteger();
            int threads = 4;
            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch start = new CountDownLatch(1);

            try {
                for (int t = 0; t < threads; t++) {
                    pool.submit(() -> {
                        try {
                            start.await();
                            while (!root.isDisposed()) {
                                try {
                                    root.effect("e", undone::incrementAndGet);
                                    registered.incrementAndGet();
                                } catch (com.cordis.exception.CordisException expected) {
                                    break;
                                }
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                pool.submit(() -> {
                    try {
                        start.await();
                        Thread.yield();
                        root.dispose();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
            assertEquals(registered.get(), undone.get(),
                    "已注册的 effect 必须全部被 dispose 回收，不能因并发漏撤销");
        }
    }

    @Test
    void concurrentPluginServiceResolveIsSafe() throws Exception {
        Context root = new Context();
        Plugin provider = new Plugin() {
            public String name() {
                return "provider";
            }

            public List<String> provides() {
                return List.of("pluginSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("pluginSvc", "P");
            }
        };
        new PluginResolver(root).register(provider).resolve();

        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            if (!"P".equals(root.resolve("pluginSvc"))) {
                                errors.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, errors.get(), "并发解析插件服务不应失败（定位器快照需无锁可见）");
    }

    @Test
    void resolveIgnoresResolverLock() throws Exception {
        Context root = new Context();
        Plugin provider = new Plugin() {
            public String name() {
                return "lockProvider";
            }

            public List<String> provides() {
                return List.of("lockSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("lockSvc", "P");
            }
        };
        PluginResolver resolver = new PluginResolver(root).register(provider).resolve();

        java.lang.reflect.Field field = PluginResolver.class.getDeclaredField("lock");
        field.setAccessible(true);
        java.util.concurrent.locks.ReentrantLock resolverLock =
                (java.util.concurrent.locks.ReentrantLock) field.get(resolver);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            resolverLock.lock();
            try {
                java.util.concurrent.Future<String> future = pool.submit(() -> root.resolve("lockSvc"));
                assertEquals("P", future.get(5, TimeUnit.SECONDS),
                        "插件服务解析不得等待 Resolver 全局锁");
            } finally {
                resolverLock.unlock();
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void isolatedChildIsFullyPublished() throws Exception {
        Context root = new Context();
        root.provide("shared", "ROOT");
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        List<String> violations = new java.util.concurrent.CopyOnWriteArrayList<>();
        Thread observer = new Thread(() -> {
            while (running.get()) {
                for (Context child : root.children()) {
                    if (child.resolveOptional("shared").isPresent()) {
                        violations.add(child.name());
                    }
                }
            }
        }, "isolate-observer");
        observer.start();
        try {
            for (int i = 0; i < 2000; i++) {
                root.isolate("iso-" + i);
            }
        } finally {
            running.set(false);
            observer.join(5000);
        }
        assertFalse(observer.isAlive(), "observer thread alive");
        assertTrue(violations.isEmpty(),
                "经 children() 观察到的隔离作用域不得看到父服务: " + violations);
    }
}
