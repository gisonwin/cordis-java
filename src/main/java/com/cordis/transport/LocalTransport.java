package com.cordis.transport;

import com.cordis.Context;
import com.cordis.exception.CordisException;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地直调 transport：按 FQN 从 Context 解析实现并反射调用。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class LocalTransport implements Transport {

    private final Context root;

    public LocalTransport(Context root) {
        this.root = root;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> R invoke(String fqn, String methodName, Object[] args, Class<R> returnType) {
        Object service = root.resolveOptional(fqn)
                .orElseThrow(() -> new CordisException("Service not registered: " + fqn));
        try {
            Method method = findMethod(service.getClass(), methodName, args);
            Object result = method.invoke(service, prepareArgs(method, args));
            return TransportReflect.castResult(result, returnType,
                    fqn + "." + methodName);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            // Error 与运行时业务异常原样透传
            if (cause instanceof Error error) {
                throw error;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new CordisException("Local invoke failed: " + fqn + "." + methodName, cause);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new CordisException("Local invoke failed: " + fqn + "." + methodName, e);
        }
    }

    /** 精确签名优先，否则按可赋值类型选择最具体候选，支持 varargs。 */
    private Method findMethod(Class<?> clazz, String name, Object[] args) throws NoSuchMethodException {
        try {
            Method exact = clazz.getMethod(name, TransportReflect.paramTypes(args));
            if (TransportMethods.isObjectMethod(exact)) {
                throw new NoSuchMethodException(name + " is an Object method");
            }
            return accessible(exact);
        } catch (NoSuchMethodException exactMiss) {
            List<Method> matches = new ArrayList<>();
            for (Method m : clazz.getMethods()) {
                if (!m.getName().equals(name) || m.isBridge() || m.isSynthetic()
                        || TransportMethods.isObjectMethod(m)) {
                    continue;
                }
                if (matchesMethod(m, args)) {
                    matches.add(m);
                }
            }
            if (matches.size() > 1) {
                matches = TransportReflect.filterMostSpecific(matches);
            }
            if (matches.size() == 1) {
                return accessible(matches.get(0));
            }
            if (matches.size() > 1) {
                throw new CordisException("Ambiguous local method: " + clazz.getName()
                        + "." + name + ", candidates=" + matches);
            }
            throw exactMiss;
        }
    }

    private static boolean matchesMethod(Method method, Object[] args) {
        int actual = args == null ? 0 : args.length;
        if (method.isVarArgs()) {
            return matchesVarArgs(method.getParameterTypes(), args, actual);
        }
        return method.getParameterCount() == actual && TransportReflect.paramsMatch(method, args);
    }

    private static boolean matchesVarArgs(Class<?>[] params, Object[] args, int actual) {
        int fixed = params.length - 1;
        if (!params[fixed].isArray() || actual < fixed) {
            return false;
        }
        for (int i = 0; i < fixed; i++) {
            if (args[i] != null
                    && !TransportReflect.box(params[i]).isAssignableFrom(
                            TransportReflect.box(args[i].getClass()))) {
                return false;
            }
        }
        Class<?> component = TransportReflect.box(params[fixed].getComponentType());
        for (int i = fixed; i < actual; i++) {
            if (args[i] != null && !component.isAssignableFrom(TransportReflect.box(args[i].getClass()))) {
                return false;
            }
        }
        return true;
    }

    /** varargs 调用前把尾部实参打包成数组 */
    private static Object[] prepareArgs(Method method, Object[] args) {
        if (!method.isVarArgs()) {
            return args;
        }
        int actual = args == null ? 0 : args.length;
        int fixed = method.getParameterCount() - 1;
        Class<?> arrayType = method.getParameterTypes()[fixed];

        if (actual == method.getParameterCount()
                && (args[fixed] == null || arrayType.isInstance(args[fixed]))) {
            return args;
        }
        Class<?> component = arrayType.getComponentType();
        Object rest = Array.newInstance(component, Math.max(0, actual - fixed));
        for (int i = fixed; i < actual; i++) {
            Array.set(rest, i - fixed, args[i]);
        }
        Object[] packed = new Object[method.getParameterCount()];
        System.arraycopy(args == null ? new Object[0] : args, 0, packed, 0, Math.min(fixed, actual));
        packed[fixed] = rest;
        return packed;
    }

    /** 兼容非 public 实现类：尝试放开公开方法访问，无法访问时统一抛 CordisException */
    private static Method accessible(Method method) {
        boolean accessible;
        try {
            accessible = method.trySetAccessible();
        } catch (RuntimeException e) {
            // 例如模块化下的 InaccessibleObjectException
            throw new CordisException("Cannot access service method: " + method, e);
        }
        if (!accessible) {
            throw new CordisException("Cannot access service method: " + method);
        }
        return method;
    }

    @Override
    public String name() {
        return "local";
    }
}
