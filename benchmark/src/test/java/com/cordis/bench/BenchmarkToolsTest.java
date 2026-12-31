package com.cordis.bench;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.infra.Blackhole;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 统计、参数校验与并发采样工具测试。 */
class BenchmarkToolsTest {

    @Test
    void ci95SmallSampleTValues() {
        // 样本 [0, 2]：mean=1, sample stddev=sqrt(2), n=2, df=1, t=12.706
        Stats two = new Stats(new double[]{0, 2});
        assertEquals(12.706 * Math.sqrt(2) / Math.sqrt(2), two.ci95(), 1e-6);

        // 样本 [0, 1, 2]：mean=1, sample stddev=1, n=3, df=2, t=4.303
        Stats three = new Stats(new double[]{0, 1, 2});
        assertEquals(4.303 / Math.sqrt(3), three.ci95(), 1e-6);

        // df=1..40 查表：n=31(df=30) 用 2.042，n=41(df=40) 用 2.021；df>40 回退 1.96
        double[] n31 = new double[31];
        double[] n41 = new double[41];
        double[] n42 = new double[42];
        for (int i = 0; i < 31; i++) {
            n31[i] = i;
        }
        for (int i = 0; i < 41; i++) {
            n41[i] = i;
            n42[i] = i;
        }
        n42[41] = 41;
        assertEquals(2.042 * new Stats(n31).stddev() / Math.sqrt(31),
                new Stats(n31).ci95(), 1e-6);
        assertEquals(2.021 * new Stats(n41).stddev() / Math.sqrt(41),
                new Stats(n41).ci95(), 1e-6);
        assertEquals(1.96 * new Stats(n42).stddev() / Math.sqrt(42),
                new Stats(n42).ci95(), 1e-6);
    }

    @Test
    void benchOptionsRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--threads"}));
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--threads", "abc"}));
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--threads", "0"}));
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--measure", "-1"}));
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--layer", "unknown"}));
        assertThrows(IllegalArgumentException.class, () -> BenchOptions.parse(new String[]{"--unknown"}));

        for (String layer : BenchOptions.LAYERS) {
            assertEquals(layer, BenchOptions.parse(new String[]{"--layer", layer}).layer);
        }
    }

    @Test
    void buildReportEscapesLayerValue() {
        BenchOptions opt = new BenchOptions();
        opt.layer = "l1\"bad";
        String json = BenchmarkMain.buildReport(opt, java.util.List.of(),
                java.util.List.of("leak \"a\"\nline2"), 1L);
        assertTrue(json.contains("\"layer\": \"l1\\\"bad\""), json);
        assertTrue(json.contains("\"leak \\\"a\\\"\\nline2\""), json);
    }

    @Test
    void concurrentDrainWindowKeepsSamples() throws Exception {
        Metrics metrics = new Metrics();
        Metrics.Shard shard = metrics.newShard();
        int count = 10_000;
        for (int i = 0; i < count; i++) {
            metrics.record(shard, 1_000_000L, true);
        }
        int readers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(readers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            for (int i = 0; i < readers; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int j = 0; j < 20; j++) {
                            metrics.drainWindow();
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertNull(failure.get(), String.valueOf(failure.get()));
            // 全部 sample 只被消费一次：累计直方图总数应正好等于写入数
            String histogram = metrics.snapshot().histogramJson();
            var matcher = java.util.regex.Pattern.compile("\"total\":(\\d+)").matcher(histogram);
            assertTrue(matcher.find(), histogram);
            assertEquals(count, Long.parseLong(matcher.group(1)), histogram);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void jmhLocalStubEchoTakesBlackhole() throws Exception {
        Method m = JmhL1.class.getMethod("localStubEcho", Blackhole.class);
        assertNotNull(m);
    }

    @Test
    void roundFileNaming() {
        java.nio.file.Path base = java.nio.file.Path.of("/tmp/out/report.json");
        assertEquals(java.nio.file.Path.of("/tmp/out/report-round3.json"),
                BenchmarkMain.roundFile(base, 3));
    }

    /** 长稳模式生成最终报告与逐轮报告。 */
    @Test
    void enduranceWritesFinalAndRoundReports() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("cordis-endurance-test-");
        java.nio.file.Path report = dir.resolve("report.json");
        java.nio.file.Path log = dir.resolve("endurance.log");
        try {
            String javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String classpath = System.getProperty("surefire.test.class.path",
                    System.getProperty("java.class.path"));
            Process proc = new ProcessBuilder(
                    javaBin, "-Dendurance.hours=0.0002",
                    "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", classpath,
                    BenchmarkMain.class.getName(),
                    "--layer", "l4", "--endurance", "--cycles", "1",
                    "--out", report.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            // 先等待进程退出，再读取重定向的输出文件
            boolean finished = proc.waitFor(60, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
            }
            assertTrue(finished, "长稳模式进程应在 60s 内结束");
            String output = java.nio.file.Files.exists(log)
                    ? java.nio.file.Files.readString(log) : "";
            assertEquals(0, proc.exitValue(), output);

            assertTrue(java.nio.file.Files.exists(report), output);
            String json = java.nio.file.Files.readString(report);
            assertTrue(java.util.regex.Pattern.compile("\"scenarios\": \\[\\s*\\{", java.util.regex.Pattern.DOTALL)
                    .matcher(json).find(), "最终报告不应为空: " + json);
            assertTrue(json.contains("\"label\""), json);
            long roundFiles;
            try (var stream = java.nio.file.Files.list(dir)) {
                roundFiles = stream.filter(p -> p.getFileName().toString().startsWith("report-round"))
                        .count();
            }
            assertTrue(roundFiles >= 1, "应至少生成一轮报告文件");
        } finally {
            try (var stream = java.nio.file.Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (java.io.IOException ignored) {
                        // 清理临时文件，忽略失败
                    }
                });
            }
        }
    }
}
