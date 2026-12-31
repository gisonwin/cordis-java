package com.cordis;

import com.cordis.proto.ProtoService;
import com.google.protobuf.StringValue;

/** 示例 protobuf 服务契约（对应 src/main/proto/cordis/demo.proto 的 DeviceService） */
@ProtoService(value = "cordis.demo.v1.DeviceService", description = "设备服务契约")
/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface DeviceService {

    StringValue query(StringValue request);

    boolean control(StringValue request);
}
