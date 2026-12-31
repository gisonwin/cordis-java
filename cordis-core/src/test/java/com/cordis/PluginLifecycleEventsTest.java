package com.cordis;

import com.cordis.exception.CordisException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插件生命周期状态、事件与统一错误通道测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class PluginLifecycleEventsTest {

    private static Plugin plugin(String name, List<String> inject, List<String> provides) {
        return new Plugin() {
            public String name() {
                return name;
            }

            public List<String> inject() {
                return inject;
            }

            public List<String> provides() {
                return provides;
            }

            public void apply(Context ctx) {
                for (String service : provides) {
                    ctx.provide(service, name + ":" + service);
                }
            }
        };
    }

    @Test
    void statesEventsAndUnifiedErrorsFollowLifecycle() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> errors = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onRegistered(String pluginName, Plugin plugin) {
                events.add("registered:" + pluginName);
            }

            @Override
            public void onStateChanged(String pluginName, PluginState from, PluginState to) {
                events.add("state:" + pluginName + ":" + from + "->" + to);
            }

            @Override
            public void onReplaced(String pluginName, Plugin previous, Plugin replacement) {
                events.add("replaced:" + pluginName + ":" + previous.name() + "->" + replacement.name());
            }

            @Override
            public void onUnloaded(String pluginName, Plugin previous) {
                events.add("unloaded:" + pluginName);
            }

            @Override
            public void onError(String pluginName, Throwable error) {
                errors.add(pluginName + ":" + error.getMessage());
            }
        });

        assertEquals(PluginState.UNREGISTERED, resolver.stateOf("missing"));
        assertNull(resolver.failureOf("missing"));

        Plugin provider = plugin("provider", List.of("ext"), List.of("svc"));
        Plugin consumer = plugin("consumer", List.of("svc"), List.of());
        Plugin pending = plugin("pending", List.of("never"), List.of());
        resolver.register(provider).register(consumer).register(pending);
        assertEquals(PluginState.PENDING, resolver.stateOf("provider"));
        assertEquals(PluginState.PENDING, resolver.stateOf("consumer"));
        assertEquals(PluginState.PENDING, resolver.stateOf("pending"));
        assertTrue(events.contains("registered:provider"));
        assertTrue(events.contains("state:provider:UNREGISTERED->PENDING"), events.toString());
        assertTrue(events.contains("state:consumer:UNREGISTERED->PENDING"), events.toString());
        long stateEventsBeforeResolve = events.stream()
                .filter(e -> e.startsWith("state:")).count();

        resolver.resolve();
        assertEquals(stateEventsBeforeResolve, events.stream()
                        .filter(e -> e.startsWith("state:")).count(),
                "依赖未满足时保持 pending，不应产生新的状态迁移: " + events);

        root.provide("ext", "E");
        assertEquals(PluginState.ACTIVE, resolver.stateOf("provider"));
        assertEquals(PluginState.ACTIVE, resolver.stateOf("consumer"));
        assertEquals(PluginState.PENDING, resolver.stateOf("pending"));
        assertTrue(events.contains("state:provider:PENDING->LOADING"), events.toString());
        assertTrue(events.contains("state:provider:LOADING->ACTIVE"), events.toString());
        assertTrue(events.contains("state:consumer:PENDING->LOADING"), events.toString());
        assertTrue(events.contains("state:consumer:LOADING->ACTIVE"), events.toString());
        assertTrue(resolver.states().containsKey("provider"));
        assertEquals(PluginState.ACTIVE, resolver.states().get("provider"));

        // 激活失败：进入 FAILED，记录原因并上报统一错误通道
        Plugin broken = new Plugin() {
            public String name() {
                return "broken";
            }

            public List<String> provides() {
                return List.of("brokenSvc");
            }

            public void apply(Context ctx) {
                ctx.provide("brokenSvc", "B");
                throw new IllegalStateException("broken-apply");
            }
        };
        resolver.register(broken);
        assertThrows(CordisException.class, resolver::resolve);
        assertEquals(PluginState.FAILED, resolver.stateOf("broken"));
        assertNotNull(resolver.failureOf("broken"));
        assertTrue(resolver.failureOf("broken").getMessage().contains("Failed to apply plugin"));
        assertTrue(events.contains("state:broken:PENDING->LOADING"), events.toString());
        assertTrue(events.contains("state:broken:LOADING->FAILED"), events.toString());
        assertTrue(errors.stream().anyMatch(e -> e.startsWith("broken:")), errors.toString());
        assertTrue(resolver.states().containsKey("broken"));

        // 用 replaceOrRollback 换成正常实现：FAILED -> ACTIVE，清除失败原因
        Plugin fixed = plugin("broken", List.of(), List.of("brokenSvc"));
        resolver.replaceOrRollback("broken", fixed);
        assertEquals(PluginState.ACTIVE, resolver.stateOf("broken"));
        assertNull(resolver.failureOf("broken"));
        assertTrue(events.stream().anyMatch(e -> e.startsWith("replaced:broken:")), events.toString());
        assertTrue(events.contains("state:broken:FAILED->LOADING"), events.toString());
        assertTrue(events.contains("state:broken:LOADING->ACTIVE"), events.toString());

        // 卸载提供者：级联撤销消费者，状态迁移并通知 unloaded
        resolver.unload("provider");
        assertEquals(PluginState.UNREGISTERED, resolver.stateOf("provider"));
        assertEquals(PluginState.PENDING, resolver.stateOf("consumer"));
        assertFalse(resolver.isActivated("consumer"));
        assertTrue(events.contains("state:provider:ACTIVE->UNLOADING"), events.toString());
        assertTrue(events.contains("state:provider:UNLOADING->UNREGISTERED"), events.toString());
        assertTrue(events.contains("state:consumer:ACTIVE->UNLOADING"), events.toString());
        assertTrue(events.contains("state:consumer:UNLOADING->PENDING"), events.toString());
        assertTrue(events.contains("unloaded:provider"), events.toString());

        // 监听器异常不阻断核心流程，并进入错误通道
        List<String> listenerErrors = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onStateChanged(String pluginName, PluginState from, PluginState to) {
                throw new IllegalStateException("listener-boom");
            }

            @Override
            public void onError(String pluginName, Throwable error) {
                listenerErrors.add(error.getMessage());
            }
        });
        Plugin extra = plugin("extra", List.of(), List.of());
        resolver.register(extra).resolve();
        assertEquals(PluginState.ACTIVE, resolver.stateOf("extra"));
        assertTrue(listenerErrors.contains("listener-boom"), listenerErrors.toString());

        resolver.close();
        root.dispose();
    }

    @Test
    void replaceWithMissingDependenciesEmitsReplacedAndPendingState() {
        Context root = new Context();
        PluginResolver resolver = new PluginResolver(root);
        List<String> events = new CopyOnWriteArrayList<>();
        resolver.onLifecycle(new LifecycleListener() {
            @Override
            public void onStateChanged(String pluginName, PluginState from, PluginState to) {
                events.add("state:" + pluginName + ":" + from + "->" + to);
            }

            @Override
            public void onReplaced(String pluginName, Plugin previous, Plugin replacement) {
                events.add("replaced:" + pluginName + ":" + previous.name() + "->"
                        + replacement.name());
            }
        });
        resolver.register(plugin("p", List.of(), List.of("svc"))).resolve();
        assertEquals(PluginState.ACTIVE, resolver.stateOf("p"));

        Plugin pendingReplacement = new Plugin() {
            public String name() {
                return "p";
            }

            public List<String> inject() {
                return List.of("missing");
            }

            public List<String> provides() {
                return List.of("svc");
            }

            public void apply(Context ctx) {
            }
        };
        resolver.replace("p", pendingReplacement);
        assertEquals(PluginState.PENDING, resolver.stateOf("p"));
        assertNull(resolver.failureOf("p"));
        assertTrue(events.contains("state:p:ACTIVE->UNLOADING"), events.toString());
        assertTrue(events.contains("state:p:UNLOADING->PENDING"), events.toString());
        assertTrue(events.stream().anyMatch(e -> e.startsWith("replaced:p:")),
                "即使新实现依赖缺失回落 pending，也应通知 replaced 事件: " + events);
        resolver.close();
        root.dispose();
    }
}
