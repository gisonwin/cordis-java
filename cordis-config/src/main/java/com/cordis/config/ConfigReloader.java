package com.cordis.config;

import com.cordis.Context;
import com.cordis.PluginResolver;
import com.cordis.exception.CordisException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * cordis.yml 配置热重载器。轮询配置内容指纹，变化时先在独立的新代 Context 中
 * 完成加载，再切换引用并回收旧代；失败时保留旧代并回调 onError。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class ConfigReloader implements AutoCloseable {

    private final Context root;
    private final Path ymlPath;
    private final long pollIntervalMs;
    private final ScheduledExecutorService scheduler;

    private final AtomicReference<Generation> current = new AtomicReference<>();
    private final AtomicReference<Throwable> lastError = new AtomicReference<>();
    private final AtomicLong fingerprint = new AtomicLong(-1L);
    private final AtomicLong generationNo = new AtomicLong(0L);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 连续加载失败次数，用于指数退避（避免坏配置每个轮询周期都重建一代） */
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    /** 退避截止时刻（System.nanoTime）；0 表示不限制 */
    private volatile long nextRetryAtNanos;
    private static final long MAX_RETRY_BACKOFF_MS = 30_000L;
    /** 串行化 reloadNow，防止调度线程与主动调用并发重建导致 scope 泄漏 */
    private final Object reloadLock = new Object();

    private volatile Consumer<PluginResolver> onReload = r -> { };
    private volatile Consumer<Throwable> onError = t -> { };

    public ConfigReloader(Context root, Path ymlPath) {
        this(root, ymlPath, 1000L);
    }

    public ConfigReloader(Context root, Path ymlPath, long pollIntervalMs) {
        this.root = Objects.requireNonNull(root, "root");
        this.ymlPath = Objects.requireNonNull(ymlPath, "ymlPath");
        if (pollIntervalMs < 50L) {
            throw new IllegalArgumentException("pollIntervalMs must be >= 50");
        }
        this.pollIntervalMs = pollIntervalMs;
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cordis-config-reload-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        // 随 root 生命周期关闭；注册失败时回收调度线程
        try {
            root.effect("config-reloader:" + ymlPath, this::close);
        } catch (Throwable t) {
            scheduler.shutdownNow();
            throw t;
        }
    }

    public ConfigReloader onReload(Consumer<PluginResolver> listener) {
        this.onReload = Objects.requireNonNull(listener, "onReload");
        return this;
    }

    public ConfigReloader onError(Consumer<Throwable> listener) {
        this.onError = Objects.requireNonNull(listener, "onError");
        return this;
    }

    /** 首次加载并启动轮询；首轮失败只记录错误，不阻断后续轮询自愈 */
    public ConfigReloader start() {
        checkOpen();
        if (!started.compareAndSet(false, true)) {
            return this;
        }
        try {
            reloadNow();
        } catch (Throwable t) {

            recordError(t);
        }
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    if (System.nanoTime() < nextRetryAtNanos) {
                        // 退避窗口内跳过重载
                        return;
                    }
                    reloadNow();
                } catch (Throwable t) {

                    recordError(t);
                }
            }, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // 与 close() 并发时关闭优先
            if (!closed.get()) {
                throw e;
            }
        }
        return this;
    }

    /**
     * 主动检查配置指纹；有变化则重建一代。
     *
     * @return true 表示发生了重载；配置文件缺失/不可读/加载失败时返回 false 并通过 onError 上报
     */
    public boolean reloadNow() {
        checkOpen();
        Generation toNotify;
        synchronized (reloadLock) {
            checkOpen();
            ConfigSnapshot snapshot;
            try {
                snapshot = readSnapshot();
            } catch (RuntimeException e) {

                recordFailure(e);
                return false;
            }
            long fp = snapshot.fingerprint();
            if (current.get() != null && fp == fingerprint.get()) {
                return false;
            }
            String content = snapshot.content();
            Generation old = current.get();
            Generation next;
            long candidateGen = generationNo.get() + 1;
            Context scope = null;
            try {
                // 在独立的新代 Context 中加载，失败不影响旧代
                scope = root.derive("cordis-config-gen-" + candidateGen);
                PluginResolver resolver = CordisConfigLoader.load(scope, content);
                next = new Generation(scope, resolver);
            } catch (Throwable t) {
                // 加载失败时回收刚派生的 scope，且不覆盖原始错误
                if (scope != null) {
                    try {
                        scope.dispose();
                    } catch (Throwable rollback) {
                        t.addSuppressed(rollback);
                    }
                }
                recordFailure(t);
                return false;
            }
            // 加载期间可能发生重入 close()（例如插件 apply 内关闭），此时不得再发布新代
            if (closed.get()) {
                try {
                    next.resolver().close();
                } catch (Throwable rollback) {
                    recordError(rollback);
                }
                try {
                    next.scope().dispose();
                } catch (Throwable rollback) {
                    recordError(rollback);
                }
                return false;
            }
            // 成功后切换引用并推进代际号
            generationNo.set(candidateGen);
            current.set(next);
            fingerprint.set(fp);
            lastError.set(null);
            resetRetry();
            // 关闭旧代 resolver 与 scope，避免残留监听器与定位器
            if (old != null) {
                try {
                    old.resolver().close();
                } catch (Throwable t) {
                    recordError(t);
                }
                try {
                    old.scope().dispose();
                } catch (Throwable t) {
                    recordError(t);
                }
            }
            toNotify = next;
        }
        // onReload 在锁外执行；仅当该代仍为当前代且 reloader 未关闭时回调
        if (!closed.get() && current.get() == toNotify) {
            try {
                onReload.accept(toNotify.resolver());
            } catch (Throwable t) {
                // 回调失败不等于加载失败：只上报 onError，不污染 lastError
                notifyError(t);
            }
        }
        return true;
    }


    private ConfigSnapshot readSnapshot() {
        try {
            if (!Files.exists(ymlPath)) {
                throw new CordisException("Config file not found: " + ymlPath);
            }
            byte[] bytes = Files.readAllBytes(ymlPath);
            // 指纹与内容来自同一次读取；SHA-256 取前 64 位
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            long result = 0L;
            for (int i = 0; i < 8; i++) {
                result = (result << 8) | (digest[i] & 0xFFL);
            }
            return new ConfigSnapshot(result, new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CordisException("Failed to read config snapshot: " + ymlPath, e);
        }
    }

    private void recordError(Throwable t) {
        lastError.set(t);
        notifyError(t);
    }

    private void notifyError(Throwable t) {
        try {
            onError.accept(t);
        } catch (Throwable ignored) {
            // 错误回调自身失败不打断轮询
        }
    }

    /** 记录失败并进入指数退避，上限 30s */
    private void recordFailure(Throwable t) {
        recordError(t);
        int failures = consecutiveFailures.incrementAndGet();
        long backoff = pollIntervalMs;
        for (int i = 1; i < failures && backoff < MAX_RETRY_BACKOFF_MS; i++) {
            backoff *= 2;
        }
        nextRetryAtNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.min(backoff, MAX_RETRY_BACKOFF_MS));
    }


    private void resetRetry() {
        consecutiveFailures.set(0);
        nextRetryAtNanos = 0L;
    }

    public PluginResolver currentResolver() {
        Generation g = current.get();
        return g == null ? null : g.resolver();
    }

    public Context currentScope() {
        Generation g = current.get();
        return g == null ? null : g.scope();
    }

    public long generation() {
        return generationNo.get();
    }

    public Throwable lastError() {
        return lastError.get();
    }

    public Path ymlPath() {
        return ymlPath;
    }

    private void checkOpen() {
        if (closed.get()) {
            throw new CordisException("ConfigReloader is closed: " + ymlPath);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (reloadLock) {
            scheduler.shutdownNow();
            Generation g = current.getAndSet(null);
            if (g != null) {
                // 旧代回收失败只记录，不阻断 close()
                try {
                    g.resolver().close();
                } catch (Throwable t) {
                    recordError(t);
                }
                try {
                    g.scope().dispose();
                } catch (Throwable t) {
                    recordError(t);
                }
            }
        }
    }

    private record Generation(Context scope, PluginResolver resolver) {
    }

    private record ConfigSnapshot(long fingerprint, String content) {
    }
}
