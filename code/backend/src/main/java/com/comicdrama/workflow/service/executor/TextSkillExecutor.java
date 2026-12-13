package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillOutput;
import com.comicdrama.workflow.dto.SkillRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文本执行器：渲染 manifest.executor.prompt（{{参数名}} 占位）→ magpie chat。
 *
 * 模型用运行时配置的文本模型（magpieClient.getTextModel()），与
 * /api/settings/models 的切换保持一致。
 */
@Component
public class TextSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(TextSkillExecutor.class);

    private final MagpieClient magpieClient;
    private final MediaDirs mediaDirs;

    public TextSkillExecutor(MagpieClient magpieClient, MediaDirs mediaDirs) {
        this.magpieClient = magpieClient;
        this.mediaDirs = mediaDirs;
    }

    @Override
    public String type() {
        return "text";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) {
        String prompt = renderPrompt(manifest, params);
        String model = magpieClient.getTextModel();
        log.info("[skill:text] {} model={} promptLen={}", manifest.getId(), model, prompt.length());
        String text = magpieClient.chat(prompt, model).block();
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("文本模型返回空结果");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (SkillOutput o : manifest.getOutputs()) {
            out.put(o.getName(), text);
        }
        out.putIfAbsent("text", text);
        out.put("model", model);
        // 产物归档：media/skills/<runId>/output.txt（/media/skills/** 静态映射可回看）
        try {
            Path dir = mediaDirs.getBase().resolve("skills").resolve(run.getRunId());
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("output.txt"), text);
            out.put("fileUrl", "/media/skills/" + run.getRunId() + "/output.txt");
        } catch (Exception e) {
            log.warn("[skill:text] 产物落盘失败 {}: {}", run.getRunId(), e.getMessage());
        }
        return out;
    }

    /** 把 {{参数名}} 替换成参数值；_name/_description/_params 是内置变量。 */
    private String renderPrompt(SkillManifest manifest, Map<String, Object> params) {
        String tpl = manifest.getExecutor() == null ? null : manifest.getExecutor().getPrompt();
        if (tpl == null || tpl.isBlank()) {
            tpl = "你是「{{_name}}」skill 执行助手。\n【说明】{{_description}}\n【输入】\n{{_params}}\n"
                    + "只输出最终结果，不要解释。";
        }
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("_name", manifest.getName() == null ? manifest.getId() : manifest.getName());
        vars.put("_description", manifest.getDescription() == null ? "" : manifest.getDescription());
        StringBuilder lines = new StringBuilder();
        for (Map.Entry<String, Object> e : params.entrySet()) {
            vars.put(e.getKey(), String.valueOf(e.getValue()));
            lines.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
        }
        vars.put("_params", lines.toString().trim());
        String out = tpl;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", e.getValue());
        }
        return out;
    }
}
