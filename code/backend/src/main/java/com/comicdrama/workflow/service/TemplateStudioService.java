package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模板工作台的 AI 能力：
 * - chat：在模板详情对话框里把自然语言需求抽成模板参数（只允许模板声明过的字段）
 * - draft：一句描述生成模板草稿（五要素 + 参数 schema + HTML）
 *
 * 模型走本机 magpie 网关文本模型；失败时降级到备用模型，保证对话框不会整条链路 503。
 */
@Service
public class TemplateStudioService {

    private static final Logger log = LoggerFactory.getLogger(TemplateStudioService.class);
    private static final String FALLBACK_MODEL = "auto/minimax-m3.1-flash";

    private final LocalTemplateRenderer renderer;
    private final MagpieClient magpieClient;
    private final ObjectMapper objectMapper;

    public TemplateStudioService(LocalTemplateRenderer renderer, MagpieClient magpieClient, ObjectMapper objectMapper) {
        this.renderer = renderer;
        this.magpieClient = magpieClient;
        this.objectMapper = objectMapper;
    }

    // ==================== 对话填参 ====================

    /**
     * 模板库自然语言匹配：用户只描述想要的包装（片头/字幕条/数据卡…）时，
     * 从 catalog 里选一个模板并把描述拆成该模板的字段值。
     *
     * 与 {@link #chat} 的区别：chat 的模板已经确定，只填参数；match 先选模板再填参数。
     * 返回 {reply, templateId, texts, missing, ready}，字段名永远限定在所选模板声明过的范围内。
     */
    public Mono<Map<String, Object>> match(String message, List<Map<String, Object>> history,
                                          Map<String, String> currentTexts, String currentTemplateId) {
        if (message == null || message.isBlank()) {
            return Mono.error(new IllegalArgumentException("消息不能为空"));
        }
        Map<String, Object> catalog;
        try {
            catalog = renderer.getCatalog();
        } catch (Exception e) {
            return Mono.error(new IllegalStateException("模板目录读取失败: " + e.getMessage()));
        }
        Map<String, String> current = currentTexts == null ? new LinkedHashMap<>() : new LinkedHashMap<>(currentTexts);
        String prompt = buildMatchPrompt(catalog, message, history, current, currentTemplateId);
        return callModel(prompt).map(raw -> parseMatch(raw, catalog, current, currentTemplateId));
    }

