package com.cordis.transport;

import com.cordis.exception.CordisException;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Transport 反射调用公共工具：参数可赋值判定、重载消歧与返回值校验。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
final class TransportReflect {

    private TransportReflect() {
    }

    /** 参数个数校验 + 可赋值判定（支持装箱；null 实参视为通配） */
    static boolean paramsMatch(Method method, Object[] args) {
        int actual = paramCount(args);
        if (method.getParameterCount() != actual) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            Object arg = args[i];
            if (arg != null && !box(params[i]).isAssignableFrom(box(arg.getClass()))) {
                return false;
            }
        }
        return true;
    }

    /** 实参精确类型数组（null 视为 Object.class，供 getMethod 精确匹配） */
    static Class<?>[] paramTypes(Object[] args) {
        if (args == null) {
            return new Class<?>[0];
        }
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] == null ? Object.class : args[i].getClass();
        }
        return types;
    }

    static int paramCount(Object[] args) {
        return args == null ? 0 : args.length;
    }

    /** candidate 的每个参数类型都不宽于 other */
    static boolean isMoreSpecific(Method candidate, Method other) {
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
    static List<Method> filterMostSpecific(List<Method> matches) {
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

    /** 校验并转换反射调用结果 */
    @SuppressWarnings("unchecked")
    static <R> R castResult(Object result, Class<R> returnType, String context) {
        if (result == null) {
            return null;
        }
        Class<?> expected = box(returnType);
        if (!expected.isInstance(result)) {
            throw new CordisException("Return type mismatch for " + context
                    + ": expected " + returnType.getName() + " but got " + result.getClass().getName());
        }
        return (R) result;
    }

    static Class<?> box(Class<?> type) {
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
}
