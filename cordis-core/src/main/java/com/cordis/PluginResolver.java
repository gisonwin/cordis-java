package com.cordis;

import com.cordis.exception.CircularDependencyException;
import com.cordis.exception.ConfigValidationException;
import com.cordis.exception.CordisException;
import com.cordis.exception.DuplicateServiceException;
import com.cordis.util.Failures;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * PluginResolver：依赖图解析、pending 激活与响应式撤销。
 * 插件通过 inject 声明依赖、provides 声明能力；服务出现时自动激活，消失时级联撤销。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class PluginResolver implements Context.ServiceListener, AutoCloseable {

    private final Context root;
    private final Map<String, Plugin> plugins = new LinkedHashMap<>();
    private final Set<String> activated = new HashSet<>();
    private final Map<String, Context> pluginContexts = new LinkedHashMap<>();
    /** 服务名 → 已激活且声明 provides 的插件 Context（不可变快照） */
    private volatile Map<String, List<Context>> providedServices = Map.of();
    private final ReentrantLock lock = new ReentrantLock();
    /** 服务可用/不可用队列；重入时只入队，由最外层 drain。 */
    private final Deque<String> availableQueue = new ArrayDeque<>();
    private final Deque<String> unavailableQueue = new ArrayDeque<>();
    private boolean draining;

    /** 激活/替换/配置失败原因（插件仍注册但未激活） */
    private final Map<String, Throwable> failures = new LinkedHashMap<>();
    /** 过渡态（VALIDATING/LOADING/UPDATING/UNLOADING），同步操作期间仅同线程可观察 */
    private final Map<String, PluginState> transitional = new HashMap<>();
    private final CopyOnWriteArrayList<LifecycleListener> lifecycleListeners =
            new CopyOnWriteArrayList<>();

    private final Context.ServiceLocator locator = this::locateService;

    /** 开启后，插件实际 ctx.provide 的服务（即使未在 provides() 声明）也进入定位器与可用性传播 */
    private volatile boolean trackProvidedServices = false;

    public PluginResolver(Context root) {
        this.root = root;
        root.onServiceChange(this);
        root.useServiceLocator(locator);
    }

    /**
     * 以「运行时实际注册」作为服务可见性的事实来源（可选开关）。
     *
     * <p>默认关闭，保持「只有声明 provides() 的服务才对外可见」的既有语义；开启后，
     * 插件在 apply 中通过 {@code ctx.provide} 注册的服务即使未声明 {@code provides()} 也会
     * 被定位器解析到，并参与依赖可用性传播，消除「声明与注册」双源不一致。</p>
     */
    public PluginResolver trackProvidedServices(boolean enabled) {
        lock.lock();
        try {
            this.trackProvidedServices = enabled;
            rebuildProvidedServices();
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 插件对外提供的服务名（声明 provides 并集；开启追踪时再并入实际注册名） */
    private List<String> providedNames(Plugin plugin, Context ctx) {
        if (!trackProvidedServices) {
            return plugin.provides();
        }
        Set<String> names = new LinkedHashSet<>(plugin.provides());
        if (ctx != null) {
            names.addAll(ctx.localServiceNames());
        }
        return List.copyOf(names);
    }

    public PluginResolver register(Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        String name = Objects.requireNonNull(plugin.name(), "plugin.name");
        lock.lock();
        try {
            PluginState before = stateOfLocked(name);
            plugins.put(name, plugin);
            failures.remove(name);
            notifyRegistered(name, plugin);
            notifyStateChanged(name, before);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /**
     * 组件级热替换：用同名新实现替换已注册插件。
     *
     * <p>已激活插件保留原 Context 对象原地重启：撤销旧实现的全部 effect 后在同一 Context 上
     * 重新 apply/ready；其依赖者按层序原地重启以绑定新服务实例，无关插件不重建。
     * 新实现依赖不满足时插件回落 pending；apply/ready 失败时撤销部分副作用并释放旧作用域，
     * 插件保持注册但未激活，可再次 replace 或 resolve 重试。</p>
     */
    public PluginResolver replace(Plugin replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return doReplace(replacement.name(), replacement, false);
    }

    /**
     * 按插件槽位名替换插件实现。
     *
     * @throws CordisException        插件未注册
     * @throws IllegalArgumentException replacement.name() 与槽位名不一致
     */
    public PluginResolver replace(String pluginName, Plugin replacement) {
        return doReplace(pluginName, replacement, false);
    }

    /**
     * 组件级热替换（失败回滚）：与 {@link #replace(Plugin)} 相同，但已激活插件重启失败时
     * 自动在原 Context 上恢复旧实现并重启下游依赖者；失败仍抛出（此时旧版本已恢复运行）。
     * 新实现依赖不满足回落 pending 属于正常结果，不做回滚。
     */
    public PluginResolver replaceOrRollback(Plugin replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return doReplace(replacement.name(), replacement, true);
    }

    /** 按插件槽位名执行带回滚的热替换。 */
    public PluginResolver replaceOrRollback(String pluginName, Plugin replacement) {
        return doReplace(pluginName, replacement, true);
    }

    /**
     * 单插件在线配置更新：校验并基于新 options 构造新实现，再经带回滚的热替换原地生效。
     *
     * <p>仅适用于实现 {@link ConfigurablePlugin} 的插件；校验、应用失败时旧实现保持运行，
     * 不重建无关插件，Context 身份保留。</p>
     */
    public PluginResolver updateConfig(String pluginName, Map<String, Object> options) {
        Objects.requireNonNull(pluginName, "pluginName");
        Objects.requireNonNull(options, "options");
        lock.lock();
        try {
            Plugin current = plugins.get(pluginName);
            if (current == null) {
                throw new CordisException("Plugin not registered: " + pluginName);
            }
            if (!(current instanceof ConfigurablePlugin configurable)) {
                throw new CordisException("Plugin does not support config update: " + pluginName);
            }
            boolean active = activated.contains(pluginName);
            // 配置校验阶段：校验/规范化新配置，失败不改状态、仅上报错误
            setPhase(pluginName, PluginState.VALIDATING);
            Map<String, Object> validated;
            try {
                validated = validateUpdateOptions(pluginName, current, options);
            } catch (Throwable t) {
                endPhase(pluginName);
                notifyError(pluginName, t);
                throw rethrowAsRuntime(t);
            }
            endPhase(pluginName);

            if (active) {
                setPhase(pluginName, PluginState.UPDATING);
                boolean inPlace;
                try {
                    inPlace = configurable.reconfigure(validated);
                } catch (Throwable t) {
                    endPhase(pluginName);
                    notifyError(pluginName, t);
                    throw rethrowAsRuntime(t);
                }
                if (inPlace) {
                    endPhase(pluginName);
                    notifyUpdated(pluginName, current);
                    return this;
                }
                endPhase(pluginName);
            }

            Plugin replacement;
            try {
                replacement = configurable.withConfig(options);
            } catch (Throwable t) {
                notifyError(pluginName, t);
                throw rethrowAsRuntime(t);
            }
            replaceOrRollback(pluginName, replacement);
            notifyUpdated(pluginName, replacement);
            return this;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 重启插件：已激活插件保持同一 Context 重新执行 apply/ready 并重启下游依赖者；
     * 未激活（pending/failed）插件清除失败原因后尝试重新激活。
     */
    public PluginResolver restart(String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        lock.lock();
        try {
            if (root.isDisposed()) {
                throw new CordisException("Root context is disposed");
            }
            Plugin current = plugins.get(pluginName);
            if (current == null) {
                throw new CordisException("Plugin not registered: " + pluginName);
            }
            if (activated.contains(pluginName)) {
                replaceOrRollback(pluginName, current);
                notifyRestarted(pluginName);
                return this;
            }
            Throwable failure = null;
            boolean wasDraining = draining;
            draining = true;
            try {
                failures.remove(pluginName);
                try {
                    activateIfReady(current);
                } catch (Throwable t) {
                    failure = accumulate(failure, t, "Plugin activation failed");
                }
            } finally {
                draining = wasDraining;
            }
            if (!wasDraining) {
                failure = drain(failure);
            }
            if (failure != null) {
                Failures.rethrow(failure);
            }
            notifyRestarted(pluginName);
            return this;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 等待插件离开过渡态并返回稳定状态；其他线程正在执行 activate/replace/update/unload 时
     * 阻塞等待其完成后返回。timeoutMs &lt;= 0 表示无限等待。
     */
    public PluginState awaitSettled(String pluginName, long timeoutMs) {
        Objects.requireNonNull(pluginName, "pluginName");
        boolean locked = false;
        try {
            if (timeoutMs <= 0) {
                lock.lock();
                locked = true;
            } else {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (!locked) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        break;
                    }
                    locked = lock.tryLock(remaining, TimeUnit.NANOSECONDS);
                }
            }
            if (!locked) {
                throw new CordisException("Timed out waiting for plugin to settle: " + pluginName);
            }
            return stateOfLocked(pluginName);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CordisException("Interrupted waiting for plugin to settle: " + pluginName, e);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    /** 返回插件当前生命周期快照 */
    public PluginSnapshot snapshot(String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        lock.lock();
        try {
            return new PluginSnapshot(pluginName, stateOfLocked(pluginName),
                    plugins.get(pluginName), pluginContexts.get(pluginName), failures.get(pluginName));
        } finally {
            lock.unlock();
        }
    }

    private static Map<String, Object> validateUpdateOptions(String pluginName, Plugin plugin,
                                                             Map<String, Object> options) {
        ConfigSchema schema = plugin.configSchema();
        Map<String, Object> input = deepCopyMap(options);
        if (schema == null) {
            return input;
        }
        Map<String, Object> validated;
        try {
            validated = schema.validate(input);
        } catch (CordisException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConfigValidationException(
                    "Config validation failed for plugin: " + pluginName, e);
        }
        if (validated == null) {
            throw new ConfigValidationException(
                    "Config schema returned null for plugin: " + pluginName);
        }
        return deepCopyMap(validated);
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    private static RuntimeException rethrowAsRuntime(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new CordisException(t.getMessage(), t);
    }

    private PluginResolver doReplace(String pluginName, Plugin replacement, boolean rollback) {
        Objects.requireNonNull(pluginName, "pluginName");
        Objects.requireNonNull(replacement, "replacement");
        if (!pluginName.equals(replacement.name())) {
            throw new IllegalArgumentException(
                    "Replacement name mismatch: slot=" + pluginName + ", plugin=" + replacement.name());
        }
        Throwable failure = null;
        lock.lock();
        try {
            Plugin previous = plugins.get(pluginName);
            if (previous == null) {
                throw new CordisException("Plugin not registered: " + pluginName);
            }
            boolean wasDraining = draining;
            draining = true;
            try {
                if (activated.contains(pluginName)) {
                    failure = replaceActivated(pluginName, previous, replacement, rollback);
                } else {
                    // pending 插件：仅替换注册表实现，依赖就绪时立即激活
                    PluginState before = stateOfLocked(pluginName);
                    Throwable previousFailure = failures.get(pluginName);
                    plugins.put(pluginName, replacement);
                    boolean committed = false;
                    try {
                        activateIfReady(replacement);
                        committed = true;
                        if (!activated.contains(pluginName)) {
                            // 依赖仍未满足：新实现保持 pending，清掉旧失败原因
                            failures.remove(pluginName);
                            notifyStateChanged(pluginName, before);
                        }
                    } catch (Throwable t) {
                        failure = accumulate(failure, t, "Plugin activation failed");
                        if (rollback) {
                            // 旧插件本就未激活：恢复其注册表条目与失败状态
                            plugins.put(pluginName, previous);
                            if (previousFailure != null) {
                                failures.put(pluginName, previousFailure);
                            } else {
                                failures.remove(pluginName);
                            }
                            notifyStateChanged(pluginName, before);
                        }
                    }
                    if (committed) {
                        notifyReplaced(pluginName, previous, replacement);
                    }
                }
            } finally {
                draining = wasDraining;
            }
            // 重入调用（外层 drain 进行中）由最外层统一排空队列
            if (!wasDraining) {
                failure = drain(failure);
            }
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 原地替换已激活插件：保留 Context 身份，仅重启插件本体与受影响的下游依赖者。 */
    private Throwable replaceActivated(String name, Plugin previous, Plugin replacement,
                                       boolean rollback) {
        Context ctx = pluginContexts.get(name);
        if (ctx == null) {
            // 状态不一致时退化为普通替换
            PluginState before = stateOfLocked(name);
            Throwable previousFailure = failures.get(name);
            plugins.put(name, replacement);
            activated.remove(name);
            failures.remove(name);
            rebuildProvidedServices();
            try {
                activateIfReady(replacement);
                notifyReplaced(name, previous, replacement);
                notifyStateChanged(name, before);
            } catch (Throwable t) {
                if (rollback) {
                    plugins.put(name, previous);
                    if (previousFailure != null) {
                        failures.put(name, previousFailure);
                    } else {
                        failures.remove(name);
                    }
                }
                notifyStateChanged(name, before);
                return accumulate(null, t, "Plugin activation failed");
            }
            return null;
        }
        PluginState before = stateOfLocked(name);
        Throwable failure = null;
        // 先计算受影响的下游（按层序：直接依赖者在前）
        List<String> dependents = affectedDependents(name, previous, replacement);
        // 摘下旧实现发布状态，使新实现依赖检查不再命中旧服务
        plugins.put(name, replacement);
        activated.remove(name);
        pluginContexts.remove(name);
        failures.remove(name);
        rebuildProvidedServices();
        for (String service : providedNames(previous, ctx)) {
            unavailableQueue.addLast(service);
        }
        if (!dependenciesAvailable(replacement.inject())) {
            // 新实现依赖不满足：回收旧作用域，插件回落 pending，下游由队列级联撤销
            // 旧实现此前已从 activated 摘除，这里按捕获的 ACTIVE 状态补齐 UNLOADING 过渡事件
            transitional.put(name, PluginState.UNLOADING);
            notifyStateChanged(name, before);
            Throwable result = disposePluginScope(failure, name, ctx, null,
                    "Plugin deactivation failed");
            transitional.remove(name);
            notifyStateChanged(name, PluginState.UNLOADING);
            if (result != null) {
                notifyError(name, result);
            }
            notifyReplaced(name, previous, replacement);
            return result;
        }
        try {
            restartInPlace(name, ctx, replacement);
        } catch (Throwable t) {
            if (!rollback) {
                failure = accumulate(failure, t, "Plugin replace failed");
                failure = disposePluginScope(failure, name, ctx, replacement,
                        "Plugin deactivation failed");
                failures.put(name, failure);
                notifyError(name, failure);
                notifyStateChanged(name, before);
                return failure;
            }
            // 在同一 Context 上恢复旧实现
            Throwable replaceFailure = t;
            plugins.put(name, previous);
            try {
                restartInPlace(name, ctx, previous);
            } catch (Throwable restoreError) {
                replaceFailure.addSuppressed(restoreError);
                plugins.put(name, replacement);
                failure = accumulate(failure, replaceFailure, "Plugin replace failed");
                failure = disposePluginScope(failure, name, ctx, replacement,
                        "Plugin deactivation failed");
                failures.put(name, failure);
                notifyError(name, failure);
                notifyStateChanged(name, before);
                return failure;
            }
            for (String service : providedNames(previous, ctx)) {
                availableQueue.addLast(service);
            }
            failure = accumulate(failure, replaceFailure, "Plugin replace failed");
            notifyError(name, failure);
            notifyStateChanged(name, before);
            return restartDependents(dependents, failure);
        }
        failures.remove(name);
        notifyReplaced(name, previous, replacement);
        for (String service : providedNames(replacement, ctx)) {
            availableQueue.addLast(service);
        }
        return restartDependents(dependents, failure);
    }

    /** 按依赖层序原地重启受影响的下游；失败聚合返回。 */
    private Throwable restartDependents(List<String> dependents, Throwable failure) {
        // 依赖者按层序原地重启，绑定新服务实例；依赖不再满足的回落 pending
        for (String dependent : dependents) {
            if (!activated.contains(dependent)) {
                continue;
            }
            Plugin depPlugin = plugins.get(dependent);
            Context depCtx = pluginContexts.get(dependent);
            if (depPlugin == null || depCtx == null) {
                continue;
            }
            if (!dependenciesAvailable(depPlugin.inject())) {
                try {
                    deactivateAndNotify(dependent);
                } catch (Throwable t) {
                    failure = accumulate(failure, t, "Plugin deactivation failed");
                    notifyError(dependent, t);
                }
                continue;
            }
            try {
                restartInPlace(dependent, depCtx, depPlugin);
                for (String service : providedNames(depPlugin, depCtx)) {
                    availableQueue.addLast(service);
                }
            } catch (Throwable t) {
                CordisException depFailure = new CordisException(
                        "Plugin activation failed",
                        Failures.normalize(t, "Plugin activation failed"));
                failure = accumulate(failure, t, "Plugin activation failed");
                failure = disposePluginScope(failure, dependent, depCtx, depPlugin,
                        "Plugin deactivation failed");
                failures.put(dependent, depFailure);
                notifyError(dependent, depFailure);
                notifyStateChanged(dependent, PluginState.ACTIVE);
            }
        }
        return failure;
    }

    /** 在既有 Context 上原地重启插件；失败时清理未提交状态并保持异常链语义。 */
    private void restartInPlace(String name, Context ctx, Plugin plugin) {
        activated.remove(name);
        pluginContexts.remove(name);
        rebuildProvidedServices();
        ensureNoDuplicateProvides(name, plugin);
        try {
            ctx.resetPluginScope();
        } catch (Throwable t) {
            Failures.rethrow(t);
            return;
        }
        ctx.setDeclaredInject(plugin.inject());
        ctx.setBoundPlugin(plugin);
        try {
            plugin.apply(ctx);
        } catch (Throwable t) {
            activated.remove(name);
            pluginContexts.remove(name);
            rebuildProvidedServices();
            try {
                ctx.resetPluginScope();
            } catch (Throwable cleanup) {
                t.addSuppressed(cleanup);
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new CordisException("Failed to apply plugin: " + name, t);
        }
        activated.add(name);
        pluginContexts.put(name, ctx);
        rebuildProvidedServices();
        try {
            ctx.fireReady();
        } catch (Throwable t) {
            activated.remove(name);
            pluginContexts.remove(name);
            rebuildProvidedServices();
            try {
                ctx.resetPluginScope();
            } catch (Throwable cleanup) {
                t.addSuppressed(cleanup);
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new CordisException("Plugin ready failed: " + name, t);
        }
    }

    /** 释放失败替换/重启的插件作用域与 owner effect，返回合并后的失败。 */
    private Throwable disposePluginScope(Throwable failure, String name, Context ctx,
                                         Plugin plugin, String message) {
        activated.remove(name);
        pluginContexts.remove(name);
        failures.remove(name);
        rebuildProvidedServices();
        if (plugin != null) {
            for (String service : providedNames(plugin, ctx)) {
                unavailableQueue.addLast(service);
            }
        }
        try {
            root.disposePluginEffect(name);
        } catch (Throwable t) {
            failure = accumulate(failure, t, message);
        }
        if (ctx != null) {
            try {
                ctx.dispose();
            } catch (Throwable t) {
                failure = accumulate(failure, t, message);
            }
        }
        return failure;
    }

    /** 计算受插件替换影响的激活下游，按依赖层序返回（直接依赖者在前）。 */
    private List<String> affectedDependents(String name, Plugin previous, Plugin replacement) {
        Set<String> offered = new HashSet<>(previous.provides());
        offered.addAll(replacement.provides());
        Set<String> visited = new HashSet<>();
        visited.add(name);
        List<String> order = new ArrayList<>();
        List<String> frontier = new ArrayList<>();
        frontier.add(name);
        while (!frontier.isEmpty()) {
            List<String> next = new ArrayList<>();
            for (String candidate : plugins.keySet()) {
                if (!activated.contains(candidate) || visited.contains(candidate)) {
                    continue;
                }
                Plugin plugin = plugins.get(candidate);
                if (plugin != null && plugin.inject().stream().anyMatch(offered::contains)) {
                    visited.add(candidate);
                    next.add(candidate);
                }
            }
            for (String dependent : next) {
                Plugin plugin = plugins.get(dependent);
                if (plugin != null) {
                    offered.addAll(plugin.provides());
                }
            }
            order.addAll(next);
            frontier = next;
        }
        return order;
    }

    private boolean dependenciesAvailable(List<String> inject) {
        for (String service : inject) {
            if (!isServiceAvailable(service)) {
                return false;
            }
        }
        return true;
    }

    /** 解析并激活全部插件；单插件失败不阻断其余，聚合抛出 */
    public PluginResolver resolve() {
        Throwable failure = null;
        lock.lock();
        try {
            Map<String, List<String>> index = providerIndex();
            detectCycle(index);
            List<String> order = topologicalOrder(index);
            for (String name : order) {
                try {
                    activateIfReady(plugins.get(name));
                } catch (Throwable t) {
                    failure = accumulate(failure, t, "Plugin activation failed");
                }
            }
            failure = drain(failure);
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 服务可用：激活依赖已满足的 pending 插件 */
    @Override
    public void onAvailable(String serviceName) {
        Throwable failure = null;
        lock.lock();
        try {
            availableQueue.addLast(serviceName);
            failure = drain(failure);
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
    }

    /** 服务不可用：复核依赖可解析性后级联撤销依赖插件 */
    @Override
    public void onUnavailable(String serviceName) {
        Throwable failure = null;
        lock.lock();
        try {
            unavailableQueue.addLast(serviceName);
            failure = drain(failure);
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
    }

    /** 迭代处理可用/不可用队列直至为空；重入时只入队。调用方持有 lock。 */
    private Throwable drain(Throwable failure) {
        if (draining) {
            return failure;
        }
        draining = true;
        try {
            while (!unavailableQueue.isEmpty() || !availableQueue.isEmpty()) {
                while (!unavailableQueue.isEmpty()) {
                    String current = unavailableQueue.removeFirst();
                    List<String> toDeactivate = new ArrayList<>();
                    for (String name : activated) {
                        Plugin plugin = plugins.get(name);
                        if (plugin != null && plugin.inject().contains(current)
                                && !isServiceAvailable(current)) {
                            toDeactivate.add(name);
                        }
                    }
                    // 单插件撤销失败不阻断其余依赖者
                    for (String name : toDeactivate) {
                        try {
                            deactivateAndNotify(name);
                        } catch (Throwable t) {
                            failure = accumulate(failure, t, "Plugin deactivation failed");
                            notifyError(name, t);
                        }
                    }
                }
                while (!availableQueue.isEmpty()) {
                    String current = availableQueue.removeFirst();
                    for (Plugin plugin : List.copyOf(plugins.values())) {
                        if (!activated.contains(plugin.name()) && plugin.inject().contains(current)) {
                            try {
                                activateIfReady(plugin);
                            } catch (Throwable t) {
                                failure = accumulate(failure, t, "Plugin activation failed");
                            }
                        }
                    }
                }
            }
        } finally {
            draining = false;
        }
        return failure;
    }

    /** 撤销一个插件：撤销父栈 effect 并释放其 Context */
    private void deactivate(String name) {
        Plugin plugin = plugins.get(name);
        Context ctx = pluginContexts.remove(name);
        activated.remove(name);
        failures.remove(name);
        // 先刷新快照，解析不再命中正在撤销的插件
        rebuildProvidedServices();
        // 按声明的 provides（开启追踪时并入实际注册名）复核下游依赖
        if (plugin != null) {
            for (String provided : providedNames(plugin, ctx)) {
                unavailableQueue.addLast(provided);
            }
        }
        if (ctx != null) {
            try {
                // 撤销父栈 plugin effect（undo 即释放子 Context）
                root.disposePluginEffect(name);
            } finally {
                ctx.dispose();
            }
        }
    }

    /** 撤销插件并广播 ACTIVE → PENDING/UNREGISTERED 状态变化 */
    private void deactivateAndNotify(String name) {
        PluginState before = stateOfLocked(name);
        boolean phased = before != PluginState.UNLOADING && before != PluginState.UNREGISTERED;
        if (phased) {
            setPhase(name, PluginState.UNLOADING);
        }
        try {
            deactivate(name);
        } finally {
            if (phased) {
                endPhase(name);
            } else {
                notifyStateChanged(name, before);
            }
        }
    }

    /** 显式卸载插件：移出注册表并释放其 Context，作为终态不再自动激活 */
    public void unload(String pluginName) {
        Throwable failure = null;
        lock.lock();
        try {
            PluginState before = stateOfLocked(pluginName);
            boolean phased = before != PluginState.UNLOADING && before != PluginState.UNREGISTERED;
            if (phased) {
                setPhase(pluginName, PluginState.UNLOADING);
            }
            try {
                Plugin plugin = plugins.remove(pluginName);
                failures.remove(pluginName);
                if (activated.contains(pluginName)) {
                    deactivate(pluginName);
                } else {
                    Context ctx = pluginContexts.remove(pluginName);
                    rebuildProvidedServices();
                    if (ctx != null) {
                        try {
                            root.disposePluginEffect(pluginName);
                        } finally {
                            ctx.dispose();
                        }
                    }
                }
                if (plugin != null) {
                    for (String provided : providedNames(plugin, null)) {
                        unavailableQueue.addLast(provided);
                    }
                }
                if (phased) {
                    endPhase(pluginName);
                } else {
                    notifyStateChanged(pluginName, before);
                }
                if (plugin != null) {
                    notifyUnloaded(pluginName, plugin);
                }
                failure = drain(failure);
            } finally {
                if (phased && transitional.containsKey(pluginName)) {
                    endPhase(pluginName);
                }
            }
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
    }

    /** 回滚所有已激活插件并保留注册表；单个失败不阻断其余，幂等。 */
    public PluginResolver rollback() {
        Throwable failure = null;
        lock.lock();
        try {
            for (String name : List.copyOf(activated)) {
                try {
                    deactivateAndNotify(name);
                } catch (Throwable t) {
                    failure = accumulate(failure, t, "Plugin rollback failed");
                    notifyError(name, t);
                }
            }
            failure = drain(failure);
        } finally {
            lock.unlock();
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 注销服务监听与定位器；插件及其 Context 仍由所属作用域管理。 */
    @Override
    public void close() {
        lock.lock();
        try {
            root.offServiceChange(this);
            root.clearServiceLocator(locator);
        } finally {
            lock.unlock();
        }
    }



    /** 重新评估某服务的可用性 */
    public void onServiceAvailable(String serviceName) {
        onAvailable(serviceName);
    }

    private void activateIfReady(Plugin plugin) {
        if (plugin == null || activated.contains(plugin.name())) {
            return;
        }
        // 已卸载或已被替换的插件不再激活
        if (plugins.get(plugin.name()) != plugin) {
            return;
        }
        for (String dep : plugin.inject()) {
            if (!isServiceAvailable(dep)) {
                return; // pending
            }
        }
        String name = plugin.name();
        PluginState before = stateOfLocked(name);
        try {
            ensureNoDuplicateProvides(name, plugin);
        } catch (Throwable t) {
            failures.put(name, t);
            notifyError(name, t);
            notifyStateChanged(name, before);
            Failures.rethrow(t);
            return;
        }
        setPhase(name, PluginState.LOADING);
        // 先标记激活，防止 apply/ready 重入触发重复激活
        activated.add(name);
        Context child;
        try {
            child = root.plugin(plugin, false);
            pluginContexts.put(name, child);
            // 先发布服务快照，再触发 ready
            rebuildProvidedServices();
        } catch (Throwable t) {
            // apply 阶段失败保持 Context.plugin 的异常语义
            rollbackFailedActivation(name, t);
            failures.put(name, t);
            notifyError(name, t);
            endPhase(name);
            Failures.rethrow(t);
            return;
        }
        try {
            child.fireReady();
        } catch (Throwable t) {
            Throwable failure = (t instanceof Error)
                    ? t
                    : new CordisException("Plugin ready failed: " + name, t);
            rollbackFailedActivation(name, failure);
            failures.put(name, failure);
            notifyError(name, failure);
            endPhase(name);
            Failures.rethrow(failure);
        }
        failures.remove(name);
        endPhase(name);
        // 新提供的服务可能继续满足 pending 依赖，入队交由 drain 迭代推进
        for (String provided : providedNames(plugin, child)) {
            availableQueue.addLast(provided);
        }
    }

    /** 激活失败时回滚已占位的激活状态；回滚失败作为 suppressed 保留。 */
    private void rollbackFailedActivation(String pluginName, Throwable failure) {
        try {
            deactivate(pluginName);
        } catch (Throwable rollback) {
            failure.addSuppressed(rollback);
        }
    }

    /** 聚合激活/撤销失败：Error 优先，其余失败进 suppressed。 */
    private static Throwable accumulate(Throwable first, Throwable failure, String message) {
        if (failure instanceof Error) {
            return first == null ? failure : Failures.merge(failure, first);
        }
        // 保留「Plugin activation failed → 原始失败」错误链
        CordisException wrapped = new CordisException(message, Failures.normalize(failure, message));
        if (first == null) {
            return wrapped;
        }
        if (first instanceof Error) {
            return Failures.merge(first, wrapped);
        }
        first.addSuppressed(wrapped);
        return first;
    }

    /** 依赖是否就绪：按实际可解析性判断 */
    private boolean isServiceAvailable(String serviceName) {
        return root.resolveOptional(serviceName).isPresent();
    }

    /** 严格重复服务策略下：拒绝与其它活跃插件声明能力冲突的 provides */
    private void ensureNoDuplicateProvides(String name, Plugin plugin) {
        if (root.duplicateProvidePolicy() != DuplicateServicePolicy.REJECT) {
            return;
        }
        for (String serviceName : plugin.provides()) {
            List<Context> existing = providedServices.get(serviceName);
            if (existing == null || existing.isEmpty()) {
                continue;
            }
            // 标签 realm 的服务不进入默认层级快照，同 realm 冲突由 Context.provide 注册表保证
            for (Context ctx : existing) {
                if (ctx.localService(serviceName) != null) {
                    throw new DuplicateServiceException("Service '" + serviceName
                            + "' is already provided by another active plugin; plugin=" + name);
                }
            }
        }
    }

    /** 调用方持有 lock */
    private PluginState stateOfLocked(String pluginName) {
        PluginState phase = transitional.get(pluginName);
        if (phase != null) {
            return phase;
        }
        if (!plugins.containsKey(pluginName)) {
            return PluginState.UNREGISTERED;
        }
        if (root.isDisposed()) {
            return PluginState.DISPOSED;
        }
        if (activated.contains(pluginName)) {
            return PluginState.ACTIVE;
        }
        return failures.containsKey(pluginName) ? PluginState.FAILED : PluginState.PENDING;
    }

    /** 进入过渡态并广播状态变化 */
    private void setPhase(String pluginName, PluginState phase) {
        PluginState before = stateOfLocked(pluginName);
        transitional.put(pluginName, phase);
        notifyStateChanged(pluginName, before);
    }

    /** 退出过渡态并广播到实际稳定状态 */
    private void endPhase(String pluginName) {
        PluginState phase = transitional.remove(pluginName);
        if (phase != null) {
            notifyStateChanged(pluginName, phase);
        }
    }

    private void notifyRegistered(String pluginName, Plugin plugin) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onRegistered(pluginName, plugin);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyStateChanged(String pluginName, PluginState before) {
        PluginState after = stateOfLocked(pluginName);
        if (before == after) {
            return;
        }
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onStateChanged(pluginName, before, after);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyReplaced(String pluginName, Plugin previous, Plugin replacement) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onReplaced(pluginName, previous, replacement);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyUnloaded(String pluginName, Plugin previous) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onUnloaded(pluginName, previous);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyUpdated(String pluginName, Plugin plugin) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onUpdated(pluginName, plugin);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyRestarted(String pluginName) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onRestarted(pluginName);
            } catch (Throwable t) {
                notifyError(pluginName, t);
            }
        }
    }

    private void notifyError(String pluginName, Throwable error) {
        for (LifecycleListener listener : lifecycleListeners) {
            try {
                listener.onError(pluginName, error);
            } catch (Throwable ignored) {
                // 统一错误通道监听器异常忽略，避免递归与阻断核心流程
            }
        }
    }

    /** 仅在已激活且声明 provides 的插件上下文中查找服务，读取不可变快照。 */
    private Object locateService(String serviceName) {
        List<Context> contexts = providedServices.get(serviceName);
        if (contexts == null) {
            return null;
        }
        for (Context ctx : contexts) {
            Object service = ctx.localService(serviceName);
            if (service != null) {
                return service;
            }
        }
        return null;
    }

    /** 重建服务快照（调用方持有 lock） */
    private void rebuildProvidedServices() {
        Map<String, List<Context>> grouped = new LinkedHashMap<>();
        for (Map.Entry<String, Context> entry : pluginContexts.entrySet()) {
            Plugin plugin = plugins.get(entry.getKey());
            if (plugin == null) {
                continue;
            }
            for (String serviceName : providedNames(plugin, entry.getValue())) {
                grouped.computeIfAbsent(serviceName, k -> new ArrayList<>()).add(entry.getValue());
            }
        }
        Map<String, List<Context>> snapshot = new HashMap<>(grouped.size());
        grouped.forEach((serviceName, contexts) -> snapshot.put(serviceName, List.copyOf(contexts)));
        providedServices = Map.copyOf(snapshot);
    }

    /** 服务名 → 声明提供该服务的插件名列表（单次线性建表，供环检测与拓扑排序复用） */
    private Map<String, List<String>> providerIndex() {
        Map<String, List<String>> index = new HashMap<>();
        for (Plugin plugin : plugins.values()) {
            for (String serviceName : plugin.provides()) {
                index.computeIfAbsent(serviceName, k -> new ArrayList<>()).add(plugin.name());
            }
        }
        return index;
    }

    /** 显式栈三色 DFS，保留环路径信息。 */
    private void detectCycle(Map<String, List<String>> index) {
        Map<String, Integer> color = new HashMap<>();
        Deque<DfsFrame> stack = new ArrayDeque<>();
        for (String name : plugins.keySet()) {
            if (color.getOrDefault(name, 0) != 0) {
                continue;
            }
            color.put(name, 1);
            stack.push(new DfsFrame(name, providersOf(name, index).iterator()));
            while (!stack.isEmpty()) {
                DfsFrame frame = stack.peek();
                if (!frame.providers.hasNext()) {
                    color.put(frame.name, 2);
                    stack.pop();
                    continue;
                }
                String provider = frame.providers.next();
                int c = color.getOrDefault(provider, 0);
                if (c == 1) {
                    List<String> path = new ArrayList<>();
                    for (DfsFrame f : stack) {
                        path.add(f.name);
                    }
                    Collections.reverse(path);
                    throw new CircularDependencyException(
                            "Circular dependency detected: " + provider + " -> " + frame.name
                                    + " (path=" + path + ")");
                }
                if (c == 0) {
                    color.put(provider, 1);
                    stack.push(new DfsFrame(provider, providersOf(provider, index).iterator()));
                }
            }
        }
    }

    private List<String> providersOf(String name, Map<String, List<String>> index) {
        Plugin plugin = plugins.get(name);
        if (plugin == null) {
            return List.of();
        }
        List<String> providers = new ArrayList<>();
        for (String dep : plugin.inject()) {
            // 同一服务的所有 provider 都需检查环
            providers.addAll(index.getOrDefault(dep, List.of()));
        }
        return providers;
    }

    private record DfsFrame(String name, Iterator<String> providers) {
    }

    private List<String> topologicalOrder(Map<String, List<String>> index) {
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> graph = new HashMap<>();
        for (String name : plugins.keySet()) {
            inDegree.put(name, 0);
        }
        for (String name : plugins.keySet()) {
            // 所有 provider 均纳入依赖边，避免遗漏非首个 provider 形成的环
            for (String provider : new HashSet<>(providersOf(name, index))) {
                inDegree.put(name, inDegree.get(name) + 1);
                graph.computeIfAbsent(provider, k -> new ArrayList<>()).add(name);
            }
        }
        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                queue.add(e.getKey());
            }
        }
        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String name = queue.poll();
            order.add(name);
            for (String next : graph.getOrDefault(name, List.of())) {
                int d = inDegree.get(next) - 1;
                inDegree.put(next, d);
                if (d == 0) {
                    queue.add(next);
                }
            }
        }
        return order;
    }

    public boolean isActivated(String pluginName) {
        lock.lock();
        try {
            return activated.contains(pluginName);
        } finally {
            lock.unlock();
        }
    }

    /** 插件是否已注册（含 pending 与已激活） */
    public boolean isRegistered(String pluginName) {
        lock.lock();
        try {
            return plugins.containsKey(pluginName);
        } finally {
            lock.unlock();
        }
    }

    /** 返回已注册插件的当前实现；未注册返回 null */
    public Plugin pluginOf(String pluginName) {
        lock.lock();
        try {
            return plugins.get(pluginName);
        } finally {
            lock.unlock();
        }
    }

    public Set<String> pending() {
        lock.lock();
        try {
            Set<String> result = new HashSet<>(plugins.keySet());
            result.removeAll(activated);
            return result;
        } finally {
            lock.unlock();
        }
    }

    public Context contextOf(String pluginName) {
        lock.lock();
        try {
            return pluginContexts.get(pluginName);
        } finally {
            lock.unlock();
        }
    }

    /** 查询插件生命周期状态；未注册返回 {@link PluginState#UNREGISTERED} */
    public PluginState stateOf(String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        lock.lock();
        try {
            return stateOfLocked(pluginName);
        } finally {
            lock.unlock();
        }
    }

    /** 查询插件失败原因；非 FAILED 或未注册返回 null */
    public Throwable failureOf(String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        lock.lock();
        try {
            return failures.get(pluginName);
        } finally {
            lock.unlock();
        }
    }

    /** 当前已注册插件状态快照（按注册顺序不可变） */
    public Map<String, PluginState> states() {
        lock.lock();
        try {
            Map<String, PluginState> result = new LinkedHashMap<>();
            for (String name : plugins.keySet()) {
                result.put(name, stateOfLocked(name));
            }
            return Collections.unmodifiableMap(result);
        } finally {
            lock.unlock();
        }
    }

    /** 注册生命周期/错误监听器 */
    public PluginResolver onLifecycle(LifecycleListener listener) {
        lifecycleListeners.add(Objects.requireNonNull(listener, "listener"));
        return this;
    }

    /** 注销生命周期监听器 */
    public PluginResolver offLifecycle(LifecycleListener listener) {
        lifecycleListeners.remove(listener);
        return this;
    }
}
