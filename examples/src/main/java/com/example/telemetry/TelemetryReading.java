package com.example.telemetry;

/**
 * 遥测读数事件。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public record TelemetryReading(String deviceId, int value) {
}
