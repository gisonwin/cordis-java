package com.cordis.bench;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L3 轻量断言式单测：预置拐点并发以跳过 L2 阶梯压测，用最小参数驱动热插拔冲击场景，
 * 验证 4 个场景均产出非空吞吐与秒级窗口/切换事件序列，不依赖完整压测时长。
 */
class L3HotSwapTest {

    @Test
    void l3HotSwapProducesReportsWithSwapEvents() {
        BenchOptions opt = new BenchOptions();
        opt.threads = 4;
        opt.warmupSec = 0;
        opt.measureSec = 1;
        opt.repeats = 2;
        opt.cycles = 1;

        // 预置拐点并发，跳过 findKneeThreads 的 5 档并发阶梯压测（仅测 L3 热插拔本身）
        L2Steady.lastKneeThreads = 4;

        List<L1Baseline.Report> reports = L3HotSwap.run(opt);

        assertEquals(4, reports.size(), "L3 应产出 4 个场景（resolver 稳态/突发 + reloader + burst）");
        assertTrue(reports.get(0).label().startsWith("L3 resolver unload"), reports.get(0).label());
        assertTrue(reports.get(1).label().contains("burst"), reports.get(1).label());
        assertTrue(reports.get(2).label().startsWith("L3 ConfigReloader generation"), reports.get(2).label());
        assertTrue(reports.get(3).label().contains("burst hot-swap"), reports.get(3).label());

        for (L1Baseline.Report report : reports) {
            assertTrue(report.snapshot().qps() > 0, report.label() + " qps 应大于 0");
            String series = report.seriesJson();
            assertTrue(series != null && series.contains("seconds"), report.label() + " 应含秒级窗口");
            assertTrue(series.contains("swaps"), report.label() + " 应含切换事件");
        }
    }
}
