package com.cordis.transport;

/**
 * Transport 抽象：stub 调用如何到达服务实现。
 *
 * <p>LocalTransport 提供进程内直调，GrpcTransport 提供跨进程调用；
 * 内核只认「FQN + 方法名 + 参数」，不关心 transport 实现。</p>
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface Transport {

    /**
     * 调用一个 protobuf 服务方法。
     *
     * @param fqn        服务全限定名
     * @param methodName 方法名
     * @param args       参数
     * @param <R>        返回类型
     * @return 调用结果
     */
    <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType);

    /**
     * 带单次调用超时的调用；timeoutMs &lt;= 0 时使用 transport 默认策略。
     * 默认实现忽略 timeoutMs 直接调用 {@link #invoke(String, String, Object[], Class)}。
     */
    default <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType,
                         long timeoutMs) {
        return invoke(fqn, methodName, args, returnType);
    }

    /** transport 名称 */
    String name();
}
