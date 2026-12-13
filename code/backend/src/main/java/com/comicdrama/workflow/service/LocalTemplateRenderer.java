package com.comicdrama.workflow.service;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地模板渲染器（W1-phase3）。
 *
 * 流程：复制模板到临时目录 → 按 texts 替换 {{field}} 占位符 →
 * headless Chrome 渲染（motion 模板逐帧 render(t)，static 模板单帧截图）→
 * ffmpeg 合成 mp4 → 落 media/openmotion/。
 *
 * 零 PAT 依赖：不调云端 MCP，全部本地执行。
 *
 * 帧渲染协议（可行性实测 12-08 实证）：
 *   seek()/time()/progress() 只移播放头不触发 onUpdate→draw()；
 *   render(t) 经 GSAP ticker 异步触发 onUpdate→draw()，配合 --virtual-time-budget 可正确渲染任意帧。
 */
@Service
public class LocalTemplateRenderer {

    private static final Logger log = LoggerFactory.getLogger(LocalTemplateRenderer.class);

    @Value("${localtemplate.template-dir:}")
    private String templateDirRaw;

    @Value("${localtemplate.chrome-executable:C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe}")
    private String chromeExecutable;

    @Value("${localtemplate.ffmpeg-executable:}")
    private String ffmpegExecutable;

    @Value("${localtemplate.frame-rate:10}")
    private int frameRate;

    @Value("${localtemplate.virtual-time-budget-ms:10000}")
    private int virtualTimeBudgetMs;

    @Value("${localtemplate.chrome-timeout-seconds:90}")
    private int chromeTimeoutSeconds;

    @Value("${localtemplate.static-video-seconds:5}")
    private int staticVideoSeconds;

    @Autowired
    private MediaDirs mediaDirs;

    @Autowired
    private ObjectMapper objectMapper;

    private Path templateDir;
    private Path openmotionDir;

    @PostConstruct
    public void init() throws IOException {
        if (templateDirRaw != null && !templateDirRaw.isBlank()) {
            templateDir = Paths.get(templateDirRaw).toAbsolutePath();
        } else {
            // 从 media base（开发时=code/backend）向上逐级查找项目根下的
            // assets/templates/openmotion，避免写死层级（backend→code→项目根）
            templateDir = findTemplateDirFrom(mediaDirs.getBase());
        }
        openmotionDir = mediaDirs.getBase().resolve("openmotion");
        Files.createDirectories(openmotionDir);
        log.info("LocalTemplateRenderer 初始化: templateDir={}, openmotionDir={}, chrome={}, ffmpeg={}, fps={}",
                templateDir, openmotionDir, chromeExecutable, ffmpegExecutable, frameRate);
    }

    /** 从 media base 向上逐级查找项目根下的 assets/templates/openmotion（最多 5 级）。 */
    private Path findTemplateDirFrom(Path start) {
        Path cur = start;
        for (int i = 0; i < 5 && cur != null; i++) {
            Path candidate = cur.resolve("assets/templates/openmotion");
            if (Files.isDirectory(candidate)) {
                return candidate.toAbsolutePath();
            }
            cur = cur.getParent();
        }
        // 未找到：回退到 base 上溯两级（开发布局 code/backend → 项目根）
        return start.getParent().getParent().resolve("assets/templates/openmotion").toAbsolutePath();
    }

    /** 五类模板分类（与 talking-head-motion-cards 的分类体系对齐） */
    public static final List<String> CATEGORIES = List.of(
            "空间与运镜", "图片与转场", "数字与图表", "语义结构", "文字与标题");

