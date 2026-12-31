package com.cordis.exception;

/**
 * 插件配置校验失败。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class ConfigValidationException extends CordisException {

    public ConfigValidationException(String message) {
        super(message);
    }

    public ConfigValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
