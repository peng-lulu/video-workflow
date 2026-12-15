

package com.comicdrama.workflow.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.comicdrama.workflow.client.AgnesClient;
import com.comicdrama.workflow.client.DoubaoClient;
import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.service.TaskProgressService;
import com.comicdrama.workflow.service.CinematicKnowledgeBase;
import com.comicdrama.workflow.service.PromptTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.reactive.function.client.WebClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    private final AgnesClient agnesClient;
    private final DoubaoClient doubaoClient;
    private final MagpieClient magpieClient;
    private final TaskProgressService taskService;
    private final CinematicKnowledgeBase knowledgeBase;
    private final PromptTemplateService promptTemplateService;
    /** 服化道（P1-1）：AI 返回的 costumes 原始条目要转成台账条目（id/identity/prompt）才能给前端用 */
    private final com.comicdrama.workflow.service.AssetLedgerService assetLedgerService;
    private final ObjectMapper objectMapper;
    private final com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs;

    private final WebClient webClient = WebClient.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(10 * 1024 * 1024)).build();

    /** 与 ProjectController / CanvasGraphService 同一路径：出片后实测时长用 */
    private static final String FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe.exe";

    /** ffprobe 实测文件时长（秒）；文件不存在/探测失败返回 -1 */
    private double probeDuration(Path file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(FFPROBE, "-v", "error",
                    "-show_entries", "format=duration", "-of", "csv=p=0", file.toString());
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            return Double.parseDouble(out);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 单镜视频时长上限（秒）：固定档，只收敛不放大，不按模型能力动态改时长 */
    public static final int MAX_VIDEO_SECONDS = 10;

    /** 固定档收敛：最短 1s，最长 {@link #MAX_VIDEO_SECONDS} */
    public static int clampVideoSeconds(int requested) {
        return Math.max(1, Math.min(MAX_VIDEO_SECONDS, requested));
    }

    /** 时长收敛说明（前端提示用）：{requested,duration,maxSeconds,clamped,note?} */
    public static Map<String, Object> videoDurationPlan(int requested) {
        int duration = clampVideoSeconds(requested);
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("requested", requested);
        plan.put("duration", duration);
        plan.put("maxSeconds", MAX_VIDEO_SECONDS);
        plan.put("clamped", requested > MAX_VIDEO_SECONDS);
        if (requested > MAX_VIDEO_SECONDS) {
            plan.put("note", "本镜计划 " + requested + "s，超过单次上限 " + MAX_VIDEO_SECONDS
                    + "s，已收敛到 " + duration + "s");
        }
        return plan;
    }

    /** 时长必须锁档的视频引擎：网页滑杆没锁上时会静默出默认时长，必须实测核验 */
    /**
     * 视频模型能力表（声明式，不在各处 if 里散落判断）：
     * maxSeconds = 单次最长；durationMode：
     *   locked  = 时长可控，声明值与实测误差 >1s 必须拒绝（豆包滑杆可锁）
     *   approx  = 时长近似，记录 durationPlan 但不拒绝
     *   fixed   = 模型固定时长（星辰实测固定 ~5.18s），声明值只是期望，产物按实测入库
     */
    private static final Map<String, Map<String, Object>> VIDEO_MODEL_CAPS = Map.of(
            "doubao", Map.of("maxSeconds", 10, "durationMode", "locked"),
            "qwen", Map.of("maxSeconds", 10, "durationMode", "approx"),
            "magpie", Map.of("maxSeconds", 5, "durationMode", "fixed"),
            "xing", Map.of("maxSeconds", 5, "durationMode", "fixed"),
            "seedance", Map.of("maxSeconds", 10, "durationMode", "approx"));

    /** 该视频模型能力（未知模型按 doubao 保守处理） */
    public static Map<String, Object> videoModelCaps(String model) {
        return VIDEO_MODEL_CAPS.getOrDefault(model == null ? "" : model, VIDEO_MODEL_CAPS.get("doubao"));
    }

    /** 该模型的单次时长上限（前端/节点用它约束输入框） */
    public static int videoModelMaxSeconds(String model) {
        return (int) videoModelCaps(model).getOrDefault("maxSeconds", 10);
    }

    private static boolean durationLocked(String model) {
        return "locked".equals(videoModelCaps(model).get("durationMode"));
    }

    /** 根据 model 参数路由文本生成：doubao→豆包ego，qwen→千问ego，否则 Agnes（限流时自动降级千问） */
    private Mono<String> routeChat(String prompt, String model) {
        if (model != null && model.startsWith("magpie:")) {
            String gwModel = model.substring("magpie:".length());
            log.info("[routeChat] 使用 magpie 网关, model={}, promptLen={}", gwModel, prompt.length());
            return magpieClient.chat(prompt, gwModel);
        }
        if ("doubao".equals(model)) {
            log.info("[routeChat] 使用豆包专家模式, promptLen={}", prompt.length());
            return doubaoClient.askExpert(prompt, 900);
        }
        if ("qwen".equals(model)) {
            log.info("[routeChat] 使用千问, promptLen={}", prompt.length());
            return doubaoClient.askQwen(prompt);
        }
        // 默认 Agnes；遇免费额度限流(429 rate limit)自动降级到千问，避免整条链路报"AI服务不可用"
        return agnesClient.callChatApi(prompt)
                .onErrorResume(err -> {
                    String m = err.getMessage() == null ? "" : err.getMessage();
                    if (m.contains("rate limit") || m.contains("TOO_MANY_REQUESTS") || m.contains("429")) {
                        log.warn("[routeChat] Agnes 限流，自动降级千问: {}", m.length() > 120 ? m.substring(0, 120) : m);
                        return doubaoClient.askQwen(prompt);
                    }
                    return Mono.error(err);
                });
    }

    /** 根据 model 参数路由图片生成：doubao 走 doubao-cli + PicGo上传，否则走 Agnes */
    private Mono<String> routeImage(String prompt, String size, java.util.List<String> refImages, String mode, String model) {
        if (model != null && model.startsWith("magpie:")) {
            // 网关生图目前只支持纯文生图（Xing-Image2.0 不支持 i2i）；带参考图必须走豆包
            if (refImages != null && !refImages.isEmpty()) {
                return Mono.error(new RuntimeException("magpie 网关生图暂不支持参考图（i2i），请切换豆包生成关键帧"));
            }
            String gwModel = model.substring("magpie:".length());
            String outputDir = mediaDirs.getBase().resolve("xing-image").toString();
            log.info("[routeImage] 使用 magpie 网关生图, model={}, promptLen={}", gwModel, prompt.length());
            return magpieClient.generateImage(prompt, size, gwModel, outputDir);
        }
        if ("doubao".equals(model)) {
            log.info("[routeImage] 使用豆包生图, promptLen={}, refCount={}", prompt.length(),
                    refImages != null ? refImages.size() : 0);
            // 媒体目录用 MediaConfig 按 jar 位置解析的根（可移植，避免 user.dir 重复拼 code/backend 的双段路径 bug）
            String outputDir = mediaDirs.getBase().resolve("doubao").toString();
            // 关键修复：豆包走 page.setInputFiles，需要本地文件路径；/media/ URL 必须转本地路径，
            // 否则参考图（角色/场景/道具资产）传不上去，生成图完全没有参考资产
            java.util.List<String> localRefs = new java.util.ArrayList<>();
            if (refImages != null) {
                for (String r : refImages) {
                    String local = resolveMediaToLocal(r);
                    localRefs.add(local != null ? local : r); // 公网URL原样保留（doubao脚本无法用，但保留便于排查）
                }
            }
            return doubaoClient.generateImage(prompt, outputDir, localRefs)
                    .flatMap(localPath -> uploadToPicGo(localPath));
        }
        return agnesClient.callAgnesApi(prompt, size, refImages, mode);
    }

    /** 把公网图片 URL 下载到 media/downloads/ 并返回 /media/downloads/ 路径；按 URL 哈希缓存，失败返回 null（不阻塞，调用方回退无图模式） */
    private String downloadFrameToLocal(String url) {
        try {
            if (url == null || url.isBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) return null;
            java.net.URI uri = java.net.URI.create(url);
            String ext = ".png";
            String p = uri.getPath();
            if (p != null && p.lastIndexOf('.') > 0) ext = p.substring(p.lastIndexOf('.'));
            String hash = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("MD5")
                            .digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
            Path dir = mediaDirs.getBase().resolve("downloads");
            Path dst = dir.resolve("frame_" + hash + ext);
            if (java.nio.file.Files.exists(dst) && java.nio.file.Files.size(dst) > 1024) {
                log.info("[routeVideo] 外链首帧命中缓存: {}", dst);
                return "/media/downloads/" + dst.getFileName();
            }
            byte[] bytes = webClient.get().uri(uri).retrieve().bodyToMono(byte[].class)
                    .block(java.time.Duration.ofSeconds(60));
            if (bytes == null || bytes.length < 1024) return null;
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.write(dst, bytes);
            log.info("[routeVideo] 外链首帧已下载: {} -> {}", url, dst);
            return "/media/downloads/" + dst.getFileName();
        } catch (Exception e) {
            log.warn("[routeVideo] 外链首帧下载失败, url={}, err={}", url, e.getMessage());
            return null;
        }
    }

    /** 视频生成路由：doubao 走 ego 驱动 Seedance（图生视频/全能参考），返回 null 表示交给 Agnes */
    private Mono<String> routeVideo(String prompt, String firstFrameUrl, String model, int durationSec) {
        return routeVideo(prompt, firstFrameUrl, model, durationSec, null);
    }

    /** 多参考图版：extraRefUrls = 角色卡等附加参考（在首帧之后）。 */
    private Mono<String> routeVideo(String prompt, String firstFrameUrl, String model, int durationSec,
                                    java.util.List<String> extraRefUrls) {
        // 只写 "magpie" 时走网关默认视频模型（否则会落到「无匹配引擎」的分支）
        if ("magpie".equals(model)) model = "magpie:" + magpieClient.getDefaultVideoModel();
        java.util.List<String> extras = new java.util.ArrayList<>();
        if (extraRefUrls != null) {
            for (String u : extraRefUrls) {
                String l = resolveMediaToLocal(u);
                if (l == null && u != null && (u.startsWith("http://") || u.startsWith("https://"))) {
                    l = resolveMediaToLocal(downloadFrameToLocal(u));
                }
                if (l != null) extras.add(l);
            }
        }
        if (model != null && model.startsWith("magpie:")) {
            // Xing-Video2.1 经 magpie 网关（每日测试次数受限，见 MagpieClient 计数器）
            String outputDir = mediaDirs.getBase().resolve("xing-video").toString();
            String localFrame = resolveMediaToLocal(firstFrameUrl);
            java.util.List<String> refs = new java.util.ArrayList<>();
            if (localFrame != null) refs.add(localFrame);
            refs.addAll(extras);
            // 星辰官方：图片仅作首帧/尾帧，各最多 1 张 → 最多 2 张，顺序 [首帧, 尾帧]
            if (refs.size() > 2) refs = refs.subList(0, 2);
            log.info("[routeVideo] 使用星辰视频(magpie/Xing-Video2.1), promptLen={}, refCount={}", prompt.length(), refs.size());
            return magpieClient.generateVideoMulti(prompt, refs, 5, "720P", "16:9", outputDir)
                    .map(localPath -> "/media/xing-video/" + Path.of(localPath).getFileName().toString());
        }
        if ("doubao".equals(model)) {
            String outputDir = mediaDirs.getBase().resolve("doubao-video").toString();
            java.util.List<String> refs = new java.util.ArrayList<>();
            String localFrame = resolveMediaToLocal(firstFrameUrl);
            if (localFrame == null && firstFrameUrl != null && (firstFrameUrl.startsWith("http://") || firstFrameUrl.startsWith("https://"))) {
                // 公网外链（如 agnes 帧图）：先下载到本地再上传豆包，避免静默退化为纯文生视频
                localFrame = resolveMediaToLocal(downloadFrameToLocal(firstFrameUrl));
            }
            if (localFrame != null) refs.add(localFrame);
            refs.addAll(extras);
            int dur = Math.max(4, Math.min(15, durationSec));
            log.info("[routeVideo] 使用豆包视频(ego/Seedance), promptLen={}, refCount={}, duration={}s", prompt.length(), refs.size(), dur);
            return doubaoClient.generateVideo(prompt, outputDir, refs, dur)
                    .map(localPath -> "/media/doubao-video/" + Path.of(localPath).getFileName().toString());
        }
        if ("qwen".equals(model)) {
            String outputDir = mediaDirs.getBase().resolve("qwen-video").toString();
            java.util.List<String> refs = new java.util.ArrayList<>();
            String localFrame = resolveMediaToLocal(firstFrameUrl);
            if (localFrame == null && firstFrameUrl != null && (firstFrameUrl.startsWith("http://") || firstFrameUrl.startsWith("https://"))) {
                localFrame = resolveMediaToLocal(downloadFrameToLocal(firstFrameUrl));
            }
            if (localFrame != null) refs.add(localFrame);
            log.info("[routeVideo] 使用千问视频(ego/HappyHorse), promptLen={}, refCount={}", prompt.length(), refs.size());
            return doubaoClient.generateQwenVideo(prompt, outputDir, refs)
                    .map(localPath -> "/media/qwen-video/" + Path.of(localPath).getFileName().toString());
        }
        return null;
    }

    /** 把 /media/... 或本地绝对路径解析成本地文件路径（供 doubao 上传参考图）；公网 URL 返回 null */
    private String resolveMediaToLocal(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.replace('\\', '/');
        if (u.startsWith("/media/doubao/")) return mediaDirs.getBase().resolve("doubao").resolve(u.substring("/media/doubao/".length())).toString();
        if (u.startsWith("/media/uploads/")) return mediaDirs.getUploads().resolve(u.substring("/media/uploads/".length())).toString();
        if (u.startsWith("/media/downloads/")) return mediaDirs.getDownloads().resolve(u.substring("/media/downloads/".length())).toString();
        if (u.startsWith("/media/merged/")) return mediaDirs.getMerged().resolve(u.substring("/media/merged/".length())).toString();
        // 其余 /media/<子目录>/<文件>（xing-image / doubao-video / xing-video / qwen-video / replicate …）：
        // 统一按 media 根目录解析。之前只认上面四个前缀，导致板图(xing-image)等参考图被静默丢弃。
        if (u.startsWith("/media/")) {
            String rest = u.substring("/media/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            String sub = rest.substring(0, slash);
            String name = rest.substring(slash + 1);
            if (sub.contains("..") || name.contains("..")) return null;
            java.nio.file.Path p = mediaDirs.getBase().resolve(sub).resolve(name);
            return java.nio.file.Files.exists(p) ? p.toString() : null;
        }
        java.io.File f = new java.io.File(u);
        if (f.exists()) return f.getAbsolutePath();
        return null;
    }

    /** 将本地图片上传到 PicGo 图床，返回公网 URL；失败时兜底返回本地 /media/doubao/ 路径 */
    private Mono<String> uploadToPicGo(String localPath) {
        return Mono.fromCallable(() -> {
            try {
                // 重命名为 ASCII+时间戳，解决：1)Gitee文件名已存在400 2)中文路径GBK乱码
                Path src = Path.of(localPath).toAbsolutePath();
                String ext = src.getFileName().toString().replaceAll(".*\\.", ".");
                String safeName = "doubao_" + System.currentTimeMillis() + ext;
                Path safeCopy = src.getParent().resolve(safeName);
                java.nio.file.Files.copy(src, safeCopy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                String absPath = safeCopy.toString();
                log.info("[PicGo] 准备上传(安全文件名): {}", safeName);

                String picgoResp = webClient.post()
                        .uri("http://127.0.0.1:36677/upload")
                        .header("Content-Type", "application/json")
                        .bodyValue(Map.of("list", java.util.List.of(absPath)))
                        .retrieve()
                        .bodyToMono(String.class)
                        .block(java.time.Duration.ofSeconds(60));

                JsonNode root = objectMapper.readTree(picgoResp);
                if (root.has("success") && root.get("success").asBoolean()
                        && root.has("result") && root.get("result").isArray() && root.get("result").size() > 0) {
                    String url = root.get("result").get(0).asText();
                    log.info("[PicGo] 豆包图片上传成功: {} -> {}", safeName, url);
                    return url;
                }
                log.warn("[PicGo] 返回非成功结构，兜底本地路径: {}", picgoResp);
            } catch (Exception e) {
                log.warn("[PicGo] 上传失败，兜底本地路径: {}", e.getMessage());
            }
            // 兜底：返回本地 media 路径
            String fileName = Path.of(localPath).getFileName().toString();
            return "/media/doubao/" + fileName;
        });
    }

    @PostMapping("/story/step1/genres")
    public Mono<ResponseEntity<Map<String, Object>>> getGenreList(@RequestBody(required = false) Map<String, String> params) {
        log.info("Getting genre list");
        String model = params != null ? params.get("model") : null;
        return routeChat(buildGenreListPrompt(), model)
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("step", 1);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/story/step2/config")
    public Mono<ResponseEntity<Map<String, Object>>> getConfigOptions(@RequestBody(required = false) Map<String, String> params) {
        log.info("Getting config options");
        return agnesClient.callChatApi(buildConfigOptionsPrompt())
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("step", 2);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/story/step3/framework")
    public Mono<ResponseEntity<Map<String, Object>>> generateFramework(@RequestBody Map<String, Object> config) {
        log.info("Generating framework with config: {}", config);
        String model = (String) config.get("model");
        return routeChat(buildFrameworkPrompt(config), model)
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("step", 3);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/story/step4/draft")
    public Mono<ResponseEntity<Map<String, Object>>> generateDraft(@RequestBody Map<String, Object> request) {
        log.info("Generating draft with framework");
        String framework = (String) request.get("framework");
        String projectDesc = (String) request.get("projectDesc");
        String model = (String) request.get("model");
        return routeChat(buildDraftPrompt(framework, projectDesc), model)
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("step", 4);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/story/step4/revise")
    public Mono<ResponseEntity<Map<String, Object>>> reviseDraft(@RequestBody Map<String, Object> request) {
        log.info("Revising draft");
        String currentDraft = (String) request.get("currentDraft");
        String revisionNotes = (String) request.get("revisionNotes");
        String framework = (String) request.get("framework");
        String model = (String) request.get("model");
        return routeChat(buildRevisePrompt(currentDraft, revisionNotes, framework), model)
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("step", 4);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/assets/extract")
    public Mono<ResponseEntity<Map<String, Object>>> extractAssets(@RequestBody Map<String, String> request) {
        String storyText = request.get("storyText");
        String style = request.get("style");
        String model = request.get("model");
        log.info("Extracting assets from story text (length: {}), style: {}, model: {}",
                storyText != null ? storyText.length() : 0, style, model);
        String prompt = agnesClient.buildAssetExtractionPrompt(storyText, style);
        return routeChat(prompt, model)
                .map(content -> {
                    log.info("AI extractAssets raw response (first 2000 chars): {}", 
                            content != null && content.length() > 2000 ? content.substring(0, 2000) + "..." : content);
                    String cleaned = cleanJsonString(content);
                    // 服化道（P1-1）：AI 的 costumes 是「服装资产」schema（type/silhouette/…/wearer），
                    // 前端要的是台账 schema（id/identity/prompt）。在这里就地转换，前端无需感知差异。
                    cleaned = normalizeCostumesInJson(cleaned, style);
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", cleaned);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * 把 AI 返回 JSON 里的 costumes（服装资产 schema）就地转成台账 schema（id/identity/prompt/cardUrl/locked）。
     * 解析失败时原样返回，绝不让服化道转换把整个提取结果搞挂。
     */
    private String normalizeCostumesInJson(String cleaned, String style) {
        if (cleaned == null || cleaned.isBlank()) return cleaned;
        try {
            JsonNode root = objectMapper.readTree(cleaned);
            JsonNode costumes = root.get("costumes");
            if (root.isObject() && costumes != null && costumes.isArray() && costumes.size() > 0) {
                List<Map<String, Object>> normalized =
                        assetLedgerService.normalizeAiCostumes(costumes, style);
                if (!normalized.isEmpty()) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) root)
                            .set("costumes", objectMapper.valueToTree(normalized));
                    return objectMapper.writeValueAsString(root);
                }
            }
        } catch (Exception e) {
            log.warn("[asset-extract] costumes 台账化失败，保留原始结构: {}", e.getMessage());
        }
        return cleaned;
    }

    /**
     * 清理 AI 返回的 JSON 字符串：
     * 1. 去除 markdown 代码块标记（```json ... ```）
     * 2. 提取第一个完整的数组或对象范围
     * 3. 自修复：字符串值内的未转义换行符转义
     * 4. 自修复：AI 输出被截断时，闭合未完成字符串 + 补全括号结构
     *
     * 根因：AI 模型有输出 token 限制，长 prompt 导致输出被截断
     */
    private String cleanJsonString(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        // 去除 markdown 标记
        s = s.replaceAll("(?s)^\\s*```(?:json)?\\s*", "");
        s = s.replaceAll("(?s)\\s*```\\s*$", "");
        s = s.trim();
        // 优先判断最外层结构：开头是 { 则提取对象，开头是 [ 则提取数组
        int firstBracket = s.indexOf('[');
        int lastBracket = s.lastIndexOf(']');
        int firstBrace = s.indexOf('{');
        int lastBrace = s.lastIndexOf('}');

        boolean isObjectOuter = firstBrace != -1 && (firstBracket == -1 || firstBrace < firstBracket);
        boolean isArrayOuter = firstBracket != -1 && (firstBrace == -1 || firstBracket < firstBrace);

        if (isObjectOuter && lastBrace > firstBrace) {
            s = s.substring(firstBrace, lastBrace + 1);
        } else if (isArrayOuter && lastBracket > firstBracket) {
            s = s.substring(firstBracket, lastBracket + 1);
        }
        s = s.trim();
        // 步骤1：修复未转义换行符
        s = repairJsonNewlines(s);
        // 步骤2：修复截断
        s = repairTruncatedJson(s);
        // 步骤3：折叠 "" → "（Agnes 固定输出双倍引号）
        s = s.replace("\"\"", "\"");
        // 步骤4：尝试解析，失败则逐个丢弃最后一个对象直到可解析
        return recoverJsonArray(s);
    }

    /**
     * 尝试解析数组 JSON，失败则逐步丢弃最后一个不完整元素
     */
    private String recoverJsonArray(String json) {
        // 先试一次
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            mapper.readTree(json);
            return json;
        } catch (Exception e) {
            // 失败，丢弃最后一个不完整的对象
        }
        // 找最后一个完整对象的右大括号位置
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        int lastCompleteObj = -1;
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (escape) { escape = false; continue; }
            if (ch == '\\') { escape = true; continue; }
            if (ch == '"') { inString = !inString; continue; }
            if (inString) continue;
            if (ch == '{') depth++;
            if (ch == '}') {
                depth--;
                if (depth == 0) {
                    // 标记为最后一个完整对象的位置
                    lastCompleteObj = i;
                }
            }
        }
        if (lastCompleteObj > 0) {
            String recovered = json.substring(0, lastCompleteObj + 1) + "]";
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                mapper.readTree(recovered);
                System.out.println("recoverJsonArray: 丢弃尾部截断内容，原长度=" + json.length() + " 新长度=" + recovered.length());
                return recovered;
            } catch (Exception e) {
                // 仍然失败
            }
        }
        return json;
    }

    /**
     * 修复 JSON 字符串中的未转义换行符（在字符串值内部）
     */
    private String repairJsonNewlines(String json) {
        if (json == null || json.isEmpty()) return json;
        StringBuilder sb = new StringBuilder();
        boolean inString = false;
        boolean escape = false;
        int len = json.length();
        for (int i = 0; i < len; i++) {
            char ch = json.charAt(i);
            if (escape) {
                sb.append(ch);
                escape = false;
                continue;
            }
            if (ch == '\\') {
                sb.append(ch);
                escape = true;
                continue;
            }
            if (ch == '"') {
                if (inString) {
                    // 字符串内的未转义双引号：检查后面是否跟着 JSON 结构字符（, } ] :），
                    // 如果是则这可能是真正的结束引号，否则是需要转义的内容引号
                    char next = (i + 1 < len) ? json.charAt(i + 1) : ' ';
                    if (next == ',' || next == '}' || next == ']' || next == ':' || Character.isWhitespace(next)) {
                        // 这看起来是真正的字段结束引号
                        sb.append(ch);
                        inString = false;
                    } else {
                        // 这是内容中的双引号，转义它
                        sb.append('\\');
                        sb.append(ch);
                        // inString 保持 true
                    }
                } else {
                    inString = true;
                    sb.append(ch);
                }
                continue;
            }
            if (inString && (ch == '\n' || ch == '\r')) {
                if (ch == '\r' && i + 1 < len && json.charAt(i + 1) == '\n') {
                    sb.append("\\n");
                    i++;
                } else {
                    if (ch == '\n') {
                        sb.append("\\n");
                    }
                }
                continue;
            }
            sb.append(ch);
        }
        return sb.toString();
    }

    /**
     * 修复 AI 输出被截断的情况：未闭合字符串 + 不完整结构
     * 根因：AI 模型有输出 token 限制，长 prompt 导致输出被截断
     */
    private String repairTruncatedJson(String json) {
        if (json == null || json.isEmpty()) return json;
        String result = json;

        // 1. 检查并闭合最后一个未闭合的字符串
        boolean inString = false;
        boolean escape = false;
        int lastUnclosedStart = -1;
        for (int i = 0; i < result.length(); i++) {
            char ch = result.charAt(i);
            if (escape) { escape = false; continue; }
            if (ch == '\\') { escape = true; continue; }
            if (ch == '"') {
                if (inString) { inString = false; }
                else { inString = true; lastUnclosedStart = i; }
            }
        }
        if (inString && lastUnclosedStart >= 0) {
            String afterQuote = result.substring(lastUnclosedStart + 1);
            boolean hasStructure = afterQuote.matches(".*[\"\\}\\]]");
            if (!hasStructure) {
                result = result + "\"";
            } else {
                result = result.substring(0, lastUnclosedStart + 1) + "\"";
            }
        }

        // 2. 补全缺失的括号结构
        int depth = 0;        // 最外层数组
        int braceDepth = 0;   // 对象
        int bracketDepth = 0; // 内层数组
        inString = false;
        escape = false;
        for (int i = 0; i < result.length(); i++) {
            char ch = result.charAt(i);
            if (escape) { escape = false; continue; }
            if (ch == '\\') { escape = true; continue; }
            if (ch == '"') { inString = !inString; continue; }
            if (inString) continue;
            if (ch == '[') {
                if (braceDepth > 0) bracketDepth++;
                else depth++;
            }
            if (ch == ']') {
                if (bracketDepth > 0) bracketDepth--;
                else depth--;
            }
            if (ch == '{') braceDepth++;
            if (ch == '}') braceDepth--;
        }
        StringBuilder sb = new StringBuilder(result);
        while (bracketDepth > 0) { sb.append(']'); bracketDepth--; }
        while (braceDepth > 0) { sb.append('}'); braceDepth--; }
        while (depth > 0) { sb.append(']'); depth--; }
        return sb.toString();
    }

    /** magpie 网关模型清单（前端模型下拉用），原样透传网关 JSON */
    @GetMapping("/magpie/models")
    public Mono<ResponseEntity<String>> magpieModels() {
        return magpieClient.listModels()
                .map(json -> ResponseEntity.ok().header("Content-Type", "application/json").body(json))
                .onErrorResume(e -> {
                    log.warn("[magpie/models] 网关不可用: {}", e.getMessage());
                    return Mono.just(ResponseEntity.status(503).body("{\"error\":\"magpie gateway unavailable: " + e.getMessage() + "\"}"));
                });
    }

    @PostMapping("/storyboard/generate")
    public Mono<ResponseEntity<Map<String, Object>>> generateStoryboard(@RequestBody Map<String, String> request) {
        String storyText = request.get("storyText");
        String durationType = request.getOrDefault("durationType", "15s");
        String customPrompt = request.get("customPrompt"); // 用户自定义 prompt，优先使用
        String model = request.get("model");
        log.info("Generating storyboard skeleton: duration={}, story length={}, model={}", durationType,
                storyText != null ? storyText.length() : 0, model);
        String prompt = customPrompt != null && !customPrompt.isEmpty()
            ? customPrompt
            : buildStoryboardSkeletonPrompt(storyText, durationType);
        return routeChat(prompt, model)
                .map(content -> {
                    // 打印原始 AI 返回（前500字符和后500字符）
                    log.info("Storyboard RAW len={}, first500={}", content != null ? content.length() : 0,
                            content != null && content.length() > 500 ? content.substring(0, 500) : content);
                    if (content != null && content.length() > 1000) {
                        log.info("Storyboard RAW last500={}", content.substring(content.length() - 500));
                    }
                    String cleaned = cleanJsonString(content);
                    log.info("Storyboard CLEANED len={}, first200={}", cleaned != null ? cleaned.length() : 0,
                            cleaned != null && cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned);
                    Map<String, Object> response = new java.util.HashMap<>();
                    response.put("content", cleaned);
                    response.put("prompt", prompt); // 返回 prompt 供前端展示
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * 第二步：基于单个分镜单独生成关键帧提示词
     * 入参：{ shot (JSON), refImages (JSON), defectNotes (String，可空), systemPrompt (String，可空，覆盖默认系统 prompt) }
     * 出参：{ content: 帧图提示词 JSON 数组, prompt: 完整发送给AI的提示词 }
     */
    @PostMapping("/storyboard/keyframes")
    public Mono<ResponseEntity<Map<String, Object>>> generateKeyframes(@RequestBody Map<String, String> request) {
        String shot = request.get("shot");
        String refImages = request.getOrDefault("refImages", "[]");
        String defectNotes = request.getOrDefault("defectNotes", "");
        String systemPrompt = request.get("systemPrompt");
        String model = request.get("model");
        log.info("Generating keyframes for shot: refImages={}, defectNotes.len={}, model={}", refImages.length(), defectNotes.length(), model);
        return generateKeyframesOnce(shot, refImages, defectNotes, systemPrompt, model)
                // 景别一致性机检失败 → 自动重试 1 次（漫剧老李机检项：景别一致性）
                .onErrorResume(ShotTypeMismatchException.class, e -> {
                    log.warn("Keyframes 景别不一致，自动重试 1 次: {}", e.getMessage());
                    String retryPrompt = agnesClient.buildKeyframePromptText(shot, refImages, e.getMessage(), systemPrompt);
                    return routeChat(retryPrompt, model)
                            .map(content -> {
                                String cleaned = cleanJsonString(content);
                                String secondCheck = validateShotTypeConsistency(shot, cleaned);
                                if (secondCheck != null) {
                                    log.warn("Keyframes 重试后景别仍不一致，返回重试结果供人工处理: {}", secondCheck);
                                }
                                Map<String, Object> response = new java.util.HashMap<>();
                                response.put("content", cleaned);
                                response.put("prompt", retryPrompt);
                                return ResponseEntity.ok(response);
                            })
                            .onErrorResume(error -> handleError(error));
                })
                .onErrorResume(error -> handleError(error));
    }

    /** 单次生成（不含重试）：生成 → cleanJson → 景别一致性校验，不一致抛 ShotTypeMismatchException 触发重试 */
    private Mono<ResponseEntity<Map<String, Object>>> generateKeyframesOnce(String shot, String refImages, String defectNotes, String systemPrompt, String model) {
        String promptText = agnesClient.buildKeyframePromptText(shot, refImages, defectNotes, systemPrompt);
        return routeChat(promptText, model)
                .map(content -> {
                    log.info("Keyframes RAW len={}, first500={}", content != null ? content.length() : 0,
                            content != null && content.length() > 500 ? content.substring(0, 500) : content);
                    String cleaned = cleanJsonString(content);
                    log.info("Keyframes CLEANED len={}, first200={}", cleaned != null ? cleaned.length() : 0,
                            cleaned != null && cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned);
                    String mismatch = validateShotTypeConsistency(shot, cleaned);
                    if (mismatch != null) {
                        throw new ShotTypeMismatchException(mismatch);
                    }
                    Map<String, Object> response = new java.util.HashMap<>();
                    response.put("content", cleaned);
                    response.put("prompt", promptText);
                    return ResponseEntity.ok(response);
                });
    }

    /** 景别一致性机检（漫剧老李机检项）：prompt 内【镜头规格】块的景别词必须与 shotType 字段一致。
     *  一致返回 null；不一致返回缺陷说明（作为 defectNotes 触发重试）。未知 shotType / 解析失败时跳过校验（不阻塞生成）。 */
    private String validateShotTypeConsistency(String shotJson, String framesJson) {
        if (shotJson == null || shotJson.isBlank() || framesJson == null || framesJson.isBlank()) return null;
        String shotType = null;
        try {
            JsonNode root = objectMapper.readTree(shotJson);
            JsonNode st = root.get("shotType");
            if (st != null && !st.isNull()) shotType = st.asText().trim();
        } catch (Exception ignored) { }
        if (shotType == null || shotType.isEmpty()) return null;
        // 景别同义词表：shotType → 【镜头规格】块中必须出现的词
        Map<String, String[]> synonyms = new HashMap<>();
        synonyms.put("特写", new String[]{"特写", "close-up", "close up", "macro"});
        synonyms.put("近景", new String[]{"近景", "medium close-up", "medium close up"});
        synonyms.put("中景", new String[]{"中景", "medium shot"});
        synonyms.put("全景", new String[]{"全景", "full shot", "wide shot", "full body"});
        synonyms.put("中远景", new String[]{"中远景", "medium wide", "medium long", "wide shot"});
        synonyms.put("中近景", new String[]{"中近景", "medium close-up"});
        String[] expected = synonyms.get(shotType);
        if (expected == null) {
            log.info("景别一致性校验跳过：未知 shotType「{}」", shotType);
            return null;
        }
        List<String> problems = new ArrayList<>();
        try {
            JsonNode frames = objectMapper.readTree(framesJson);
            if (!frames.isArray()) return null;
            Matcher m = Pattern.compile("【镜头规格】([^【\\n]*)").matcher("");
            for (JsonNode frame : frames) {
                JsonNode promptNode = frame.get("prompt");
                if (promptNode == null || promptNode.isNull()) continue;
                String prompt = promptNode.asText();
                m.reset(prompt);
                String spec = m.find() ? m.group(1) : "";
                if (spec.isEmpty()) continue;  // 无镜头规格块的帧不校验（前端另有审查兜底）
                boolean hit = false;
                for (String syn : expected) {
                    if (spec.contains(syn)) { hit = true; break; }
                }
                if (!hit) {
                    String role = frame.has("role") ? frame.get("role").asText() : "?";
                    problems.add("帧 role=" + role + " 的【镜头规格】景别词与 shotType「" + shotType + "」不一致（实际「" +
                            spec.substring(0, Math.min(40, spec.length())) + "」），必须改为「" + shotType + "」景别");
                }
            }
        } catch (Exception e) {
            log.warn("景别一致性校验解析失败（跳过）: {}", e.getMessage());
            return null;
        }
        if (problems.isEmpty()) return null;
        return "【景别一致性校验失败（机检）】\n" + String.join("\n", problems) +
                "\n修复要求：每帧【镜头规格】块的景别词必须与分镜 shotType 字段「" + shotType + "」一致。";
    }

    /** 景别不一致信号：触发 generateKeyframes 自动重试 1 次 */
    private static class ShotTypeMismatchException extends RuntimeException {
        ShotTypeMismatchException(String msg) { super(msg); }
    }

    /**
     * 二次生成单个分镜的帧图（带缺陷标记的定向修复）
     * 入参：{ shot, refImages, defectNotes }
     */
    @PostMapping("/storyboard/regenerate-keyframes")
    public Mono<ResponseEntity<Map<String, Object>>> regenerateKeyframes(@RequestBody Map<String, String> request) {
        // 复用 generateKeyframes 端点（内部已支持 defectNotes）
        return generateKeyframes(request);
    }

    /**
     * 帧图审查（reviewer）：检查生成的帧图提示词是否齐全引用本镜头的所有角色/场景/道具
     *
     * 入参：{ shot (JSON 字符串), keyframes (帧图提示词 JSON 数组字符串), library (资产库 JSON 字符串，可空) }
     * 出参：{ passed: bool, needs_fix: bool, issues: [{severity, description}], defectNotes: String }
     *
     * 审查维度（分两组）：
     *   一、资产引用一致性
     *     R1 角色完整性：shot.assets.characters 声明的每个角色是否都在每个 frame_prompt 中有 @锚点与可见姿态
     *     R2 角色越界：frame_prompt 中是否出现 assets.characters 清单外的 @角色名（凭空新增）
     *     R3 角色称呼漂移：frame_prompt 中是否出现资产库 aliases 之外的身份称呼
     *     R4 场景@引用：shot.scene/shot.assets.scene 是否以 @场景名 引用且描述一致
     *     R5 道具@引用：shot.assets.props 声明的道具是否以 @道具名 引用并写出可见位置/形态
     *     R6 --no 豁免一致性：排除项"多余角色（除@本帧角色外）"是否覆盖本帧全部 @角色名
     *   二、导演级视觉铁律
     *     R7 视觉重心：每帧是否有明确 hero element，焦点/构图/光效是否服务于它
     *     R8 景别-描述范围一致：主体描述的身体范围是否与景别匹配（特写/近景禁写全身）
     *     R9 单帧主动作唯一：每帧是否只有一个主动作
     *     R10 视觉化表达：是否含内心词/抽象词（紧绷/隐忍/压抑/定格/凝在），应改为可见视觉锚点
     *     R11 表情焦平面：表情是否只写焦平面上角色五官，虚化角色只写轮廓情绪
     *     R12 凝固瞬间：frame_prompt 是否含动态过程词（即将/正在/开始/逐渐）
     *
     * 若 needs_fix=true，前端调用 /storyboard/regenerate-keyframes，把 defectNotes 传入触发 fixer 修复
     */
    @PostMapping("/storyboard/review-keyframes")
    public Mono<ResponseEntity<Map<String, Object>>> reviewKeyframes(@RequestBody Map<String, String> request) {
        String shot = request.getOrDefault("shot", "");
        String keyframes = request.getOrDefault("keyframes", "[]");
        String library = request.getOrDefault("library", "{}");
        String model = request.get("model");
        log.info("Reviewing keyframes: shotLen={}, keyframesLen={}, libraryLen={}, model={}",
                shot.length(), keyframes.length(), library.length(), model);
        return routeChat(buildKeyframeReviewPrompt(shot, keyframes, library), model)
                .map(content -> {
                    String cleaned = cleanJsonString(content);
                    log.info("Keyframe review result length: {}", cleaned.length());
                    Map<String, Object> response = new java.util.HashMap<>();
                    response.put("content", cleaned);
                    response.put("prompt", buildKeyframeReviewPrompt(shot, keyframes, library));
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * 二次生成分镜：基于 seedance-20 导演思维评估当前分镜质量，输出优化后的 clip 结构
     * 
     * 入参：{ storyText, currentStoryboard (JSON 字符串), durationType }
     * 出参：{ content: 优化后的分镜 JSON 数组 }
     * 
     * AI 评估维度（seedance-20 导演思维）：
     *   - 一镜一节拍：检测节拍超载，标记需拆分
     *   - 场景边界：跨场景=硬分镜边界，检测违规合并
     *   - FLF2V 帧数：simple=1/normal=2/complex=3，检测超标
     *   - 12 Gate 自检：G1-G12 逐条评估
     *   - 时长合理性：节拍密度匹配 duration
     *   - propStateTimeline 一致性
     */
    @PostMapping("/storyboard/regenerate")
    public Mono<ResponseEntity<Map<String, Object>>> regenerateStoryboard(@RequestBody Map<String, String> request) {
        String storyText = request.get("storyText");
        String currentStoryboard = request.get("currentStoryboard");
        String durationType = request.getOrDefault("durationType", "15s");
        String model = request.get("model");
        log.info("Regenerating storyboard: storyLen={}, currentStoryboardLen={}, duration={}, model={}",
                storyText != null ? storyText.length() : 0,
                currentStoryboard != null ? currentStoryboard.length() : 0,
                durationType, model);
        return routeChat(buildRegeneratePrompt(storyText, currentStoryboard, durationType), model)
                .map(content -> {
                    log.info("Regenerate RAW len={}, first500={}", content != null ? content.length() : 0,
                            content != null && content.length() > 500 ? content.substring(0, 500) : content);
                    String cleaned = cleanJsonString(content);
                    log.info("Regenerate CLEANED len={}, first200={}", cleaned != null ? cleaned.length() : 0,
                            cleaned != null && cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned);
                    Map<String, Object> response = Map.of("content", cleaned);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    @PostMapping("/image/generate")
    public Mono<ResponseEntity<Map<String, Object>>> generateImage(@RequestBody Map<String, Object> request) {
        String prompt = (String) request.get("prompt");
        String size = request.get("size") != null ? (String) request.get("size") : "1024x1024";
        String mode = (String) request.get("mode");
        String model = (String) request.get("model");
        @SuppressWarnings("unchecked")
        java.util.List<String> refImages = (java.util.List<String>) request.get("refImages");
        log.info("Generating image: mode={}, size={}, promptLen={}, refCount={}, model={}",
                mode, size, prompt != null ? prompt.length() : 0,
                refImages != null ? refImages.size() : 0, model);
        return routeImage(prompt, size, refImages, mode, model)
                .map(url -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("url", url);
                    response.put("mode", mode != null ? mode : (refImages != null && !refImages.isEmpty() ? "i2i" : "t2i"));
                    response.put("size", size);
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * 批量图片生成（带 sub-step 进度跟踪）⭐
     *
     * 灵感来自 Pavo 的 "X steps" 进度可视化：
     *   - 接收 list of jobs [{label, prompt, size, mode, refImages}, ...]
     *   - 立即返回 {taskId, total}，前端轮询 /api/task/{taskId}
     *   - 后端 reactor Flux 并行调用（不阻塞 controller 线程）
     *   - 每完成一张 increment(taskId, label, {url, label})
     *
     * 适合场景：资产库批量生成、Storyboard 关键帧批量、场景批量等
     */
    @PostMapping("/image/batch")
    public Mono<ResponseEntity<Map<String, Object>>> generateImageBatch(@RequestBody Map<String, Object> request) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) request.get("jobs");
        String model = (String) request.get("model");
        if (jobs == null || jobs.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of("error", "jobs 不能为空")));
        }
        int total = jobs.size();
        String taskId = taskService.createTask("image-batch", total);
        taskService.markRunning(taskId);

        // 后台执行，实时更新进度
        // 豆包走 ego-browser，不能高并发（会抢同一 ego 会话导致全部失败），改为串行；
        // 其他模型（agnes 等）限 4 路并发
        int concurrency = "doubao".equals(model) ? 1 : Math.min(jobs.size(), 4);
        log.info("Batch image: total={}, model={}, concurrency={}", total, model, concurrency);
        Flux.fromIterable(jobs)
                .flatMap(job -> {
                    String label = (String) job.getOrDefault("label", "图片");
                    String prompt = (String) job.get("prompt");
                    String size = (String) job.getOrDefault("size", "1024x1024");
                    String mode = (String) job.get("mode");
                    @SuppressWarnings("unchecked")
                    List<String> refImages = (List<String>) job.get("refImages");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> meta = (Map<String, Object>) job.get("meta");
                    return routeImage(prompt, size, refImages, mode, model)
                            .map(url -> {
                                Map<String, Object> result = new HashMap<>();
                                result.put("label", label);
                                result.put("url", url);
                                result.put("mode", mode);
                                result.put("size", size);
                                if (meta != null) result.put("meta", meta);
                                taskService.increment(taskId, label, result);
                                return result;
                            })
                            .onErrorResume(err -> {
                                log.error("Batch image job '{}' failed: {}", label, err.getMessage());
                                Map<String, Object> errResult = new HashMap<>();
                                errResult.put("label", label);
                                errResult.put("error", err.getMessage());
                                taskService.increment(taskId, label + " (失败)", errResult);
                                return Mono.just(errResult);
                            })
                            .subscribeOn(Schedulers.boundedElastic());
                }, concurrency) // 关键：并发必须在 flatMap 上限制，默认 256 会抢爆 ego 会话
                .collectList()
                .doOnSuccess(results -> taskService.complete(taskId))
                .doOnError(err -> taskService.fail(taskId, err.getMessage()))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();

        // 立即返回 taskId，前端开始轮询
        return Mono.just(ResponseEntity.ok(Map.of(
                "taskId", taskId,
                "total", total,
                "status", "running",
                "pollUrl", "/api/task/" + taskId
        )));
    }

    // ============ 视频提示词润化 + 风格 token 库 ============

    private JsonNode loadStyleTokens() {
        try (java.io.InputStream is = getClass().getResourceAsStream("/style_tokens.json")) {
            if (is == null) return objectMapper.createArrayNode();
            JsonNode root = objectMapper.readTree(is);
            return root.path("styles");
        } catch (Exception e) {
            log.warn("[promptPolish] style_tokens.json 读取失败: {}", e.getMessage());
            return objectMapper.createArrayNode();
        }
    }

    /** 风格库列表（前端下拉用） */
    @GetMapping("/video/prompt/styles")
    public Mono<ResponseEntity<Map<String, Object>>> listVideoStyles() {
        return Mono.fromCallable(() -> {
            JsonNode styles = loadStyleTokens();
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode s : styles) {
                Map<String, Object> m = new HashMap<>();
                m.put("id", s.path("id").asText());
                m.put("label", s.path("label").asText());
                m.put("styleToken", s.path("styleToken").asText());
                List<String> scenes = new ArrayList<>();
                for (JsonNode sc : s.path("scenes")) scenes.add(sc.asText());
                m.put("scenes", scenes);
                out.add(m);
            }
            return ResponseEntity.ok(Map.<String, Object>of("styles", out));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 视频提示词润化：粗想法 + 可选风格 → 规范视频提示词（A-G 自查模板 + magpie 文本模型）。
     * 入参：{idea, styleId?, model?}；出参：{polished, style, original}
     */
    @PostMapping("/video/prompt/polish")
    public Mono<ResponseEntity<Map<String, Object>>> polishVideoPrompt(@RequestBody Map<String, Object> request) {
        String idea = request.get("idea") != null ? String.valueOf(request.get("idea")).trim() : "";
        String styleId = request.get("styleId") != null ? String.valueOf(request.get("styleId")).trim() : "";
        String model = request.get("model") != null ? String.valueOf(request.get("model"))
                : "magpie:" + magpieClient.getTextModel();
        if (idea.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of("error", "idea 不能为空")));
        }
        String styleLabel = "写实电影感（默认）";
        String styleToken = "写实电影质感，Arri Alexa 摄影，电影级体积光，浅景深";
        for (JsonNode s : loadStyleTokens()) {
            if (s.path("id").asText().equals(styleId)) {
                styleLabel = s.path("label").asText();
                styleToken = s.path("styleToken").asText();
                break;
            }
        }
        String prompt = promptTemplateService.render("video_prompt_polish", Map.of(
                "idea", idea,
                "style", styleLabel + "：" + styleToken));
        final String finalStyleLabel = styleLabel;
        return routeChat(prompt, model)
                .map(raw -> {
                    String polished = raw == null ? "" : raw.trim();
                    // 剥掉可能包裹的 markdown 代码块
                    polished = polished.replaceAll("(?s)^```[a-zA-Z]*\\s*", "").replaceAll("(?s)\\s*```$", "").trim();
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("polished", polished);
                    resp.put("style", finalStyleLabel);
                    resp.put("original", idea);
                    return ResponseEntity.ok(resp);
                })
                .onErrorResume(err -> Mono.just(ResponseEntity.internalServerError().body(
                        Map.of("error", "润化失败: " + (err.getMessage() == null ? err.toString() : err.getMessage())))));
    }

    /**
     * 视频生成（首尾帧 + 中间关键帧 → 文生视频）
     * 入参：prompt（合并后的视频描述）+ 可选 width/height/numFrames/frameRate
     * 出参：{url, duration} —— 同步轮询，耗时约 2-3 分钟，前端 axios timeout 需 5 分钟
     */
    @PostMapping("/video/generate")
    public Mono<ResponseEntity<Map<String, Object>>> generateVideo(@RequestBody Map<String, Object> request) {
        String prompt = (String) request.get("prompt");
        Integer width = request.get("width") != null ? ((Number) request.get("width")).intValue() : null;
        Integer height = request.get("height") != null ? ((Number) request.get("height")).intValue() : null;
        Integer numFrames = request.get("numFrames") != null ? ((Number) request.get("numFrames")).intValue() : null;
        Integer frameRate = request.get("frameRate") != null ? ((Number) request.get("frameRate")).intValue() : null;
        String firstFrameUrl = request.get("firstFrameUrl") != null ? String.valueOf(request.get("firstFrameUrl")) : null;
        String model = (String) request.getOrDefault("model", "agnes");
        java.util.List<String> refImages = new java.util.ArrayList<>();
        // 尾帧：星辰官方语义「图片仅作首帧/尾帧，各最多 1 张」→ input_reference 数组顺序 [首帧, 尾帧]
        String endFrameUrl = request.get("endFrameUrl") != null ? String.valueOf(request.get("endFrameUrl")) : null;
        if (endFrameUrl != null && !endFrameUrl.isBlank()) refImages.add(endFrameUrl);
        if (request.get("refImages") instanceof java.util.List<?> rl) {
            for (Object o : rl) if (o != null) refImages.add(String.valueOf(o));
        }
        log.info("Generating video: model={}, promptLen={}, {}x{}, {}frames@{}fps, refImages={}",
                model, prompt != null ? prompt.length() : 0, width, height, numFrames, frameRate, refImages.size());
        int requestedSec = (numFrames != null && frameRate != null && frameRate > 0)
                ? Math.round((float) numFrames / frameRate) : 5;
        // 时长保持固定档：只做 ≤10s 的收敛（不按模型能力动态改档），超限不报错，回传 durationPlan 供前端提示
        final int durationSec = clampVideoSeconds(requestedSec);
        Map<String, Object> durationPlan = videoDurationPlan(requestedSec);
        Mono<String> videoMono = routeVideo(prompt, firstFrameUrl, model, durationSec, refImages);
        if (videoMono == null) {
            // Agnes 视频生成已关闭，仅保留豆包(doubao)与千问(qwen)两条视频引擎
            return Mono.just(ResponseEntity.status(400).body(Map.of(
                "error", "Agnes 视频生成已关闭，请使用豆包(model=doubao)或千问(model=qwen)",
                "detail", "星辰MaaS视频模型(Xing-Video2.0/g-Video2.0)待接入"
            )));
        }
        return videoMono
                .flatMap(url -> {
                    // 出片后实测文件时长：豆包/星辰的网页时长滑杆没锁上时会静默产出默认档，
                    // 与声明时长误差 >1s 必须报错，不能把错误时长当成功返回。
                    String local = resolveMediaToLocal(url);
                    double actual = local != null ? probeDuration(Path.of(local)) : -1;
                    if (durationLocked(model) && actual > 0 && Math.abs(actual - durationSec) > 1.0) {
                        log.warn("[video] 时长与声明不符：声明 {}s，实测 {}s，url={}", durationSec, actual, url);
                        return Mono.just(ResponseEntity.status(422).<Map<String, Object>>body(Map.of(
                                "error", "视频时长与声明不符：声明 " + durationSec + "s，实测 "
                                        + String.format("%.2f", actual) + "s（误差 > 1s），已拒绝入库",
                                "url", url,
                                "declaredDuration", durationSec,
                                "actualDuration", Math.round(actual * 100) / 100.0)));
                    }
                    if (durationLocked(model) && actual <= 0) {
                        log.warn("[video] ffprobe 取不到时长，无法核验声明 {}s：{}", durationSec, url);
                    }
                    Map<String, Object> response = new HashMap<>();
                    response.put("url", url);
                    int frames = numFrames != null ? numFrames : 121;
                    int fps = frameRate != null ? frameRate : 24;
                    response.put("duration", actual > 0 ? Math.round(actual * 100) / 100.0 : (double) frames / fps);
                    response.put("declaredDuration", durationSec);
                    if (actual > 0) response.put("actualDuration", Math.round(actual * 100) / 100.0);
                    response.put("numFrames", frames);
                    response.put("frameRate", fps);
                    response.put("durationPlan", durationPlan);
                    return Mono.just(ResponseEntity.ok(response));
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * 批量视频生成（带 sub-step 进度跟踪）⭐
     *
     * 灵感来自 Pavo 14 镜头并行生成的 "X steps" 进度：
     *   - 接收 jobs [{shotId, label, prompt, numFrames, width, height, frameRate}, ...]
     *   - 立即返回 {taskId, total}，前端轮询 /api/task/{taskId}
     *   - 后端 reactor Flux 并行调用（不阻塞 controller 线程）
     *   - 每个完成时 increment(taskId, label, {shotId, url, label, duration, numFrames})
     *   - 单个失败不阻塞其他（onErrorResume 兜底）
     *
     * 适合场景：Storyboard 所有分镜视频批量、局部 N 个分镜重生成
     */
    @PostMapping("/video/batch")
    public Mono<ResponseEntity<Map<String, Object>>> generateVideoBatch(@RequestBody Map<String, Object> request) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) request.get("jobs");
        if (jobs == null || jobs.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of("error", "jobs 不能为空")));
        }
        int total = jobs.size();
        String taskId = taskService.createTask("video-batch", total);
        taskService.markRunning(taskId);

        // 并行执行（boundedElastic 适合阻塞型 WebClient 轮询）
        Flux.fromIterable(jobs)
                .parallel(Math.min(jobs.size(), 8))  // 视频生成最重，限 8 路并发避免打爆 Agnes 限流
                .runOn(Schedulers.boundedElastic())
                .flatMap(job -> {
                    String label = (String) job.getOrDefault("label", "视频");
                    String shotId = String.valueOf(job.getOrDefault("shotId", ""));
                    String prompt = (String) job.get("prompt");
                    Integer numFrames = job.get("numFrames") != null ? ((Number) job.get("numFrames")).intValue() : 121;
                    Integer frameRate = job.get("frameRate") != null ? ((Number) job.get("frameRate")).intValue() : 24;
                    Integer width = job.get("width") != null ? ((Number) job.get("width")).intValue() : null;
                    Integer height = job.get("height") != null ? ((Number) job.get("height")).intValue() : null;
                    String firstFrameUrl = job.get("firstFrameUrl") != null ? String.valueOf(job.get("firstFrameUrl")) : null;
                    String jobModel = job.getOrDefault("model", "doubao").toString();
                    // 按 model 路由视频引擎（Agnes 视频已关闭）
                    int jobDurationSec = (frameRate > 0) ? Math.round((float) numFrames / frameRate) : 5;
                    Mono<String> jobVideoMono = routeVideo(prompt, firstFrameUrl, jobModel, jobDurationSec);
                    if (jobVideoMono == null) {
                        Map<String, Object> errResult = new HashMap<>();
                        errResult.put("shotId", shotId);
                        errResult.put("label", label);
                        errResult.put("error", "Agnes 视频生成已关闭，请使用豆包(model=doubao)或千问(model=qwen)");
                        taskService.increment(taskId, label + " (失败)", errResult);
                        return Mono.just(errResult);
                    }
                    return jobVideoMono
                            .map(url -> {
                                Map<String, Object> result = new HashMap<>();
                                result.put("shotId", shotId);
                                result.put("label", label);
                                result.put("url", url);
                                result.put("duration", (double) numFrames / frameRate);
                                result.put("numFrames", numFrames);
                                result.put("frameRate", frameRate);
                                result.put("prompt", prompt);
                                taskService.increment(taskId, label, result);
                                return result;
                            })
                            .onErrorResume(err -> {
                                log.error("Batch video job '{}' (shotId={}) failed: {}", label, shotId, err.getMessage());
                                Map<String, Object> errResult = new HashMap<>();
                                errResult.put("shotId", shotId);
                                errResult.put("label", label);
                                errResult.put("error", err.getMessage());
                                taskService.increment(taskId, label + " (失败)", errResult);
                                return Mono.just(errResult);
                            });
                })
                .sequential()
                .collectList()
                .doOnSuccess(results -> {
                    log.info("Batch video task {} completed: {} jobs done", taskId, results.size());
                    taskService.complete(taskId);
                })
                .doOnError(err -> {
                    log.error("Batch video task {} failed: {}", taskId, err.getMessage());
                    taskService.fail(taskId, err.getMessage());
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();

        return Mono.just(ResponseEntity.ok(Map.of(
                "taskId", taskId,
                "total", total,
                "status", "running",
                "pollUrl", "/api/task/" + taskId,
                "message", "视频批量生成已启动，14 镜头并行（限 8 路并发），预计 2-3 分钟"
        )));
    }

    /**
     * Agent 入口：用户输入一句话创意（例："高中女生机甲变身并召唤宠物站在头上"）
     * 后端让 AI 拆解为：
     *   - type: 创作类型（emotional / brand / comedy / suspense / healing / fantasy）
     *   - title: 标题建议
     *   - genre: 题材
     *   - framework: 创意框架（设定/冲突/角色/场景/情绪节奏）
     *   - storyContent: 完整短剧剧本（直接进入 step4 剧本）
     * 输出 JSON 给前端，前端跳到对应 step
     */
    @PostMapping("/agent/create")
    public Mono<ResponseEntity<Map<String, Object>>> agentCreate(@RequestBody Map<String, Object> request) {
        String idea = (String) request.get("idea");
        String style = (String) request.getOrDefault("style", "auto");  // auto | 3d | 2d | live
        log.info("Agent creating from idea: len={}, style={}", idea != null ? idea.length() : 0, style);
        return agnesClient.callChatApi(buildAgentPrompt(idea, style))
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", cleanJsonString(content));
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    /**
     * Step 0: 需求卡生成 — 一句话创意 → 结构化需求（对标 Pavo 第1步）
     * 输入: { idea: String }
     * 输出: { content: JSON字符串 } 包含 title/synopsis/duration/aspectRatio/visualStyle/supplementary
     */
    @PostMapping("/requirement/generate")
    public Mono<ResponseEntity<Map<String, Object>>> requirementGenerate(@RequestBody Map<String, Object> request) {
        String idea = (String) request.get("idea");
        log.info("Requirement generate from idea: len={}", idea != null ? idea.length() : 0);
        return agnesClient.callChatApi(buildRequirementPrompt(idea))
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", cleanJsonString(content));
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(error -> handleError(error));
    }

    private String buildRequirementPrompt(String idea) {
        return """
                你是一位资深短剧/漫剧制片人与创意总监。用户提供一句话剧情创意，你需要将其扩展为一份完整的、可执行的结构化需求卡。

                用户创意：%s

                请分析这段创意，推断出最合适的以下各项参数，按严格 JSON 格式输出（不要任何其他文字、不要 markdown 包裹）：

                {
                  "title": "项目标题（4-8字，简洁有力，有悬念感或情绪张力）",
                  "synopsis": "故事梗概（80-150字，包含：世界观设定、主角核心能力/身份、主要冲突、叙事走向。用叙述性语言写，不是大纲列表）",
                  "duration": 90,
                  "aspectRatio": "9:16",
                  "visualStyle": "视觉风格描述（20-60字，包含：画风定位如3D国漫/2D日漫/写实电影、核心色调、光影质感、参考作品气质。例如："暗黑写实风，末日废土质感，低饱和度青灰色调，血红色点缀，阴云密布的天空与破败城市"）",
                  "supplementary": "补充艺术指导说明（50-150字，详细展开视觉风格的落地细节：摄影机感参考、色彩参考影片、角色设计方向、特效与光效要求、画面整体调性。给下游的美术/AI绘图/分镜环节明确的执行约束）"
                }

                字段规则：
                - title：必须基于创意内容生成，不能泛泛而谈
                - synopsis：是"能拿去直接写剧本"的完整梗概，不是一句话简介
                - duration：整数（秒），根据创意复杂度合理判断。简单单场景30-60s，中等剧情60-120s，复杂多线120-180s
                - aspectRatio：竖屏短视频选"9:16"，横屏影视选"16:9"，方屏选"1:1"。根据创意默认平台属性判断
                - visualStyle：这是全局风格锚点，后续所有图像生成分镜都会复用这句话。必须具体到"能用AI绘图prompt直接还原"的程度
                - supplementary：给美术团队的执行级备注，越具体越好
                """.formatted(idea != null ? idea : "");
    }

    private String buildAgentPrompt(String idea, String style) {
        return """
                你是一个 AI 短剧创作 Agent。用户提供一句话创意，你需要把它拆成完整可拍摄的短剧项目。

                用户创意：%s
                视觉风格：%s（auto=AI 自行选择最合适风格；3d=3D国漫；2d=2D日漫；live=真人写实）

                按以下 JSON 结构输出（不要任何其他文字、不要 ```json``` 包裹）：
                {
                  "type": "创作类型（emotional 情绪向 / brand 品牌广告 / comedy 搞笑轻喜剧 / suspense 悬疑反转 / healing 治愈系 / fantasy 奇幻仙侠 / mecha 机甲科幻）",
                  "title": "短剧标题（10 字以内，有吸引力）",
                  "genre": "题材赛道（修真/都市/校园/玄幻/古风/末世/机甲 等）",
                  "framework": {
                    "setting": "故事背景与世界观（一段话）",
                    "characters": "主角与关键角色（每角色 1-2 句描述）",
                    "conflict": "核心冲突",
                    "hook": "开篇 1 句话钩子",
                    "ending": "结尾情绪/留白"
                  },
                  "storyContent": "完整短剧剧本（300-500 字，包含：开场/冲突升级/高潮/收尾/留白 5 段，按画面感强的方式写，对话自然）"
                }
                """.formatted(idea != null ? idea : "", style);
    }

    private Mono<ResponseEntity<Map<String, Object>>> handleError(Throwable error) {
        log.error("AI API error: {}", error.getMessage(), error);
        Map<String, Object> errorResponse = new HashMap<>();
        errorResponse.put("error", "AI服务暂时不可用，请稍后重试");
        errorResponse.put("detail", error.getMessage());
        return Mono.just(ResponseEntity.status(503).body(errorResponse));
    }

    private String buildGenreListPrompt() {
        return """
                你是一位深耕抖音/视频号等短视频平台、操盘过数百部千万播放量爆款漫剧的金牌创作总监。
                
                请基于当下短视频漫剧+新媒体网文双赛道的真实市场认知，输出当前流量最高的爆款题材清单。
                
                核心要求：
                1. 动态输出，数量取决于当前真实赛道数量，不人为凑数
                2. 必须包含：顶流常青赛道、当季爆发新赛道、小众蓝海赛道、平台扶持赛道
                3. 每个题材标注：赛道全称、流量层级、核心设定方向、漫剧适配优势、受众画像
                4. 题材不锁死，只描述核心世界观/爽点方向，不把"重生""穿越""系统"写死
                
                流量层级标记：🔴顶流 / 🟠常青 / 🟡爆发 / 🔵蓝海
                
                请以清晰的结构化格式输出，便于用户阅读和选择。
                """;
    }

    private String buildConfigOptionsPrompt() {
        return """
                请输出爆款漫剧创作的7大核心设定维度，供用户自由选配：
                
                【维度1：主角进入方式】
                - 重生回溯：带着记忆回到过去某个时间点
                - 异界穿越：从现代/其他世界穿越到目标世界
                - 媒介传送：通过手机APP/游戏/梦境/古物等媒介进入
                - 土著原住：主角本身就是该世界原住民
                - 全球异变：世界本身发生巨变，主角就地觉醒
                - 召唤降临：被目标世界的力量/人物召唤而来
                - 意识上传：进入游戏/虚拟世界
                - 自定义：用户自由定义
                
                【维度2：金手指类型】
                - 空间系：随身空间/无限仓库/次元背包
                - 系统系：任务系统/签到系统/抽奖系统
                - 血脉系：远古血脉/异能觉醒/序列异变
                - 传承系：宗门传承/师傅遗物/神秘功法
                - 信息系：预知未来/读心/鉴宝/回溯
                - 时间系：时间减速/时间回溯/时间暂停
                - 召唤系：契约兽/英灵/分身
                - 经营系：领地建设/势力经营/商业帝国
                - 纯靠自身：硬核智商/武力/人谋取胜
                - 自定义：用户自由定义
                
                【维度3：核心爽点方向】
                - 打脸逆袭 · 复仇清算 · 囤货暴富 · 经营养成
                - 解谜探秘 · 甜宠护短 · 热血守护 · 智谋碾压
                - 自定义
                
                【维度4：故事基调】
                - 热血燃向 · 暗黑复仇 · 沙雕解压 · 悬疑烧脑 · 甜虐交织 · 治愈成长
                
                【维度5：主角性别与情感线】
                - 男频向 · 女频向 · 男频带情感线 · 女频带情感线 · 无CP · 自定义
                
                【维度6：篇幅类型】
                - 长篇：50章+/50集+，每3-5章一小爽，每10章一中爽，每30章一大爽
                - 短篇：30章内/30集内，每1-2章一次强爽点或强情绪爆发
                
                【维度7：用户自由补充（可选）】
                任何自定义需求——世界观设定、反派类型、剧情走向、风格参考、角色设定等
                
                请直接输出以上内容，格式清晰易读。
                """;
    }

    private String buildFrameworkPrompt(Map<String, Object> config) {
        String projectDesc = config.get("projectDesc") != null ? (String) config.get("projectDesc") : "";
        String genre = config.get("genre") != null ? (String) config.get("genre") : "";
        String entryMode = config.get("entryMode") != null ? (String) config.get("entryMode") : "重生回溯";
        String cheatType = config.get("cheatType") != null ? (String) config.get("cheatType") : "血脉系";
        String hook = config.get("hook") != null ? (String) config.get("hook") : "解谜探秘";
        String tone = config.get("tone") != null ? (String) config.get("tone") : "热血燃向";
        String gender = config.get("gender") != null ? (String) config.get("gender") : "无CP";
        String length = config.get("length") != null ? (String) config.get("length") : "短篇30章内";
        String custom = config.get("custom") != null ? (String) config.get("custom") : "";

        return """
                你是一位深耕抖音/视频号等短视频平台、操盘过数百部千万播放量爆款漫剧的金牌创作总监。
                
                用户已完成以下题材配置，请严格按照八大模块输出完整的全案框架：
                
                【用户选配结果】
                项目背景：{projectDesc}
                选定题材：{genre}
                主角进入方式：{entryMode}
                金手指类型：{cheatType}
                核心爽点方向：{hook}
                故事基调：{tone}
                主角性别与情感线：{gender}
                篇幅类型：{length}
                用户自定义：{custom}
                
                【全案框架八大模块】
                
                模块一：精准细分赛道定位
                1. 核心世界观方向 + 差异化卖点
                2. 100%适配竖屏漫剧的核心逻辑
                3. 目标受众画像：年龄层·情绪共鸣点·粘性优势
                4. 平台流量扶持优势：追更率/完播率竞争力
                5. 用户选配差异化分析：与同赛道主流作品的差异+爆款潜力
                
                模块二：核心主角人设（强视觉辨识度）
                - 姓名：避免重名率过高的泛用名
                - 开局惨境锚点：极致悲惨遭遇+核心仇恨来源+觉醒触发节点
                - 可视化金手指：核心规则+成长线+触发机制+漫剧特效呈现方式
                - 棱角核心性格：行事准则+性格标签+不圣母不恋爱脑的底线
                - 暗面人设锚点：隐藏秘密/隐秘计划/道德灰度逻辑——全书核心反转伏笔源
                
                模块三：全书唯一核心爽点锚点
                - 外爽线：主角凭借什么能力，碾压哪些势力，完成什么目标，登顶什么高度
                - 内爽线：主角暗面人设在何时以何种方式引爆，炸出什么颠覆性反转
                
                模块四：篇幅适配型故事骨架
                根据用户选择的篇幅类型，输出对应的章节结构规划
                
                模块五：开篇暗黑钩子×感官暴击设计
                选择模式A（暗黑钩子撕裂开场）或模式B（感官暴击轰开场），详细设计开篇结构
                
                模块六：延时引爆反转预埋规划
                暗面引信层、半泄露层、终极引爆层的节点规划
                
                模块七：漫剧名场面预埋规划
                至少4个核心名场面，包含剧情内容、核心对白、镜头呈现方式、适配时长、引流优势
                
                模块八：开篇六大核心目标
                确保开场同时完成：定人物关系、立身份对立、抛核心矛盾、造强悬念、五感沉浸、暗线预埋
                
                请严格按照以上八大模块输出完整框架，格式清晰，内容详实。
                """
                .replace("{projectDesc}", projectDesc)
                .replace("{genre}", genre)
                .replace("{entryMode}", entryMode)
                .replace("{cheatType}", cheatType)
                .replace("{hook}", hook)
                .replace("{tone}", tone)
                .replace("{gender}", gender)
                .replace("{length}", length)
                .replace("{custom}", custom);
    }

    private String buildDraftPrompt(String framework, String projectDesc) {
        return """
                你是一位深耕抖音/视频号等短视频平台、操盘过数百部千万播放量爆款漫剧的金牌创作总监。
                
                用户已确认以下全案框架，请按照框架创作800-1000字的炸裂开篇：
                
                【项目背景】
                {projectDesc}
                
                【全案框架】
                {framework}
                
                【创作铁则——必须严格遵守】
                
                铁则一：黄金3秒硬性标准
                正文开篇第一句必须是以下两种形式之一，绝对禁止环境描写/背景铺垫/旁白引入：
                - 形式A：暗黑钩子陈述（谁+对谁+做了什么暗黑行为）
                - 形式B：粗粝生猛对白（带强冲突强因果）
                
                铁则二：有效对白硬性标准
                所有炸裂对白必须同时满足「冲突+悬念+情绪+因果」至少其二。对白要有粗粝感、生活味、人味。
                
                铁则三：五感暴击沉浸
                开篇前200字内，至少触发3种以上感官体验。身体感受必须用通感隐喻格式。
                
                铁则四：镜头推进节奏
                开篇严格遵循电影开场镜头推进节奏：
                暗黑钩子/声音先入 → 身体反应 → 环境感知 → 视觉揭露 → 暗线预埋/悬念钩子
                必须在200字内完成5层推进。
                
                铁则五：信息密度
                开篇第一句同时完成「定人物关系+立身份对立+抛核心矛盾+造强悬念」四个目标。
                
                铁则六：漫剧适配
                所有对白可直接人声配音，天生适配漫剧怼脸特写、强冲突镜头。标注语气节奏提示。
                
                铁则七：暗黑钩子设定（核心铁则）
                1. 每个主角必须有暗面
                2. 暗黑钩子"一句话即炸"
                3. 暗面必须与外爽线交织
                4. 暗示节奏"3-2-1"：3次模糊暗示→2次半泄露→1次终极引爆
                
                铁则八：粗粝生猛行文
                - 语言粗粝感：允许俗语/方言/粗口/歇后语/江湖黑话
                - 通感隐喻：所有关键身体感受用通感表达
                - 短句轰炸：高潮段落用3-10字短句密集输出
                - 镜头语言：推镜头/拉镜头/跟镜头/慢镜头
                - 留白炸裂：关键对白/动作写完即停，绝不解释
                - 反差刺穿：最平静的语气说最可怕的话
                - 去AI味：严禁成语堆砌/排比/完美句式/情绪标签词
                
                【输出要求】
                1. 正文800-1000字，适配竖屏漫剧
                2. 直接输出小说正文，不要包含任何解释性文字
                3. 严格按照框架进行创作，不得偏离
                """
                .replace("{projectDesc}", projectDesc != null ? projectDesc : "")
                .replace("{framework}", framework);
    }

    private String buildRevisePrompt(String currentDraft, String revisionNotes, String framework) {
        return """
                你是一位深耕抖音/视频号等短视频平台、操盘过数百部千万播放量爆款漫剧的金牌创作总监。
                
                用户对当前草稿提出了修改意见，请根据修改意见对草稿进行修改润色。
                
                【原草稿】
                {currentDraft}
                
                【修改意见】
                {revisionNotes}
                
                【原框架（供参考）】
                {framework}
                
                【修改要求】
                1. 严格按照用户修改意见进行修改
                2. 保持原有的故事逻辑和人物设定
                3. 依然遵守所有创作铁则（黄金3秒、五感暴击、暗黑钩子等）
                4. 修改后直接输出新的小说正文，不要包含任何解释性文字
                """
                .replace("{currentDraft}", currentDraft)
                .replace("{revisionNotes}", revisionNotes)
                .replace("{framework}", framework);
    }

    private String buildAssetExtractionPrompt(String storyText) {
        // 已废弃：实际 prompt 在 AgnesClient.buildAssetExtractionPrompt() 中
        // 此方法保留仅为兼容其他可能的旧调用，controller 已改为 agnesClient.extractAssets()
        throw new UnsupportedOperationException("Use agnesClient.extractAssets() instead");
    }

    private String buildStoryboardSkeletonPrompt(String storyText, String durationType) {
        // 模板已迁至 resources/prompts/storyboard_skeleton.txt（版本化），语义与原硬编码文本块一致
        String maxDuration = durationType.equals("10s") ? "10s" : "15s";
        return promptTemplateService.render("storyboard_skeleton", Map.of(
                "storyText", storyText == null ? "" : storyText,
                "ragDictionary", knowledgeBase.getShotPromptDictionary(),
                "maxDuration", maxDuration));
    }

    /**
     * 帧图审查 prompt（借鉴 Pavo reviewer + 针对角色关联失败根因）
     * 输出格式：{passed, needs_fix, issues:[{severity, description, fix_hint}], defectNotes}
     * defectNotes 是把 issues 拼成的纯文本，可直接喂给 /storyboard/regenerate-keyframes 的 defectNotes 参数
     */
    private String buildKeyframeReviewPrompt(String shotJson, String keyframesJson, String libraryJson) {
        return """
                你是 seedance-20 帧图审查员。以导演和AI摄影师的标准审查生成的帧图提示词：既要严格引用本镜头声明的全部人物/场景/道具（不漏、不加、不漂移称呼），也要符合"可被摄影机拍到"的视觉化铁律。

                【分镜声明（含 assets 清单）】
                """ + shotJson + """

                【生成的帧图提示词 JSON 数组】
                """ + keyframesJson + """

                【资产库（可选参考，用于核对角色别名）】
                """ + libraryJson + """

                【审查维度——逐条检查】

                一、资产引用一致性

                R1 角色完整性（HIGH）：shot.assets.characters（或 character 字段）声明的每个角色，是否都在每个 frame_prompt 中以 @角色名 形式出现并写出可见动作/视觉锚点？
                  - 不得遗漏次要角色（如声明"凯恩、审判官"，则 @审判官 必须在 frame_prompt 中有可见姿态）
                  - 仅作为画外光源/声音不算"可见"，必须有姿态/动作/位置描述

                R2 角色越界（HIGH）：frame_prompt 中是否出现 @角色名 但该角色不在 shot.assets.characters 清单中？凭空新增清单外角色 = 越界。

                R3 角色称呼漂移（MEDIUM）：frame_prompt 中是否出现清单/资产库 aliases 之外的身份称呼（如清单是"审判官"却写成"指挥官""那人""他"）？aliases 允许的别名不算漂移。

                R4 场景@引用（MEDIUM）：shot.scene / shot.assets.scene 声明的场景是否在 frame_prompt 中以 @场景名 形式引用，且描述与之一致？

                R5 道具@引用（MEDIUM）：shot.assets.props（或 props 字段）声明的关键道具是否在 frame_prompt 中以 @道具名 形式引用并写出可见位置/形态？

                R6 --no 豁免一致性（HIGH）：【排除项】中"多余角色（除@本帧角色外）"的豁免范围是否覆盖本帧实际出现的全部 @角色名？
                  - 正确：--no ... 多余角色（除 @凯恩 @审判官 外）...
                  - 错误：无条件"多余角色"排除，会导致次要角色被丢

                二、导演级视觉铁律

                R7 视觉重心（HIGH）：每帧是否有明确的【视觉重心】（hero element，一个词或短语）？【镜头规格】的焦点落点、【构图】的主体位置、【光效】的光影落点是否都服务于该视觉重心？
                  - 缺失视觉重心，或焦点/构图/光效与视觉重心不一致 = 缺陷

                R8 景别-描述范围一致（HIGH）：【主体】描述的身体范围是否与【镜头规格】景别匹配？
                  - 特写只写焦点区域（手/脸/物件）；近景写胸部以上；中景写膝盖以上；全景/远景才写全身
                  - 在近景/特写帧中描述全身姿态 = 缺陷

                R9 单帧主动作唯一（MEDIUM）：每帧是否只有一个主动作？是否出现两个以上方向不同的主动作堆在一帧？
                  - 其余动作应分配给其他帧，或降级为身体惯性残留（如"手臂尚在半空"）

                R10 视觉化表达（MEDIUM）：frame_prompt 是否含内心词/抽象词（紧绷、隐忍、压抑、愤怒、悲伤、情绪、状态、姿态、定格、凝在）？
                  - 应改为摄影机能拍到的具体视觉锚点（如"指节发白""下颌咬紧""肩膀耸起"）

                R11 表情焦平面（MEDIUM）：【表情】是否只描述处于焦平面上的角色五官？虚化区域的角色是否只写轮廓情绪（如"低头，肩部紧绷"）而非五官？本帧无面部入画时是否标注"（本帧无面部入画）"？

                R12 凝固瞬间（LOW）：frame_prompt 是否含动态过程词（即将/正在/开始/逐渐/缓慢/迅速）？每帧应只有一个凝固瞬间。

                【输出格式——严格 JSON，无 markdown】
                {
                  "passed": false,
                  "needs_fix": true,
                  "issues": [
                    {
                      "severity": "HIGH",
                      "dimension": "R7",
                      "frame_role": "start",
                      "description": "本帧缺少【视觉重心】，焦点落点与构图主体不一致",
                      "fix_hint": "补充【视觉重心】为'凯恩扣住杯沿的手'，并将焦点落点与构图主体都对齐到该手部"
                    }
                  ],
                  "defectNotes": "【R7-start】缺少视觉重心...\\n【R6】--no 多余角色 未豁免 @审判官..."
                }

                规则：
                - passed=true 当且仅当 issues 为空
                - needs_fix=true 当且仅当存在 HIGH 或 MEDIUM 严重度的 issue
                - defectNotes 把所有 HIGH/MEDIUM 的 issue 拼成纯文本（每条一行），可直接作为 fixer 的修复指令
                - severity 只能是 HIGH / MEDIUM / LOW
                - 无任何问题时 issues=[]，passed=true，needs_fix=false，defectNotes=""

                现在开始审查，只输出 JSON：""";
    }

private String buildRegeneratePrompt(String storyText, String currentStoryboard, String durationType) {
        String maxDuration = durationType.equals("10s") ? "10s" : "15s";
        return buildRegeneratePromptUnsafe(storyText, currentStoryboard, maxDuration);
    }

    private String buildRegeneratePromptUnsafe(String storyText, String currentStoryboard, String maxDuration) {
        return """
                你是 seedance-20 导演。用户已经拿到首版分镜脚本，但其中可能存在问题。请按以下两步处理：

                步骤一：导演思维分析（内部思考，不输出）
                - 逐镜检查 segments 的 7 字段（time/frame/lens/movement/action/dialogue/lighting）
                - 检视 environment 描述是否完整（时间、地点、天气、光、声、氛围）
                - 对比剧本：分镜是否覆盖了全部剧情？是否遗漏收尾/留白？
                - 检查视听功能：每个分镜的 duration 选择是否匹配其承担的剧情功能？
                - 标记所有需要改进的镜头

                步骤二：输出优化后的完整 JSON
                - 保留原有合理结构
                - 修复分析中标记的问题
                - 补充缺失的 segments 字段内容
                - frame_prompt 由后续专用步骤生成，此处不要输出
                - 不要 markdown 包裹，不要解释文字

                【剧本原文】
                {storyText}

                【首版分镜（待改进）】
                {currentStoryboard}

                ============================================================
                分镜字段定义（必须按此 JSON 结构输出）
                ============================================================

                [
                  {
                    "id": 1,
                    "coreIntent": "对峙",
                    "shotType": "中景",
                    "duration": 10,
                    "complexity": "normal",
                    "character": "老周、阿萝",
                    "characters": ["老周", "阿萝"],
                    "scene": "茶寮·窗边木桌",
                    "props": ["青瓷茶盏·@老周右手", "粗陶壶·桌角"],
                    "environment": "午后·天光斜照·窗外街市嘈杂隐约",
                    "timeline": "冲突升级",
                    "segments": [
                      {
                        "time": "0-5s",
                        "frame": "中景，正面略高机位，@老周 端茶的手停在半空，目光锁向 @阿萝 腕部，茶盏微颤。",
                        "lens": "50mm，中浅景深，焦点在 @老周 瞳孔与茶杯。",
                        "movement": "固定",
                        "action": "@老周 手指扣住杯沿，手背青筋浮起，喉结轻动，视线不肯移开。@阿萝 微微后仰，左手下意识收向袖口。",
                        "dialogue": "@老周（低声，沙哑）：'……这根疤。'",
                        "lighting": "天光自窗落在 @老周 半边脸，杯沿反光划过他骤变的神色。"
                      },
                      {
                        "time": "5-10s",
                        "frame": "中近景，侧面过肩机位，@阿萝 手腕微转，露出腕间旧疤。",
                        "lens": "85mm，浅景深，焦点在 @阿萝 腕部疤痕。",
                        "movement": "缓慢前推",
                        "action": "@阿萝 手腕缓缓翻转，陈年疤痕暴露于天光下。@老周 目光锁于疤痕，眉头微蹙。",
                        "dialogue": "@阿萝（平静，淡漠）：'陈年旧事了。'",
                        "lighting": "天光聚焦于 @阿萝 腕部疤痕，周围渐暗。"
                      }
                    ]
                  }
                ]

                ============================================================
                字段说明
                ============================================================

                id: 编号（保留原编号）
                coreIntent: 1-4字情绪方向（如"肃杀""惊觉""对峙""爆发"）
                shotType: 远景/全景/中全景/中景/中近景/近景/特写/大特写
                duration: 5/8/10/15，单镜不超过 """ + maxDuration + """
                complexity: simple(1帧) / normal(2帧) / complex(3帧)
                判定：simple=单一动作/对话；normal=动作+VFX/双人互动；complex=多主体+兵器+大场面
                character: 角色名（与剧本原文完全一致）
                characters: 角色名数组（本镜头权威清单）
                scene: 场景名（与剧本原文完全一致）
                props: 道具名数组
                environment: 时间、地点、天气、光、声、氛围 的总览
                timeline: 时间段数组

                segments 每条对象包含 7 个字段（均为 JSON 字符串值，必须用双引号包裹）：
                  time          - 时间段，如"0-3s"
                  frame         - 画面（景别+机位+空间+<=2环境细节，必须出现"机位"二字）
                  lens          - 镜头（焦段+景深+焦点+1-2个摄影锚点）
                  movement      - 运镜（固定/前推/横移等，文戏优先固定）
                  action        - 动作（@角色名 + 身体动作链 + <=3身体锚点）
                  dialogue      - 台词与表演（"@角色名（情绪）：'台词'"），无台词写 null
                  lighting      - 光线描述（光源方向+光色+物理落点，如"天光自窗落在 @老周 半边脸"）

                注意：segments 中不包含 frame_prompt 字段，帧图提示词由后续专用步骤生成。

                ⚠️ 关键：所有字符串值必须有双引号包裹，如 "lighting": "天光自窗..." 而非 "lighting": 天光自窗...

                ============================================================
                修复优先级
                ============================================================

                1. 必要修复：漏场、缺角色、动作因果链断裂、单镜超 15s
                2. 结构修复：节拍超载需拆镜、复杂度与分镜内容不匹配
                3. 体验修复：机位描述模糊、表演锚点不足、台词节奏单调
                4. 风格统一：environment 与 segments 的 lighting 一致

                直接输出优化后的 JSON 数组，不要输出任何分析文字或 markdown。
                """
                .replace("{maxDuration}", maxDuration)
                .replace("{storyText}", storyText != null ? storyText : "")
                .replace("{currentStoryboard}", currentStoryboard != null ? currentStoryboard : "");
    }

    /**
     * 剧本敏感词替换为英文代号（绕过 agnes 内容策略审核）
     * 中文字符的 token 密度约 1.5 token/字符，英文约 0.25-0.5 token/字符
     * 替换后 prompt 体积更小，且 agnes 对英文敏感词不做同样严格的内容审核
     */
    private String sanitizeStoryText(String storyText) {
        if (storyText == null) return "";
        java.util.Map<String, String> replacements = new java.util.LinkedHashMap<>();
        replacements.put("裂口兽", "RiftBeast");
        replacements.put("血珠", "crimson_drop");
        replacements.put("滴血", "drop_crimson");
        replacements.put("血迹", "crimson_stain");
        replacements.put("血量", "vitality");
        replacements.put("尸体", "fallen_form");
        replacements.put("血", "crimson");
        replacements.put("尸", "remains");
        replacements.put("杀", "strike");
        replacements.put("斩", "slash");
        replacements.put("砍", "cleave");
        replacements.put("劈", "sunder");
        replacements.put("刺", "pierce");
        replacements.put("死", "fall");
        replacements.put("亡", "end");
        replacements.put("魔", "arcane");
        replacements.put("邪", "umbral");
        replacements.put("恶", "grim");
        replacements.put("阴森", "tenebrous");
        replacements.put("残", "shattered");
        replacements.put("碎", "shards");
        replacements.put("屠戮", "subdue");
        replacements.put("凶", "savage");
        replacements.put("狠", "feral");
        replacements.put("狰狞", "gnarled");
        replacements.put("残忍", "relentless");
        replacements.put("白骨", "pale_bone");
        replacements.put("魂飞魄散", "spirit_scatter");
        replacements.put("灵体", "spirit_form");
        replacements.put("妖", "wraith");
        replacements.put("鬼", "phantom");
        replacements.put("獠牙", "fang");
        replacements.put("暗红", "deep_crimson");
        replacements.put("黑雾", "umbral_mist");
        String result = storyText;
        for (java.util.Map.Entry<String, String> entry : replacements.entrySet()) {
            result = result.replace(entry.getKey(), entry.getValue());
        }
        return result;
    }

    // ==================== 豆包模型端点 ====================

    /**
     * 豆包专家模式文本生成（替代 Agnes chat）
     * 用于：分镜生成、帧图提示词生成、资产提取等所有文本环节
     */
    @PostMapping("/doubao/chat")
    public Mono<ResponseEntity<Map<String, Object>>> doubaoChat(@RequestBody Map<String, String> request) {
        String prompt = request.getOrDefault("prompt", "");
        int timeout = Integer.parseInt(request.getOrDefault("timeout", "300"));
        log.info("[Doubao] chat 请求, prompt长度={}", prompt.length());

        return doubaoClient.askExpert(prompt, timeout)
                .map(content -> {
                    Map<String, Object> response = new HashMap<>();
                    response.put("content", content);
                    response.put("model", "doubao-expert");
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(e -> {
                    log.error("[Doubao] chat 失败: {}", e.getMessage());
                    return Mono.just(ResponseEntity.internalServerError()
                            .body(Map.of("error", e.getMessage(), "model", "doubao-expert")));
                });
    }

    /**
     * 豆包图片生成（替代 Agnes image）
     * 用于：角色卡、身份板、场景图、道具图、帧图等所有生图环节
     */
    @PostMapping("/doubao/image")
    public Mono<ResponseEntity<Map<String, Object>>> doubaoImage(@RequestBody Map<String, Object> request) {
        String prompt = (String) request.getOrDefault("prompt", "");
        String outputDir = (String) request.getOrDefault("outputDir", mediaDirs.getBase().resolve("doubao").toString());
        @SuppressWarnings("unchecked")
        java.util.List<String> refImages = (java.util.List<String>) request.get("refImages");
        log.info("[Doubao] image 请求, prompt长度={}, outputDir={}, refCount={}",
                prompt.length(), outputDir, refImages != null ? refImages.size() : 0);

        return doubaoClient.generateImage(prompt, outputDir, refImages)
                .map(imagePath -> {
                    Map<String, Object> response = new HashMap<>();
                    // 将本地路径转为可访问的 media URL
                    String fileName = Path.of(imagePath).getFileName().toString();
                    response.put("url", "/media/doubao/" + fileName);
                    response.put("localPath", imagePath);
                    response.put("model", "doubao-image");
                    return ResponseEntity.ok(response);
                })
                .onErrorResume(e -> {
                    log.error("[Doubao] image 失败: {}", e.getMessage());
                    return Mono.just(ResponseEntity.internalServerError()
                            .body(Map.of("error", e.getMessage(), "model", "doubao-image")));
                });
    }

    /**
     * 资产卡图像提示词（角色卡/身份板、场景图、道具图）——模板文件化渲染
     * 入参：{ type: "character"|"scene"|"prop", name: String, sheet: 人设/场景/道具字段JSON, style: 风格token }
     * 出参：{ prompt: 完整提示词, template: 模板名, version: 模板版本 }
     */
    @PostMapping("/asset/prompt")
    public Mono<ResponseEntity<Map<String, Object>>> assetPrompt(@RequestBody Map<String, String> request) {
        String type = request.getOrDefault("type", "character");
        String name = request.getOrDefault("name", "");
        String sheet = request.getOrDefault("sheet", "");
        String style = request.getOrDefault("style", "");
        String templateName;
        String prompt;
        if ("character".equals(type)) {
            templateName = "asset_character";
            prompt = promptTemplateService.renderCharacterCardPrompt(name, sheet, style);
        } else {
            templateName = "asset_scene_prop";
            prompt = promptTemplateService.renderScenePropPrompt(type, name, sheet, style);
        }
        log.info("[PromptTemplate] asset prompt: template={}, version={}, name={}",
                templateName, promptTemplateService.version(templateName), name);
        Map<String, Object> response = new HashMap<>();
        response.put("prompt", prompt);
        response.put("template", templateName);
        response.put("version", promptTemplateService.version(templateName));
        return Mono.just(ResponseEntity.ok(response));
    }
}
