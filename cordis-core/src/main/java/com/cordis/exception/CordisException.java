package com.cordis.exception;

/**
 * Cordis 内核异常基类。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class CordisException extends RuntimeException {

    public CordisException(String message) {
        super(message);
    }

    public CordisException(String message, Throwable cause) {
        super(message, cause);
    }
}
