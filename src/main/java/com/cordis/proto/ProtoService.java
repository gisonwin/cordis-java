package com.cordis.proto;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注一个 Java 接口对应的 protobuf 服务契约。
 *
 * <p>value = protobuf 全限定服务名（FQN），如 {@code cordis.demo.v1.DeviceService}。</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
/**
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public @interface ProtoService {

    /** protobuf 服务全限定名 */
    String value();

    /** 描述 */
    String description() default "";
}
