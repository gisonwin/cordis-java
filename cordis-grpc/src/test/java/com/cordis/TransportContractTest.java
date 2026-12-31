package com.cordis;

import com.cordis.exception.CordisException;
import com.cordis.proto.ProtoService;
import com.cordis.proto.StreamStub;
import com.cordis.proto.StubFactory;
import com.cordis.stream.StreamObserver;
import com.cordis.transport.GrpcTransport;
import com.cordis.transport.LocalTransport;
import com.cordis.transport.StreamingTransport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stub 代理、反射调用与 Transport 行为测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class TransportContractTest {

    @ProtoService("test.v1.Contract")
    interface DummyContract {
        void stream(Object req, StreamObserver<Object> observer);
    }

    @Test
    void streamStubProxyIsReflexive() {
        GrpcTransport transport = new GrpcTransport("127.0.0.1:1");
        try {
            StreamingTransport st = transport;
            DummyContract proxy = new StreamStub(st).stub(DummyContract.class);
            assertTrue(proxy.equals(proxy));
            assertFalse(proxy.equals(new Object()));
        } finally {
            transport.close();
        }
    }

    public static class FakeStub {
        public String echo(CharSequence s) {
            return "E" + s;
        }
    }

    @Test
    void grpcInvokeToleratesSubtypeArguments() {
        GrpcTransport transport = new GrpcTransport("127.0.0.1:1");
        try {
            transport.registerStub("fake", new FakeStub());
            Object result = transport.invoke("fake", "echo", new Object[]{"abc"}, String.class);
            assertEquals("Eabc", result);
        } finally {
            transport.close();
        }
    }

    @Test
    void typedEventSupportsDeclaredSupertype() {
        Context root = new Context();
        List<String> base = new ArrayList<>();
        List<String> exact = new ArrayList<>();
        root.onTyped("evt", CharSequence.class, m -> base.add(m.toString()));
        root.onTyped("evt", String.class, m -> exact.add(m));

        root.emitTyped("evt", "hello");
        assertEquals(List.of("hello"), base, "声明父类型的监听器应收到子类型消息");
        assertEquals(List.of("hello"), exact);

        root.emitTyped("evt", 42);
        assertEquals(1, base.size(), "不匹配的监听器不应被触发");
        assertEquals(1, exact.size());
    }

    public static class OverloadedImpl {
        public String echo(CharSequence s) {
            return "CS:" + s;
        }

        public String echo(Integer i) {
            return "INT:" + i;
        }
    }

    @Test
    void localTransportPicksAssignableOverload() {
        Context root = new Context();
        root.provide("overloaded", new OverloadedImpl());
        LocalTransport transport = new LocalTransport(root);

        assertEquals("CS:abc",
                transport.invoke("overloaded", "echo", new Object[]{"abc"}, String.class));
        assertEquals("INT:7",
                transport.invoke("overloaded", "echo", new Object[]{7}, String.class));
    }

    static final class PackagePrivateImpl {
        public String ping(String s) {
            return "P:" + s;
        }
    }

    @Test
    void localTransportInvokesPackagePrivate() {
        Context root = new Context();
        root.provide("pkg", new PackagePrivateImpl());
        assertEquals("P:x", new LocalTransport(root)
                .invoke("pkg", "ping", new Object[]{"x"}, String.class));
    }

    @ProtoService("test.v1.Failing")
    interface FailingContract {
        String boom();
    }

    public static class FailingImpl implements FailingContract {
        @Override
        public String boom() {
            throw new IllegalStateException("user boom");
        }
    }

    @Test
    void stubPropagatesUserRuntimeException() {
        Context root = new Context();
        root.provide("test.v1.Failing", new FailingImpl());
        FailingContract stub = new StubFactory(new LocalTransport(root)).stub(FailingContract.class);

        IllegalStateException e = assertThrows(IllegalStateException.class, stub::boom);
        assertEquals("user boom", e.getMessage());
    }

    public static class VarargsImpl {
        public String join(String prefix, String... parts) {
            return prefix + ":" + String.join(",", parts);
        }
    }

    @Test
    void localTransportSupportsVarargs() {
        Context root = new Context();
        root.provide("varargs", new VarargsImpl());
        LocalTransport transport = new LocalTransport(root);

        assertEquals("p:a,b", transport.invoke("varargs", "join",
                new Object[]{"p", "a", "b"}, String.class));
        assertEquals("p:", transport.invoke("varargs", "join",
                new Object[]{"p"}, String.class));
    }

    public static class ObjectArgImpl {
        public String take(CharSequence value) {
            return "cs:" + value;
        }
    }

    @Test
    void objectArgNotTreatedAsNullWildcard() {
        Context root = new Context();
        root.provide("obj", new ObjectArgImpl());
        LocalTransport transport = new LocalTransport(root);

        com.cordis.exception.CordisException e =
                assertThrows(com.cordis.exception.CordisException.class,
                        () -> transport.invoke("obj", "take", new Object[]{new Object()}, Object.class));
        assertTrue(e.getCause() instanceof NoSuchMethodException,
                "应按无匹配处理，而不是误匹配后调用失败: " + e.getCause());
    }

    @Test
    void localTransportSingleVararg() {
        Context root = new Context();
        root.provide("varargs", new VarargsImpl());
        LocalTransport transport = new LocalTransport(root);

        assertEquals("p:a", transport.invoke("varargs", "join",
                new Object[]{"p", "a"}, String.class));
        assertEquals("p:", transport.invoke("varargs", "join",
                new Object[]{"p"}, String.class));
        assertEquals("p:a,b", transport.invoke("varargs", "join",
                new Object[]{"p", new String[]{"a", "b"}}, String.class));
    }

    @ProtoService("audit.DefaultMethodService")
    public interface DefaultMethodService {
        String ping(String value);

        default String greet(String value) {
            return "hi-" + value;
        }
    }

    public static class DefaultMethodServiceImpl {
        public String ping(String value) {
            return "pong-" + value;
        }
    }

    @Test
    void stubInvokesDefaultMethodLocally() {
        Context root = new Context();
        root.provide("audit.DefaultMethodService", new DefaultMethodServiceImpl());
        DefaultMethodService stub =
                new StubFactory(new LocalTransport(root)).stub(DefaultMethodService.class);

        assertEquals("hi-x", stub.greet("x"));
        assertEquals("pong-x", stub.ping("x"));
        root.dispose();
    }

    public static class NullableVarargsImpl {
        public int size(String... values) {
            return values == null ? -1 : values.length;
        }
    }

    @Test
    void localTransportExplicitNullVarargs() {
        Context root = new Context();
        root.provide("nullable-varargs", new NullableVarargsImpl());
        LocalTransport transport = new LocalTransport(root);

        assertEquals(-1, transport.invoke("nullable-varargs", "size", new Object[]{null}, int.class));
        assertEquals(1, transport.invoke("nullable-varargs", "size",
                new Object[]{new String[]{null}}, int.class));
        root.dispose();
    }

    @Test
    void grpcDeadlineIsAppliedToGeneratedStub() {
        try (com.cordis.transport.GrpcTransport transport =
                     new com.cordis.transport.GrpcTransport("127.0.0.1:1")) {
            DeadlineStub stub = new DeadlineStub();
            transport.registerStub("fake.Deadline", stub);
            assertEquals("ok", transport.invoke("fake.Deadline", "echo",
                    new Object[]{"ok"}, String.class));
            assertEquals(30_000L, stub.appliedMillis);
            transport.withDeadline(1234L);
            transport.invoke("fake.Deadline", "echo", new Object[]{"ok"}, String.class);
            assertEquals(1234L, stub.appliedMillis);
        }
    }

    public static final class DeadlineStub {
        long appliedMillis = -1L;

        public DeadlineStub withDeadlineAfter(long timeout, TimeUnit unit) {
            appliedMillis = unit.toMillis(timeout);
            return this;
        }

        public String echo(String value) {
            return value;
        }
    }

    @Test
    void transportRejectsObjectMethods() {
        Context root = new Context();
        root.provide("svc", new Object());
        LocalTransport transport = new LocalTransport(root);
        assertThrows(CordisException.class,
                () -> transport.invoke("svc", "wait", new Object[0], void.class));
        assertThrows(CordisException.class,
                () -> transport.invoke("svc", "getClass", new Object[0], Class.class));
    }

    @Test
    void transportsValidateReturnType() {
        Context root = new Context();
        root.provide("typed", new OverloadedImpl());
        CordisException local = assertThrows(CordisException.class,
                () -> new LocalTransport(root).invoke("typed", "echo", new Object[]{"abc"}, Integer.class));
        assertTrue(local.getMessage().contains("Return type mismatch"), local.getMessage());

        try (com.cordis.transport.GrpcTransport grpc =
                     new com.cordis.transport.GrpcTransport("127.0.0.1:1")) {
            grpc.registerStub("typed", new DeadlineStub());
            CordisException remote = assertThrows(CordisException.class,
                    () -> grpc.invoke("typed", "echo", new Object[]{"ok"}, Integer.class));
            assertTrue(remote.getMessage().contains("Return type mismatch"), remote.getMessage());
        }
    }
}
