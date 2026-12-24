package com.cordis;

import com.cordis.exception.CircularDependencyException;
import com.cordis.exception.CordisException;
import com.cordis.util.Failures;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private final Context.ServiceLocator locator = this::locateService;

    public PluginResolver(Context root) {
        this.root = root;
        root.onServiceChange(this);
        root.useServiceLocator(locator);
    }

    public PluginResolver register(Plugin plugin) {
        lock.lock();
        try {
            plugins.put(plugin.name(), plugin);
        } finally {
            lock.unlock();
        }
        return this;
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
                            deactivate(name);
                        } catch (Throwable t) {
                            failure = accumulate(failure, t, "Plugin deactivation failed");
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
        // 先刷新快照，解析不再命中正在撤销的插件
        rebuildProvidedServices();
        // 按声明的 provides 复核下游依赖
        if (plugin != null) {
            for (String provided : plugin.provides()) {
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

    /** 显式卸载插件：移出注册表并释放其 Context，作为终态不再自动激活 */
    public void unload(String pluginName) {
        Throwable failure = null;
        lock.lock();
        try {
            Plugin plugin = plugins.remove(pluginName);
            if (activated.contains(pluginName)) {
                deactivate(pluginName);
            } else {
                Context ctx = pluginContexts.remove(pluginName);
                rebuildProvidedServices();
                if (ctx != null) {
                    ctx.dispose();
                }
            }
            if (plugin != null) {
                for (String provided : plugin.provides()) {
                    unavailableQueue.addLast(provided);
                }
            }
            failure = drain(failure);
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
                    deactivate(name);
                } catch (Throwable t) {
                    failure = accumulate(failure, t, "Plugin rollback failed");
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
        // 先标记激活，防止 apply/ready 重入触发重复激活
        activated.add(plugin.name());
        Context child;
        try {
            child = root.plugin(plugin, false);
            pluginContexts.put(plugin.name(), child);
            // 先发布服务快照，再触发 ready
            rebuildProvidedServices();
        } catch (Throwable t) {
            // apply 阶段失败保持 Context.plugin 的异常语义
            rollbackFailedActivation(plugin.name(), t);
            Failures.rethrow(t);
            return;
        }
        try {
            child.fireReady();
        } catch (Throwable t) {
            Throwable failure = (t instanceof Error)
                    ? t
                    : new CordisException("Plugin ready failed: " + plugin.name(), t);
            rollbackFailedActivation(plugin.name(), failure);
            Failures.rethrow(failure);
        }
        // 新提供的服务可能继续满足 pending 依赖，入队交由 drain 迭代推进
        for (String provided : plugin.provides()) {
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
            for (String serviceName : plugin.provides()) {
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
}
