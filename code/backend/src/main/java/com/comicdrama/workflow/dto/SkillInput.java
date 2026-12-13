package com.comicdrama.workflow.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * Skill 参数定义（SkillManifest.inputs 的一项）。
 *
 * 前端按 type 渲染表单控件；后端按 required / options / type 做校验与默认值填充。
 * source=upstream 表示该参数由画布上游节点注入（例如剧情/资产/首帧），表单里不重复填。
 */
public class SkillInput {

    private String name;
    private String label;
    /** text | textarea | number | select | color | switch | asset | file | model */
    private String type = "text";
    private boolean required;
    /** JSON 字段名就是 default（default 是 Java 关键字，内部字段叫 defaultValue） */
    @JsonProperty("default")
    private Object defaultValue;
    private List<String> options = new ArrayList<>();
    private String placeholder;
    private String description;
    /** user = 表单填写；upstream = 画布上游连线注入 */
    private String source = "user";

    public SkillInput() {
    }

    public SkillInput(String name, String label, String type, boolean required) {
        this.name = name;
        this.label = label;
        this.type = type;
        this.required = required;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }

    @JsonProperty("default")
    public Object getDefaultValue() { return defaultValue; }

    @JsonProperty("default")
    public void setDefaultValue(Object defaultValue) { this.defaultValue = defaultValue; }

    public List<String> getOptions() { return options; }
    public void setOptions(List<String> options) { this.options = options == null ? new ArrayList<>() : options; }

    public String getPlaceholder() { return placeholder; }
    public void setPlaceholder(String placeholder) { this.placeholder = placeholder; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
}
