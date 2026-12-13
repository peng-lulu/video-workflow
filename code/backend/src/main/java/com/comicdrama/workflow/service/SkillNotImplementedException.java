package com.comicdrama.workflow.service;

/**
 * 执行器骨架尚未实现（Controller 映射为结构化 501）。
 *
 * MVP 只实现 text / image / template 三种执行器；video / audio / qa 返回 501 而不是 500 裸堆栈。
 */
public class SkillNotImplementedException extends RuntimeException {

    private final String executorType;

    public SkillNotImplementedException(String executorType, String message) {
        super(message);
        this.executorType = executorType;
    }

    public String getExecutorType() {
        return executorType;
    }
}
