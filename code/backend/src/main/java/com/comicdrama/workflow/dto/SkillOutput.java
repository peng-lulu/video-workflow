package com.comicdrama.workflow.dto;

/**
 * Skill 产物定义：kind 决定前端怎么展示（text 文本 / image 图片 / video 播放器 / audio / json）。
 */
public class SkillOutput {

    private String name;
    private String label;
    /** text | image | video | audio | json */
    private String kind = "text";

    public SkillOutput() {
    }

    public SkillOutput(String name, String label, String kind) {
        this.name = name;
        this.label = label;
        this.kind = kind;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
}
