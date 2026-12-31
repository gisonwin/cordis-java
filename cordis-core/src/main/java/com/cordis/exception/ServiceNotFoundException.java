package com.cordis.exception;

/**
 * 依赖的服务未在 Context 树中提供。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class ServiceNotFoundException extends CordisException {

    public ServiceNotFoundException(String serviceName) {
        super("Service not found: " + serviceName);
    }
}
