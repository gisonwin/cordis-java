package com.cordis.proto;

import com.cordis.exception.CordisException;
import com.cordis.stream.StreamObserver;
import com.cordis.transport.StreamingTransport;
import com.cordis.transport.TransportMethods;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流式 stub 工厂：把带 {@link ServerStreaming}/{@link ClientStreaming}/{@link BidiStreaming}
 * 注解的接口方法路由到 {@link StreamingTransport} 的对应流模式。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class StreamStub {

    private final StreamingTransport transport;
    /** 同一流式契约复用代理实例 */
    private final Map<Class<?>, Object> proxies = new ConcurrentHashMap<>();

    public StreamStub(StreamingTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    /** 创建一个实现给定流式契约接口的动态代理（按契约缓存） */
    @SuppressWarnings("unchecked")
    public <T> T stub(Class<T> contract) {
        return (T) proxies.computeIfAbsent(contract, this::createStub);
    }

    @SuppressWarnings("unchecked")
    private <T> T createStub(Class<T> contract) {
        ProtoServiceKey key = ProtoServiceKey.of(contract);
        InvocationHandler handler = (proxy, method, args) -> dispatch(proxy, key.fqn(), contract, method, args);
        return (T) Proxy.newProxyInstance(
                contract.getClassLoader(), new Class<?>[]{contract}, handler);
    }

    @SuppressWarnings("unchecked")
    private Object dispatch(Object proxy, String fqn, Class<?> contract, Method method, Object[] args) {
        // Object 方法（toString/equals/hashCode）直接本地处理
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "toString" -> "StreamStub(" + fqn + ")";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && args[0] == proxy;
                default -> throw new CordisException("Unsupported Object method: " + method.getName());
            };
        }
        // 接口 default 方法在代理本地执行
        if (method.isDefault()) {
            return invokeDefault(proxy, method, args);
        }
        Object[] a = args == null ? new Object[0] : args;
        TransportMethods.requireContractMethod(contract, method.getName(), a);
        String grpcMethod = method.getName();
        if (method.isAnnotationPresent(ServerStreaming.class)) {
            requireArgs(a, 2, "server streaming expects (request, StreamObserver)");
            transport.serverStream(fqn, grpcMethod, a[0], (StreamObserver<Object>) a[1]);
            return null;
        }
        if (method.isAnnotationPresent(ClientStreaming.class)) {
            requireArgs(a, 1, "client streaming expects (StreamObserver)");
            return transport.clientStream(fqn, grpcMethod, (StreamObserver<Object>) a[0]);
        }
        if (method.isAnnotationPresent(BidiStreaming.class)) {
            requireArgs(a, 1, "bidi streaming expects (StreamObserver)");
            return transport.bidiStream(fqn, grpcMethod, (StreamObserver<Object>) a[0]);
        }
        throw new CordisException("Stream method missing streaming annotation: " + grpcMethod
                + " (annotate with @ServerStreaming/@ClientStreaming/@BidiStreaming)");
    }

    private static Object invokeDefault(Object proxy, Method method, Object[] args) {
        try {
            return InvocationHandler.invokeDefault(proxy, method, args);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new CordisException("Default method failed: " + method.getName(), t);
        }
    }

    private static void requireArgs(Object[] args, int expected, String hint) {
        if (args.length != expected) {
            throw new CordisException("Bad stream method args: expected " + expected + ", " + hint);
        }
    }
}
