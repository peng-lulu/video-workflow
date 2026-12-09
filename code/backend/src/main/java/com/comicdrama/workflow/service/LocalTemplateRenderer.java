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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

    /** 读取 catalog.json，返回完整目录 */
    public Map<String, Object> getCatalog() throws IOException {
        Path catalogPath = templateDir.resolve("catalog.json");
        if (!Files.exists(catalogPath)) {
            throw new IOException("catalog.json 不存在: " + catalogPath);
        }
        return objectMapper.readValue(catalogPath.toFile(), Map.class);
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
        return render(templateId, texts, 0);
    }

    /**
     * @param maxDurationSec 预览模式时长上限（秒）；>0 时取 min(模板时长, 上限)，用于渲 3s 短预览样片；0 = 全片
     */
    public Map<String, Object> render(String templateId, Map<String, String> texts, int maxDurationSec) throws Exception {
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

        // 2. 解析模板源目录
        Path srcDir = templateDir.resolve(templateId);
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
        throw new IOException("模板不存在于 catalog: " + templateId);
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
                    + String.format("%.4f", t) + ");console.log(\"RENDER_T\";)}</script>";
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
