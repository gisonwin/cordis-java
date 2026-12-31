package com.cordis.transport;

import com.cordis.exception.CordisException;

import java.lang.reflect.Method;

/**
 * 契约方法白名单：动态代理只转发服务接口声明的方法。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public final class TransportMethods {

    private TransportMethods() {
    }

    /** 校验方法名属于契约接口（含继承接口），且不是 Object 方法 */
    public static void requireContractMethod(Class<?> contract, String methodName) {
        for (Method method : contract.getMethods()) {
            if (method.getName().equals(methodName) && method.getDeclaringClass() != Object.class) {
                return;
            }
        }
        throw new CordisException("Method not declared by service contract: "
                + contract.getName() + "." + methodName);
    }

    /** 校验方法属于契约接口且实参匹配其签名 */
    public static void requireContractMethod(Class<?> contract, String methodName, Object[] args) {
        for (Method method : contract.getMethods()) {
            if (method.getName().equals(methodName) && method.getDeclaringClass() != Object.class
                    && TransportReflect.paramsMatch(method, args)) {
                return;
            }
        }
        throw new CordisException("Method not declared by service contract: "
                + contract.getName() + "." + methodName);
    }

    /** 反射候选过滤：拒绝 Object 方法（getClass/wait/notify/hashCode 等） */
    public static boolean isObjectMethod(Method method) {
        return method.getDeclaringClass() == Object.class;
    }
}
