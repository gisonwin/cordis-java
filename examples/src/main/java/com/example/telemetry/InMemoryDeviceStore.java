package com.example.telemetry;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存设备存储。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class InMemoryDeviceStore implements DeviceStore {

    private final Set<String> devices = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    @Override
    public void register(String deviceId) {
        ensureOpen();
        devices.add(deviceId);
    }

    @Override
    public boolean exists(String deviceId) {
        return !closed && devices.contains(deviceId);
    }

    @Override
    public List<String> devices() {
        return devices.stream().sorted().toList();
    }

    @Override
    public void close() {
        closed = true;
        devices.clear();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("device store is closed");
        }
    }
}
