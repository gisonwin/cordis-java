package com.cordis;

import com.cordis.effect.AsyncEffect;
import com.cordis.effect.Effect;
import com.cordis.effect.EffectStack;
import com.cordis.dispatch.DispatchConfig;
import com.cordis.dispatch.DispatchExecutor;
import com.cordis.exception.CordisException;
import com.cordis.exception.DuplicateServiceException;
import com.cordis.exception.ServiceAccessException;
import com.cordis.exception.ServiceNotFoundException;
import com.cordis.util.Failures;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Context：作用域树 + 服务注册/解析 + 事件传播 + 副作用归属。
 *
 * <p>空间维度的核心：父 Context 提供的服务子可见；子提供的私有服务父与兄弟不可见。</p>
 * <p>响应式 Coeffect：服务注册/移除会向上冒泡通知，驱动依赖它的插件自动激活或撤销。</p>
 * <p>并发策略：ReentrantLock 保护 children/lifecycle 与注册代次；服务表用 ConcurrentHashMap，
 * 解析路径无锁读取（高并发下不被单一锁串行化）；锁外执行 effect undo 与通知。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class Context implements AutoCloseable {

    private final Context parent;
    private final List<Context> children = new ArrayList<>();

    private final Map<String, Object> services = new ConcurrentHashMap<>();
    /** 服务名 → 注册 effect */
    private final Map<String, Effect> serviceEffects = new LinkedHashMap<>();
    private final EffectStack effects = new EffectStack();
    private final EventBus eventBus = new EventBus();
    private final String name;
    private final ReentrantLock lock = new ReentrantLock();


    private final CopyOnWriteArrayList<ServiceListener> serviceListeners = new CopyOnWriteArrayList<>();

    /** Context 级统一错误监听器：事件监听器/异步分发异常上报通道 */
    private final CopyOnWriteArrayList<Consumer<Throwable>> errorListeners = new CopyOnWriteArrayList<>();


    private final CopyOnWriteArrayList<Runnable> readyHooks = new CopyOnWriteArrayList<>();

    /** isolate 标记（构造时确定） */
    private volatile boolean isolated;

    /** group 标签（构造时确定） */
    private volatile String groupTag;

    /** parallel 分发线程池，随 Context 回收 */
    private volatile DispatchExecutor dispatcher;

    /** 插件依赖注入的服务定位回退；后安装者优先，关闭时只移除自己 */
    private final CopyOnWriteArrayList<ServiceLocator> serviceLocators = new CopyOnWriteArrayList<>();

    /** 直接通过 plugin() 加载的插件槽位（按插件名登记），供 replacePlugin 原地替换 */
    private final Map<String, PluginSlot> pluginSlots = new LinkedHashMap<>();

    /** 当前代际取消令牌；dispose/resetPluginScope 时取消并换新 */
    private volatile CancelToken cancelToken = new CancelToken();
    /** 作用域任务执行器，懒加载，随 dispose/reset 关闭 */
    private volatile ExecutorService taskExecutor;
    /** 活跃任务集合，卸载/重置时等待或取消 */
    private final Set<CompletableFuture<?>> activeTasks = ConcurrentHashMap.newKeySet();
    private volatile long taskTerminationTimeoutMs = 5_000L;
    private final AtomicInteger taskSeq = new AtomicInteger(1);

    /** 错误事件名：错误除上报 onError 监听器外，也以事件形式沿父链冒泡，供插件订阅 */
    public static final String INTERNAL_ERROR_EVENT = "internal/error";

    /** 防止 reportError → emit(internal/error) → 监听器失败 → reportError 递归 */
    private static final ThreadLocal<Boolean> REPORTING_ERROR = ThreadLocal.withInitial(() -> false);

    /** 重复 provide 策略；null 表示继承父 Context（根默认 REPLACE） */
    private volatile DuplicateServicePolicy duplicateServicePolicy;

    /** 插件 inject 访问策略；null 表示非插件作用域（root/derive 不受限） */
    private volatile InjectPolicy injectPolicy;

    private static final AtomicLong REALM_SEQ = new AtomicLong();

    /** 按服务名的跨作用域隔离标签（不可变继承映射）；null 标签模式走默认父子层级解析 */
    private final Map<String, String> realmOverrides;

    /** 拦截元数据链（不可变继承映射） */
    private final Map<String, Object> interceptConfig;

    /** 当前插件 Context 绑定的插件（用于解析其 injectMetadata） */
    private volatile Plugin boundPlugin;

    /** 根 Context 共享的标签 realm 服务注册表：serviceName → realmLabel → binding */
    private final Map<String, ConcurrentHashMap<String, RealmBinding>> realmRegistry =
            new ConcurrentHashMap<>();

    private final Context rootContext;

    private record RealmBinding(Context owner, Object instance) {
    }

    private static final class InjectPolicy {
        final Set<String> allowed;
        final Context owner;

        InjectPolicy(List<String> inject, Context owner) {
            Set<String> names = new HashSet<>();
            if (inject != null) {
                for (String name : inject) {
                    if (name != null) {
                        names.add(name);
                    }
                }
            }
            this.allowed = Set.copyOf(names);
            this.owner = owner;
        }

        InjectPolicy(Set<String> allowed, Context owner) {
            this.allowed = Set.copyOf(allowed);
            this.owner = owner;
        }

        boolean allows(String serviceName) {
            return allowed.contains(serviceName);
        }

        InjectPolicy withAdditional(List<String> extra, Context defaultOwner) {
            Set<String> merged = new HashSet<>(allowed);
            if (extra != null) {
                for (String name : extra) {
                    if (name != null) {
                        merged.add(name);
                    }
                }
            }
            return new InjectPolicy(merged, defaultOwner);
        }
    }

    private static final class PluginSlot {
        volatile Plugin plugin;
        final Context context;

        PluginSlot(Plugin plugin, Context context) {
            this.plugin = plugin;
            this.context = context;
        }
    }


    private static final long DEFAULT_DISPATCH_TIMEOUT_MS = 30_000;

    private volatile boolean disposed;


    /**
     * 服务可用性监听器。
     *
     * <p>并发 provide/withdraw 时通知在锁外发出，可用/不可用事件可能交错到达；
     * 监听器如需强一致状态，应以 {@link Context#resolveOptional(String)} 实时复核。</p>
     */
    public interface ServiceListener {
        void onAvailable(String serviceName);

        default void onUnavailable(String serviceName) {
        }
    }

    /** 服务解析不到时的回退定位器 */
    @FunctionalInterface
    interface ServiceLocator {

        Object locate(String serviceName);
    }


    public Context() {
        this(null, "root");
    }

    /** 创建根 Context 并指定重复 provide 策略 */
    public Context(DuplicateServicePolicy policy) {
        this(null, "root");
        this.duplicateServicePolicy = Objects.requireNonNull(policy, "policy");
    }

    private Context(Context parent, String name) {
        this(parent, name, false, null);
    }

    private Context(Context parent, String name, boolean isolated, String groupTag) {
        this(parent, name, isolated, groupTag,
                parent == null ? Map.of() : parent.realmOverrides,
                parent == null ? Map.of() : parent.interceptConfig,
                parent == null ? null : parent.boundPlugin);
    }

    private Context(Context parent, String name, boolean isolated, String groupTag,
                    Map<String, String> realmOverrides,
                    Map<String, Object> interceptConfig,
                    Plugin boundPlugin) {
        this.parent = parent;
        this.name = name;
        this.isolated = isolated;
        this.groupTag = groupTag;
        this.realmOverrides = realmOverrides;
        this.interceptConfig = interceptConfig;
        this.boundPlugin = boundPlugin;
        this.rootContext = parent == null ? this : parent.rootContext;
    }

    public String name() {
        return name;
    }

    public Context parent() {
        return parent;
    }

    public boolean isRoot() {
        return parent == null;
    }

    Context rootContext() {
        return rootContext;
    }

    /** 跳过 inject 访问策略的原始解析，仅供框架内部（访问器/注入作用域）使用 */
    Object resolveRawUnchecked(String serviceName) {
        return resolveRaw(serviceName);
    }

    public boolean isDisposed() {
        return disposed;
    }


    public Context derive(String childName) {
        return deriveWith(childName, false, null);
    }

    /** 创建不继承父服务的隔离子 Context */
    public Context isolate(String childName) {
        return deriveWith(childName, true, null);
    }

    /** 按分组标签派生子 Context */
    public Context group(String childName, String groupTag) {
        return deriveWith(childName, false, groupTag);
    }

    /**
     * 按服务名创建隔离 realm 子 Context：仅 {@code serviceName} 服务切换到指定/匿名 realm，
     * 其它服务解析与事件行为保持继承；相同 realmLabel 的多个 isolate 共享同一 realm。
     */
    public Context isolate(String serviceName, String realmLabel) {
        Objects.requireNonNull(serviceName, "serviceName");
        lock.lock();
        try {
            checkAlive();
            Map<String, String> realms = new LinkedHashMap<>(realmOverrides);
            realms.put(serviceName, normalizeRealmLabel(realmLabel));
            Context child = new Context(this, "isolate:" + serviceName, false, null,
                    Collections.unmodifiableMap(realms), interceptConfig, boundPlugin);
            child.injectPolicy = this.injectPolicy;
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /** 按服务名创建匿名独立 realm（不与任何其它 isolate 共享） */
    public Context isolateService(String serviceName) {
        return isolate(serviceName, null);
    }

    private static String normalizeRealmLabel(String label) {
        return label == null
                ? "anon#" + REALM_SEQ.incrementAndGet()
                : "label#" + label;
    }

    /** 为指定服务追加拦截元数据（返回子 Context，不修改父 Context） */
    public Context intercept(String serviceName, Object metadata) {
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(metadata, "metadata");
        lock.lock();
        try {
            checkAlive();
            Map<String, Object> config = new LinkedHashMap<>(interceptConfig);
            config.put(serviceName, metadata);
            Context child = new Context(this, "intercept:" + serviceName, false, null,
                    realmOverrides, Collections.unmodifiableMap(config), boundPlugin);
            child.injectPolicy = this.injectPolicy;
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 解析服务拦截元数据：祖先 intercept 链按根到近日合并 Map（非 Map 取最近标量值），
     * 最后叠加当前绑定插件的 {@link Plugin#injectMetadata(String)}（最高优先级）。
     */
    public Object resolveIntercept(String serviceName) {
        Objects.requireNonNull(serviceName, "serviceName");
        List<Object> values = new ArrayList<>();
        for (Context c = this; c != null; c = c.parent) {
            if (c.interceptConfig.containsKey(serviceName)) {
                Object value = c.interceptConfig.get(serviceName);
                if (value != null) {
                    values.add(value);
                }
            }
        }
        Collections.reverse(values);
        Plugin plugin = boundPlugin;
        if (plugin != null) {
            Object metadata = plugin.injectMetadata(serviceName);
            if (metadata != null) {
                values.add(metadata);
            }
        }
        if (values.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        boolean hasMap = false;
        Object scalar = null;
        boolean scalarLast = false;
        for (Object value : values) {
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getKey() != null) {
                        merged.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                hasMap = true;
                scalarLast = false;
            } else {
                scalar = value;
                scalarLast = true;
            }
        }
        if (scalarLast) {
            return scalar;
        }
        return hasMap ? Collections.unmodifiableMap(merged) : Map.of();
    }

    void setBoundPlugin(Plugin plugin) {
        this.boundPlugin = plugin;
    }

    /** 在父锁内构造并发布子 Context，避免暴露未初始化的隔离/分组状态。 */
    private Context deriveWith(String childName, boolean isolated, String groupTag) {
        lock.lock();
        try {
            checkAlive();
            Context child = new Context(this, childName, isolated, groupTag);
            // 派生作用域继承父作用域的 inject 访问策略（root 之外未设置时为 null 表示不受限）
            child.injectPolicy = this.injectPolicy;
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /** 返回与分组标签匹配的子 Context 列表 */
    public List<Context> intersect(String groupTag) {
        lock.lock();
        try {
            List<Context> result = new ArrayList<>();
            for (Context child : children) {
                // null 只匹配无标签作用域
                if (Objects.equals(groupTag, child.groupTag)) {
                    result.add(child);
                }
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    public String groupTag() {
        return groupTag;
    }


    public Context onServiceChange(ServiceListener listener) {
        lock.lock();
        try {
            checkAlive();
            serviceListeners.add(listener);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注销服务可用性监听器 */
    public Context offServiceChange(ServiceListener listener) {
        serviceListeners.remove(listener);
        return this;
    }

    /** 提供服务并通知可用 */
    public <T> Context provide(String serviceName, T instance) {
        checkAlive();
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(instance, "instance");
        Effect registration;
        Effect previous = null;
        String explicitRealm = realmOverrides.get(serviceName);
        // 代次校验：undo 只撤销当前生效的注册
        Effect[] self = new Effect[1];
        lock.lock();
        try {
            checkAlive();
            if (explicitRealm != null) {
                // 标签 realm：跨作用域共享，同 realm 重复提供冲突
                ConcurrentHashMap<String, RealmBinding> realms =
                        rootContext.realmRegistry.computeIfAbsent(serviceName,
                                k -> new ConcurrentHashMap<>());
                RealmBinding binding = new RealmBinding(this, instance);
                if (realms.putIfAbsent(explicitRealm, binding) != null) {
                    throw new DuplicateServiceException("Service '" + serviceName
                            + "' is already provided in realm '" + explicitRealm + "'");
                }
                try {
                    registration = effects.push(name, "provide:" + serviceName,
                            () -> unprovideRealmIfCurrent(serviceName, explicitRealm,
                                    binding, self[0]));
                } catch (Throwable t) {
                    realms.remove(explicitRealm, binding);
                    throw t;
                }
                self[0] = registration;
                serviceEffects.put(serviceName, registration);
            } else {
                if (duplicateProvidePolicy() == DuplicateServicePolicy.REJECT
                        && serviceEffects.containsKey(serviceName)) {
                    throw new DuplicateServiceException(
                            "Service '" + serviceName + "' is already provided in context: " + name);
                }
                // 同名服务重复提供时先移除旧注册
                previous = serviceEffects.remove(serviceName);
                services.put(serviceName, instance);
                // 服务注册作为 effect 随 Context 回收
                // 使用代次而非实例身份校验，同实例重复 provide 安全
                registration = effects.push(name, "provide:" + serviceName,
                        () -> unprovideIfCurrent(serviceName, self[0]));
                self[0] = registration;
                serviceEffects.put(serviceName, registration);
            }
        } finally {
            lock.unlock();
        }
        if (previous != null) {
            effects.remove(previous);
            previous.dispose();
        }
        notifyAvailable(serviceName);
        return this;
    }

    /** 按服务名撤销并通知不可用 */
    public Context withdraw(String serviceName) {
        Effect registration;
        lock.lock();
        try {
            registration = serviceEffects.get(serviceName);
        } finally {
            lock.unlock();
        }
        if (registration != null) {
            effects.remove(registration);
            registration.dispose();
        }
        return this;
    }

    /** 删除仍生效的注册并通知不可用 */
    private void unprovideIfCurrent(String serviceName, Effect registration) {
        if (registration == null) {
            return;
        }
        lock.lock();
        try {
            // 校验与移除在同一临界区完成
            if (serviceEffects.get(serviceName) != registration) {
                return;
            }
            services.remove(serviceName);
            serviceEffects.remove(serviceName);
        } finally {
            lock.unlock();
        }
        notifyUnavailable(serviceName);
    }

    /** 删除仍生效的标签 realm 注册并通知不可用 */
    private void unprovideRealmIfCurrent(String serviceName, String realmKey,
                                         RealmBinding binding, Effect registration) {
        if (registration == null) {
            return;
        }
        lock.lock();
        try {
            if (serviceEffects.get(serviceName) != registration) {
                return;
            }
            serviceEffects.remove(serviceName);
        } finally {
            lock.unlock();
        }
        ConcurrentHashMap<String, RealmBinding> realms = rootContext.realmRegistry.get(serviceName);
        if (realms != null) {
            realms.remove(realmKey, binding);
        }
        notifyUnavailable(serviceName);
    }

    private void notifyAvailable(String serviceName) {
        Throwable failure = null;
        for (ServiceListener listener : serviceListeners) {
            try {
                listener.onAvailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        if (parent != null) {
            try {
                parent.notifyAvailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }

    private void notifyUnavailable(String serviceName) {
        Throwable failure = null;
        for (ServiceListener listener : serviceListeners) {
            try {
                listener.onUnavailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        if (parent != null) {
            try {
                parent.notifyUnavailable(serviceName);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
    }

    /** 沿 parent 链解析服务 */
    @SuppressWarnings("unchecked")
    public <T> T resolve(String serviceName) {
        checkInjectAccess(serviceName);
        Object instance = resolveRaw(serviceName);
        if (instance == null) {
            throw new ServiceNotFoundException(serviceName);
        }
        return (T) instance;
    }

    public Optional<Object> resolveOptional(String serviceName) {
        checkInjectAccess(serviceName);
        return Optional.ofNullable(resolveRaw(serviceName));
    }

    /** 以类型化服务键注册服务 */
    public <T> Context provide(ServiceKey<T> key, T instance) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(instance, "instance");
        key.cast(instance);
        return provide(key.name(), instance);
    }

    /** 以类型化服务键解析服务并校验声明类型 */
    public <T> T resolve(ServiceKey<T> key) {
        Objects.requireNonNull(key, "key");
        Object instance = resolve(key.name());
        return key.cast(instance);
    }

    /** 以类型化服务键解析服务，类型不匹配或不可用时返回空 */
    public <T> Optional<T> resolveOptional(ServiceKey<T> key) {
        Objects.requireNonNull(key, "key");
        Optional<Object> value = resolveOptional(key.name());
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(key.cast(value.get()));
        } catch (ClassCastException e) {
            reportError(e);
            return Optional.empty();
        }
    }

    /** 以类型化服务键撤销服务 */
    public Context withdraw(ServiceKey<?> key) {
        Objects.requireNonNull(key, "key");
        return withdraw(key.name());
    }

    /**
     * 创建绑定当前作用域的服务访问器：类型化、惰性解析、随作用域回收自动注销。
     * 同一服务名重复创建访问器各自独立监听与版本计数。
     */
    public <T> ServiceRef<T> access(ServiceKey<T> key) {
        Objects.requireNonNull(key, "key");
        checkAlive();
        return new ServiceRef<>(this, key);
    }

    /** 创建无类型校验的服务访问器 */
    public ServiceRef<Object> access(String serviceName) {
        return access(ServiceKey.of(serviceName));
    }

    /**
     * 反应式注入：依赖服务全部可用时在专属子作用域执行回调；依赖变化时自动撤销上一次
     * 回调的 effect 并重跑。返回句柄可查询当前作用域或停止注入。
     */
    public Injection inject(Collection<String> dependencies, Consumer<Context> callback) {
        Objects.requireNonNull(dependencies, "dependencies");
        List<String> names = new ArrayList<>();
        for (String dependency : dependencies) {
            if (dependency != null) {
                names.add(dependency);
            }
        }
        checkAlive();
        return new Injection(this, names, callback);
    }

    /** 反应式注入（可变参数便捷重载） */
    public Injection inject(Consumer<Context> callback, String... dependencies) {
        Objects.requireNonNull(dependencies, "dependencies");
        return inject(java.util.Arrays.asList(dependencies), callback);
    }

    /** 为反应式注入创建子作用域：继承父访问策略并额外放行注入依赖 */
    Context newInjectionScope(List<String> dependencies) {
        lock.lock();
        try {
            checkAlive();
            String scopeName = dependencies.isEmpty()
                    ? "inject[]" : "inject[" + String.join(",", dependencies) + "]";
            Context child = new Context(this, scopeName);
            InjectPolicy base = this.injectPolicy;
            if (base != null) {
                child.injectPolicy = base.withAdditional(dependencies, child);
            } else {
                child.injectPolicy = new InjectPolicy(dependencies, child);
            }
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /** 为 Fork 创建独立插件作用域（不登记 pluginSlots，按 owner 隔离 effect） */
    Context newForkScope(Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        lock.lock();
        try {
            checkAlive();
            String pluginName = Objects.requireNonNull(plugin.name(), "plugin.name");
            Context child = new Context(this, pluginName);
            child.injectPolicy = new InjectPolicy(plugin.inject(), child);
            child.boundPlugin = plugin;
            children.add(child);
            return child;
        } finally {
            lock.unlock();
        }
    }

    /** 包内注册作用域级 effect 并返回句柄（Fork 等内部机制使用） */
    Effect addOwnedEffect(String owner, String description, AutoCloseable undo) {
        lock.lock();
        try {
            checkAlive();
            return effects.push(owner, description, undo);
        } finally {
            lock.unlock();
        }
    }

    /** 加载插件并返回独立的 Fork 句柄；同一插件可多次 fork 为多个互不干扰的实例 */
    public Fork fork(Plugin plugin) {
        return Fork.create(this, plugin).applySync();
    }

    /** 异步加载插件并返回 Fork：applyAsync 完成后 Fork 可用，失败自动回收作用域 */
    public CompletableFuture<Fork> forkAsync(Plugin plugin) {
        return Fork.create(this, plugin).applyAsync();
    }

    /** 设置当前作用域的重复 provide 策略（子作用域默认继承，可单独覆盖） */
    public Context strictDuplicateProvide(boolean strict) {
        this.duplicateServicePolicy = strict
                ? DuplicateServicePolicy.REJECT : DuplicateServicePolicy.REPLACE;
        return this;
    }

    /** 生效的重复 provide 策略（未设置时沿父链继承，根默认 REPLACE） */
    public DuplicateServicePolicy duplicateProvidePolicy() {
        for (Context c = this; c != null; c = c.parent) {
            DuplicateServicePolicy policy = c.duplicateServicePolicy;
            if (policy != null) {
                return policy;
            }
        }
        return DuplicateServicePolicy.REPLACE;
    }

    /** 插件 Context 绑定/更新声明的 inject 集合（Resolver 与直接替换共用） */
    void setDeclaredInject(List<String> inject) {
        this.injectPolicy = new InjectPolicy(inject, this);
    }

    /**
     * inject 访问检查：插件作用域只能解析 inject 声明过的服务，或自身/派生链上
     * 本地已提供的服务；root 与普通 derive/isolate/group 作用域不受限。
     */
    private void checkInjectAccess(String serviceName) {
        InjectPolicy policy = injectPolicy;
        if (policy == null || policy.allows(serviceName)) {
            return;
        }
        for (Context c = this; c != null; c = c.parent) {
            if (isOwnLocalService(c, serviceName)) {
                return;
            }
            if (c == policy.owner) {
                break;
            }
        }
        throw new ServiceAccessException("Service '" + serviceName
                + "' is not declared in inject of plugin context '" + name
                + "'; declare it in Plugin.inject()");
    }

    /** 当前作用域（或其标签 realm 绑定）是否为该服务的本地提供者 */
    private boolean isOwnLocalService(Context c, String serviceName) {
        if (c.services.containsKey(serviceName)) {
            return true;
        }
        RealmBinding binding = realmBinding(c, serviceName);
        return binding != null && binding.owner() == c;
    }

    /**
     * 统一查找指定作用域对某服务的标签 realm 绑定；无覆盖或未注册时返回 null。
     * realm 与默认父子层级服务共享同一解析入口（resolveRaw），此处仅负责 realm 分支。
     */
    private RealmBinding realmBinding(Context c, String serviceName) {
        String explicit = c.realmOverrides.get(serviceName);
        if (explicit == null) {
            return null;
        }
        ConcurrentHashMap<String, RealmBinding> realms = rootContext.realmRegistry.get(serviceName);
        return realms == null ? null : realms.get(explicit);
    }

    /** 指定作用域是否为该服务声明了 realm 覆盖（存在覆盖即隔离，即使尚无绑定也不回退父链） */
    private boolean hasRealmOverride(Context c, String serviceName) {
        return c.realmOverrides.get(serviceName) != null;
    }

    @SuppressWarnings("resource")
    private Object resolveRaw(String serviceName) {
        // 标签 realm：只要该作用域声明了 realm 覆盖，就只看同 realm 注册表（隔离，不回退父链）
        if (hasRealmOverride(this, serviceName)) {
            RealmBinding realm = realmBinding(this, serviceName);
            return realm == null ? null : realm.instance();
        }
        for (Context c = this; c != null; c = c.parent) {
            // 解析热路径无锁读取
            Object local = c.services.get(serviceName);
            if (local != null) {
                return local;
            }
            // 后安装者优先；多个 Resolver 共存时互不覆盖
            for (ServiceLocator locator : c.serviceLocators) {
                Object located;
                try {
                    located = locator.locate(serviceName);
                } catch (RuntimeException ignored) {
                    // 单个定位器异常不阻断后续定位器与父链解析
                    continue;
                }
                if (located != null) {
                    return located;
                }
            }
            // isolate 边界：本作用域自身可见，停止向父作用域查找
            if (c.isolated) {
                break;
            }
        }
        return null;
    }

    /** 安装服务定位器（后安装者优先） */
    Context useServiceLocator(ServiceLocator locator) {
        serviceLocators.add(0, locator);
        return this;
    }

    /** 移除指定定位器（仅移除自己） */
    Context clearServiceLocator(ServiceLocator locator) {
        serviceLocators.remove(locator);
        return this;
    }

    /** 读取本作用域自身的服务（不回退父链/定位器），供定位器检索插件上下文；无锁读 */
    Object localService(String serviceName) {
        return services.get(serviceName);
    }

    /** 本作用域自身注册的服务名快照（默认层级路径，不含标签 realm）；供 PluginResolver 追踪实际注册 */
    Set<String> localServiceNames() {
        return Set.copyOf(services.keySet());
    }

    /** 插件 effect 的 owner 命名空间 */
    private static String pluginOwner(String pluginName) {
        return "plugin:" + pluginName;
    }

    /** 撤销插件的注册 effect（其 undo 释放子 Context） */
    void disposePluginEffect(String pluginName) {
        effects.disposeOwner(pluginOwner(pluginName));
    }

    /**
     * 清空插件作用域内部状态但保留 Context 对象本身，供组件热替换原地重启复用。
     *
     * <p>回收嵌套子作用域、全部 effect、服务监听器、定位器与 ready 钩子，
     * 但不标记 disposed、不移除父作用域上的 owner effect；随后可在同一 Context 上重新 apply 插件。</p>
     */
    void resetPluginScope() {
        List<Context> childSnapshot;
        lock.lock();
        try {
            checkAlive();
            childSnapshot = new ArrayList<>(children);
            children.clear();
            readyHooks.clear();
            serviceListeners.clear();
            serviceLocators.clear();
            pluginSlots.clear();
            errorListeners.clear();
        } finally {
            lock.unlock();
        }
        Throwable failure = null;
        terminateTasks();
        for (Context child : childSnapshot) {
            try {
                child.dispose();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        try {
            effects.disposeAll();
        } catch (Throwable t) {
            failure = Failures.merge(failure, t);
        } finally {
            dispatcher = null;
            cancelToken = new CancelToken();
            boundPlugin = null;
        }
        Failures.rethrow(failure);
    }

    /** 当前代际取消令牌（dispose 或插件作用域重置时触发） */
    public CancelToken cancelToken() {
        return cancelToken;
    }

    /** 配置卸载/重置时等待活跃任务的超时（毫秒，默认 5000；<=0 立即取消） */
    public Context taskTerminationTimeout(long timeoutMs) {
        if (timeoutMs < 0) {
            throw new IllegalArgumentException("timeoutMs must be >= 0");
        }
        this.taskTerminationTimeoutMs = timeoutMs;
        return this;
    }

    /** 作用域任务执行器：daemon 线程池，随 dispose/reset 关闭 */
    public ExecutorService executor() {
        ExecutorService ex = taskExecutor;
        if (ex == null) {
            lock.lock();
            try {
                checkAlive();
                if (taskExecutor == null) {
                    taskExecutor = Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r,
                                "cordis-task-" + name + "-" + taskSeq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    });
                }
                ex = taskExecutor;
            } finally {
                lock.unlock();
            }
        }
        if (disposed) {
            throw new CordisException("Context is disposed: " + name);
        }
        return ex;
    }

    /** 在作用域执行器上运行并跟踪任务；卸载/重置时会被取消或等待完成 */
    public <T> CompletableFuture<T> task(Supplier<T> work) {
        Objects.requireNonNull(work, "work");
        checkAlive();
        CompletableFuture<T> future = CompletableFuture.supplyAsync(work, executor());
        return trackTask(future);
    }

    /** 跟踪一个异步任务 Future（如 CompletableFuture）；卸载/重置时等待或取消 */
    public <T> CompletableFuture<T> taskAsync(Supplier<CompletableFuture<T>> work) {
        Objects.requireNonNull(work, "work");
        checkAlive();
        CompletableFuture<T> future;
        try {
            future = Objects.requireNonNull(work.get(), "task future");
        } catch (Throwable t) {
            future = new CompletableFuture<>();
            future.completeExceptionally(t);
        }
        return trackTask(future);
    }

    private <T> CompletableFuture<T> trackTask(CompletableFuture<T> future) {
        activeTasks.add(future);
        future.whenComplete((v, err) -> activeTasks.remove(future));
        if (disposed || cancelToken.isCancelled()) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
        return future;
    }

    /** 取消当前代际、等待活跃任务（有界），取消剩余并关闭执行器 */
    private void terminateTasks() {
        cancelToken.cancel();
        long timeoutMs = taskTerminationTimeoutMs;
        if (timeoutMs > 0 && !activeTasks.isEmpty()) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            for (CompletableFuture<?> future : List.copyOf(activeTasks)) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    future.get(remaining, TimeUnit.NANOSECONDS);
                } catch (Throwable ignored) {
                    // 超时/取消/失败仅用于等待任务结束，不影响卸载流程
                }
            }
        }
        for (CompletableFuture<?> future : List.copyOf(activeTasks)) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
        activeTasks.clear();
        ExecutorService ex = taskExecutor;
        taskExecutor = null;
        if (ex != null) {
            ex.shutdownNow();
            try {
                ex.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 注册可逆副作用，存活检查与入栈原子完成 */
    public Context effect(String description, AutoCloseable undo) {
        lock.lock();
        try {
            checkAlive();
            effects.push(name, description, undo);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 包内注册 effect 并返回句柄（EventEmitter 等内部监听绑定使用） */
    Effect addEffect(String description, AutoCloseable undo) {
        lock.lock();
        try {
            checkAlive();
            return effects.push(name, description, undo);
        } finally {
            lock.unlock();
        }
    }

    /** 包内按实例移除 effect（不执行 undo） */
    boolean removeEffect(Effect effect) {
        return effects.remove(effect);
    }

    /** 注册异步可逆副作用；Context 回收/reset 时按 LIFO 等待 closeAsync 完成 */
    public Context effectAsync(String description, AsyncEffect undo) {
        Objects.requireNonNull(undo, "undo");
        lock.lock();
        try {
            checkAlive();
            effects.pushAsync(name, description, undo);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 创建绑定当前 Context 生命周期的对象级事件发射器 */
    public EventEmitter emitter() {
        return new EventEmitter(this);
    }

    /** 注册事件监听（自动作为 effect） */
    public Context on(String event, Consumer<Object> handler) {
        return on(event, handler, EventOptions.DEFAULT);
    }

    /** 注册事件监听（支持 prepend / global 选项） */
    public Context on(String event, Consumer<Object> handler, EventOptions options) {
        EventOptions effective = options == null ? EventOptions.DEFAULT : options;
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.on(event, handler, effective);
            effects.push(name, "on:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注册 Context 级错误监听器（事件监听器/异步分发异常上报） */
    public Context onError(Consumer<Throwable> listener) {
        Objects.requireNonNull(listener, "listener");
        lock.lock();
        try {
            checkAlive();
            errorListeners.add(listener);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注销 Context 级错误监听器 */
    public Context offError(Consumer<Throwable> listener) {
        errorListeners.remove(listener);
        return this;
    }

    /** 上报错误到当前 Context 及祖先的错误监听器，并以 internal/error 事件沿父链冒泡；监听器异常忽略 */
    void reportError(Throwable error) {
        for (Context c = this; c != null; c = c.parent) {
            for (Consumer<Throwable> listener : c.errorListeners) {
                try {
                    listener.accept(error);
                } catch (Throwable ignored) {
                    // 错误监听器自身异常忽略
                }
            }
        }
        // 以事件形式暴露错误（供插件订阅），用线程级重入保护避免事件监听器失败引发递归
        if (!disposed && !REPORTING_ERROR.get()) {
            REPORTING_ERROR.set(true);
            try {
                emit(INTERNAL_ERROR_EVENT, error);
            } catch (Throwable ignored) {
                // 事件订阅者失败已通过 reportError 反馈，这里不再继续冒泡
            } finally {
                REPORTING_ERROR.set(false);
            }
        }
    }

    /** 沿 parent 链冒泡发射事件；global 监听器可跨过 isolate 边界继续向上接收 */
    @SuppressWarnings("resource")
    public Context emit(String event, Object payload) {
        checkAlive();
        Throwable failure = null;
        boolean globalOnly = false;
        for (Context c = this; c != null; c = c.parent) {
            try {
                c.eventBus.emitLocal(event, payload, globalOnly, this, this::reportError);
            } catch (Throwable t) {
                // 单个监听器失败不阻断其余监听器
                failure = Failures.merge(failure, t);
            }
            if (c.isolated) {
                globalOnly = true;
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 异步并发发射事件：返回完成信号；单个监听器失败不阻断其余，失败聚合后上报并作为 future 异常 */
    public CompletableFuture<Void> emitAsync(String event, Object payload) {
        checkAlive();
        return runHandlersAsync(collectListeners(event), payload);
    }

    private List<Consumer<Object>> collectListeners(String event) {
        List<Consumer<Object>> handlers = new ArrayList<>();
        boolean globalOnly = false;
        for (Context c = this; c != null; c = c.parent) {
            handlers.addAll(c.eventBus.listeners(event, globalOnly, this));
            if (c.isolated) {
                globalOnly = true;
            }
        }
        return handlers;
    }

    private <M> List<Consumer<Object>> collectTypedListeners(String event, M message) {
        List<Consumer<Object>> handlers = new ArrayList<>();
        boolean globalOnly = false;
        for (Context c = this; c != null; c = c.parent) {
            handlers.addAll(c.eventBus.typedListeners(event, message, globalOnly, this));
            if (c.isolated) {
                globalOnly = true;
            }
        }
        return handlers;
    }

    private CompletableFuture<Void> runHandlersAsync(List<Consumer<Object>> handlers, Object payload) {
        if (handlers.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        ExecutorService executorService;
        try {
            executorService = executor();
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
        List<CompletableFuture<Throwable>> captures = new ArrayList<>(handlers.size());
        for (Consumer<Object> handler : handlers) {
            try {
                captures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        handler.accept(payload);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }, executorService));
            } catch (Throwable t) {
                captures.add(CompletableFuture.completedFuture(t));
            }
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture<?>[] all = captures.toArray(new CompletableFuture<?>[0]);
        CompletableFuture.allOf(all).whenComplete((v, err) -> {
            Throwable failure = null;
            for (CompletableFuture<Throwable> capture : captures) {
                try {
                    Throwable handlerFailure = capture.join();
                    if (handlerFailure != null) {
                        reportError(handlerFailure);
                        failure = Failures.merge(failure, handlerFailure);
                    }
                } catch (Throwable joinFailure) {
                    reportError(joinFailure);
                    failure = Failures.merge(failure, joinFailure);
                }
            }
            if (err != null) {
                reportError(err);
                failure = Failures.merge(failure, err);
            }
            if (failure != null) {
                result.completeExceptionally(failure);
            } else {
                result.complete(null);
            }
        });
        return result;
    }

    /** 注册带返回值的 handler */
    public Context onReduce(String event, java.util.function.Function<Object, Object> handler) {
        return onReduce(event, handler, EventOptions.DEFAULT);
    }

    /** 注册带返回值的 handler（支持 prepend / global 选项） */
    public Context onReduce(String event, java.util.function.Function<Object, Object> handler,
                            EventOptions options) {
        EventOptions effective = options == null ? EventOptions.DEFAULT : options;
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.onReduce(event, handler, effective);
            effects.push(name, "onReduce:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 收集从当前作用域到根的 reducer（isolate 边界之后仅收集 global reducer） */
    @SuppressWarnings("resource")
    private List<java.util.function.Function<Object, Object>> reducers(String event) {
        List<java.util.function.Function<Object, Object>> all = new ArrayList<>();
        boolean globalOnly = false;
        for (Context c = this; c != null; c = c.parent) {
            all.addAll(c.eventBus.reducers(event, globalOnly, this));
            if (c.isolated) {
                globalOnly = true;
            }
        }
        return all;
    }

    /** serial：顺序调用所有 handler，返回结果列表 */
    public List<Object> dispatchSerial(String event, Object payload) {
        checkAlive();
        return reportingDispatch(() -> EventDispatch.serial(reducers(event), payload));
    }

    /** serial（带超时）：timeoutMs <= 0 表示不限时；单个 handler 在调度线程池执行，支持取消 */
    public List<Object> dispatchSerial(String event, Object payload, long timeoutMs) {
        return dispatchSerial(event, payload, timeoutMs, null);
    }

    /** serial（带超时与取消令牌） */
    public List<Object> dispatchSerial(String event, Object payload, long timeoutMs,
                                       CancelToken token) {
        checkAlive();
        List<java.util.function.Function<Object, Object>> handlers = reducers(event);
        if (handlers.isEmpty()) {
            return List.of();
        }
        return reportingDispatch(() -> EventDispatch.serial(
                handlers, payload, dispatcherOrCreate(), timeoutMs, token));
    }

    /** parallel：并行调用所有 handler，返回结果列表（默认 30s 超时） */
    public List<Object> dispatchParallel(String event, Object payload) {
        return dispatchParallel(event, payload, DEFAULT_DISPATCH_TIMEOUT_MS);
    }

    /** parallel：并行调用，可指定超时（毫秒） */
    public List<Object> dispatchParallel(String event, Object payload, long timeoutMs) {
        checkAlive();
        List<java.util.function.Function<Object, Object>> handlers = reducers(event);
        if (handlers.isEmpty()) {
            // 无 handler 时不创建线程池
            return List.of();
        }
        return reportingDispatch(() -> EventDispatch.parallel(
                handlers, payload, dispatcherOrCreate(), timeoutMs));
    }

    /** 分发失败上报 Context 错误通道后原样抛出 */
    private <T> T reportingDispatch(Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            reportError(e);
            throw e;
        } catch (Error err) {
            reportError(err);
            throw err;
        }
    }

    /** 懒加载线程池，随 Context dispose 关闭 */
    private DispatchExecutor dispatcherOrCreate() {
        DispatchExecutor d = dispatcher;
        if (d == null) {
            lock.lock();
            try {
                // 存活检查与入栈在同一把锁内，避免线程池注册与 dispose 交错
                checkAlive();
                if (dispatcher == null) {
                    dispatcher = new DispatchExecutor(DispatchConfig.defaults());
                    effects.push(name, "dispatch-executor", dispatcher::close);
                }
                d = dispatcher;
            } finally {
                lock.unlock();
            }
        }
        // dispose 后不再分发
        if (disposed) {
            throw new CordisException("Context is disposed: " + name);
        }
        return d;
    }

    /** 供测试/监控读取当前执行器（未触发 parallel 时为 null） */
    public DispatchExecutor dispatcher() {
        return dispatcher;
    }

    /** waterfall：流水线，上一结果作为下一输入 */
    public Object dispatchWaterfall(String event, Object initial) {
        checkAlive();
        return reportingDispatch(() -> EventDispatch.waterfall(reducers(event), initial));
    }

    /** waterfall（带超时）：timeoutMs <= 0 表示不限时；支持取消令牌中止 */
    public Object dispatchWaterfall(String event, Object initial, long timeoutMs) {
        return dispatchWaterfall(event, initial, timeoutMs, null);
    }

    /** waterfall（带超时与取消令牌） */
    public Object dispatchWaterfall(String event, Object initial, long timeoutMs,
                                    CancelToken token) {
        checkAlive();
        List<java.util.function.Function<Object, Object>> handlers = reducers(event);
        if (handlers.isEmpty()) {
            return initial;
        }
        return reportingDispatch(() -> EventDispatch.waterfall(
                handlers, initial, dispatcherOrCreate(), timeoutMs, token));
    }

    /** bail：第一个返回非 null 的 handler 短路 */
    public Object dispatchBail(String event, Object payload) {
        checkAlive();
        return reportingDispatch(() -> EventDispatch.bail(reducers(event), payload));
    }

    /** bail（带超时）：timeoutMs <= 0 表示不限时；支持取消令牌中止 */
    public Object dispatchBail(String event, Object payload, long timeoutMs) {
        return dispatchBail(event, payload, timeoutMs, null);
    }

    /** bail（带超时与取消令牌） */
    public Object dispatchBail(String event, Object payload, long timeoutMs,
                               CancelToken token) {
        checkAlive();
        List<java.util.function.Function<Object, Object>> handlers = reducers(event);
        if (handlers.isEmpty()) {
            return null;
        }
        return reportingDispatch(() -> EventDispatch.bail(
                handlers, payload, dispatcherOrCreate(), timeoutMs, token));
    }

    /** 一次性事件监听：首次触发后自动退订（并发 emit 下也只触发一次），并释放注册 effect */
    public Context once(String event, Consumer<Object> handler) {
        return once(event, handler, EventOptions.DEFAULT);
    }

    /** 一次性事件监听（支持 prepend / global 选项） */
    public Context once(String event, Consumer<Object> handler, EventOptions options) {
        EventOptions effective = options == null ? EventOptions.DEFAULT : options;
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable[] unsub = new Runnable[1];
        Effect[] self = new Effect[1];
        lock.lock();
        try {
            checkAlive();
            unsub[0] = eventBus.on(event, payload -> {
                if (!fired.compareAndSet(false, true)) {
                    return;
                }
                try {
                    handler.accept(payload);
                } finally {
                    if (unsub[0] != null) {
                        unsub[0].run();
                    }
                    // 触发后立即释放注册 effect
                    if (self[0] != null) {
                        effects.remove(self[0]);
                    }
                }
            }, effective);
            self[0] = effects.push(name, "once:" + event, unsub[0]::run);
            if (fired.get()) {
                // 并发触发可能早于退订句柄入栈，此时补做退订与释放
                unsub[0].run();
                effects.remove(self[0]);
            }
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 注册类型化监听；声明父类型的监听器可接收子类型消息 */
    public <M> Context onTyped(String event, Class<M> messageType, java.util.function.Consumer<M> handler) {
        return onTyped(event, messageType, handler, EventOptions.DEFAULT);
    }

    /** 注册类型化监听（支持 prepend / global 选项） */
    public <M> Context onTyped(String event, Class<M> messageType,
                               java.util.function.Consumer<M> handler, EventOptions options) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(messageType, "messageType");
        Objects.requireNonNull(handler, "handler");
        EventOptions effective = options == null ? EventOptions.DEFAULT : options;
        lock.lock();
        try {
            checkAlive();
            Runnable unsubscribe = eventBus.onTyped(event, messageType,
                    payload -> handler.accept(messageType.cast(payload)), effective);
            effects.push(name, "onTyped:" + event, unsubscribe::run);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 发射类型化事件；global 类型化监听器可跨 isolate 边界接收 */
    @SuppressWarnings("resource")
    public <M> Context emitTyped(String event, M message) {
        checkAlive();
        Objects.requireNonNull(message, "message");
        Throwable failure = null;
        boolean globalOnly = false;
        for (Context c = this; c != null; c = c.parent) {
            try {
                c.eventBus.emitTypedLocal(event, message, globalOnly, this, this::reportError);
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
            if (c.isolated) {
                globalOnly = true;
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 异步并发发射类型化事件 */
    public <M> CompletableFuture<Void> emitAsyncTyped(String event, M message) {
        checkAlive();
        Objects.requireNonNull(message, "message");
        return runHandlersAsync(collectTypedListeners(event, message), message);
    }

    /** ready 阶段钩子：依赖全部就绪后执行（由 PluginResolver 触发） */
    public Context onReady(Runnable hook) {
        lock.lock();
        try {
            checkAlive();
            readyHooks.add(hook);
        } finally {
            lock.unlock();
        }
        return this;
    }

    /** 触发一次 ready 钩子；单个 hook 失败不阻断其余 */
    public Context fireReady() {
        List<Runnable> batch;
        lock.lock();
        try {
            checkAlive();
            batch = new ArrayList<>(readyHooks);
            readyHooks.clear();
        } finally {
            lock.unlock();
        }
        Throwable failure = null;
        for (Runnable hook : batch) {
            try {
                // dispose 与 hook 并发时逐个复核存活状态
                checkAlive();
                hook.run();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        Failures.rethrow(failure);
        return this;
    }

    /** 加载插件：派生 Context → apply → ready，并通过 effect 关联子 Context 生命周期。 */
    public Context plugin(Plugin plugin) {
        return mountPlugin(plugin, true, true);
    }

    /** 加载插件；fireReady 决定 apply 后是否立即触发 ready。由 Resolver 管理，不登记直接替换槽位。 */
    Context plugin(Plugin plugin, boolean fireReady) {
        return mountPlugin(plugin, fireReady, false);
    }

    private Context mountPlugin(Plugin plugin, boolean fireReady, boolean trackSlot) {
        checkAlive();
        Objects.requireNonNull(plugin, "plugin");
        String pluginName = Objects.requireNonNull(plugin.name(), "plugin.name");
        Context child;
        Effect registration;
        lock.lock();
        try {
            checkAlive();
            child = new Context(this, pluginName);
            child.injectPolicy = new InjectPolicy(plugin.inject(), child);
            child.boundPlugin = plugin;
            children.add(child);
            // 占位 effect 用于取消正在 apply/ready 的加载
            registration = effects.push(pluginOwner(pluginName), "plugin:" + pluginName, child::dispose);
        } finally {
            lock.unlock();
        }
        try {
            plugin.apply(child);
            if (fireReady) {
                child.fireReady();
            }
        } catch (Throwable t) {
            effects.remove(registration);
            try {
                child.dispose();
            } catch (Throwable disposeFailure) {
                t.addSuppressed(disposeFailure);
            }
            if (t instanceof RuntimeException re) {
                throw new CordisException("Failed to apply plugin: " + pluginName, re);
            }
            // 子 Context 已回收，原始 Error 直接穿透
            if (t instanceof Error err) {
                throw err;
            }
            throw new CordisException("Failed to apply plugin: " + pluginName, t);
        }
        if (trackSlot) {
            lock.lock();
            try {
                if (!child.isDisposed() && !disposed) {
                    pluginSlots.put(pluginName, new PluginSlot(plugin, child));
                }
            } finally {
                lock.unlock();
            }
        }
        return child;
    }

    /**
     * 原地热替换通过 {@link #plugin(Plugin)} 直接加载的插件，复用其子 Context 身份。
     *
     * <p>撤销旧插件全部 effect 后在同一子 Context 上 apply 新实现并触发 ready；
     * 失败时撤销部分副作用并尝试在同一 Context 上恢复旧实现，恢复失败则清理该插件槽位。
     * 由 {@link PluginResolver} 管理的插件请使用 Resolver 的 replace 接口。</p>
     */
    public Context replacePlugin(Plugin replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return replacePlugin(replacement.name(), replacement);
    }

    /** 按插件名原地替换直接加载的插件实现。 */
    public Context replacePlugin(String pluginName, Plugin replacement) {
        checkAlive();
        Objects.requireNonNull(pluginName, "pluginName");
        Objects.requireNonNull(replacement, "replacement");
        if (!pluginName.equals(replacement.name())) {
            throw new IllegalArgumentException(
                    "Replacement name mismatch: slot=" + pluginName + ", plugin=" + replacement.name());
        }
        PluginSlot slot;
        lock.lock();
        try {
            checkAlive();
            PluginSlot found = pluginSlots.get(pluginName);
            if (found == null || found.context.isDisposed()) {
                pluginSlots.remove(pluginName);
                throw new CordisException("Plugin not loaded: " + pluginName);
            }
            slot = found;
        } finally {
            lock.unlock();
        }
        synchronized (slot) {
            checkAlive();
            if (slot.context.isDisposed()) {
                lock.lock();
                try {
                    if (pluginSlots.get(pluginName) == slot) {
                        pluginSlots.remove(pluginName);
                    }
                } finally {
                    lock.unlock();
                }
                throw new CordisException("Plugin context is disposed: " + pluginName);
            }
            Context child = slot.context;
            Plugin previous = slot.plugin;
            try {
                applyDirectPlugin(child, pluginName, replacement);
                slot.plugin = replacement;
                return this;
            } catch (Throwable t) {
                try {
                    // 旧实现恢复：重新 apply/ready 到同一 Context
                    applyDirectPlugin(child, pluginName, previous);
                } catch (Throwable restoreFailure) {
                    t.addSuppressed(restoreFailure);
                    Throwable cleanup = disposeDirectPluginSlot(pluginName, child);
                    if (cleanup != null) {
                        t.addSuppressed(cleanup);
                    }
                    throw failureAsThrowable(t);
                }
                throw failureAsThrowable(t);
            }
        }
    }

    private void applyDirectPlugin(Context child, String pluginName, Plugin plugin) {
        try {
            child.resetPluginScope();
        } catch (Throwable t) {
            throw failureAsThrowable(t);
        }
        child.setDeclaredInject(plugin.inject());
        child.setBoundPlugin(plugin);
        try {
            plugin.apply(child);
            child.fireReady();
        } catch (Throwable t) {
            try {
                child.resetPluginScope();
            } catch (Throwable cleanup) {
                t.addSuppressed(cleanup);
            }
            if (t instanceof RuntimeException re) {
                throw new CordisException("Failed to apply plugin: " + pluginName, re);
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new CordisException("Failed to apply plugin: " + pluginName, t);
        }
    }

    private static RuntimeException failureAsThrowable(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new CordisException(t.getMessage(), t);
    }

    private Throwable disposeDirectPluginSlot(String pluginName, Context child) {
        lock.lock();
        try {
            PluginSlot current = pluginSlots.get(pluginName);
            if (current != null && current.context == child) {
                pluginSlots.remove(pluginName);
            }
        } finally {
            lock.unlock();
        }
        Throwable failure = null;
        try {
            effects.disposeOwner(pluginOwner(pluginName));
        } catch (Throwable t) {
            failure = Failures.merge(failure, t);
        }
        if (child != null) {
            try {
                child.dispose();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        return failure;
    }

    /** 按 owner 卸载插件并释放子 Context */
    public void unload(String pluginName) {
        checkAlive();
        lock.lock();
        try {
            pluginSlots.remove(pluginName);
        } finally {
            lock.unlock();
        }
        effects.disposeOwner(pluginOwner(pluginName));
    }

    public EffectStack effects() {
        return effects;
    }

    public List<Context> children() {
        lock.lock();
        try {
            return List.copyOf(children);
        } finally {
            lock.unlock();
        }
    }

    /** 级联回收子树并撤销自身 effect */
    public void dispose() {
        List<Context> snapshot;
        lock.lock();
        try {
            if (disposed) {
                return;
            }
            disposed = true;
            snapshot = new ArrayList<>(children);
            children.clear();
            pluginSlots.clear();
            errorListeners.clear();
        } finally {
            lock.unlock();
        }
        // 触发当前代际取消并等待活跃任务结束（在释放 children/effect 之前，允许任务使用资源收尾）
        terminateTasks();
        // 先释放自身锁再持父锁，避免死锁
        if (parent != null) {
            parent.detachChild(this);
        }
        // 子树与自身 effect 独立回收，失败聚合抛出
        Throwable failure = null;
        for (Context child : snapshot) {
            try {
                child.dispose();
            } catch (Throwable t) {
                failure = Failures.merge(failure, t);
            }
        }
        try {
            effects.disposeAll();
        } catch (Throwable t) {
            failure = Failures.merge(failure, t);
        } finally {
            dispatcher = null;
            if (parent == null) {
                realmRegistry.clear();
            }
        }
        Failures.rethrow(failure);
    }

    /** 从 children 中移除已回收的子 Context 及其插件槽位登记 */
    private void detachChild(Context child) {
        lock.lock();
        try {
            children.remove(child);
            pluginSlots.values().removeIf(slot -> slot.context == child);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        dispose();
    }

    private void checkAlive() {
        if (disposed) {
            throw new CordisException("Context is disposed: " + name);
        }
    }
}
