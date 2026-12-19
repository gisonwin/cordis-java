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
            return (R) result;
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
            Method exact = clazz.getMethod(name, paramTypes(args));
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
                matches = filterMostSpecific(matches);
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
        return method.getParameterCount() == actual && paramsMatch(method.getParameterTypes(), args);
    }

    private static boolean matchesVarArgs(Class<?>[] params, Object[] args, int actual) {
        int fixed = params.length - 1;
        if (!params[fixed].isArray() || actual < fixed) {
            return false;
        }
        for (int i = 0; i < fixed; i++) {
            if (args[i] != null && !box(params[i]).isAssignableFrom(box(args[i].getClass()))) {
                return false;
            }
        }
        Class<?> component = params[fixed].getComponentType();
        for (int i = fixed; i < actual; i++) {
            if (args[i] != null && !box(component).isAssignableFrom(box(args[i].getClass()))) {
                return false;
            }
        }
        return true;
    }

    /** 参数可赋值判定（支持装箱；null 实参视为通配，不对真实 Object 实参放宽） */
    private static boolean paramsMatch(Class<?>[] params, Object[] args) {
        if (params.length != (args == null ? 0 : args.length)) {
            return false;
        }
        for (int i = 0; i < params.length; i++) {
            if (args[i] == null) {
                continue;
            }
            if (!box(params[i]).isAssignableFrom(box(args[i].getClass()))) {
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

    private static Class<?>[] paramTypes(Object[] args) {
        if (args == null) {
            return new Class<?>[0];
        }
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] == null ? Object.class : args[i].getClass();
        }
        return types;
    }

    /** 兼容非 public 实现类：尝试放开公开方法访问，无法访问时抛出 CordisException */
    private static Method accessible(Method method) {
        if (!method.trySetAccessible()) {
            throw new CordisException("Cannot access service method: " + method);
        }
        return method;
    }

    /** 候选方法是否比另一个更具体：每个参数类型都不宽于对方 */
    private static boolean isMoreSpecific(Method candidate, Method other) {
        Class<?>[] left = candidate.getParameterTypes();
        Class<?>[] right = other.getParameterTypes();
        for (int i = 0; i < left.length; i++) {
            if (!box(right[i]).isAssignableFrom(box(left[i]))) {
                return false;
            }
        }
        return true;
    }

    /** 多候选中过滤出最具体重载（被其余候选严格支配的淘汰） */
    private static List<Method> filterMostSpecific(List<Method> matches) {
        List<Method> mostSpecific = new ArrayList<>();
        for (Method candidate : matches) {
            boolean dominated = false;
            for (Method other : matches) {
                if (candidate != other && isMoreSpecific(other, candidate)
                        && !isMoreSpecific(candidate, other)) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                mostSpecific.add(candidate);
            }
        }
        return mostSpecific;
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        if (type == char.class) {
            return Character.class;
        }
        return type;
    }

    @Override
    public String name() {
        return "local";
    }
}
