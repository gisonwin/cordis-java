package com.cordis.bench;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L4 轻量断言式单测：用最小循环次数直接驱动插拔疲劳 / 失败回退 / ClassLoader 热重载场景，
 * 验证报告结构完整、无资源泄漏违规，不依赖完整压测时长。
 */
class L4FatigueTest {

    @Test
    void l4CyclesProduceReportsWithNoResourceViolations() {
        BenchOptions opt = new BenchOptions();
        opt.cycles = 1;

        List<L1Baseline.Report> reports = L4Fatigue.run(opt);

        assertEquals(4, reports.size(), "L4 应产出 4 个场景");
        assertTrue(reports.get(0).label().startsWith("L4 resolver unload/reload"), reports.get(0).label());
        assertTrue(reports.get(1).label().startsWith("L4 ConfigReloader generation"), reports.get(1).label());
        assertTrue(reports.get(2).label().startsWith("L4 ConfigReloader failure fallback"), reports.get(2).label());
        assertTrue(reports.get(3).label().startsWith("L4 PluginHotReloader classloader"), reports.get(3).label());

        // 每个场景都有非空指标快照（qps 与延迟分位可序列化）
        for (L1Baseline.Report report : reports) {
            assertTrue(report.snapshot().qps() > 0, report.label() + " qps 应大于 0");
            assertTrue(report.seriesJson() != null && report.seriesJson().contains("cycles"),
                    report.label() + " 应含 cycles 序列");
        }

        assertTrue(L4Fatigue.violations().isEmpty(),
                "资源回收/失败回退检查不应有违规: " + L4Fatigue.violations());
    }
}
