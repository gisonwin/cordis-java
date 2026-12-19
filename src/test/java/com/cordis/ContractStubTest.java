package com.cordis;

import com.cordis.proto.ProtoServiceKey;
import com.cordis.proto.StubFactory;
import com.cordis.transport.GrpcTransport;
import com.cordis.transport.LocalTransport;
import com.google.protobuf.StringValue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约服务键、动态代理 stub、类型化事件与 ready 阶段测试。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
class ContractStubTest {

    @Test
    void protoServiceKeyParsesFqn() {
        ProtoServiceKey key = ProtoServiceKey.of(DeviceService.class);

        assertEquals("cordis.demo.v1.DeviceService", key.fqn());
        assertEquals("cordis.demo.v1", key.packageName());
        assertEquals("DeviceService", key.shortName());
        assertEquals(key, ProtoServiceKey.ofFqn("cordis.demo.v1.DeviceService"));
    }

    @Test
    void stubViaLocalTransportInvokesImplementation() {
        Context root = new Context();
        // 用 FQN 作为服务键注册实现
        root.provide("cordis.demo.v1.DeviceService", new DeviceServiceImpl());

        StubFactory factory = new StubFactory(new LocalTransport(root));
        DeviceService stub = factory.stub(DeviceService.class);

        assertNotNull(stub);
        StringValue result = stub.query(StringValue.of("dev1"));
        assertEquals("QUERY:dev1", result.getValue());
        assertTrue(stub.control(StringValue.of("dev1")));
    }

    @Test
    void stubSeesReplacedImplementation() {
        Context root = new Context();
        root.provide("cordis.demo.v1.DeviceService", new DeviceServiceImpl());
        StubFactory factory = new StubFactory(new LocalTransport(root));
        DeviceService stub = factory.stub(DeviceService.class);

        assertEquals("QUERY:a", stub.query(StringValue.of("a")).getValue());

        // 替换实现：stub 引用不变，调用落到新实现
        root.provide("cordis.demo.v1.DeviceService", new NewDeviceServiceImpl());

        assertEquals("NEW:a", stub.query(StringValue.of("a")).getValue());
    }

    @Test
    void typedEventFiltersByMessageType() {
        Context root = new Context();
        List<String> strings = new ArrayList<>();
        List<Integer> integers = new ArrayList<>();

        root.onTyped("evt", StringValue.class, m -> strings.add(m.getValue()));
        root.onTyped("evt", Integer.class, integers::add);

        root.emitTyped("evt", StringValue.of("hello"));
        root.emitTyped("evt", 42);

        assertEquals(List.of("hello"), strings);
        assertEquals(List.of(42), integers);
    }

    @Test
    void readyHookFiresAfterPluginActivation() {
        Context root = new Context();
        AtomicInteger readyCount = new AtomicInteger();

        Plugin cache = new Plugin() {
            public String name() { return "cache"; }
            public List<String> inject() { return List.of("dbSvc"); }
            public void apply(Context ctx) {
                ctx.onReady(() -> {
                    // ready 阶段：依赖已就绪，可以做基于依赖的初始化
                    ctx.resolve("dbSvc");
                    readyCount.incrementAndGet();
                });
            }
        };

        PluginResolver resolver = new PluginResolver(root).register(cache);

        // 依赖未就绪 → pending，ready 不触发
        resolver.resolve();
        assertEquals(0, readyCount.get());

        // 依赖就绪 → 激活插件 → ready 触发
        root.provide("dbSvc", "DB");
        assertEquals(1, readyCount.get());
        assertTrue(resolver.isActivated("cache"));
    }

    @Test
    void grpcTransportIsPluggable() {
        try (GrpcTransport transport = new GrpcTransport("localhost:9090")) {
            StubFactory factory = new StubFactory(transport);
            DeviceService stub = factory.stub(DeviceService.class);
            assertNotNull(stub);
            assertFalse(factory.transport().name().isEmpty());
        }
    }
}
