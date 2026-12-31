package com.cordis.exception;

/**
 * 插件通过 Context 解析了未在 Plugin.inject() 中声明的服务。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class ServiceAccessException extends CordisException {

    public ServiceAccessException(String message) {
        super(message);
    }
}
