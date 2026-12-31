package com.cordis.transport;

import com.cordis.stream.StreamObserver;

/**
 * 流式传输抽象：为 {@link Transport} 补充 server/client/bidi 三种流模式。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public interface StreamingTransport extends Transport {

    /** server streaming：一个请求，多个响应，通过 observer 推回 */
    <Req, Resp> void serverStream(String fqn, String methodName, Req request,
                                  StreamObserver<Resp> observer);

    /** client streaming：多个请求（通过返回的 observer 写入），一个响应 */
    <Req, Resp> StreamObserver<Req> clientStream(String fqn, String methodName,
                                                 StreamObserver<Resp> responseObserver);

    /** bidirectional streaming：双向多元素 */
    <Req, Resp> StreamObserver<Req> bidiStream(String fqn, String methodName,
                                               StreamObserver<Resp> responseObserver);
}
