package com.cordis;

/**
 * 同名服务重复 provide 的策略。
 * @author <a href=mailto:gisonwin@qq.com>Gison.Win</a>
 */
public enum DuplicateServicePolicy {
    /** 默认：同 Context 重复 provide 替换旧注册并撤销旧 effect（兼容既有行为） */
    REPLACE,
    /** 严格：同 Context 重复 provide 抛 DuplicateServiceException；Resolver 激活时拒绝冲突的 declared provides */
    REJECT
}
