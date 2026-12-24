package com.cordis.bench;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 采集并序列化 benchmark 执行环境，保证报告可独立复现。
 *
 * <p>包含时间戳、主机、JDK/JVM 信息与参数、堆配置、GC 收集器、
 * OS 版本与架构、CPU 型号与核数、物理内存。采集失败时以 {@code null} 降级，
 * 不影响 benchmark 本身。</p>
 */
final class Environment {

    private Environment() {
    }

    static String toJson() {
        List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        long heapInitMb = memory.getHeapMemoryUsage().getInit() / (1024 * 1024);
        long heapMaxMb = memory.getHeapMemoryUsage().getMax() / (1024 * 1024);
        List<String> gcNames = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(GarbageCollectorMXBean::getName)
                .collect(Collectors.toList());

        StringBuilder sb = new StringBuilder("{");
        field(sb, "timestamp", Instant.now().toString(), true);
        field(sb, "hostname", hostname(), true);
        field(sb, "pid", String.valueOf(ProcessHandle.current().pid()), false);
        field(sb, "jdk", System.getProperty("java.version"), true);
        field(sb, "jvmVendor", System.getProperty("java.vendor"), true);
        field(sb, "jvmName", System.getProperty("java.vm.name"), true);
        field(sb, "jvmVersion", System.getProperty("java.vm.version"), true);
        field(sb, "jvmArgs", jsonArray(jvmArgs), false);
        field(sb, "heapInitMb", String.valueOf(heapInitMb), false);
        field(sb, "heapMaxMb", String.valueOf(heapMaxMb), false);
        field(sb, "gcCollectors", jsonArray(gcNames), false);
        field(sb, "os", System.getProperty("os.name"), true);
        field(sb, "osVersion", System.getProperty("os.version"), true);
        field(sb, "osArch", System.getProperty("os.arch"), true);
        field(sb, "availableProcessors",
                String.valueOf(Runtime.getRuntime().availableProcessors()), false);
        field(sb, "cpuModel", cpuModel(), true);
        field(sb, "totalMemoryMb", String.valueOf(totalMemoryMb()), false);
        // 去掉末尾逗号
        if (sb.charAt(sb.length() - 1) == ',') {
            sb.setLength(sb.length() - 1);
        }
        return sb.append('}').toString();
    }

    private static void field(StringBuilder sb, String key, String value, boolean quoted) {
        if (value == null) {
            return; // 采集失败字段直接省略
        }
        sb.append('"').append(key).append("\":");
        sb.append(quoted ? quote(value) : value);
        sb.append(',');
    }

    static String quote(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static String jsonArray(List<String> items) {
        return items.stream().map(Environment::quote)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 /proc/cpuinfo 读取 CPU 型号；非 Linux 或不可读时返回 null。 */
    private static String cpuModel() {
        return procFirstMatch(Path.of("/proc/cpuinfo"), "^model name\\s*:\\s*(.+)$");
    }

    /** 从 /proc/meminfo 读取物理内存总量（MB）；不可读时返回 -1。 */
    private static long totalMemoryMb() {
        String line = procFirstMatch(Path.of("/proc/meminfo"), "^MemTotal:\\s*(\\d+)\\s*kB$");
        if (line == null) {
            return -1;
        }
        try {
            return Long.parseLong(line) / 1024;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String procFirstMatch(Path file, String regex) {
        if (!Files.isReadable(file)) {
            return null;
        }
        var pattern = java.util.regex.Pattern.compile(regex);
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            for (String line : (Iterable<String>) lines::iterator) {
                var m = pattern.matcher(line);
                if (m.find()) {
                    return m.group(1).trim();
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }
}
