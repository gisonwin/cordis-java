package com.cordis;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServiceFactSourceTest {

    static final class Provider implements Plugin {
        @Override
        public String name() {
            return "provider";
        }

        @Override
        public List<String> provides() {
            return List.of(); // 故意不声明，仅运行时 ctx.provide
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("svc", "V");
        }
    }

    static final class Consumer implements Plugin {
        @Override
        public String name() {
            return "consumer";
        }

        @Override
        public List<String> inject() {
            return List.of("svc");
        }

        @Override
        public void apply(Context ctx) {
            ctx.provide("consumed", "OK:" + ctx.resolve("svc"));
        }
    }

    @Test
    void undeclaredServiceInvisibleByDefault() {
        Context root = new Context();
        try {
            PluginResolver resolver = new PluginResolver(root);
            resolver.register(new Consumer()).register(new Provider()).resolve();

            assertTrue(resolver.isActivated("provider"));
            assertFalse(resolver.isActivated("consumer"));
            assertTrue(root.resolveOptional("svc").isEmpty());
        } finally {
            root.dispose();
        }
    }

    @Test
    void trackProvidedServicesMakesRuntimeRegistrationTheSourceOfTruth() {
        Context root = new Context();
        try {
            PluginResolver resolver = new PluginResolver(root).trackProvidedServices(true);
            resolver.register(new Consumer()).register(new Provider()).resolve();

            assertTrue(resolver.isActivated("provider"));
            assertTrue(resolver.isActivated("consumer"));
            assertEquals("V", root.resolve("svc"));
            assertEquals("OK:V", root.resolve("consumed"));
        } finally {
            root.dispose();
        }
    }
}
