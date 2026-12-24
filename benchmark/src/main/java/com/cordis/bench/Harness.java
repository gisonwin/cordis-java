package com.cordis.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 压测驱动：固定并发、预热、稳态测量、秒级采样。
 *
 * <p>每个 worker 用独立的 {@link Metrics.Shard} 写延迟直方图，异常计入错误率但不中断压测。
 * 单次耗时记录为「上一次完成到本次完成」，worker 被 GC 或线程切换阻塞产生的间隙会算到下一次请求上，
 * 在闭环压测下近似补偿 coordinated omission。</p>
 */
final class Harness {

    @FunctionalInterface
    interface Operation {
        void run() throws Throwable;
    }

    @FunctionalInterface
    interface SecondHook {
        void onSecond(long second, Metrics.WindowSnapshot window, long cumulativeErrors);
    }

    static final class Result {
        final Metrics.Snapshot snapshot;
        final Metrics.SecondSeries series;

        Result(Metrics.Snapshot snapshot, Metrics.SecondSeries series) {
            this.snapshot = snapshot;
            this.series = series;
        }
    }

    private Harness() {
    }

    /** 预热 + 稳态测量，返回稳态快照与秒级序列。 */
    static Result run(String label, int threads, int warmupSec, int measureSec, Operation op) {
        return run(label, threads, warmupSec, measureSec, op, null);
    }

    static Result run(String label, int threads, int warmupSec, int measureSec,
                      Operation op, SecondHook hook) {
        return run(label, threads, warmupSec, measureSec, op, hook, null);
    }

    /** 测量开始前的回调，用于把热插拔切换事件的时间窗和秒级采样对应起来。 */
    static Result run(String label, int threads, int warmupSec, int measureSec,
                      Operation op, SecondHook hook, Runnable beforeMeasure) {
        if (warmupSec > 0) {
            execute(label + " [warmup]", threads, warmupSec, op, null);
        }
        if (beforeMeasure != null) {
            beforeMeasure.run();
        }
        return execute(label, threads, measureSec, op, hook);
    }

    private static Result execute(String label, int threads, int durationSec,
                                  Operation op, SecondHook hook) {
        Metrics metrics = new Metrics();
        Metrics.SecondSeries series = new Metrics.SecondSeries();
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch start = new CountDownLatch(1);
        AtomicLong errors = new AtomicLong();
        List<Thread> workers = new ArrayList<>();
        String workerName = "bench-worker-" + label.replaceAll("[^a-zA-Z0-9_-]", "_");

        for (int i = 0; i < threads; i++) {
            Metrics.Shard shard = metrics.newShard();
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long lastEnd = 0L;
                while (running.get()) {
                    long t0 = System.nanoTime();
                    boolean ok = true;
                    try {
                        op.run();
                    } catch (Throwable e) {
                        ok = false;
                        errors.incrementAndGet();
                    }
                    long end = System.nanoTime();
                    long duration = end - t0;
                    long recorded = lastEnd == 0L ? duration : end - lastEnd;
                    lastEnd = end;
                    metrics.record(shard, recorded, ok);
                }
            }, workerName);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }

        Thread sampler = null;
        if (hook != null) {
            sampler = new Thread(() -> {
                long sec = 0;
                while (running.get()) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    Metrics.WindowSnapshot w = metrics.drainWindow();
                    series.add(sec, w, errors.get());
                    hook.onSecond(sec, w, errors.get());
                    sec++;
                }
            }, "bench-sampler");
            sampler.setDaemon(true);
            sampler.start();
        }

        start.countDown();
        try {
            Thread.sleep(durationSec * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            running.set(false);
        }
        for (Thread t : workers) {
            try {
                t.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (sampler != null) {
            try {
                sampler.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Metrics.WindowSnapshot tail = metrics.drainWindow();
            if (tail.ops() > 0) {
                series.addNext(tail, errors.get());
            }
        }
        return new Result(metrics.snapshot(), series);
    }
}
