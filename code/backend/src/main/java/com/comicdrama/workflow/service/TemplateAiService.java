package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 动效模板 AI 生成（一句话 → 完整模板包 → 落盘 → 3s 预览）。
 *
 * 与 {@link TemplateStudioService} 的分工：studio 负责「选模板 / 填参数 / static 草稿」，
 * 本服务负责产出**可渲染的动效模板包**（index.html + motion.js + TEMPLATE.md + catalog 条目）
 * 并复用 {@link LocalTemplateRenderer} 的落盘与渲染能力。
 *
 * 模板包协议（模型输出，规范化后）：
 * {id,name,styleTags,category,useCase,description,durationSec,aspect,
 *  fields[], layers[], motionPlan{}, html, motionJs, templateMd}
 *
 * 分层语义对齐 hybrid-cinema 四层：
 *   L1 物理底片（禁字）/ L2 清晰信息（矢量文字）/ L3 光学融合 / L4 精准秒表（render(t)）。
 *
 * 模型走本机 magpie 网关文本模型（magpieClient.getTextModel()），失败降级到备用模型。
 */
@Service
public class TemplateAiService {

    private static final Logger log = LoggerFactory.getLogger(TemplateAiService.class);
    private static final String FALLBACK_MODEL = "auto/minimax-m3.1-flash";

    /** 画幅白名单 → 渲染尺寸（与 catalog 里既有模板一致） */
    private static final Map<String, int[]> ASPECTS = Map.of(
            "16:9", new int[]{1280, 720},
            "9:16", new int[]{720, 1280},
            "1:1", new int[]{1080, 1080},
            "4:3", new int[]{1024, 768});