    /** 读取 catalog.json 并合并「我的模板」，每条补齐 category/author/editable */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getCatalog() throws IOException {
        Path catalogPath = templateDir.resolve("catalog.json");
        if (!Files.exists(catalogPath)) {
            throw new IOException("catalog.json 不存在: " + catalogPath);
        }
        Map<String, Object> catalog = objectMapper.readValue(catalogPath.toFile(), Map.class);
        List<Map<String, Object>> templates = new ArrayList<>();
        Object raw = catalog.get("templates");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> t = new LinkedHashMap<>((Map<String, Object>) m);
                    enrich(t);
                    templates.add(t);
                }
            }
        }
        templates.addAll(loadUserTemplates());
        catalog.put("templates", templates);
        catalog.put("categories", CATEGORIES);
        return catalog;
    }

    /** 给模板条目补分类/作者/可编辑标记（内置模板不改 catalog.json 文件） */
    private void enrich(Map<String, Object> t) {
        Object cat = t.get("category");
        if (cat == null || String.valueOf(cat).isBlank()) {
            t.put("category", deriveCategory(t));
        }
        t.putIfAbsent("author", "openmotion");
        t.putIfAbsent("editable", false);
        t.putIfAbsent("source", "builtin");
    }

    /** 按 tags / 渲染类型推导五类分类 */
    public static String deriveCategory(Map<String, Object> t) {
        StringBuilder sb = new StringBuilder();
        Object tags = t.get("styleTags");
        if (tags instanceof List<?> list) {
            for (Object tag : list) sb.append(String.valueOf(tag).toLowerCase()).append(' ');
        }
        sb.append(' ').append(String.valueOf(t.get("id")).toLowerCase());
        String s = sb.toString();
        if (containsAny(s, "chart", "data", "dashboard", "report", "finance", "metric", "stat")) return "数字与图表";
        if (containsAny(s, "deck", "landing", "product", "pricing", "saas", "waitlist", "okr", "kanban", "spec", "roadmap", "pipeline")) return "语义结构";
        if (containsAny(s, "card", "quote", "poster", "magazine", "editorial", "blog", "docs", "invoice", "notes", "resume", "title", "text")) return "文字与标题";
        if (containsAny(s, "brand", "motion", "palette", "reveal", "color", "generative", "orbit", "spatial")) return "空间与运镜";
        return "图片与转场";
    }

    private static boolean containsAny(String s, String... keys) {
        for (String k : keys) if (s.contains(k)) return true;
        return false;
    }

    /** 扫描 _user/<id>/template.json */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadUserTemplates() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        Path userDir = userDir();
        if (!Files.isDirectory(userDir)) return out;
        try (var stream = Files.list(userDir)) {
            List<Path> dirs = stream.filter(Files::isDirectory).sorted().toList();
            for (Path dir : dirs) {
                Path meta = dir.resolve("template.json");
                if (!Files.exists(meta)) continue;
                Map<String, Object> t = objectMapper.readValue(meta.toFile(), Map.class);
                t.put("id", dir.getFileName().toString());
                t.put("path", "_user/" + dir.getFileName());
                t.put("author", "user");
                t.put("editable", true);
                t.put("source", "user");
                enrich(t);
                out.add(t);
            }
        }
        return out;
    }

    private Path userDir() {
        return templateDir.resolve("_user");
    }

    /** 获取模板的必填字段列表（用于渲染前校验） */
    public List<String> getRequiredFields(String templateId) throws IOException {
        JsonNode template = findTemplate(templateId);
        List<String> required = new ArrayList<>();
        JsonNode fields = template.get("fields");
        if (fields != null) {
            for (JsonNode f : fields) {
                if (f.get("required") != null && f.get("required").asBoolean()) {
                    required.add(f.get("name").asText());
                }
            }
        }
        return required;
    }

    /**
     * 执行渲染。
     * @param templateId 模板 ID（对应 catalog.json 中的 id）
     * @param texts 文案参数 {fieldName: value}
     * @return 结果 Map {url, fileName, size, templateId, frames, type}
     */
    public Map<String, Object> render(String templateId, Map<String, String> texts) throws Exception {
        return render(templateId, texts, List.of(), 0);
    }

    /**
     * @param maxDurationSec 预览模式时长上限（秒）；>0 时取 min(模板时长, 上限)，用于渲 3s 短预览样片；0 = 全片
     */
    public Map<String, Object> render(String templateId, Map<String, String> texts, int maxDurationSec) throws Exception {
        return render(templateId, texts, List.of(), maxDurationSec);
    }

    /**
     * 带真图渲染。
     *
     * @param images 与模板 HTML 中 __IMG_1__ / __IMG_2__ … 对应的图片列表，
     *               每项可为本地文件路径（D:/a.png、file:///a.png）、
     *               后端媒体路径（/media/doubao/a.png）、http(s) URL 或 data:image/... base64。
     *               图片会被复制进模板工作目录，占位替换为相对路径。
     */
    public Map<String, Object> render(String templateId, Map<String, String> texts,
                                      List<String> images, int maxDurationSec) throws Exception {
        // 1. 读 catalog，定位模板
        JsonNode template = findTemplate(templateId);
        JsonNode renderNode = template.get("render");
        String renderType = renderNode.get("type").asText();
        int width = renderNode.get("width").asInt();
        int height = renderNode.get("height").asInt();
        double duration = renderNode.has("duration") ? renderNode.get("duration").asDouble() : 5.0;
        if (maxDurationSec > 0 && duration > maxDurationSec) {
            duration = maxDurationSec;
            log.info("预览模式：时长截短为 {}s（原 {}s）", maxDurationSec, renderNode.path("duration").asDouble());
        }

        // 2. 解析模板源目录（我的模板带 path=_user/<id>）
        Path srcDir = templateDir.resolve(templatePath(template));
        if (!Files.isDirectory(srcDir)) {
            throw new IOException("模板目录不存在: " + srcDir);
        }

        // 3. 建临时工作目录，复制模板
        Path workDir = Files.createTempDirectory("localtemplate_" + templateId + "_");
        copyTemplate(srcDir, workDir);
        log.info("模板已复制到临时目录: {}", workDir);

        // 4. 文案替换：构建完整 texts（缺失的可选字段用 catalog 默认值填充）
        Map<String, String> fullTexts = buildFullTexts(template, texts);
        replaceTexts(workDir, fullTexts);
        log.info("文案替换完成，替换字段数: {}", fullTexts.size());

        // 4.1 真图替换：图片复制进工作目录，替换 __IMG_n__ 占位
        int imagesApplied = replaceImages(workDir, images);
        log.info("图片占位替换完成，真图 {} 张", imagesApplied);

        // 5. 渲染
        List<Path> frames = new ArrayList<>();
        if ("motion".equals(renderType)) {
            frames = renderMotionFrames(workDir, width, height, duration);
        } else {
            frames.add(renderStaticFrame(workDir, width, height));
        }
        log.info("帧渲染完成，共 {} 帧", frames.size());

        // 6. ffmpeg 合成 mp4
        String fileName = "localtemplate_" + sanitize(templateId)
                + "_" + UUID.randomUUID().toString().substring(0, 8) + ".mp4";
        Path outputPath = openmotionDir.resolve(fileName);
        if ("motion".equals(renderType)) {
            composeMp4(frames, outputPath);
        } else {
            convertSingleFrame(frames.get(0), outputPath);
        }

        // 7. 清理临时目录
        cleanup(workDir);

        // 8. 返回结果
        Map<String, Object> result = new HashMap<>();
        result.put("templateId", templateId);
        result.put("url", "/media/openmotion/" + fileName);
        result.put("fileName", fileName);
        result.put("size", safeSize(outputPath));
        result.put("frames", frames.size());
        result.put("type", renderType);
        result.put("images", imagesApplied);
        log.info("本地模板渲染完成: templateId={}, file={}, size={}, frames={}",
                templateId, fileName, result.get("size"), frames.size());
        return result;
    }

    // ========== 内部方法 ==========

    private JsonNode findTemplate(String templateId) throws IOException {
        Path catalogPath = templateDir.resolve("catalog.json");
        if (!Files.exists(catalogPath)) {
            throw new IOException("catalog.json 不存在: " + catalogPath);
        }
        JsonNode catalog = objectMapper.readTree(catalogPath.toFile());
        JsonNode templates = catalog.get("templates");
        if (templates == null) {
            throw new IOException("catalog.json 格式异常：缺少 templates 数组");
        }
        for (JsonNode t : templates) {
            if (t.get("id").asText().equals(templateId)) {
                return t;
            }
        }
        // 我的模板：_user/<id>/template.json
        Path userMeta = userDir().resolve(templateId).resolve("template.json");
        if (Files.exists(userMeta)) {
            return objectMapper.readTree(userMeta.toFile());
        }
        throw new IOException("模板不存在: " + templateId);
    }

    /** 公开取模板元数据（对话/草稿服务用） */
    public JsonNode getTemplate(String templateId) throws IOException {
        return findTemplate(templateId);
    }

    /** 模板目录里是否已存在同 id 的目录（AI 生成防覆盖内置模板） */
    public boolean templateDirExists(String templateId) {
        return templateId != null && !templateId.isBlank() && Files.isDirectory(templateDir.resolve(templateId));
    }

    /**
     * 读取模板完整包（AI 微调 / 详情展示用）：catalog 元信息 + index.html + motion.js + TEMPLATE.md。
     * 只读，不校验可编辑性（内置模板也可读源码）。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> readTemplateBundle(String templateId) throws IOException {
        JsonNode t = findTemplate(templateId);
        Path dir = templateDir.resolve(templatePath(t));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.path("id").asText(templateId));
        out.put("name", t.path("name").asText(templateId));
        out.put("category", t.path("category").asText(""));
        out.put("useCase", t.path("useCase").asText(""));
        out.put("description", t.path("description").asText(""));
        out.put("styleTags", t.path("styleTags").isArray()
                ? objectMapper.convertValue(t.path("styleTags"), List.class) : List.of());
        out.put("render", t.path("render").isObject()
                ? objectMapper.convertValue(t.path("render"), Map.class) : Map.of());
        out.put("fields", t.path("fields").isArray()
                ? objectMapper.convertValue(t.path("fields"), List.class) : List.of());
        out.put("layers", t.path("layers").isArray()
                ? objectMapper.convertValue(t.path("layers"), List.class) : List.of());
        out.put("motionPlan", t.path("motionPlan").isObject()
                ? objectMapper.convertValue(t.path("motionPlan"), Map.class) : Map.of());
        out.put("path", templatePath(t));
        out.put("dir", dir.toString());
        out.put("html", readIfExists(dir.resolve("index.html")));
        out.put("motionJs", readIfExists(dir.resolve("motion.js")));
        out.put("templateMd", readIfExists(dir.resolve("TEMPLATE.md")));
        return out;
    }

    private String readIfExists(Path p) throws IOException {
        return Files.exists(p) ? Files.readString(p) : "";
    }

    /** 模板相对目录：我的模板用 path，内置模板用 id */
    private String templatePath(JsonNode template) {
        JsonNode p = template.get("path");
        if (p != null && !p.asText().isBlank()) return p.asText();
        String id = template.get("id").asText();
        if (Files.isDirectory(userDir().resolve(id))) return "_user/" + id;
        return id;
    }

    public boolean isUserTemplate(String templateId) {
        return Files.isDirectory(userDir().resolve(templateId));
    }

    /** 读取模板源码 index.html（仅我的模板可编辑，内置模板也允许查看） */
    public String readTemplateSource(String templateId) throws IOException {
        JsonNode t = findTemplate(templateId);
        Path src = templateDir.resolve(templatePath(t)).resolve("index.html");
        if (!Files.exists(src)) throw new IOException("模板源码不存在: " + src);
        return Files.readString(src);
    }

    /**
     * 新建/更新「我的模板」。
     * body: {id?, name, category, useCase, description, styleTags[], fields[], render{}, html?, baseTemplateId?}
     */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> saveUserTemplate(Map<String, Object> body) throws IOException {
        String name = str(body.get("name"));
        if (name.isBlank()) throw new IllegalArgumentException("模板名称不能为空");
        String id = str(body.get("id"));
        boolean update = !id.isBlank() && isUserTemplate(id);
        if (!id.isBlank() && !update) throw new IllegalArgumentException("只能编辑我的模板: " + id);
        if (id.isBlank()) id = "user-" + Long.toString(System.currentTimeMillis(), 36) + "-" + UUID.randomUUID().toString().substring(0, 4);

        Path dir = userDir().resolve(id);
        Path metaPath = dir.resolve("template.json");
        Map<String, Object> meta = new LinkedHashMap<>();
        if (update && Files.exists(metaPath)) {
            meta.putAll(objectMapper.readValue(metaPath.toFile(), Map.class));
        }
        meta.put("id", id);
        meta.put("name", name);
        String category = str(body.get("category"));
        meta.put("category", CATEGORIES.contains(category) ? category : "文字与标题");
        meta.put("useCase", str(body.get("useCase")));
        meta.put("description", str(body.get("description")));
        Object tags = body.get("styleTags");
        meta.put("styleTags", tags instanceof List<?> l ? l : List.of());

        // render 配置：沿用旧的，缺省 static 1920x1080 5s
        Map<String, Object> render = new LinkedHashMap<>();
        Object oldRender = meta.get("render");
        if (oldRender instanceof Map<?, ?> m) m.forEach((k, v) -> render.put(String.valueOf(k), v));
        Object newRender = body.get("render");
        if (newRender instanceof Map<?, ?> m) m.forEach((k, v) -> render.put(String.valueOf(k), v));
        render.putIfAbsent("type", "static");
        render.putIfAbsent("width", 1920);
        render.putIfAbsent("height", 1080);
        render.putIfAbsent("fps", frameRate);
        render.putIfAbsent("duration", staticVideoSeconds);
        if ("motion".equals(String.valueOf(render.get("type")))) {
            render.putIfAbsent("protocol", "window.__timelines.main.render(t)");
        } else {
            render.remove("protocol");
        }
        meta.put("render", render);

        // HTML：优先 body.html；派生时复制基础模板；新建时给 starter
        String html = str(body.get("html"));
        String baseId = str(body.get("baseTemplateId"));
        boolean fresh = !update;
        if (!baseId.isBlank() && fresh) {
            JsonNode base = findTemplate(baseId);
            Path baseDir = templateDir.resolve(templatePath(base));
            if (!Files.isDirectory(baseDir)) throw new IOException("基础模板目录不存在: " + baseDir);
            Files.createDirectories(dir);
            copyTemplate(baseDir, dir);
            // 默认沿用基础模板的 render/fields（用户没显式给时）
            if (body.get("render") == null) {
                JsonNode br = base.get("render");
                if (br != null) {
                    Map<String, Object> brMap = objectMapper.convertValue(br, Map.class);
                    brMap.forEach(render::putIfAbsent);
                    meta.put("render", render);
                }
            }
            if (body.get("fields") == null && base.get("fields") != null) {
                meta.put("fields", objectMapper.convertValue(base.get("fields"), List.class));
            }
        }
        if (!html.isBlank()) {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("index.html"), html);
        }

        // fields：显式传入 → 清洗；否则沿用旧值；再否则从 {{placeholder}} 推导
        List<Map<String, Object>> fields = new ArrayList<>();
        Object rawFields = body.get("fields");
        if (rawFields instanceof List<?> l) {
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> fm)) continue;
                String fn = str(fm.get("name"));
                if (!fn.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("name", fn);
                f.put("label", str(fm.get("label")).isBlank() ? fn : str(fm.get("label")));
                f.put("type", str(fm.get("type")).isBlank() ? "text" : str(fm.get("type")));
                f.put("required", Boolean.parseBoolean(String.valueOf(fm.get("required"))));
                f.put("default", fm.get("default") == null ? "" : String.valueOf(fm.get("default")));
                fields.add(f);
            }
        }
        if (fields.isEmpty() && meta.get("fields") instanceof List<?> old) {
            for (Object o : old) if (o instanceof Map<?, ?> m) fields.add((Map<String, Object>) m);
        }
        if (fields.isEmpty()) {
            String src = Files.exists(dir.resolve("index.html")) ? Files.readString(dir.resolve("index.html")) : "";
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}").matcher(src);
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            while (matcher.find()) seen.add(matcher.group(1));
            for (String fn : seen) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("name", fn);
                f.put("label", fn);
                f.put("type", "text");
                f.put("required", true);
                f.put("default", "");
                fields.add(f);
            }
        }
        meta.put("fields", fields);

        Files.createDirectories(dir);
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(metaPath.toFile(), meta);
        log.info("我的模板已保存: id={}, update={}, fields={}", id, update, fields.size());

        Map<String, Object> out = new LinkedHashMap<>(meta);
        out.put("path", "_user/" + id);
        out.put("author", "user");
        out.put("editable", true);
        out.put("source", "user");
        return out;
    }

    public synchronized void deleteUserTemplate(String id) throws IOException {
        if (!isUserTemplate(id)) throw new IllegalArgumentException("只能删除我的模板: " + id);
        deleteRecursively(userDir().resolve(id));
        log.info("我的模板已删除: {}", id);
    }

    // ========== 模板工作台「一站式创建」：写入正式模板库 ==========

    /**
     * 把表单生成的模板目录写到 assets/templates/openmotion/&lt;id&gt;/，
     * 并把条目文本插入 catalog.json（只做局部插入/替换，不整体重排）。
     *
     * body: {id?, name, category?, styleTags[], render{}, fields[], html, motionJs?, previewImage?, description?, useCase?}
     *
     * @return {id, name, path, dir, files[], preview, catalogUpdated, created}
     */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> saveOpenMotionTemplate(Map<String, Object> body) throws IOException {
        String name = str(body.get("name"));
        if (name.isBlank()) throw new IllegalArgumentException("模板名称不能为空");
        String id = str(body.get("id"));
        if (id.isBlank()) id = slug(name);
        if (!id.matches("[a-z0-9][a-z0-9-]{0,63}")) {
            throw new IllegalArgumentException("模板 ID 非法（仅小写字母/数字/短横线，最长 64）: " + id);
        }
        String html = str(body.get("html"));
        if (html.isBlank()) throw new IllegalArgumentException("模板 HTML 不能为空");

        Path dir = templateDir.resolve(id);
        boolean created = !Files.isDirectory(dir);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("index.html"), html);
        List<String> files = new ArrayList<>(List.of("index.html"));

        String motionJs = str(body.get("motionJs"));
        if (!motionJs.isBlank()) {
            Files.writeString(dir.resolve("motion.js"), motionJs);
            files.add("motion.js");
        }

        // 预览图（可选）：data URL / /media/... / 本地路径
        boolean hasPreview = Files.exists(dir.resolve("preview.png"));
        String previewSrc = str(body.get("previewImage"));
        if (!previewSrc.isBlank() && !previewSrc.startsWith("http")) {
            Path tmp = Files.createTempDirectory("tpl_preview_");
            try {
                String rel = materializeImage(tmp, previewSrc, 1);
                Files.copy(tmp.resolve(rel), dir.resolve("preview.png"), StandardCopyOption.REPLACE_EXISTING);
                hasPreview = true;
                files.add("preview.png");
            } catch (Exception e) {
                log.warn("模板预览图保存失败: {}", e.getMessage());
            } finally {
                cleanup(tmp);
            }
        }

        // render 配置
        Map<String, Object> render = new LinkedHashMap<>();
        if (body.get("render") instanceof Map<?, ?> rm) {
            rm.forEach((k, v) -> render.put(String.valueOf(k), v));
        }
        render.putIfAbsent("type", "motion");
        render.putIfAbsent("width", 1280);
        render.putIfAbsent("height", 720);
        render.putIfAbsent("fps", frameRate);
        render.putIfAbsent("duration", 5);
        if ("motion".equals(String.valueOf(render.get("type")))) {
            render.putIfAbsent("protocol", "window.__timelines.main.render(t)");
        } else {
            render.remove("protocol");
        }

        List<Map<String, Object>> fields = cleanFields(body.get("fields"));
        if (fields.isEmpty()) fields = deriveFields(html + "\n" + motionJs);

        List<String> tags = new ArrayList<>();
        if (body.get("styleTags") instanceof List<?> l) {
            for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) tags.add(String.valueOf(o).trim());
        }

        String category = str(body.get("category"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("name", name);
        entry.put("styleTags", tags);
        entry.put("source", str(body.get("source")).isBlank() ? "template-creator" : str(body.get("source")));
        entry.put("category", CATEGORIES.contains(category) ? category : "图片与转场");
        entry.put("render", render);
        entry.put("fields", fields);
        entry.put("path", id);
        if (hasPreview) entry.put("preview", id + "/preview.png");
        entry.put("author", "local");
        entry.put("editable", false);
        String description = str(body.get("description"));
        if (!description.isBlank()) entry.put("description", description);
        String useCase = str(body.get("useCase"));
        if (!useCase.isBlank()) entry.put("useCase", useCase);
        // AI 生成的分层结构 / 动效规划：随条目落 catalog，便于前端与后续微调读取
        if (body.get("layers") instanceof List<?> layers && !layers.isEmpty()) entry.put("layers", layers);
        if (body.get("motionPlan") instanceof Map<?, ?> plan && !plan.isEmpty()) entry.put("motionPlan", plan);

        // TEMPLATE.md：元信息 + 占位清单 + 渲染要求，AI 设计说明附在末尾
        String templateMd = buildTemplateMd(entry, html, motionJs);
        String aiNotes = str(body.get("templateMd"));
        if (!aiNotes.isBlank()) {
            templateMd = templateMd + "\n## AI 设计说明\n\n" + aiNotes.strip() + "\n";
        }
        Files.writeString(dir.resolve("TEMPLATE.md"), templateMd);
        files.add("TEMPLATE.md");

        boolean catalogUpdated = upsertCatalogEntry(entry);
        log.info("模板已写入模板库: id={}, created={}, files={}, catalogUpdated={}",
                id, created, files, catalogUpdated);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("path", id);
        out.put("dir", dir.toString());
        out.put("files", files);
        out.put("preview", hasPreview ? "/templates/openmotion/" + id + "/preview.png" : null);
        out.put("catalogUpdated", catalogUpdated);
        out.put("created", created);
        return out;
    }

    private List<Map<String, Object>> cleanFields(Object raw) {
        List<Map<String, Object>> fields = new ArrayList<>();
        if (!(raw instanceof List<?> l)) return fields;
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> fm)) continue;
            String fn = str(fm.get("name"));
            if (!fn.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", fn);
            f.put("label", str(fm.get("label")).isBlank() ? fn : str(fm.get("label")));
            f.put("type", str(fm.get("type")).isBlank() ? "text" : str(fm.get("type")));
            f.put("required", Boolean.parseBoolean(String.valueOf(fm.get("required"))));
            f.put("default", fm.get("default") == null ? "" : String.valueOf(fm.get("default")));
            fields.add(f);
        }
        return fields;
    }

    /** 没有显式 fields 时，从 {{placeholder}} 推导 */
    private List<Map<String, Object>> deriveFields(String source) {
        List<Map<String, Object>> fields = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher m = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}").matcher(source);
        while (m.find()) seen.add(m.group(1));
        for (String fn : seen) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", fn);
            f.put("label", fn);
            f.put("type", "text");
            f.put("required", true);
            f.put("default", "");
            fields.add(f);
        }
        return fields;
    }

    private String slug(String name) {
        String s = name.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.isBlank()) s = "tpl-" + Long.toString(System.currentTimeMillis(), 36);
        if (!Character.isLetterOrDigit(s.charAt(0))) s = "tpl-" + s;
        return s.length() > 64 ? s.substring(0, 64).replaceAll("-+$", "") : s;
    }

    /** TEMPLATE.md：模板说明 + 占位符清单 + 渲染要求 */
    private String buildTemplateMd(Map<String, Object> entry, String html, String motionJs) {
        String id = String.valueOf(entry.get("id"));
        @SuppressWarnings("unchecked")
        Map<String, Object> render = (Map<String, Object>) entry.get("render");
        StringBuilder md = new StringBuilder();
        md.append("# ").append(entry.get("name")).append("\n\n");
        md.append("- **模板 ID**: `").append(id).append("`\n");
        md.append("- **分类**: ").append(entry.get("category")).append("\n");
        md.append("- **渲染类型**: ").append(render.get("type")).append("\n");
        md.append("- **尺寸**: ").append(render.get("width")).append("×").append(render.get("height"))
                .append(" @ ").append(render.get("fps")).append("fps · ")
                .append(render.get("duration")).append("s\n");
        md.append("- **来源**: 模板工作台一站式创建\n");
        if (entry.get("useCase") != null) md.append("- **适用场景**: ").append(entry.get("useCase")).append("\n");
        if (entry.get("description") != null) md.append("- **说明**: ").append(entry.get("description")).append("\n");
        md.append("\n## 文案占位\n\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) entry.get("fields");
        if (fields.isEmpty()) md.append("- （无）\n");
        for (Map<String, Object> f : fields) {
            md.append("- `{{").append(f.get("name")).append("}}`");
            if (f.get("label") != null && !String.valueOf(f.get("label")).equals(f.get("name"))) {
                md.append(" — ").append(f.get("label"));
            }
            if (f.get("default") != null && !String.valueOf(f.get("default")).isBlank()) {
                md.append("（默认：").append(f.get("default")).append("）");
            }
            md.append("\n");
        }
        Set<Integer> imgIdx = new TreeSet<>();
        Matcher m = IMG_PLACEHOLDER.matcher(html + "\n" + motionJs);
        while (m.find()) imgIdx.add(Integer.parseInt(m.group(1)));
        md.append("\n## 图片占位\n\n");
        if (imgIdx.isEmpty()) {
            md.append("- （无）\n");
        } else {
            for (Integer i : imgIdx) {
                md.append("- `__IMG_").append(i).append("__` → 第 ").append(i).append(" 张真图（render 请求 images[").append(i - 1).append("]）\n");
            }
            md.append("\n支持 raster 图片：png / jpg / jpeg / webp / gif / bmp。\n");
        }
        md.append("\n## 渲染要求\n\n");
        md.append("- 浏览器: headless Chrome\n");
        if ("motion".equals(String.valueOf(render.get("type")))) {
            md.append("- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（motion.js 暴露该对象）\n");
        } else {
            md.append("- static 模板: 单帧截图\n");
        }
        md.append("- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`\n");
        return md.toString();
    }

    /**
     * catalog.json 文本级 upsert：存在同 id 条目则替换该条目文本，否则插入到 templates 数组开头。
     * 其余条目文本完全不动（不整体重排）。
     *
     * @return true = 新增，false = 更新
     */
    private boolean upsertCatalogEntry(Map<String, Object> entry) throws IOException {
        Path catalogPath = templateDir.resolve("catalog.json");
        if (!Files.exists(catalogPath)) throw new IOException("catalog.json 不存在: " + catalogPath);
        String text = Files.readString(catalogPath);
        String entryText = catalogEntryText(entry);
        String id = String.valueOf(entry.get("id"));

        int templatesKey = text.indexOf("\"templates\"");
        if (templatesKey < 0) throw new IOException("catalog.json 缺少 templates");
        int arrStart = text.indexOf('[', templatesKey);
        if (arrStart < 0) throw new IOException("catalog.json templates 不是数组");

        // 扫描 templates 数组的顶层对象区间（考虑字符串与转义）
        List<int[]> spans = new ArrayList<>();
        int i = arrStart + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '{') {
                int start = i;
                int depth = 0;
                boolean inStr = false;
                boolean esc = false;
                for (; i < text.length(); i++) {
                    char ch = text.charAt(i);
                    if (inStr) {
                        if (esc) esc = false;
                        else if (ch == '\\') esc = true;
                        else if (ch == '"') inStr = false;
                    } else if (ch == '"') {
                        inStr = true;
                    } else if (ch == '{') {
                        depth++;
                    } else if (ch == '}') {
                        depth--;
                        if (depth == 0) { i++; break; }
                    }
                }
                spans.add(new int[]{start, i});
            } else if (c == ']') {
                break;
            } else {
                i++;
            }
        }

        int replaceStart = -1;
        int replaceEnd = -1;
        for (int[] span : spans) {
            try {
                JsonNode node = objectMapper.readTree(text.substring(span[0], span[1]));
                if (id.equals(node.path("id").asText())) {
                    replaceStart = span[0];
                    replaceEnd = span[1];
                    break;
                }
            } catch (Exception ignored) {
                // 单个条目解析失败不影响其它条目
            }
        }

        String updated;
        boolean created;
        if (replaceStart >= 0) {
            created = false;
            // 连同条目所在行的缩进一起替换（entryText 自带 4 空格基准缩进），避免首行缩进叠加
            int lineStart = text.lastIndexOf('\n', replaceStart) + 1;
            boolean onlyIndent = text.substring(lineStart, replaceStart).isBlank();
            int from = onlyIndent ? lineStart : replaceStart;
            updated = text.substring(0, from) + entryText + text.substring(replaceEnd);
        } else {
            created = true;
            int after = arrStart + 1;
            boolean emptyArray = text.substring(after).trim().startsWith("]");
            String insert = emptyArray ? "\n" + entryText + "\n  " : "\n" + entryText + ",";
            updated = text.substring(0, after) + insert + text.substring(after);
        }

        // 语法自检：解析失败则不落盘，避免损坏 catalog
        objectMapper.readTree(updated);
        Files.writeString(catalogPath, updated);
        return created;
    }

    /** 单个 catalog 条目文本：2 空格缩进 + 4 空格基准缩进，风格对齐现有 catalog.json */
    private String catalogEntryText(Map<String, Object> entry) throws IOException {
        com.fasterxml.jackson.core.util.DefaultPrettyPrinter pp =
                new com.fasterxml.jackson.core.util.DefaultPrettyPrinter();
        com.fasterxml.jackson.core.util.DefaultIndenter indent =
                new com.fasterxml.jackson.core.util.DefaultIndenter("  ", "\n");
        pp.indentObjectsWith(indent);
        pp.indentArraysWith(indent);
        String raw = objectMapper.writer(pp).writeValueAsString(entry).replace("\" : ", "\": ");
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) sb.append("    ").append(line).append('\n');
        return sb.toString().stripTrailing();
    }

    private void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> s = Files.walk(path)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private Map<String, String> buildFullTexts(JsonNode template, Map<String, String> texts) {
        Map<String, String> full = new HashMap<>(texts);
        JsonNode fields = template.get("fields");
        if (fields != null) {
            for (JsonNode f : fields) {
                String name = f.get("name").asText();
                if (!full.containsKey(name) && f.has("default")) {
                    full.put(name, f.get("default").asText());
                }
            }
        }
        return full;
    }

    private void copyTemplate(Path src, Path dest) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path rel = src.relativize(p);
                Path target = dest.resolve(rel);
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void replaceTexts(Path workDir, Map<String, String> texts) throws IOException {
        try (Stream<Path> walk = Files.walk(workDir)) {
            for (Path p : walk.toList()) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                if (!name.endsWith(".html") && !name.endsWith(".js")) continue;
                String content = Files.readString(p);
                String replaced = content;
                for (Map.Entry<String, String> e : texts.entrySet()) {
                    replaced = replaced.replace("{{" + e.getKey() + "}}", e.getValue());
                }
                if (!replaced.equals(content)) {
                    Files.writeString(p, replaced);
                }
            }
        }
    }

    // ========== 真图支持（raster） ==========

    /** 模板里的图片占位，如 __IMG_1__ / __IMG_12__ */
    private static final Pattern IMG_PLACEHOLDER = Pattern.compile("__IMG_(\\d+)__");

    /** 可参与占位替换的文本类文件 */
    private static final List<String> PLACEHOLDER_FILE_EXTS =
            List.of(".html", ".htm", ".js", ".mjs", ".css", ".svg", ".json");

    /** 接受的栅格图片扩展名（矢量 svg 明确拒绝） */
    private static final List<String> RASTER_EXTS =
            List.of(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp");

    /**
     * 把 images 里的图片落到工作目录 assets/user/，并替换 __IMG_n__ 占位。
     * 未被用户图片覆盖的占位会用自动生成的灰色占位图填充（避免破图）。
     *
     * @return 实际替换的真图数量
     */
    private int replaceImages(Path workDir, List<String> images) throws IOException {
        Map<String, String> replacements = new LinkedHashMap<>();
        int applied = 0;
        if (images != null) {
            for (int i = 0; i < images.size(); i++) {
                String raw = images.get(i);
                if (raw == null || raw.isBlank()) continue;
                String rel = materializeImage(workDir, raw.trim(), i + 1);
                replacements.put("__IMG_" + (i + 1) + "__", rel);
                applied++;
            }
        }

        // 扫描模板文件，补齐未提供的占位（占位图，保证预览不破图）
        Set<Integer> used = new TreeSet<>();
        for (Path p : placeholderFiles(workDir)) {
            Matcher m = IMG_PLACEHOLDER.matcher(Files.readString(p));
            while (m.find()) used.add(Integer.parseInt(m.group(1)));
        }
        for (Integer idx : used) {
            String key = "__IMG_" + idx + "__";
            if (replacements.containsKey(key)) continue;
            Path ph = workDir.resolve("assets/user/placeholder_" + idx + ".png");
            createPlaceholderImage(ph, idx);
            replacements.put(key, "assets/user/placeholder_" + idx + ".png");
        }
        if (replacements.isEmpty()) return 0;

        for (Path p : placeholderFiles(workDir)) {
            String content = Files.readString(p);
            String replaced = content;
            for (Map.Entry<String, String> e : replacements.entrySet()) {
                replaced = replaced.replace(e.getKey(), e.getValue());
            }
            if (!replaced.equals(content)) Files.writeString(p, replaced);
        }
        return applied;
    }

    private List<Path> placeholderFiles(Path workDir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(workDir)) {
            for (Path p : walk.toList()) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString().toLowerCase();
                for (String ext : PLACEHOLDER_FILE_EXTS) {
                    if (name.endsWith(ext)) { out.add(p); break; }
                }
            }
        }
        return out;
    }

    /**
     * 单张图片落地：data URL / http(s) URL / /media/... / file: URI / 本地路径。
     * @return 相对 index.html 的可访问路径（assets/user/img_N.ext）
     */
    private String materializeImage(Path workDir, String src, int index) throws IOException {
        byte[] bytes;
        String ext;
        if (src.startsWith("data:")) {
            int comma = src.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("非法 data URL 图片");
            String meta = src.substring(5, comma);
            String data = src.substring(comma + 1);
            bytes = meta.contains("base64")
                    ? Base64.getDecoder().decode(data.replaceAll("\\s", ""))
                    : URLDecoder.decode(data, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
            ext = mimeToExt(meta.split(";")[0]);
        } else if (src.startsWith("http://") || src.startsWith("https://")) {
            byte[] downloaded = downloadImage(src);
            if (downloaded == null) {
                // 下载失败：原样交给浏览器（联网环境下仍可显示）
                log.warn("图片下载失败，保留原始 URL: {}", src);
                return src;
            }
            bytes = downloaded;
            ext = extFromName(src);
        } else {
            Path local = resolveLocalImage(src);
            if (!Files.isRegularFile(local)) {
                throw new IOException("图片不存在: " + src + "（解析为 " + local + "）");
            }
            bytes = Files.readAllBytes(local);
            ext = extFromName(local.getFileName().toString());
        }
        ext = normalizeRasterExt(ext);

        Path dir = workDir.resolve("assets/user");
        Files.createDirectories(dir);
        Path target = dir.resolve("img_" + index + ext);
        Files.write(target, bytes);
        log.info("图片已落地: {} → {} ({} KB)", src.length() > 80 ? src.substring(0, 80) + "…" : src,
                workDir.relativize(target), bytes.length / 1024);
        return "assets/user/img_" + index + ext;
    }

    /** /media/... → 后端媒体目录；file: → URI；其余按本地路径（Windows 绝对路径也可） */
    private Path resolveLocalImage(String src) {
        if (src.startsWith("file:")) return Paths.get(URI.create(src));
        if (src.startsWith("/media/")) {
            String rel = src.substring("/media/".length());
            return mediaDirs.getBase().resolve(rel).normalize();
        }
        return Paths.get(src).toAbsolutePath();
    }

    private byte[] downloadImage(String url) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                return resp.body();
            }
            log.warn("图片下载返回 {}: {}", resp.statusCode(), url);
        } catch (Exception e) {
            log.warn("图片下载异常 {}: {}", url, e.getMessage());
        }
        return null;
    }

    private String extFromName(String name) {
        int q = name.indexOf('?');
        if (q >= 0) name = name.substring(0, q);
        int dot = name.lastIndexOf('.');
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (dot > slash && dot < name.length() - 1) return name.substring(dot).toLowerCase();
        return ".png";
    }

    private String mimeToExt(String mime) {
        String m = mime == null ? "" : mime.toLowerCase().trim();
        if (m.contains("jpeg") || m.contains("jpg")) return ".jpg";
        if (m.contains("webp")) return ".webp";
        if (m.contains("gif")) return ".gif";
        if (m.contains("bmp")) return ".bmp";
        return ".png";
    }

    /** 只接受栅格图片；.jpe 归一化为 .jpg，矢量 svg 明确拒绝 */
    private String normalizeRasterExt(String ext) {
        String e = ext == null ? "" : ext.toLowerCase();
        if (".jpe".equals(e)) e = ".jpg";
        if (!RASTER_EXTS.contains(e)) {
            throw new IllegalArgumentException("不支持的图片格式（仅支持栅格 png/jpg/jpeg/webp/gif/bmp）: " + ext);
        }
        return e;
    }

    /** 生成占位图（灰底 + 虚线框 + IMG n），用户没给图时预览不破图 */
    private void createPlaceholderImage(Path file, int index) throws IOException {
        Files.createDirectories(file.getParent());
        int w = 1280, h = 720;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x1b, 0x1d, 0x24));
        g.fillRect(0, 0, w, h);
        g.setColor(new Color(0x3a, 0x3f, 0x4d));
        g.setStroke(new BasicStroke(4, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10, new float[]{18, 14}, 0));
        g.drawRect(40, 40, w - 80, h - 80);
        g.setColor(new Color(0x8a, 0x8f, 0x9e));
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 72));
        String label = "IMG " + index;
        int tw = g.getFontMetrics().stringWidth(label);
        g.drawString(label, (w - tw) / 2, h / 2 + 24);
        g.dispose();
        ImageIO.write(img, "png", file.toFile());
    }

    /** motion 模板：逐帧 render(t) → Chrome 截图 */
    private List<Path> renderMotionFrames(Path workDir, int width, int height, double duration) throws Exception {
        List<Path> frames = new ArrayList<>();
        int totalFrames = (int) Math.ceil(duration * frameRate) + 1;
        Path indexHtml = workDir.resolve("index.html");
        String baseHtml = Files.readString(indexHtml);

        for (int i = 0; i < totalFrames; i++) {
            double t = i / (double) frameRate;
            // 注入 render(t) 脚本
            String renderScript = "<script>if(window.__timelines){window.__timelines.main.render("
                    // Locale.ROOT：避免小数逗号（如 1,2000）把 render(t) 变成两个参数
                    + String.format(java.util.Locale.ROOT, "%.4f", t)
                    + ");console.log(\"RENDER_T\");}</script>";
            String variantHtml = baseHtml.replace("</body>", renderScript + "</body>");
            Path variantPath = workDir.resolve("frame_" + String.format("%04d", i) + ".html");
            Files.writeString(variantPath, variantHtml);

            Path screenshot = workDir.resolve("frame_" + String.format("%04d", i) + ".png");
            runChrome(screenshot, width, height, variantPath.toUri().toString());
            if (Files.exists(screenshot)) {
                frames.add(screenshot);
            } else {
                log.warn("帧 {} 截图未生成，跳过", i);
            }
            // 清理变体 HTML（保留 PNG）
            Files.deleteIfExists(variantPath);
        }
        return frames;
    }

    /** static 模板：单帧截图 */
    private Path renderStaticFrame(Path workDir, int width, int height) throws Exception {
        Path indexHtml = workDir.resolve("index.html");
        Path screenshot = workDir.resolve("screenshot.png");
        runChrome(screenshot, width, height, indexHtml.toUri().toString());
        if (!Files.exists(screenshot)) {
            throw new IOException("静态模板截图未生成");
        }
        return screenshot;
    }

    /** 启动 headless Chrome 截图 */
    private void runChrome(Path screenshot, int width, int height, String htmlUrl) throws Exception {
        List<String> cmd = List.of(
                chromeExecutable,
                "--headless=new",
                "--disable-gpu",
                "--no-sandbox",
                "--hide-scrollbars",
                "--screenshot=" + screenshot.toAbsolutePath(),
                "--window-size=" + width + "," + height,
                "--virtual-time-budget=" + virtualTimeBudgetMs,
                htmlUrl
        );
        // 硬杀上限：可配置（默认 90s），配合 --virtual-time-budget 防模板无限动画卡死
        int exit = runProcess(cmd, Duration.ofSeconds(chromeTimeoutSeconds));
        if (exit != 0) {
            throw new IOException("Chrome 退出码 " + exit + "，截图可能未生成: " + screenshot);
        }
    }

    /** motion 帧合成 mp4 */
    private void composeMp4(List<Path> frames, Path output) throws Exception {
        // 帧文件名统一为 frame_%04d.png 模式，先重命名确保连续编号
        Path frameDir = output.getParent().resolve("frames_" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(frameDir);
        int idx = 1;
        for (Path f : frames) {
            Path target = frameDir.resolve(String.format("frame_%04d.png", idx++));
            Files.copy(f, target, StandardCopyOption.REPLACE_EXISTING);
        }
        List<String> cmd = List.of(
                ffmpegExecutable,
                "-framerate", String.valueOf(frameRate),
                "-i", frameDir.resolve("frame_%04d.png").toString(),
                "-c:v", "libx264",
                "-pix_fmt", "yuv420p",
                "-y",
                output.toAbsolutePath().toString()
        );
        int exit = runProcess(cmd, Duration.ofSeconds(120));
        if (exit != 0 || !Files.exists(output)) {
            throw new IOException("ffmpeg 合成失败，退出码 " + exit);
        }
        cleanup(frameDir);
    }

    /** static 单帧转 mp4（循环播放 N 秒） */
    private void convertSingleFrame(Path png, Path output) throws Exception {
        List<String> cmd = List.of(
                ffmpegExecutable,
                "-loop", "1",
                "-i", png.toAbsolutePath().toString(),
                "-c:v", "libx264",
                "-t", String.valueOf(staticVideoSeconds),
                "-pix_fmt", "yuv420p",
                "-y",
                output.toAbsolutePath().toString()
        );
        int exit = runProcess(cmd, Duration.ofSeconds(60));
        if (exit != 0 || !Files.exists(output)) {
            throw new IOException("ffmpeg 转换失败，退出码 " + exit);
        }
    }

    /** 运行外部进程，消费输出避免阻塞，带超时 */
    private int runProcess(List<String> cmd, Duration timeout) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        // 后台消费输出，避免管道缓冲区满导致进程阻塞
        Thread consumer = new Thread(() -> {
            try (InputStream is = p.getInputStream()) {
                is.readAllBytes();
            } catch (IOException ignored) {
            }
        });
        consumer.setDaemon(true);
        consumer.start();
        boolean exited = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!exited) {
            p.destroyForcibly();
            throw new IOException("进程超时: " + String.join(" ", cmd));
        }
        return p.exitValue();
    }

    private void cleanup(Path dir) {
        if (dir == null) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            log.warn("清理临时目录失败 {}: {}", dir, e.getMessage());
        }
    }

    private static String sanitize(String id) {
        return id.replaceAll("[^A-Za-z0-9-_]", "_");
    }

    private static long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return -1;
        }
    }
}
