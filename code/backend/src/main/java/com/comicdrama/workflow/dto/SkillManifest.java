package com.comicdrama.workflow.dto;

import java.util.ArrayList;
import java.util.List;

/**
 * Skill 清单（一个 skill 一份描述）：参数、产物、执行器、来源。
 *
 * 来源两类：
 *   - builtin：本仓库内置（resources/代码里的清单）；
 *   - agents ：扫描 D:/AgentDirs/.agents/skills/*&#47;SKILL.md 得到的 agent skill（解析 frontmatter）。
 */
public class SkillManifest {

    private String id;
    private String name;
    private String description;
    /** text | image | video | audio | template | qa | agent */
    private String category = "text";
    private String icon = "🧩";
    private List<String> tags = new ArrayList<>();
    private List<SkillInput> inputs = new ArrayList<>();
    private List<SkillOutput> outputs = new ArrayList<>();
    private SkillExecutorSpec executor = new SkillExecutorSpec();
    /** builtin | agents */
    private String source = "builtin";
    /** agent skill 的 SKILL.md 路径（builtin 为空） */
    private String path;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public String getIcon() { return icon; }
    public void setIcon(String icon) { this.icon = icon; }

    public List<String> getTags() { return tags; }
    public void setTags(List<String> tags) { this.tags = tags == null ? new ArrayList<>() : tags; }

    public List<SkillInput> getInputs() { return inputs; }
    public void setInputs(List<SkillInput> inputs) { this.inputs = inputs == null ? new ArrayList<>() : inputs; }

    public List<SkillOutput> getOutputs() { return outputs; }
    public void setOutputs(List<SkillOutput> outputs) { this.outputs = outputs == null ? new ArrayList<>() : outputs; }

    public SkillExecutorSpec getExecutor() { return executor; }
    public void setExecutor(SkillExecutorSpec executor) { this.executor = executor; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }

    /** 参数定义（按 name 查，找不到返回 null）。 */
    public SkillInput input(String name) {
        for (SkillInput in : inputs) {
            if (in.getName().equals(name)) return in;
        }
        return null;
    }
}