    private static final Pattern TEXT_PLACEHOLDER =
            Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}");
    private static final Pattern DURATION_HINT =
            Pattern.compile("(\\d{1,2})\\s*(?:s|S|秒)");

    /** 可微调的模板来源（防止 AI 覆盖内置模板） */
    private static final Set<String> REFINABLE_SOURCES = Set.of("ai-generate", "template-creator");

    private final LocalTemplateRenderer renderer;
    private final MagpieClient magpieClient;
    private final ObjectMapper objectMapper;

    public TemplateAiService(LocalTemplateRenderer renderer, MagpieClient magpieClient, ObjectMapper objectMapper) {
        this.renderer = renderer;
        this.magpieClient = magpieClient;
        this.objectMapper = objectMapper;
    }

    // ==================== 生成 ====================

    /**
     * 一句话需求 → 模板包 → 落盘 → 3s 预览。
     *
     * @param images 真图/参考图（本地路径 / /media/... / http(s) / data URL），按顺序对应 __IMG_n__
     */
    public Mono<Map<String, Object>> generate(String requirement, List<String> images, Integer duration, String aspect) {
        if (requirement == null || requirement.isBlank()) {
            return Mono.error(new IllegalArgumentException("请先写一句模板需求"));
        }
        List<String> imgs = cleanImages(images);
        String requestedAspect = aspect == null ? "" : normalizeAspect(aspect);
        String prompt = buildGeneratePrompt(requirement.trim(), imgs.size(), requestedAspect,
                duration == null ? 0 : clamp(duration, 3, 60));
        return withRetry(prompt,
                raw -> normalizePackage(raw, requirement.trim(), imgs, requestedAspect, duration), 0)
                .flatMap(pkg -> Mono.fromCallable(() -> persist(pkg, imgs, null))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    // ==================== 微调 ====================

    /**
     * 对话微调：只改 AI 生成/自建模板的 motion.js / html / fields / 默认文案，id 不变，改完重渲预览。
     */
    public Mono<Map<String, Object>> refine(String templateId, String instruction, Map<String, String> texts,
                                            List<String> images) {
        if (instruction == null || instruction.isBlank()) {
            return Mono.error(new IllegalArgumentException("请说明要怎么改"));
        }
        Map<String, Object> bundle;
        try {
            assertRefinable(templateId);
            bundle = renderer.readTemplateBundle(templateId);
        } catch (Exception e) {
            return Mono.error(e instanceof IllegalArgumentException ? e
                    : new IllegalArgumentException("模板读取失败: " + e.getMessage()));
        }
        Map<String, String> currentTexts = texts == null ? Map.of() : texts;
        String prompt = buildRefinePrompt(bundle, instruction.trim(), currentTexts);
        List<String> imgs = cleanImages(images);
        return withRetry(prompt, raw -> normalizeRefine(raw, bundle, currentTexts), 0)
                .flatMap(pkg -> Mono.fromCallable(() -> persist(pkg, imgs, templateId))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    /** 只有 AI 生成或模板工作台自建的模板可微调（内置模板只读，_user 模板走 TemplateStudioController） */
    private void assertRefinable(String templateId) throws Exception {
        JsonNode t = renderer.getTemplate(templateId);
        String source = t.path("source").asText("");
        if (!REFINABLE_SOURCES.contains(source)) {
            throw new IllegalArgumentException("只能微调 AI 生成或模板工作台自建的模板: " + templateId);
        }
    }

    // ==================== 落盘 + 预览 ====================

    private Map<String, Object> persist(Map<String, Object> pkg, List<String> images, String forcedId) throws Exception {
        String id = forcedId;
        if (id == null) {
            id = String.valueOf(pkg.get("id"));
            // 防覆盖：模板库里已有同 id 目录时换后缀
            if (renderer.templateDirExists(id)) {
                id = id + "-ai-" + Long.toString(System.currentTimeMillis(), 36);
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("name", pkg.get("name"));
        body.put("category", pkg.get("category"));
        body.put("styleTags", pkg.get("styleTags"));
        body.put("useCase", pkg.get("useCase"));
        body.put("description", pkg.get("description"));
        Map<String, Object> render = new LinkedHashMap<>();
        render.put("type", "motion");
        render.put("width", pkg.get("width"));
        render.put("height", pkg.get("height"));
        render.put("duration", pkg.get("durationSec"));
        render.put("protocol", "window.__timelines.main.render(t)");
        body.put("render", render);
        body.put("fields", pkg.get("fields"));
        body.put("html", pkg.get("html"));
        body.put("motionJs", pkg.get("motionJs"));
        body.put("templateMd", pkg.get("templateMd"));
        body.put("layers", pkg.get("layers"));
        body.put("motionPlan", pkg.get("motionPlan"));
        body.put("source", "ai-generate");

        Map<String, Object> saved = renderer.saveOpenMotionTemplate(body);
        String savedId = String.valueOf(saved.get("id"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) pkg.get("fields");
        Map<String, String> defaultTexts = defaultTexts(fields);
        Map<String, String> renderTexts = new LinkedHashMap<>(defaultTexts);
        // 微调时沿用用户当前文案（非空值覆盖默认）
        if (pkg.get("texts") instanceof Map<?, ?> t) {
            t.forEach((k, v) -> {
                String val = v == null ? "" : String.valueOf(v);
                if (!val.isBlank()) renderTexts.put(String.valueOf(k), val);
            });
        }

        String previewUrl = null;
        String previewError = null;
        try {
            Map<String, Object> result = renderer.render(savedId, renderTexts, images, 3);
            previewUrl = String.valueOf(result.get("url"));
        } catch (Exception e) {
            previewError = e.getMessage() == null ? e.toString() : e.getMessage();
            log.warn("[template-ai] 3s 预览渲染失败 id={}: {}", savedId, previewError);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("templateId", savedId);
        out.put("entry", catalogEntry(savedId));
        out.put("renderPreviewUrl", previewUrl);
        out.put("previewError", previewError);
        out.put("name", pkg.get("name"));
        out.put("styleTags", pkg.get("styleTags"));
        out.put("durationSec", pkg.get("durationSec"));
        out.put("aspect", pkg.get("aspect"));
        out.put("fields", fields);
        out.put("texts", renderTexts);
        out.put("layers", pkg.get("layers"));
        out.put("motionPlan", pkg.get("motionPlan"));
        out.put("html", pkg.get("html"));
        out.put("motionJs", pkg.get("motionJs"));
        out.put("templateMd", pkg.get("templateMd"));
        out.put("reply", pkg.get("reply"));
        log.info("[template-ai] 模板已生成 id={}, fields={}, preview={}", savedId, fields.size(), previewUrl);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> catalogEntry(String id) {
        try {
            Map<String, Object> catalog = renderer.getCatalog();
            Object raw = catalog.get("templates");
            if (raw instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && id.equals(String.valueOf(m.get("id")))) {
                        return new LinkedHashMap<>((Map<String, Object>) m);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[template-ai] catalog 条目读取失败 id={}: {}", id, e.getMessage());
        }
        return Map.of("id", id);
    }

    // ==================== 生成提示词 ====================

    private String buildGeneratePrompt(String requirement, int imageCount, String requestedAspect,
                                       int requestedDuration) {
        String aspectLine;
        if (requestedAspect.isBlank()) {
            aspectLine = "自定：16:9 / 9:16 / 1:1 / 4:3 里选最适合需求的，写进 aspect";
        } else {
            aspectLine = requestedAspect;
        }
        String durationLine = requestedDuration > 0
                ? requestedDuration + "s（固定，不要改）"
                : "按需求判断（3–60s），写进 durationSec";
        String imageLine = imageCount > 0
                ? "用户提供了 " + imageCount + " 张真图/参考图：L1 底片层必须用 __IMG_1__ … __IMG_" + imageCount
                  + "__ 占位（写在 img 的 src 属性里），图片只出现在底片层"
                : "用户没有提供图片：不要写 __IMG_n__ 占位，用 CSS 渐变/图形/光效做底片";
        String sizeLine = requestedAspect.isBlank()
                ? "按 aspect 决定（16:9 → 1280×720，9:16 → 720×1280，1:1 → 1080×1080，4:3 → 1024×768）"
                : ASPECTS.get(requestedAspect)[0] + "×" + ASPECTS.get(requestedAspect)[1];

        return """
                你是动效视频模板设计师，产出能被本地 headless Chrome 逐帧渲染的动效模板包。

                【用户需求】%s
                【画幅】%s
                【画面尺寸】%s
                【时长】%s
                【帧率】10fps（渲染器逐帧调用 render(t)，t 为秒）
                【素材】%s

                只输出一个 JSON 对象，不要 markdown 代码块，不要解释：
                {
                  "id": "小写英文短横线 id（≤64）",
                  "name": "中文模板名",
                  "styleTags": ["brand", "tech", "intro"],
                  "category": "五类之一：空间与运镜 / 图片与转场 / 数字与图表 / 语义结构 / 文字与标题",
                  "useCase": "一句话适用场景",
                  "description": "一句话效果描述",
                  "durationSec": 5,
                  "aspect": "16:9",
                  "fields": [
                    {"name": "title", "label": "主标题", "type": "text", "required": true, "default": "中文示例"}
                  ],
                  "layers": [
                    {"id": "L1", "name": "底片层", "role": "L1", "description": "背景/真图/光晕，无文字"},
                    {"id": "L2", "name": "信息层", "role": "L2", "description": "标题与图形"},
                    {"id": "L3", "name": "光学层", "role": "L3", "description": "渐晕/颗粒/混合模式"},
                    {"id": "L4", "name": "秒表层", "role": "L4", "description": "render(t) 时间轴节拍"}
                  ],
                  "motionPlan": {
                    "beats": [{"at": 0, "name": "入场", "description": "0-1s 光带扫入"}],
                    "easing": "easeOutCubic",
                    "loopSafe": false
                  },
                  "html": "完整的单文件 HTML",
                  "motionJs": "完整的动效 JS",
                  "templateMd": "中文设计说明：分层、节拍、可改项"
                }

                【html 硬性要求】
                - 单文件：内联 style 与结构，动效只通过 <script src="motion.js"></script> 引入
                - 舞台 #stage 宽 100vw 高 100vh，overflow hidden，按画面尺寸设计，用 vw/vh/px 均可
                - 必须分层 DOM（data-layer 标记）：
                  L1 <div class="layer" id="l1" data-layer="L1">：背景、真图、光晕、质感底；禁止任何文字与按钮
                  L2 <div class="layer" id="l2" data-layer="L2">：只放 {{字段}} 文案与 SVG/Canvas 图形
                  L3 <div class="layer" id="l3" data-layer="L3">：渐晕、颗粒、混合模式、扫光；pointer-events none
                - 文案占位写成 {{fieldName}}，字段名必须与 fields[].name 完全一致（同一占位可多次出现）
                - 不引用任何外部网络资源（字体、图片、CDN、图标库），字体只用系统字体栈
                - 文案用中文；字号要大、层级清楚，适配该画幅
                - 颜色、圆角、间距用 CSS 变量收在 :root 里，方便后续改

                【motionJs 硬性要求】
                - 纯原生 JS（禁止 GSAP 等外部库），整体 IIFE 包裹，'use strict'
                - 必须定义 window.__timelines = { main: { render: render } }，render(t) 接收秒数 t
                - render(t) 必须幂等：只根据 t 计算并直接设置 style/transform/opacity/textContent，
                  禁止 requestAnimationFrame、setTimeout、setInterval、CSS @keyframes 驱动动画
                - 首行 var DURATION = 时长秒数; 节拍用 seg(t, a, b) + 手写缓动（easeOutCubic / easeInOutCubic）计算
                - 元素用 getElementById 在闭包顶部缓存；结尾调用一次 render(0)
                - 代码要短小可读（≤ 200 行），不写注释以外的大段说明

                【分层语义（对齐 hybrid-cinema 四层）】
                L1 物理底片：真实光影/空间/材质，禁字；L2 清晰信息：矢量标题、数据、图形；
                L3 光学融合：色温对齐、四周渐隐、混合模式、细颗粒；L4 精准秒表：单一 render(t) 时间轴。
                """.formatted(requirement, aspectLine, sizeLine, durationLine, imageLine);
    }

    private String buildRefinePrompt(Map<String, Object> bundle, String instruction, Map<String, String> texts) {
        String html = trim(String.valueOf(bundle.getOrDefault("html", "")), 20000);
        String js = trim(String.valueOf(bundle.getOrDefault("motionJs", "")), 12000);
        Object fields = bundle.getOrDefault("fields", List.of());
        Object layers = bundle.getOrDefault("layers", List.of());
        Object plan = bundle.getOrDefault("motionPlan", Map.of());
        String textsJson = toJson(texts);
        return """
                你是动效视频模板设计师，正在微调一个已经能渲染的模板。

                【模板 id】%s
                【模板名】%s
                【画幅/时长】%s
                【当前参数 schema】%s
                【当前分层】%s
                【当前动效规划】%s
                【用户当前文案】%s

                【当前 index.html】
                %s

                【当前 motion.js】
                %s

                【用户微调指令】%s

                只输出一个 JSON 对象，不要 markdown 代码块：
                {
                  "reply": "给用户看的中文一句话说明改了什么",
                  "name": "可选，改模板名",
                  "fields": [{"name": "title", "label": "主标题", "type": "text", "required": true, "default": "中文示例"}],
                  "layers": [{"id": "L1", "name": "底片层", "role": "L1", "description": "..."}],
                  "motionPlan": {"beats": [{"at": 0, "name": "入场", "description": "..."}], "easing": "...", "loopSafe": false},
                  "html": "完整的 index.html（整份，不要只给片段）",
                  "motionJs": "完整的 motion.js（整份，不要只给片段）",
                  "templateMd": "可选，更新后的中文设计说明"
                }
                规则：
                - html / motionJs 必须给完整文件，保留原有的分层 DOM 与 window.__timelines.main.render(t) 协议
                - render(t) 必须保持幂等纯函数（禁止 rAF / setTimeout / CSS keyframes 驱动）
                - 字段名只能用英文字母数字下划线，{{占位}} 必须与 fields[].name 一致
                - 不要新引外部网络资源，不要改 id
                - 只改指令涉及的方面，其余保持原样
                """.formatted(
                bundle.get("id"), bundle.get("name"), bundle.get("render"),
                toJson(fields), toJson(layers), toJson(plan), textsJson, html, js, instruction);
    }

    // ==================== 包解析 / 校验 ====================

    private Map<String, Object> normalizePackage(String raw, String requirement, List<String> images,
                                                 String requestedAspect, Integer requestedDuration) {
        JsonNode node = parseJsonObject(raw);

        String name = node.path("name").asText("").trim();
        if (name.isBlank()) name = "AI 动效模板";
        String id = node.path("id").asText("").trim().toLowerCase();
        if (!id.matches("[a-z0-9][a-z0-9-]{0,63}")) id = slug(name);

        List<String> tags = new ArrayList<>();
        if (node.path("styleTags").isArray()) {
            for (JsonNode t : node.path("styleTags")) {
                String v = t.asText("").trim();
                if (!v.isBlank() && tags.size() < 8) tags.add(v);
            }
        }

        String pkgAspect = normalizeAspect(node.path("aspect").asText(""));
        String aspect = !requestedAspect.isBlank() ? requestedAspect
                : (pkgAspect.isBlank() ? "16:9" : pkgAspect);
        int[] size = ASPECTS.get(aspect);

        int duration = requestedDuration != null && requestedDuration > 0 ? requestedDuration
                : node.path("durationSec").asInt(0);
        if (duration <= 0) {
            Matcher m = DURATION_HINT.matcher(requirement);
            duration = m.find() ? Integer.parseInt(m.group(1)) : 5;
        }
        duration = clamp(duration, 3, 60);

        String html = stripFence(node.path("html").asText(""));
        if (html.isBlank()) throw new IllegalArgumentException("AI 没有返回模板 HTML");
        String motionJs = normalizeMotionJs(node.path("motionJs").asText(""));

        List<Map<String, Object>> fields = normalizeFields(node.path("fields"));
        fields = fillMissingFields(fields, html + "\n" + motionJs);

        List<Map<String, Object>> layers = normalizeLayers(node.path("layers"));
        Map<String, Object> motionPlan = normalizeMotionPlan(node.path("motionPlan"));

        Map<String, Object> categoryProbe = new LinkedHashMap<>();
        categoryProbe.put("id", id);
        categoryProbe.put("styleTags", tags);
        String category = node.path("category").asText("");
        if (!LocalTemplateRenderer.CATEGORIES.contains(category)) {
            category = LocalTemplateRenderer.deriveCategory(categoryProbe);
        }

        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", id);
        pkg.put("name", name);
        pkg.put("styleTags", tags);
        pkg.put("category", category);
        pkg.put("useCase", node.path("useCase").asText(""));
        pkg.put("description", node.path("description").asText(""));
        pkg.put("durationSec", duration);
        pkg.put("aspect", aspect);
        pkg.put("width", size[0]);
        pkg.put("height", size[1]);
        pkg.put("fields", fields);
        pkg.put("layers", layers);
        pkg.put("motionPlan", motionPlan);
        pkg.put("html", html);
        pkg.put("motionJs", motionJs);
        String md = node.path("templateMd").asText("").trim();
        pkg.put("templateMd", md.isBlank() ? fallbackTemplateMd(name, aspect, duration, fields, layers) : md);
        pkg.put("reply", node.path("reply").asText(""));
        return pkg;
    }

    /** 微调结果合并：id 不变，未返回的字段沿用旧值 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeRefine(String raw, Map<String, Object> bundle,
                                               Map<String, String> texts) {
        JsonNode node = parseJsonObject(raw);

        String html = stripFence(node.path("html").asText(""));
        if (html.isBlank()) html = String.valueOf(bundle.getOrDefault("html", ""));
        String motionJs;
        String jsRaw = node.path("motionJs").asText("");
        motionJs = jsRaw.isBlank()
                ? String.valueOf(bundle.getOrDefault("motionJs", ""))
                : normalizeMotionJs(jsRaw);
        if (motionJs.isBlank()) throw new IllegalArgumentException("AI 没有返回 motion.js");

        List<Map<String, Object>> fields = normalizeFields(node.path("fields"));
        if (fields.isEmpty() && bundle.get("fields") instanceof List<?> old) {
            for (Object o : old) {
                if (o instanceof Map<?, ?> m) fields.add(new LinkedHashMap<>((Map<String, Object>) m));
            }
        }
        fields = fillMissingFields(fields, html + "\n" + motionJs);

        List<Map<String, Object>> layers = normalizeLayers(node.path("layers"));
        if (layers.isEmpty() && bundle.get("layers") instanceof List<?> oldLayers && !oldLayers.isEmpty()) {
            for (Object o : oldLayers) {
                if (o instanceof Map<?, ?> m) layers.add(new LinkedHashMap<>((Map<String, Object>) m));
            }
        }
        Map<String, Object> motionPlan = normalizeMotionPlan(node.path("motionPlan"));
        if (motionPlan.isEmpty() && bundle.get("motionPlan") instanceof Map<?, ?> oldPlan) {
            oldPlan.forEach((k, v) -> motionPlan.put(String.valueOf(k), v));
        }

        Map<String, Object> render = bundle.get("render") instanceof Map<?, ?> r
                ? new LinkedHashMap<>((Map<String, Object>) r) : new LinkedHashMap<>();
        int width = render.get("width") instanceof Number n ? n.intValue() : 1280;
        int height = render.get("height") instanceof Number n ? n.intValue() : 720;
        int duration = render.get("duration") instanceof Number n ? n.intValue() : 5;
        String aspect = width < height ? "9:16" : width == height ? "1:1" : (width * 3 == height * 4 ? "4:3" : "16:9");

        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", bundle.get("id"));
        pkg.put("name", node.path("name").asText("").isBlank()
                ? bundle.get("name") : node.path("name").asText());
        pkg.put("styleTags", bundle.getOrDefault("styleTags", List.of()));
        pkg.put("category", bundle.getOrDefault("category", "文字与标题"));
        pkg.put("useCase", bundle.getOrDefault("useCase", ""));
        pkg.put("description", bundle.getOrDefault("description", ""));
        pkg.put("durationSec", duration);
        pkg.put("aspect", aspect);
        pkg.put("width", width);
        pkg.put("height", height);
        pkg.put("fields", fields);
        pkg.put("layers", layers);
        pkg.put("motionPlan", motionPlan);
        pkg.put("html", html);
        pkg.put("motionJs", motionJs);
        String md = node.path("templateMd").asText("").trim();
        pkg.put("templateMd", md);
        pkg.put("texts", texts == null ? Map.of() : texts);
        pkg.put("reply", node.path("reply").asText(""));
        return pkg;
    }

    private List<Map<String, Object>> normalizeFields(JsonNode fieldsNode) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (fieldsNode.isArray()) {
            for (JsonNode f : fieldsNode) {
                String name = f.path("name").asText("").trim();
                if (!name.matches("[A-Za-z_][A-Za-z0-9_]*") || !seen.add(name)) continue;
                if (out.size() >= 8) break;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", name);
                String label = f.path("label").asText("").trim();
                m.put("label", label.isBlank() ? name : label);
                String type = f.path("type").asText("text");
                m.put("type", List.of("text", "textarea", "color").contains(type) ? type : "text");
                m.put("required", f.path("required").asBoolean(false));
                m.put("default", f.path("default").asText(""));
                out.add(m);
            }
        }
        return out;
    }

    /** HTML/JS 里出现但 schema 没声明的占位自动补字段，避免渲染出 {{x}} 残留 */
    private List<Map<String, Object>> fillMissingFields(List<Map<String, Object>> fields, String source) {
        Set<String> known = new LinkedHashSet<>();
        for (Map<String, Object> f : fields) known.add(String.valueOf(f.get("name")));
        Matcher m = TEXT_PLACEHOLDER.matcher(source);
        while (m.find()) {
            String name = m.group(1);
            if (!known.add(name) || fields.size() >= 8) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", name);
            f.put("label", name);
            f.put("type", "color".equals(name) ? "color" : "text");
            f.put("required", false);
            f.put("default", "");
            fields.add(f);
        }
        return fields;
    }

    private List<Map<String, Object>> normalizeLayers(JsonNode layersNode) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (layersNode.isArray()) {
            int i = 0;
            for (JsonNode l : layersNode) {
                if (i >= 6) break;
                String role = l.path("role").asText("").trim().toUpperCase();
                if (!role.matches("L[1-4]")) role = "L" + Math.min(4, i + 1);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", l.path("id").asText(role).isBlank() ? role : l.path("id").asText(role));
                m.put("name", l.path("name").asText(role));
                m.put("role", role);
                m.put("description", l.path("description").asText(""));
                out.add(m);
                i++;
            }
        }
        if (out.isEmpty()) {
            out.add(layer("L1", "底片层", "L1", "背景 / 真图 / 光晕与质感底，不含文字"));
            out.add(layer("L2", "信息层", "L2", "标题、数据与矢量图形，全部来自参数占位"));
            out.add(layer("L3", "光学层", "L3", "渐晕、颗粒、混合模式与色温对齐"));
            out.add(layer("L4", "秒表层", "L4", "单一 render(t) 时间轴，逐帧幂等"));
        }
        return out;
    }

    private Map<String, Object> layer(String id, String name, String role, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("role", role);
        m.put("description", desc);
        return m;
    }

    private Map<String, Object> normalizeMotionPlan(JsonNode planNode) {
        Map<String, Object> plan = new LinkedHashMap<>();
        if (planNode.isObject()) {
            List<Map<String, Object>> beats = new ArrayList<>();
            if (planNode.path("beats").isArray()) {
                for (JsonNode b : planNode.path("beats")) {
                    if (beats.size() >= 12) break;
                    Map<String, Object> bm = new LinkedHashMap<>();
                    bm.put("at", b.path("at").asDouble(0));
                    bm.put("name", b.path("name").asText(""));
                    bm.put("description", b.path("description").asText(""));
                    beats.add(bm);
                }
            }
            if (!beats.isEmpty()) plan.put("beats", beats);
            String easing = planNode.path("easing").asText("");
            if (!easing.isBlank()) plan.put("easing", easing);
            plan.put("loopSafe", planNode.path("loopSafe").asBoolean(false));
        }
        return plan;
    }

    /** motion.js 至少要有 render(t)，且暴露 window.__timelines.main.render 协议入口 */
    private String normalizeMotionJs(String rawJs) {
        String s = stripFence(rawJs);
        if (s.isBlank()) throw new IllegalArgumentException("AI 没有返回 motion.js");
        if (!s.contains("__timelines")) {
            if (s.matches("(?s).*function\\s+render\\s*\\(.*")) {
                s = s + "\n// 自动补齐渲染协议入口\n"
                        + "window.__timelines = window.__timelines || { main: { render: render } };\n";
                log.warn("[template-ai] motion.js 未暴露 __timelines，已自动补齐协议入口");
            } else {
                throw new IllegalArgumentException("AI 返回的 motion.js 没有 render(t)");
            }
        }
        return s;
    }

    private String fallbackTemplateMd(String name, String aspect, int duration,
                                      List<Map<String, Object>> fields, List<Map<String, Object>> layers) {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 生成的动效模板：").append(name).append("\n\n");
        sb.append("- 画幅：").append(aspect).append("，时长：").append(duration).append("s\n");
        sb.append("- 文案参数：");
        if (fields.isEmpty()) sb.append("（无）");
        for (int i = 0; i < fields.size(); i++) {
            sb.append(i > 0 ? "、" : "").append(fields.get(i).get("name"));
        }
        sb.append("\n- 分层：");
        for (int i = 0; i < layers.size(); i++) {
            sb.append(i > 0 ? " / " : "").append(layers.get(i).get("role")).append(' ').append(layers.get(i).get("name"));
        }
        return sb.toString();
    }

    // ==================== 模型调用 / 重试 ====================

    /**
     * 调模型 → 规范化；规范化失败（JSON 坏 / 缺 html / 缺 render）自动带错误反馈重试一次。
     */
    private Mono<Map<String, Object>> withRetry(String prompt, Function<String, Map<String, Object>> normalizer,
                                               int attempt) {
        return callModel(prompt).flatMap(raw -> {
            try {
                return Mono.just(normalizer.apply(raw));
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                if (attempt >= 1) {
                    return Mono.error(new IllegalArgumentException("AI 生成失败: " + msg));
                }
                log.warn("[template-ai] 第 {} 次输出不可用，重试: {}", attempt + 1, msg);
                return withRetry(prompt + "\n\n【上一次输出无法使用：" + oneLine(msg)
                        + "】请重新输出完整 JSON 对象，html / motionJs 必须是合法 JSON 字符串"
                        + "（换行用 \\n 转义，双引号用 \\\" 转义）。", normalizer, attempt + 1);
            }
        });
    }

    private Mono<String> callModel(String prompt) {
        String model = magpieClient.getTextModel();
        log.info("[template-ai] model={}, promptLen={}", model, prompt.length());
        Mono<String> call = magpieClient.chat(prompt, model);
        if (!FALLBACK_MODEL.equals(model)) {
            call = call.onErrorResume(err -> {
                log.warn("[template-ai] 主模型失败，降级 {}: {}", FALLBACK_MODEL, err.getMessage());
                return magpieClient.chat(prompt, FALLBACK_MODEL);
            });
        }
        return call;
    }

    private JsonNode parseJsonObject(String raw) {
        if (raw == null) throw new IllegalArgumentException("AI 返回为空");
        String s = stripFence(raw);
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) throw new IllegalArgumentException("AI 没有返回 JSON 对象");
        try {
            return objectMapper.readTree(s.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalArgumentException("AI 返回的 JSON 解析失败: " + e.getMessage());
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    // ==================== 小工具 ====================

    private List<String> cleanImages(List<String> images) {
        List<String> out = new ArrayList<>();
        if (images == null) return out;
        for (String s : images) {
            if (s != null && !s.isBlank()) out.add(s.trim());
            if (out.size() >= 6) break;
        }
        return out;
    }

    private Map<String, String> defaultTexts(List<Map<String, Object>> fields) {
        Map<String, String> texts = new LinkedHashMap<>();
        for (Map<String, Object> f : fields) {
            String def = f.get("default") == null ? "" : String.valueOf(f.get("default"));
            if (!def.isBlank()) texts.put(String.valueOf(f.get("name")), def);
        }
        return texts;
    }

    /** 画幅白名单；非法返回空串 */
    private String normalizeAspect(String aspect) {
        if (aspect == null) return "";
        String s = aspect.trim().toLowerCase().replace('x', ':').replace('：', ':');
        if (s.isBlank()) return "";
        if (s.contains("竖") || s.contains("vertical") || s.contains("portrait")) return "9:16";
        if (s.contains("方") || s.contains("square")) return "1:1";
        for (String key : ASPECTS.keySet()) {
            if (key.equals(s)) return key;
        }
        return "";
    }

    private String slug(String name) {
        String s = name.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.isBlank() || !s.matches("[a-z0-9].*")) s = "ai-tpl-" + Long.toString(System.currentTimeMillis(), 36);
        return s.length() > 64 ? s.substring(0, 64).replaceAll("-+$", "") : s;
    }

    private String stripFence(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            s = firstNl >= 0 ? s.substring(firstNl + 1) : "";
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) s = s.substring(0, lastFence);
        }
        return s.trim();
    }

    private String oneLine(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= 160 ? t : t.substring(0, 160) + "…";
    }

    private String trim(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n…（已截断）";
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
