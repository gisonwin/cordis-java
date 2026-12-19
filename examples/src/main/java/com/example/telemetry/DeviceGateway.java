package com.example.telemetry;

/**
 * 网关契约接口，通过 {@code @ProtoService} 声明 FQN 服务键。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
@com.cordis.proto.ProtoService("example.telemetry.v1.DeviceGateway")
public interface DeviceGateway {

    String status(String deviceId);

    boolean setReading(String deviceId, int value);
}
