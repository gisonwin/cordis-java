package com.cordis.exception;

/**
 * 插件依赖图中出现循环依赖。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class CircularDependencyException extends CordisException {

    public CircularDependencyException(String message) {
        super(message);
    }
}
