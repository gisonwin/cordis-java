package com.example.telemetry;

import java.util.List;

/**
 * 示例共享的设备存储服务契约。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface DeviceStore {

    void register(String deviceId);

    boolean exists(String deviceId);

    List<String> devices();

    void close();

    boolean isClosed();
}
