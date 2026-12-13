package com.comicdrama.workflow.dto;

/**
 * Skill 执行器声明：type 决定用哪个执行器（text/image/video/audio/template/qa）。
 *
 * prompt 是文本执行器的提示词模板，支持 {{参数名}} 占位符（由 TextSkillExecutor 渲染）。
 */
public class SkillExecutorSpec {

    /** text | image | video | audio | template | qa */
    private String type = "text";
    /** 模型语义：text / image / video / audio（执行器按需读取运行时模型配置） */
    private String model;
    /** 文本执行器的提示词模板（可含 {{param}} 占位符） */
    private String prompt;
    /** 可选：提示词模板文件（相对 classpath），prompt 为空时读取 */
    private String promptTemplate;
    private int timeoutSec = 300;

    public SkillExecutorSpec() {
    }

    public SkillExecutorSpec(String type) {
        this.type = type;
    }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }

    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }

    public String getPromptTemplate() { return promptTemplate; }
    public void setPromptTemplate(String promptTemplate) { this.promptTemplate = promptTemplate; }

    public int getTimeoutSec() { return timeoutSec; }
    public void setTimeoutSec(int timeoutSec) { this.timeoutSec = timeoutSec; }
}
