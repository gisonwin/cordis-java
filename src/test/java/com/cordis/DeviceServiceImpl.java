package com.cordis;

import com.google.protobuf.StringValue;

/** DeviceService 默认实现
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class DeviceServiceImpl implements DeviceService {

    @Override
    public StringValue query(StringValue request) {
        return StringValue.of("QUERY:" + request.getValue());
    }

    @Override
    public boolean control(StringValue request) {
        return true;
    }
}
