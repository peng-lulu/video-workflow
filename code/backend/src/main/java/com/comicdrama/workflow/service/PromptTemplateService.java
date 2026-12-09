package com.comicdrama.workflow.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提示词模板服务：加载 classpath:prompts/ 下的版本化模板文件，做 {占位符} 替换。
 *
 * 模板文件约定：
 *   - 首行为版本头：# prompt-template: <name> | version=X.Y（渲染时自动剥离，不进入 prompt）
 *   - 正文中的 {key} 为占位符，由 render/fill 按 vars 替换；未提供的占位符保留原文并告警
 *
 * 四类模板线（见 01-规划/提示词网关与生成链路规划.md §1.4）：
 *   storyboard_skeleton / keyframe_per_shot / asset_character / asset_scene_prop
 */
@Service
public class PromptTemplateService {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateService.class);

    private static final String PROMPTS_DIR = "prompts/";
    private static final Pattern VERSION_HEADER =
            Pattern.compile("#\\s*prompt-template:\\s*\\S+\\s*\\|\\s*version=([\\w.\\-]+)");
    /** 只匹配紧贴花括号的键名（{key}），带空格的 { id: 1 } 这类 JSON 片段不会被误替换 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}\\s]+)\\}");

    private final Map<String, String> rawCache = new ConcurrentHashMap<>();

    /** 加载模板原文（已剥离版本头）；文件缺失抛 IllegalStateException */
    public String load(String name) {
        return stripVersionHeader(raw(name));
    }

    /** 模板版本号（从版本头解析）；无版本头时返回 "unknown" */
    public String version(String name) {
        Matcher m = VERSION_HEADER.matcher(raw(name));
        return m.find() ? m.group(1) : "unknown";
    }

    /**
     * 渲染模板：{占位符} 替换 + 日志（模板名+版本）。
     * 语义等价于调用方原先拼装的硬编码文本块。
     */
    public String render(String name, Map<String, String> vars) {
        String out = fill(load(name), vars);
        log.info("[PromptTemplate] template={}, version={}, vars={}", name, version(name), vars == null ? "[]" : vars.keySet());
        return out;
    }

    /** 纯占位符替换（无日志），供需要拆分模板片段的场景（如 keyframe_per_shot 的合成区） */
    public String fill(String template, Map<String, String> vars) {
        if (vars == null || vars.isEmpty() || template == null) return template;
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String value = vars.get(key);
            if (value == null) {
                log.warn("[PromptTemplate] 模板占位符未提供值: {{{}}}（保留原文）", key);
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(value));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ==================== 资产卡模板渲染（角色卡 / 场景·道具） ====================

    /** 角色卡/身份板提示词（注入：19项人设 characterSheet + 风格 token） */
    public String renderCharacterCardPrompt(String characterName, String characterSheet, String style) {
        return render("asset_character", Map.of(
                "characterName", characterName == null ? "" : characterName,
                "characterSheet", characterSheet == null ? "" : characterSheet,
                "style", (style == null || style.isBlank()) ? "（未指定，按项目写实电影质感执行）" : style));
    }

    /** 场景/道具图提示词（注入：场景或道具字段 assetSheet + 风格 token） */
    public String renderScenePropPrompt(String sceneOrProp, String assetName, String assetSheet, String style) {
        String kind = ("prop".equalsIgnoreCase(sceneOrProp) || "道具".equals(sceneOrProp)) ? "道具" : "场景";
        return render("asset_scene_prop", Map.of(
                "sceneOrProp", kind,
                "assetName", assetName == null ? "" : assetName,
                "assetSheet", assetSheet == null ? "" : assetSheet,
                "style", (style == null || style.isBlank()) ? "（未指定，按项目写实电影质感执行）" : style));
    }

    // ==================== 内部 ====================

    private String raw(String name) {
        return rawCache.computeIfAbsent(name, n -> {
            String path = PROMPTS_DIR + n + ".txt";
            try (InputStream in = PromptTemplateService.class.getClassLoader().getResourceAsStream(path)) {
                if (in == null) {
                    throw new IllegalStateException("提示词模板文件缺失: " + path
                            + "（应位于 backend/src/main/resources/" + path + "）");
                }
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读取提示词模板失败: " + path, e);
            }
        });
    }

    /** 剥离版本头行及其后的一个空行（版本头不进 prompt） */
    private String stripVersionHeader(String raw) {
        int nl = raw.indexOf('\n');
        if (nl < 0) return raw;
        String first = raw.substring(0, nl);
        if (!VERSION_HEADER.matcher(first).find()) return raw;
        return raw.substring(nl + 1).replaceFirst("^\\r?\\n", "");
    }
}
