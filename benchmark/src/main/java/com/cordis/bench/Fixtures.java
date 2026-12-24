package com.cordis.bench;

import com.cordis.Context;
import com.cordis.Plugin;
import com.cordis.config.CordisConfigLoader;
import com.cordis.proto.ProtoService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 压测用的插件与契约夹具。
 *
 * <p>刻意让每个插件都提供可解析服务并注册可逆 effect，便于观测
 * 「依赖解析 / 副作用回收 / 资源泄漏」的真实成本。</p>
 */
final class Fixtures {

    static final String FQN = "cordis.bench.v1.EchoService";
    static final AtomicInteger ACTIVE_SERVICES = new AtomicInteger();
    /** 防止 JIT 消除返回结果和 payload 拷贝。 */
    private static final Object[] SINK = new Object[2];

    static void blackhole(Object o) {
        SINK[0] = o;
    }

    private Fixtures() {
    }

    /** 契约接口（对应 protobuf 服务键）；LocalTransport 与 StubFactory 按方法名反射调用。 */
    @ProtoService(FQN)
    public interface EchoService {
        String echo(String payload);
    }

    /** 无业务阻塞的回显实现，返回定长字符串以模拟不同 payload。 */
    public static final class EchoServiceImpl implements EchoService {
        private final int responseBytes;

        public EchoServiceImpl(int responseBytes) {
            this.responseBytes = Math.max(1, responseBytes);
        }

        @Override
        public String echo(String payload) {
            if (payload.length() == responseBytes) {
                // new String(String) 会共享底层数组，这里先转 char[] 再构造，确保真的复制了数据
                char[] chars = payload.toCharArray();
                return new String(chars);
            }
            return "x".repeat(responseBytes);
        }
    }

    /**
     * 配置驱动插件：由 CordisConfigLoader 反射实例化，支持线性链与菱形依赖。
     * options.index 决定服务名，options.inject 决定依赖，供 YAML 自由编排拓扑。
     */
    public static final class ChainPlugin implements Plugin, CordisConfigLoader.ConfigAware {
        private int index;
        private List<String> inject = List.of();
        private int payloadBytes = 64;

        @Override
        public void configure(Map<String, Object> options) {
            Object idx = options.get("index");
            if (idx != null) {
                index = Integer.parseInt(String.valueOf(idx));
            }
            Object in = options.get("inject");
            if (in != null) {
                if (in instanceof List<?> list) {
                    inject = list.stream().map(String::valueOf).toList();
                } else {
                    inject = List.of(String.valueOf(in));
                }
            }
            Object bytes = options.get("payloadBytes");
            if (bytes != null) {
                payloadBytes = Integer.parseInt(String.valueOf(bytes));
            }
        }

        @Override
        public String name() {
            return "chain-" + index;
        }

        @Override
        public List<String> inject() {
            return inject;
        }

        @Override
        public List<String> provides() {
            return List.of("bench.chain." + index);
        }

        @Override
        public void apply(Context ctx) {
            EchoService impl = new EchoServiceImpl(payloadBytes);
            ctx.provide("bench.chain." + index, impl);
            ACTIVE_SERVICES.incrementAndGet();
            ctx.effect("chain-" + index + "-close", ACTIVE_SERVICES::decrementAndGet);
        }
    }

    /** 生成线性/菱形插件链 YAML（供 CordisConfigLoader.load 使用）。 */
    static String chainYaml(int count, int payloadBytes, boolean diamond) {
        StringBuilder sb = new StringBuilder("plugins:\n");
        for (int i = 0; i < count; i++) {
            sb.append("  c").append(i).append(":\n");
            sb.append("    className: com.cordis.bench.Fixtures$ChainPlugin\n");
            sb.append("    provides: [bench.chain.").append(i).append("]\n");
            sb.append("    options:\n");
            sb.append("      index: ").append(i).append('\n');
            sb.append("      payloadBytes: ").append(payloadBytes).append('\n');
            if (i > 0) {
                if (diamond && i >= 2) {
                    sb.append("    inject: [bench.chain.").append(i - 1)
                            .append(", bench.chain.").append(i - 2).append("]\n");
                } else {
                    sb.append("    inject: [bench.chain.").append(i - 1).append("]\n");
                }
            }
        }
        return sb.toString();
    }

    /** 生成仅含一条简单插件的 YAML（供 ConfigReloader 代际切换使用）。 */
    static String simpleYaml(String tag, int payloadBytes) {
        return "plugins:\n"
                + "  echo:\n"
                + "    className: com.cordis.bench.Fixtures$ChainPlugin\n"
                + "    provides: [bench.chain.0]\n"
                + "    options:\n"
                + "      index: 0\n"
                + "      payloadBytes: " + payloadBytes + '\n'
                + "# tag=" + tag + '\n';
    }

    /** 直接以编程方式构建插件链（不经 YAML），L2/L3 热插拔用。 */
    static List<Plugin> chainPlugins(int count, int payloadBytes) {
        List<Plugin> plugins = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final int idx = i;
            plugins.add(new Plugin() {
                @Override
                public String name() {
                    return "chain-" + idx;
                }

                @Override
                public List<String> inject() {
                    return idx == 0 ? List.of() : List.of("bench.chain." + (idx - 1));
                }

                @Override
                public List<String> provides() {
                    return List.of("bench.chain." + idx);
                }

                @Override
                public void apply(Context ctx) {
                    ctx.provide("bench.chain." + idx, new EchoServiceImpl(payloadBytes));
                    ACTIVE_SERVICES.incrementAndGet();
                    ctx.effect("chain-" + idx + "-close", ACTIVE_SERVICES::decrementAndGet);
                }
            });
        }
        return plugins;
    }
}
