package com.example.telemetry;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 遥测服务：记录设备读数并进行阈值判断。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class TelemetryService {

    private final DeviceStore store;
    private final String label;
    private final int threshold;
    private final Map<String, Integer> latest = new ConcurrentHashMap<>();
    private final AtomicInteger records = new AtomicInteger();
    private volatile boolean closed;

    public TelemetryService(DeviceStore store, String label, int threshold) {
        this.store = store;
        this.label = label;
        this.threshold = threshold;
    }

    public void record(String deviceId, int value) {
        if (closed) {
            throw new IllegalStateException("telemetry service is closed");
        }
        if (!store.exists(deviceId)) {
            throw new IllegalArgumentException("unknown device: " + deviceId);
        }
        latest.put(deviceId, value);
        records.incrementAndGet();
    }

    public int latest(String deviceId) {
        Integer value = latest.get(deviceId);
        return value == null ? -1 : value;
    }

    public int records() {
        return records.get();
    }

    public String label() {
        return label;
    }

    public int threshold() {
        return threshold;
    }

    public boolean isClosed() {
        return closed;
    }

    public void close() {
        closed = true;
        latest.clear();
    }
}
