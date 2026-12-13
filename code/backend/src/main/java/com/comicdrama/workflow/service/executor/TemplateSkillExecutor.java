package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.LocalTemplateRenderer;
import com.comicdrama.workflow.service.SkillValidationException;
import com.comicdrama.workflow.service.TemplateStudioService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 动效模板执行器：LocalTemplateRenderer.render(templateId, texts[, maxDurationSec])。
 *
 * 两种入口：
 *   1. 手动参数：templateId + texts（JSON 对象或 key/value）+ preview（3 秒短样片）
 *   2. 对话式：只给 prompt（自然语言描述包装），由 TemplateStudioService 从模板库选模板并填参数，
 *      信息齐了就直接出片；缺必填字段时返回追问而不硬渲。
 * 非预览模式先按 catalog 校验模板必填字段，缺字段直接 400 而不是渲染出一段占位文案。
 */
@Component
public class TemplateSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(TemplateSkillExecutor.class);

    private final LocalTemplateRenderer renderer;
    private final TemplateStudioService studio;
    private final ObjectMapper objectMapper;

    public TemplateSkillExecutor(LocalTemplateRenderer renderer, TemplateStudioService studio,
                                 ObjectMapper objectMapper) {
        this.renderer = renderer;
        this.studio = studio;
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "template";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) throws Exception {
        String templateId = str(params.get("templateId"));
        Map<String, String> texts = parseTexts(params.get("texts"));
        boolean preview = truthy(params.get("preview"));
        String natural = firstNonBlank(str(params.get("prompt")), str(params.get("message")));
        String reply = "";
        List<String> missing = new ArrayList<>();

        // 对话式入口：自然语言 → 选模板 + 填参数（复用模板工作台的匹配提示词）
        if (!natural.isBlank()) {
            Map<String, Object> matched = studio.match(natural, history(params.get("history")), texts, templateId).block();
            if (matched == null) throw new IllegalStateException("模板匹配无响应");
            templateId = str(matched.get("templateId"));
            reply = str(matched.get("reply"));
            missing = asStrings(matched.get("missing"));
            Object t = matched.get("texts");
            if (t instanceof Map<?, ?> m) {
                texts.clear();
                m.forEach((k, v) -> {
                    if (v != null) texts.put(String.valueOf(k), String.valueOf(v));
                });
            }
            log.info("[skill:template] 对话式匹配 {} -> templateId={} missing={} texts={}",
                    manifest.getId(), templateId, missing, texts.keySet());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", reply.isBlank()
                ? (templateId.isBlank() ? "还没选到模板" : "已选模板 " + templateId)
                : reply);
        out.put("templateId", templateId);
        out.put("texts", texts);

        if (templateId.isBlank()) {
            if (!natural.isBlank()) {
                out.put("missing", missing);
                out.put("needMore", true);
                return out;   // 对话式：先追问，不硬渲
            }
            throw new SkillValidationException("模板出片缺少 templateId（也可以直接给一句自然语言描述）");
        }
        if (!preview) {
            List<String> required = renderer.getRequiredFields(templateId);
            List<String> stillMissing = required.stream()
                    .filter(f -> texts.get(f) == null || texts.get(f).isBlank())
                    .toList();
            if (!stillMissing.isEmpty()) {
                if (!natural.isBlank()) {
                    out.put("missing", stillMissing);
                    out.put("needMore", true);
                    return out;
                }
                throw new SkillValidationException("模板必填字段缺失: " + String.join(", ", stillMissing));
            }
        }
        log.info("[skill:template] {} templateId={} preview={} texts={}",
                manifest.getId(), templateId, preview, texts.keySet());
        Map<String, Object> result = renderer.render(templateId, texts, preview ? 3 : 0);
        out.putAll(result);
        out.put("video", result.get("url"));
        out.put("url", result.get("url"));
        out.put("missing", List.of());
        return out;
    }

    private String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    private List<String> asStrings(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) for (Object o : l) if (o != null) out.add(String.valueOf(o));
        return out;
    }

    /** history 支持前端直接传数组，也兼容 JSON 字符串。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> history(Object raw) {
        if (raw instanceof List<?> l) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : l) if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                JsonNode n = objectMapper.readTree(s);
                if (n.isArray()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (JsonNode item : n) if (item.isObject()) out.add(objectMapper.convertValue(item, Map.class));
                    return out;
                }
            } catch (Exception e) {
                log.warn("[skill:template] history 解析失败，忽略: {}", e.getMessage());
            }
        }
        return List.of();
    }

    /** texts 支持 JSON 字符串（表单 textarea）或 Map（画布节点直接传对象）。 */
    private Map<String, String> parseTexts(Object raw) throws Exception {
        Map<String, String> texts = new LinkedHashMap<>();
        if (raw == null) return texts;
        if (raw instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (v != null) texts.put(String.valueOf(k), String.valueOf(v));
            });
            return texts;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return texts;
        JsonNode n;
        try {
            n = objectMapper.readTree(s);
        } catch (Exception e) {
            throw new SkillValidationException("texts 需为 JSON 对象，如 {\"title\":\"标题\",\"subtitle\":\"副标题\"}");
        }
        if (n != null && n.isObject()) {
            n.fields().forEachRemaining(e -> texts.put(e.getKey(), e.getValue().asText("")));
            return texts;
        }
        throw new SkillValidationException("texts 需为 JSON 对象，如 {\"title\":\"标题\",\"subtitle\":\"副标题\"}");
    }

    private boolean truthy(Object v) {
        if (v instanceof Boolean b) return b;
        String s = str(v);
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "on".equalsIgnoreCase(s);
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}
