package com.cordis.exception;

/**
 * 服务名重复提供（严格模式下同一 Context 重复 provide，或严格模式下插件声明了
 * 已被另一活跃插件提供的服务名）。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public class DuplicateServiceException extends CordisException {

    public DuplicateServiceException(String message) {
        super(message);
    }
}
