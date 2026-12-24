package com.cordis.bench;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsTest {

    @Test
    void windowPercentilesUseAllSamplesInsteadOfTruncatingAtFirstFiftyThousand() {
        Metrics metrics = new Metrics();
        Metrics.Shard shard = metrics.newShard();
        // 前 50k 条为 1ms，之后 70k 条为 10ms；旧实现只保留前 50k 样本，会误报 P99≈1ms
        for (int i = 0; i < 50_000; i++) {
            metrics.record(shard, 1_000_000L, true);
        }
        for (int i = 0; i < 70_000; i++) {
            metrics.record(shard, 10_000_000L, true);
        }
        Metrics.WindowSnapshot window = metrics.drainWindow();
        assertEquals(120_000, window.ops());
        assertTrue(window.p99Ms() >= 5.0, "P99 应反映全部窗口样本，实际=" + window.p99Ms());
        assertTrue(window.maxMs() >= 10.0, "max 应包含后段样本，实际=" + window.maxMs());
    }

    @Test
    void secondSeriesKeepsContiguousSecondIndexes() {
        Metrics.SecondSeries series = new Metrics.SecondSeries();
        Metrics.WindowSnapshot w = new Metrics.WindowSnapshot(10, 1.0, 0.1, 0.2, 1.0, 32);
        series.add(0, w, 0);
        series.addNext(w, 0);
        series.addNext(w, 0);
        String json = series.toJson();
        assertTrue(json.contains("\"sec\":0"));
        assertTrue(json.contains("\"sec\":1"));
        assertTrue(json.contains("\"sec\":2"));
    }
}
