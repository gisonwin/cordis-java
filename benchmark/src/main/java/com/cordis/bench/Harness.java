package com.cordis.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 压测驱动：固定并发、预热、稳态测量、秒级采样。
 * 每个 worker 记录单次操作耗时；异常计入错误率而不中断压测。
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
        if (warmupSec > 0) {
            execute(label + " [warmup]", threads, warmupSec, op, null);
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

        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                while (running.get()) {
                    long t0 = System.nanoTime();
                    try {
                        op.run();
                        metrics.record(System.nanoTime() - t0, true);
                    } catch (Throwable e) {
                        errors.incrementAndGet();
                        metrics.record(System.nanoTime() - t0, false);
                    }
                }
            }, "bench-worker-" + label.replaceAll("[^a-zA-Z0-9_-]", "_"));
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }

        start.countDown();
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
                series.add(series.toJson().length(), tail, errors.get());
            }
        }
        return new Result(metrics.snapshot(), series);
    }
}
