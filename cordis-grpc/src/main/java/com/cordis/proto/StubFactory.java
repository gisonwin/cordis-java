package com.cordis.proto;

import com.cordis.exception.CordisException;
import com.cordis.transport.Transport;
import com.cordis.transport.TransportMethods;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 动态代理 stub 工厂：把契约接口调用路由到 Transport，再按 FQN 解析当前实现。
 * 实现替换与 transport 切换对调用方透明。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class StubFactory {

    private final Transport transport;
    /** 同一契约接口复用代理实例，避免高频调用重复创建 */
    private final Map<Class<?>, Object> proxies = new ConcurrentHashMap<>();

    public StubFactory(Transport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    /** 创建一个服务 stub（按契约缓存） */
    @SuppressWarnings("unchecked")
    public <T> T stub(Class<T> serviceInterface) {
        return (T) proxies.computeIfAbsent(serviceInterface, this::createStub);
    }

    @SuppressWarnings("unchecked")
    private <T> T createStub(Class<T> serviceInterface) {
        ProtoServiceKey key = ProtoServiceKey.of(serviceInterface);
        InvocationHandler handler = new StubHandler(key.fqn(), serviceInterface, transport);
        return (T) Proxy.newProxyInstance(
                serviceInterface.getClassLoader(),
                new Class<?>[]{serviceInterface},
                handler);
    }

    public Transport transport() {
        return transport;
    }

    private static final class StubHandler implements InvocationHandler {
        private final String fqn;
        private final Class<?> contract;
        private final Transport transport;

        StubHandler(String fqn, Class<?> contract, Transport transport) {
            this.fqn = fqn;
            this.contract = contract;
            this.transport = transport;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            // Object 方法（toString/hashCode/equals）本地处理
            if (method.getDeclaringClass() == Object.class) {
                return handleObjectMethod(method, args, proxy);
            }
            // 接口 default 方法在代理本地执行
            if (method.isDefault()) {
                return invokeDefault(proxy, method, args);
            }
            // 只转发契约声明且实参签名匹配的方法，避免反射命中 Object 内部方法或错误重载
            TransportMethods.requireContractMethod(contract, method.getName(), args);
            // 运行时异常与 CordisException 原样透传
            return transport.invoke(fqn, method.getName(), args, method.getReturnType());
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

        private Object handleObjectMethod(Method method, Object[] args, Object proxy) {
            switch (method.getName()) {
                case "toString":
                    return "Stub[" + fqn + "]";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new CordisException("Unsupported Object method: " + method.getName());
            }
        }
    }
}