    private String buildMatchPrompt(Map<String, Object> catalog, String message,
                                    List<Map<String, Object>> history, Map<String, String> texts,
                                    String currentTemplateId) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是视频包装模板库的选型助手：用户用自然语言描述想要的包装（片头 / 字幕条 / 数据卡 / 转场 / 片尾等），\n");
        sb.append("你要从下面的模板库里挑一个最合适的模板，并把描述拆成该模板声明过的字段值。\n\n");
        sb.append("【模板库】\n");
        Object raw = catalog == null ? null : catalog.get("templates");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> t)) continue;
                String id = str(t.get("id"));
                if (id.isBlank()) continue;
                sb.append("- ").append(id).append("｜").append(str(t.get("name")));
                String cat = str(t.get("category"));
                if (!cat.isBlank()) sb.append("｜").append(cat);
                String use = str(t.get("useCase"));
                if (use.isBlank()) use = str(t.get("description"));
                if (!use.isBlank()) sb.append("｜适用：").append(trim(use, 80));
                Object fieldsRaw = t.get("fields");
                if (fieldsRaw instanceof List<?> fields && !fields.isEmpty()) {
                    sb.append("｜字段：");
                    for (Object f : fields) {
                        if (!(f instanceof Map<?, ?> fm)) continue;
                        String name = str(fm.get("name"));
                        if (name.isBlank()) continue;
                        sb.append(name).append('(').append(strOr(fm.get("label"), name));
                        if (Boolean.TRUE.equals(fm.get("required"))) sb.append(",必填");
                        String def = str(fm.get("default"));
                        if (!def.isBlank()) sb.append(",默认:").append(trim(def, 30));
                        sb.append(") ");
                    }
                }
                sb.append('\n');
            }
        }
        if (currentTemplateId != null && !currentTemplateId.isBlank()) {
            sb.append("\n当前已选模板：").append(currentTemplateId)
                    .append("（如果它仍合适就沿用它，只改字段；明显不合适才换）\n");
        }
        if (!texts.isEmpty()) sb.append("当前参数：").append(toJson(texts)).append('\n');
        if (history != null && !history.isEmpty()) {
            sb.append("最近对话：\n");
            int from = Math.max(0, history.size() - 6);
            for (Map<String, Object> h : history.subList(from, history.size())) {
                String role = String.valueOf(h.get("role"));
                String content = String.valueOf(h.get("content"));
                if (content.length() > 300) content = content.substring(0, 300);
                sb.append("user".equals(role) ? "用户" : "助手").append(": ").append(content).append('\n');
            }
        }
        sb.append("用户新消息：").append(message).append('\n');
        sb.append("""
                只输出一个 JSON 对象，不要 markdown 代码块：
                {"reply":"给用户看的中文简短回复（选了什么模板 / 还差什么）","templateId":"模板库里的 id","texts":{"字段名":"值"}}
                规则：
                - templateId 必须是上面列出的模板 id，禁止编造
                - texts 只能用所选模板声明过的字段名，禁止编造
                - 用户没说的必填字段，按描述补一个合理的值并在 reply 里说明
                - 信息实在不够时保留缺省，在 reply 里追问，不要瞎编关键数字
                """);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMatch(String raw, Map<String, Object> catalog, Map<String, String> current,
                                          String currentTemplateId) {
        JsonNode node = parseJsonObject(raw);
        Map<String, Object> templateById = new LinkedHashMap<>();
        Object rawTemplates = catalog == null ? null : catalog.get("templates");
        if (rawTemplates instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> t && t.get("id") != null) {
                    templateById.put(String.valueOf(t.get("id")), t);
                }
            }
        }
        String templateId = node.path("templateId").asText("").trim();
        if (!templateById.containsKey(templateId)) {
            // 模型给了非法 id：能沿用上一轮已选模板就沿用，否则视为未选
            templateId = templateById.containsKey(currentTemplateId) ? currentTemplateId : "";
        }
        Map<String, String> merged = new LinkedHashMap<>(current);
        Set<String> allowed = new LinkedHashSet<>();
        Map<?, ?> tpl = templateId.isBlank() ? null : (Map<?, ?>) templateById.get(templateId);
        if (tpl != null && tpl.get("fields") instanceof List<?> fields) {
            for (Object f : fields) {
                if (f instanceof Map<?, ?> fm && fm.get("name") != null) allowed.add(String.valueOf(fm.get("name")));
            }
        }
        JsonNode textsNode = node.path("texts");
        if (textsNode.isObject()) {
            textsNode.fields().forEachRemaining(e -> {
                if (allowed.contains(e.getKey())) merged.put(e.getKey(), e.getValue().asText(""));
            });
        }
        merged.keySet().retainAll(allowed);
        List<String> missing = new ArrayList<>();
        if (tpl != null && tpl.get("fields") instanceof List<?> fields) {
            for (Object f : fields) {
                if (!(f instanceof Map<?, ?> fm)) continue;
                String name = String.valueOf(fm.get("name"));
                if (Boolean.TRUE.equals(fm.get("required")) && merged.getOrDefault(name, "").isBlank()) missing.add(name);
            }
        }
        String reply = node.path("reply").asText("");
        if (reply.isBlank()) {
            reply = templateId.isBlank() ? "没找到合适的模板，能再说具体一点吗？"
                    : missing.isEmpty() ? "已选好模板，马上出片。"
                    : "还差这些参数：" + String.join("、", missing);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", reply);
        out.put("templateId", templateId);
        out.put("templateName", tpl == null ? "" : str(tpl.get("name")));
        out.put("texts", merged);
        out.put("missing", missing);
        out.put("ready", !templateId.isBlank() && missing.isEmpty());
        return out;
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private String strOr(Object v, String fallback) {
        String s = str(v);
        return s.isBlank() ? fallback : s;
    }

    private String trim(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    public Mono<Map<String, Object>> chat(String templateId, String message, List<Map<String, Object>> history,
                                         Map<String, String> texts) {
        JsonNode template;
        try {
            template = renderer.getTemplate(templateId);
        } catch (Exception e) {
            return Mono.error(new IllegalArgumentException("模板不存在: " + templateId));
        }
        if (message == null || message.isBlank()) {
            return Mono.error(new IllegalArgumentException("消息不能为空"));
        }
        Map<String, String> current = texts == null ? new LinkedHashMap<>() : new LinkedHashMap<>(texts);
        String prompt = buildChatPrompt(template, message, history, current);
        return callModel(prompt).map(raw -> parseChat(raw, template, current));
    }

    private String buildChatPrompt(JsonNode template, String message, List<Map<String, Object>> history,
                                   Map<String, String> texts) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是视频模板工作台里的对话助手，负责把用户需求变成模板参数。\n");
        sb.append("模板：").append(template.path("name").asText(template.path("id").asText())).append('\n');
        sb.append("分类：").append(template.path("category").asText("未分类")).append('\n');
        if (!template.path("useCase").asText("").isBlank()) sb.append("适用场景：").append(template.path("useCase").asText()).append('\n');
        if (!template.path("description").asText("").isBlank()) sb.append("AI 描述：").append(template.path("description").asText()).append('\n');
        sb.append("可填字段（texts 只能用这些 name）：\n");
        JsonNode fields = template.path("fields");
        Set<String> allowed = new LinkedHashSet<>();
        if (fields.isArray()) {
            for (JsonNode f : fields) {
                String name = f.path("name").asText("");
                if (name.isBlank()) continue;
                allowed.add(name);
                sb.append("- ").append(name).append("（").append(f.path("label").asText(name)).append("，")
                        .append(f.path("required").asBoolean() ? "必填" : "可选");
                if (!f.path("default").asText("").isBlank()) sb.append("，默认：").append(f.path("default").asText());
                sb.append("）\n");
            }
        }
        sb.append("当前参数：").append(toJson(texts)).append('\n');
        if (history != null && !history.isEmpty()) {
            sb.append("最近对话：\n");
            int from = Math.max(0, history.size() - 6);
            for (Map<String, Object> h : history.subList(from, history.size())) {
                String role = String.valueOf(h.get("role"));
                String content = String.valueOf(h.get("content"));
                if (content.length() > 300) content = content.substring(0, 300);
                sb.append("user".equals(role) ? "用户" : "助手").append(": ").append(content).append('\n');
            }
        }
        sb.append("用户新消息：").append(message).append('\n');
        sb.append("""
                只输出一个 JSON 对象，不要 markdown 代码块：
                {"reply":"给用户看的中文简短回复（做了什么/还差什么）","texts":{"字段名":"值"}}
                规则：
                - texts 是完整参数：保留当前值，只改用户提到的字段
                - 只允许上面列出的字段名，禁止编造
                - 用户说得含糊时保留旧值，并在 reply 里追问
                """);
        return sb.toString();
    }

    private Map<String, Object> parseChat(String raw, JsonNode template, Map<String, String> current) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> allowed = new LinkedHashSet<>();
        JsonNode fields = template.path("fields");
        if (fields.isArray()) for (JsonNode f : fields) allowed.add(f.path("name").asText(""));
        JsonNode node = parseJsonObject(raw);
        Map<String, String> merged = new LinkedHashMap<>(current);
        JsonNode textsNode = node.path("texts");
        if (textsNode.isObject()) {
            textsNode.fields().forEachRemaining(e -> {
                if (allowed.contains(e.getKey())) merged.put(e.getKey(), e.getValue().asText(""));
            });
        }
        List<String> missing = new ArrayList<>();
        if (fields.isArray()) {
            for (JsonNode f : fields) {
                String name = f.path("name").asText("");
                if (f.path("required").asBoolean() && merged.getOrDefault(name, "").isBlank()) missing.add(name);
            }
        }
        String reply = node.path("reply").asText("");
        if (reply.isBlank()) reply = missing.isEmpty() ? "参数已齐，马上出片。" : "还差这些参数：" + String.join("、", missing);
        out.put("reply", reply);
        out.put("texts", merged);
        out.put("missing", missing);
        out.put("ready", missing.isEmpty() && !merged.isEmpty());
        return out;
    }

    // ==================== AI 草稿 ====================

    public Mono<Map<String, Object>> draft(String description) {
        if (description == null || description.isBlank()) {
            return Mono.error(new IllegalArgumentException("请先描述一下想要的效果"));
        }
        String prompt = buildDraftPrompt(description);
        return callModel(prompt).map(this::parseDraft);
    }

    private String buildDraftPrompt(String description) {
        return """
                你是动效视频模板设计师。根据用户描述设计一个可渲染的模板草稿。
                模板 = 五要素：名字、适用场景、AI 描述词、可替换参数、原始代码。
                分类只能从这五类里选：空间与运镜 / 图片与转场 / 数字与图表 / 语义结构 / 文字与标题。
                用户描述：%s

                只输出一个 JSON 对象，不要 markdown：
                {
                  "name": "模板名",
                  "category": "五类之一",
                  "useCase": "一句话适用场景",
                  "description": "给 AI 看的效果描述",
                  "styleTags": ["标签1","标签2"],
                  "render": {"type":"static","width":1920,"height":1080,"duration":5,"fps":10},
                  "fields": [{"name":"title","label":"标题","type":"text","required":true,"default":"示例"}],
                  "html": "完整的单文件 HTML"
                }
                HTML 要求：
                - 单文件，内联 CSS，不依赖外部资源（可用纯 CSS/JS 动画和 Canvas）
                - 用 {{字段名}} 作为可替换占位符，字段名必须是英文标识符
                - static 模板只渲染一帧：画面必须在任何时刻都好看，尺寸适配 render.width/height
                - 默认做成 static；只有用户明确要动效时才给 motion，motion 需引入 GSAP 并定义 window.__timelines={main: gsap.timeline({paused:true})}
                """.formatted(description);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseDraft(String raw) {
        JsonNode node = parseJsonObject(raw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", node.path("name").asText("未命名模板"));
        String category = node.path("category").asText("");
        out.put("category", LocalTemplateRenderer.CATEGORIES.contains(category) ? category : "文字与标题");
        out.put("useCase", node.path("useCase").asText(""));
        out.put("description", node.path("description").asText(""));
        List<String> tags = new ArrayList<>();
        if (node.path("styleTags").isArray()) for (JsonNode t : node.path("styleTags")) tags.add(t.asText());
        out.put("styleTags", tags);
        Map<String, Object> render = new LinkedHashMap<>();
        render.put("type", "static");
        render.put("width", 1920);
        render.put("height", 1080);
        render.put("duration", 5);
        render.put("fps", 10);
        JsonNode r = node.path("render");
        if (r.isObject()) r.fields().forEachRemaining(e -> render.put(e.getKey(), e.getValue().asText()));
        if (!"motion".equals(String.valueOf(render.get("type")))) render.put("type", "static");
        out.put("render", render);
        List<Map<String, Object>> fields = new ArrayList<>();
        if (node.path("fields").isArray()) {
            for (JsonNode f : node.path("fields")) {
                String name = f.path("name").asText("");
                if (!name.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("name", name);
                fm.put("label", f.path("label").asText(name));
                fm.put("type", f.path("type").asText("text"));
                fm.put("required", f.path("required").asBoolean(false));
                fm.put("default", f.path("default").asText(""));
                fields.add(fm);
            }
        }
        out.put("fields", fields);
        out.put("html", node.path("html").asText(""));
        return out;
    }

    // ==================== 模型调用 / JSON 解析 ====================

    private Mono<String> callModel(String prompt) {
        String model = magpieClient.getTextModel();
        log.info("[template-studio] model={}, promptLen={}", model, prompt.length());
        Mono<String> call = magpieClient.chat(prompt, model);
        if (!FALLBACK_MODEL.equals(model)) {
            call = call.onErrorResume(err -> {
                log.warn("[template-studio] 主模型失败，降级 {}: {}", FALLBACK_MODEL, err.getMessage());
                return magpieClient.chat(prompt, FALLBACK_MODEL);
            });
        }
        return call;
    }

    private JsonNode parseJsonObject(String raw) {
        if (raw == null) throw new IllegalStateException("AI 返回为空");
        String s = raw.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) throw new IllegalStateException("AI 没有返回 JSON 对象");
        try {
            return objectMapper.readTree(s.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalStateException("AI 返回的 JSON 解析失败: " + e.getMessage());
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
