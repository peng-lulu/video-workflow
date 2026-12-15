package com.comicdrama.workflow.canvas.capability;

import com.comicdrama.workflow.service.PromptTemplateService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 节点提示词构建器：**所有画布节点的生成提示词都从这里出**。
 *
 * <p>原则（owner 2026-14）：「所有的节点生成都是标准提示词 + 节点需要的内容，不能出现特殊的判断」。
 * 所以：
 * <ul>
 *   <li>提示词正文 = 模板文件（resources/prompts/*.txt），不在代码里拼字符串；</li>
 *   <li>节点差异 = 模板里的一段「任务说明」+ 若干占位符（上游内容/约束/输出 schema）；</li>
 *   <li>执行器不判断「这次要不要用特殊提示词」，只填参数。</li>
 * </ul>
 *
 * <p>输出预算（outputBudgetChars）与分段续写是**执行层的机制**，不属于提示词特殊化：
 * 同一条模板，只是分几次问、每次带哪几条。这是「预算」不是「特判」。
 */
@Component
public class NodePromptBuilder {

    private final PromptTemplateService templates;

    public NodePromptBuilder(PromptTemplateService templates) {
        this.templates = templates;
    }

    /**
     * 组装一次生成请求的提示词。
     *
     * @param templateName 模板名（resources/prompts/&lt;name&gt;.txt）
     * @param task         这道工序要做什么（节点语义，可来自描述符 purpose + 具体动作）
     * @param upstream     上游内容（剧情 / 台账 / 镜纲 / 已生成片段…），按节点需要填
     * @param constraints  约束（台账锁、镜数、时长、画幅、画风…），按节点需要填
     * @param outputSchema 输出 JSON 结构说明（不含花括号字面量，直接描述字段）
     */
    public String build(String templateName, String task, String upstream,
                        String constraints, String outputSchema) {
        return build(templateName, task, upstream, constraints, outputSchema, Map.of());
    }

    /**
     * 同上，但允许模板用额外占位符（如 canvas_frame_render 的 {ref_wiring}）。
     * 额外占位符由调用方按节点需要给，不在代码里拼提示词正文。
     */
    public String build(String templateName, String task, String upstream,
                        String constraints, String outputSchema, Map<String, String> extra) {
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("task", nz(task));
        vars.put("upstream", nz(upstream));
        vars.put("constraints", nz(constraints));
        vars.put("output_schema", nz(outputSchema));
        if (extra != null) vars.putAll(extra);
        return templates.render(templateName, vars);
    }

    /**
     * 续写分段用：同一条模板，只把「本轮要产的那几条」放进 upstream，其余作为已有内容列出。
     * 这样续写与首轮共用提示词，不产生第二套特殊提示词。
     */
    public String buildBatch(String templateName, String task, String alreadyDone,
                             String batchInput, String constraints, String outputSchema) {
        String upstream = (alreadyDone == null || alreadyDone.isBlank())
                ? ""
                : "【已完成的条目】\n" + alreadyDone + "\n\n【本轮要处理的条目】\n" + nz(batchInput);
        return build(templateName, task, upstream, constraints, outputSchema);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
