package com.comicdrama.workflow.service;

/** Skill 参数/输入校验失败（Controller 映射为 400）。 */
public class SkillValidationException extends RuntimeException {

    public SkillValidationException(String message) {
        super(message);
    }
}
