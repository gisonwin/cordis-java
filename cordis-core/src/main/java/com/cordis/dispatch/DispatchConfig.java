package com.cordis.dispatch;

import java.util.Objects;

/**
 * 线程池事件分发配置：核心线程数为 CPU 核数，最大线程数为 2 倍核数，有界队列。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class DispatchConfig {

    private final int corePoolSize;
    private final int maxPoolSize;
    private final int queueCapacity;
    private final long keepAliveSeconds;
    private final long awaitTerminationSeconds;
    private final boolean daemon;
    private final String threadNamePrefix;

    public DispatchConfig(int corePoolSize, int maxPoolSize, int queueCapacity,
                          long keepAliveSeconds, long awaitTerminationSeconds,
                          boolean daemon, String threadNamePrefix) {
        if (corePoolSize < 1 || maxPoolSize < corePoolSize) {
            throw new IllegalArgumentException("expect 1 <= corePoolSize <= maxPoolSize");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be >= 1");
        }
        this.corePoolSize = corePoolSize;
        this.maxPoolSize = maxPoolSize;
        this.queueCapacity = queueCapacity;
        this.keepAliveSeconds = Math.max(1, keepAliveSeconds);
        this.awaitTerminationSeconds = Math.max(1, awaitTerminationSeconds);
        this.daemon = daemon;
        this.threadNamePrefix = Objects.requireNonNull(threadNamePrefix, "threadNamePrefix");
    }

    /** 面向通用场景的默认配置 */
    public static DispatchConfig defaults() {
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        return new DispatchConfig(cores, cores * 2, 256, 60, 10, true, "cordis-dispatch-");
    }

    public int corePoolSize() {
        return corePoolSize;
    }

    public int maxPoolSize() {
        return maxPoolSize;
    }

    public int queueCapacity() {
        return queueCapacity;
    }

    public long keepAliveSeconds() {
        return keepAliveSeconds;
    }

    public long awaitTerminationSeconds() {
        return awaitTerminationSeconds;
    }

    public boolean daemon() {
        return daemon;
    }

    public String threadNamePrefix() {
        return threadNamePrefix;
    }

    /** 供测试/极端场景构造的紧凑配置 */
    public static DispatchConfig small(int core, int max, int queue) {
        return new DispatchConfig(core, max, queue, 5, 5, true, "cordis-dispatch-");
    }

    @Override
    public String toString() {
        return "DispatchConfig{core=" + corePoolSize + ", max=" + maxPoolSize
                + ", queue=" + queueCapacity + ", keepAlive=" + keepAliveSeconds + "s}";
    }
}
