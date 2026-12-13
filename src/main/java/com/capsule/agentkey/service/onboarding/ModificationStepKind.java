package com.capsule.agentkey.service.onboarding;

/**
 * M6-04：修改步骤类型。
 */
public enum ModificationStepKind {

    /** 在指定行之前插入内容 */
    INSERT_BEFORE_LINE,

    /** 替换指定行的内容 */
    REPLACE_LINE,

    /** 替换整个文件内容 */
    REPLACE_FILE,

    /** 删除指定行 */
    DELETE_LINE
}
