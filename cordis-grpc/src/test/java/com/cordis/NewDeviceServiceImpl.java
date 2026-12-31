package com.cordis;

import com.google.protobuf.StringValue;

/** DeviceService 替换实现（验证 stub 重绑定）
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class NewDeviceServiceImpl implements DeviceService {

    @Override
    public StringValue query(StringValue request) {
        return StringValue.of("NEW:" + request.getValue());
    }

    @Override
    public boolean control(StringValue request) {
        return false;
    }
}
