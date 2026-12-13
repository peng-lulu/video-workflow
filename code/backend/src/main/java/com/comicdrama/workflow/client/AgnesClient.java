
package com.comicdrama.workflow.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import com.comicdrama.workflow.service.CinematicKnowledgeBase;
import com.comicdrama.workflow.service.PromptTemplateService;

import java.util.HashMap;
import java.util.Map;

@Component
public class AgnesClient {

    private static final Logger log = LoggerFactory.getLogger(AgnesClient.class);

    /** keyframe_per_shot.txt 中合成区与默认系统 prompt 的分隔标记 */
    private static final String KEYFRAME_COMPOSITION_MARKER = "\n===PROMPT_COMPOSITION===\n";

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final CinematicKnowledgeBase knowledgeBase;
    private final PromptTemplateService promptTemplateService;

    @Value("${agnes.api.base-url}")
    private String baseUrl;

    @Value("${agnes.api.api-key}")
    private String apiKey;

    public AgnesClient(WebClient webClient, ObjectMapper objectMapper, CinematicKnowledgeBase knowledgeBase,
                       PromptTemplateService promptTemplateService) {
        this.webClient = webClient;
        this.objectMapper = objectMapper;
        this.knowledgeBase = knowledgeBase;
        this.promptTemplateService = promptTemplateService;
    }

    public Mono<String> generateStory(Map<String, String> config) {
        String prompt = buildStoryPrompt(config);
        return callChatApi(prompt);
    }

    public Mono<String> extractAssets(String storyText, String style) {
        String prompt = buildAssetExtractionPrompt(storyText, style);
        return callChatApi(prompt);
    }

    public Mono<String> generateStoryboard(String storyText, String durationType) {
        String prompt = buildStoryboardPrompt(storyText, durationType);
        return callChatApi(prompt);
    }

    public Mono<String> generateSceneDescription(String storyText) {
        String prompt = buildScenePrompt(storyText);
        return callAgnesApi(prompt);
    }

    public Mono<String> callAgnesApi(String prompt) {
        return callAgnesApi(prompt, "1024x1024", null, null);
    }

    /**
     * 调用 Agnes 图像生成 API
     *
     * @param prompt    提示词
     * @param size      输出尺寸，如 1024x1024 / 768x1024 / 1024x576
     * @param refImages 参考图（URL 或 Base64 Data URI 数组，null/空表示文生图）
     * @param mode      "t2i" = 文生图，"i2i" = 图生图（官方：t2i/i2i 统一用 agnes-image-2.1-flash）。null 时自动判断
     * @return 图片 URL
     *
     * 错误降级策略（针对 content_policy_violation）：
     *   1) 第一次：原 mode 原 prompt
     *   2) 失败且是 i2i：自动去掉 refImages，降级为 t2i 重试
     *   3) 失败且是 t2i：自动清洗 prompt 中的高风险敏感词，再重试一次
     *   4) 最终失败：抛出原始异常
     */
    public Mono<String> callAgnesApi(String prompt, String size, java.util.List<String> refImages, String mode) {
        boolean hasRef = refImages != null && !refImages.isEmpty();
        String useMode = (mode == null) ? (hasRef ? "i2i" : "t2i") : mode;
        return callAgnesApiRecursive(prompt, size, refImages, useMode, 0);
    }

    /**
     * 递归重试：先按原参数调；失败且是 content_policy_violation 时自动降级
     */
    private Mono<String> callAgnesApiRecursive(String prompt, String size, java.util.List<String> refImages, String useMode, int attempt) {
        // 防御性过滤：剔除 null/空白元素，避免后续 s.startsWith() 抛 NPE
        java.util.List<String> safeRefs = (refImages == null) ? java.util.Collections.emptyList()
            : refImages.stream().filter(s -> s != null && !s.trim().isEmpty()).collect(java.util.stream.Collectors.toList());
        boolean hasRef = !safeRefs.isEmpty();

        // Agnes i2i 同时支持 URL 与 base64（官方示例用 URL 数组；本项目前端传 base64 data URI，实测两者均返回 200）。
        // 因此无需把 URL 下载成 base64 —— 直接原样传给 Agnes（官方风格），少一层网络下载失败风险。
        Mono<String> imageMono;
        if (hasRef) {
            // 参考图（URL 或 base64）原样透传给 Agnes，由其原生处理
            imageMono = doCallAgnesApi(prompt, size, safeRefs, useMode, attempt);
        } else {
            imageMono = doCallAgnesApi(prompt, size, null, useMode, attempt);
        }
        return imageMono;
    }

    private Mono<String> doCallAgnesApi(String prompt, String size, java.util.List<String> refImages, String useMode, int attempt) {
        boolean hasRef = refImages != null && !refImages.isEmpty();
        // 官方规则：t2i / i2i 统一使用 agnes-image-2.1-flash（官方 i2i 示例即用 2.1-flash；实测 2.1-flash 同样支持 i2i，返回 200）
        String model = "agnes-image-2.1-flash";

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("prompt", prompt);
        requestBody.put("size", size);

        if (hasRef) {
            // Agnes i2i（agnes-image-2.1-flash）官方规则（见官方 curl 示例，已实测验证）：
            // 1) image 必须放在 extra_body 内（不要放请求顶层；单张也必须用数组包裹）
            // 2) extra_body 内显式带 response_format:"url"（官方示例即如此；实测带它不会报错，反而明确要 URL 输出）
            // 3) 不要传无关 tags 字段
            // 注意：官方示例 image 是 URL 数组；本项目前端传 base64 data URI，Agnes 同样支持（实测 2.1-flash + base64 返回 200）
            Map<String, Object> extraBody = new HashMap<>();
            extraBody.put("image", refImages); // refImages 已是 List<String>（URL 或 base64），单张也保持数组
            extraBody.put("response_format", "url"); // 对齐官方 i2i 示例
            requestBody.put("extra_body", extraBody);
        }
        // t2i（agnes-image-2.1-flash）不传 extra_body / response_format（官方规则）

        log.info("Agnes image API [attempt={}]: model={}, mode={}, size={}, refCount={}, promptLen={}",
                attempt + 1, model, useMode, size, hasRef ? refImages.size() : 0, prompt != null ? prompt.length() : 0);

        // 调试：打印完整请求体（image 位于 extra_body 内，脱敏只保留长度）
        // 注意：必须用独立深拷贝，绝不能修改真实 requestBody（否则会把真实 image 列表改成字符串）
        try {
            Map<String, Object> debugBody = new HashMap<>(requestBody);
            if (debugBody.containsKey("extra_body")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> eb = new HashMap<>((Map<String, Object>) debugBody.get("extra_body"));
                if (eb.containsKey("image")) {
                    Object img = eb.get("image");
                    if (img instanceof String) {
                        String s = (String) img;
                        eb.put("image", s.length() > 100 ? s.substring(0, 100) + "...(len=" + s.length() + ")" : s);
                    } else if (img instanceof java.util.List) {
                        eb.put("image", ((java.util.List<?>) img).size() + " images");
                    }
                }
                debugBody.put("extra_body", eb); // 用脱敏副本替换，原始 requestBody 不受影响
            }
            log.info("Agnes image API request body [attempt={}]: {}", attempt + 1, objectMapper.writeValueAsString(debugBody));
        } catch (Exception e) {
            log.warn("Failed to log request body: {}", e.getMessage());
        }

        return webClient.post()
                .uri(baseUrl + "/images/generations")
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .bodyValue(requestBody)
                .retrieve()
                .onStatus(status -> status.is4xxClientError(), response ->
                    response.bodyToMono(String.class)
                            .flatMap(body -> Mono.error(new RuntimeException("图像生成参数错误 (" + response.statusCode().value() + "): " + body)))
                )
                .onStatus(status -> status.is5xxServerError(), response ->
                    response.bodyToMono(String.class)
                            .flatMap(body -> Mono.error(new RuntimeException("图像生成服务异常 (" + response.statusCode().value() + "): " + body)))
                )
                .bodyToMono(String.class)
                .map(this::extractImageUrl)
                .doOnSuccess(url -> log.debug("Agnes image API success: {}", url))
                .onErrorResume(error -> {
                    String msg = error.getMessage() == null ? "" : error.getMessage();
                    boolean isPolicyViolation = msg.contains("content_policy_violation");

                    // ========== 自动降级重试逻辑 ==========
                    if (isPolicyViolation && attempt < 3) {
                        // 第 1 次降级：i2i 失败 → 降级 t2i（去掉 refImages）
                        if ("i2i".equals(useMode)) {
                            log.warn("[自动降级] i2i 触发内容审核 (attempt={})，降级为 t2i 重试", attempt + 1);
                            return callAgnesApiRecursive(prompt, size, null, "t2i", attempt + 1);
                        }
                        // 第 2 次降级：t2i 失败 → 清洗 prompt 敏感词重试
                        if ("t2i".equals(useMode) && attempt < 2) {
                            String cleaned = sanitizePrompt(prompt);
                            if (!cleaned.equals(prompt)) {
                                log.warn("[自动降级] t2i 触发内容审核 (attempt={})，清洗 prompt 后重试 ({}→{} chars)",
                                        attempt + 1, prompt.length(), cleaned.length());
                                return callAgnesApiRecursive(cleaned, size, null, "t2i", attempt + 1);
                            }
                        }
                    }

                    // 瞬时错误（连接重置/5xx/超时/上游抖动）自动重试，避免 agnes 过载时直接失败
                    boolean isTransient = msg.contains("Connection reset") || msg.contains("Connection refused")
                            || msg.contains("图像生成服务异常") || msg.contains("timeout") || msg.contains("Timeout")
                            || msg.contains("premature") || msg.contains("upstream");
                    if (isTransient && attempt < 2) {
                        log.warn("[瞬时重试] agnes 图像生成异常 (attempt={}): {}，2s 后重试", attempt + 1,
                                msg.length() > 60 ? msg.substring(0, 60) : msg);
                        return Mono.delay(java.time.Duration.ofSeconds(2))
                                .then(callAgnesApiRecursive(prompt, size, refImages, useMode, attempt + 1));
                    }

                    log.error("Agnes image API error [attempt={}]: {}", attempt + 1, msg);
                    return Mono.error(error);
                });
    }

    /**
     * 清洗 prompt 中的高风险敏感词
     * 漫剧/修真/玄幻题材中常见触发审核的词：血、杀、斩、杀、尸、死、魔、邪、恶、阴森、残、碎
     * 策略：替换为更安全的中性表达，保留核心语义
     */
    private String sanitizePrompt(String prompt) {
        if (prompt == null) return prompt;
        String s = prompt;

        // 血腥/暴力相关
        s = s.replaceAll("血溅[\\u4e00-\\u9fa5]{0,4}", "能量飞散");
        s = s.replaceAll("血肉模糊", "形貌破碎");
        s = s.replaceAll("血[\\u4e00-\\u9fa5]{0,3}飞溅", "能量飞散");
        s = s.replaceAll("鲜血", "能量");
        s = s.replaceAll("血液", "能量");
        s = s.replaceAll("血流[\\u4e00-\\u9fa5]{0,2}", "能量流动");
        s = s.replaceAll("血迹", "痕迹");
        s = s.replaceAll("血腥", "紧张");
        s = s.replaceAll("尸体", "倒下的身影");
        s = s.replaceAll("尸[\\u4e00-\\u9fa5]{0,2}", "残影");
        s = s.replaceAll("死亡", "消逝");
        s = s.replaceAll("死[\\u4e00-\\u9fa5]{0,1}亡", "消逝");
        s = s.replaceAll("被[\\u4e00-\\u9fa5]{0,2}杀", "被击退");
        s = s.replaceAll("斩杀", "击破");
        s = s.replaceAll("斩[\\u4e00-\\u9fa5]{0,3}", "击破");
        s = s.replaceAll("杀戮", "激烈对抗");
        s = s.replaceAll("杀[\\u4e00-\\u9fa5]{0,2}", "击破");
        s = s.replaceAll("搏杀", "激烈对决");
        s = s.replaceAll("残杀", "激烈对决");
        s = s.replaceAll("屠杀", "激烈对抗");
        s = s.replaceAll("砍[\\u4e00-\\u9fa5]{0,3}", "击破");
        s = s.replaceAll("劈[\\u4e00-\\u9fa5]{0,3}", "击破");
        s = s.replaceAll("刺[\\u4e00-\\u9fa5]{0,3}", "击破");
        s = s.replaceAll("屠戮", "激烈对抗");
        s = s.replaceAll("血[\\u4e00-\\u9fa5]{0,2}", "能量");

        // 武器/战斗相关（弱化）
        s = s.replaceAll("剑[\\u4e00-\\u9fa5]{0,1}刺[\\u4e00-\\u9fa5]{0,2}", "剑光绽放");
        s = s.replaceAll("刀[\\u4e00-\\u9fa5]{0,1}砍[\\u4e00-\\u9fa5]{0,2}", "刀光闪过");
        s = s.replaceAll("枪[\\u4e00-\\u9fa5]{0,1}刺[\\u4e00-\\u9fa5]{0,2}", "枪芒横扫");
        s = s.replaceAll("被[\\u4e00-\\u9fa5]{0,2}剑击中", "被能量击中");
        s = s.replaceAll("被[\\u4e00-\\u9fa5]{0,2}刀击中", "被能量击中");
        s = s.replaceAll("中[\\u4e00-\\u9fa5]{0,1}剑", "中招");
        s = s.replaceAll("中[\\u4e00-\\u9fa5]{0,1}刀", "中招");

        // 暗黑/恐怖/邪恶
        s = s.replaceAll("邪[\\u4e00-\\u9fa5]{0,2}", "诡");
        s = s.replaceAll("魔[\\u4e00-\\u9fa5]{0,2}气", "气场");
        s = s.replaceAll("魔[\\u4e00-\\u9fa5]{0,2}", "劲");
        s = s.replaceAll("恶[\\u4e00-\\u9fa5]{0,2}魔", "对手");
        s = s.replaceAll("恶[\\u4e00-\\u9fa5]{0,2}", "对手");
        s = s.replaceAll("阴森", "幽暗");
        s = s.replaceAll("恐怖", "紧张");
        s = s.replaceAll("恐惧", "震惊");
        s = s.replaceAll("绝望", "无助");
        s = s.replaceAll("狰狞", "严肃");
        s = s.replaceAll("残忍", "冷酷");
        s = s.replaceAll("凶[\\u4e00-\\u9fa5]{0,2}", "强");
        s = s.replaceAll("狠[\\u4e00-\\u9fa5]{0,2}", "强");

        // 残缺/破碎
        s = s.replaceAll("残[\\u4e00-\\u9fa5]{0,2}肢", "倒影");
        s = s.replaceAll("断[\\u4e00-\\u9fa5]{0,1}臂", "残影");
        s = s.replaceAll("断[\\u4e00-\\u9fa5]{0,1}腿", "残影");
        s = s.replaceAll("残[\\u4e00-\\u9fa5]{0,2}骸", "残影");
        s = s.replaceAll("白骨", "残影");

        // 死亡结局
        s = s.replaceAll("魂飞魄散", "消失");
        s = s.replaceAll("灰飞烟灭", "消失");
        s = s.replaceAll("暴毙", "倒下");
        s = s.replaceAll("自尽", "倒下");
        s = s.replaceAll("自杀", "倒下");

        return s;
    }

    /**
     * 文生视频 / 图生视频（agnes-video-2.5）
     * 异步任务：先 POST /v1/videos 创建 task，再轮询 /agnesapi?video_id=... 直至 completed
     * 参数映射（旧 width/height/numFrames/frameRate → 新 mode/seconds/size/aspect_ratio）：
     *   - 无首帧 → mode=text（文生视频）；有首帧 → mode=reference（图生视频）
     *   - numFrames/frameRate → seconds（时长 4-12s，默认 5）
     *   - width/height → size（720P/1080P）+ aspect_ratio（16:9/9:16/1:1）
     *
     * @param prompt    视频描述（建议英文，中文部分支持）
     * @param width     视频宽度（用于推导 size/aspect_ratio）
     * @param height    视频高度（用于推导 size/aspect_ratio）
     * @param numFrames 帧数（用于推导 seconds）
     * @param frameRate 帧率（用于推导 seconds）
     * @param firstFrameUrl 首帧图片 URL（图生视频，可选）
     * @return 视频 URL
     */
    public Mono<String> generateVideo(String prompt, Integer width, Integer height, Integer numFrames, Integer frameRate, String firstFrameUrl) {
        // ---- 参数映射到 Agnes 视频 API ----
        String mode = (firstFrameUrl != null && !firstFrameUrl.isBlank()) ? "reference" : "text";
        // 时长：由 numFrames/frameRate 推导，钳制在 4-12s，默认 5
        int seconds = 5;
        if (numFrames != null && frameRate != null && frameRate > 0) {
            seconds = Math.max(4, Math.min(12, (int) Math.round((double) numFrames / frameRate)));
        }
        // 分辨率档位
        String size = "720P";
        if (width != null && height != null) {
            int maxDim = Math.max(width, height);
            if (maxDim >= 1920) size = "1080P";
        }
        // 画幅比例
        String aspectRatio = "16:9";
        if (width != null && height != null && height > 0) {
            double ratio = (double) width / height;
            if (Math.abs(ratio - 9.0 / 16.0) < 0.15) aspectRatio = "9:16";
            else if (Math.abs(ratio - 1.0) < 0.15) aspectRatio = "1:1";
        }

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", "agnes-video-2.5-flash");
        requestBody.put("prompt", prompt);
        requestBody.put("mode", mode);
        requestBody.put("seconds", String.valueOf(seconds));
        requestBody.put("size", size);
        requestBody.put("aspect_ratio", aspectRatio);
        if (firstFrameUrl != null && !firstFrameUrl.isBlank()) {
            requestBody.put("image", firstFrameUrl);
        }

        log.info("Agnes video API create: promptLen={}, mode={}, {}s, {}, {}, firstFrame={}",
                prompt != null ? prompt.length() : 0, mode, seconds, size, aspectRatio,
                firstFrameUrl != null ? "yes" : "no");

        return webClient.post()
                .uri(baseUrl + "/videos")
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .bodyValue(requestBody)
                .retrieve()
                .onStatus(s -> s.is4xxClientError() || s.is5xxServerError(), r ->
                    r.bodyToMono(String.class).flatMap(b ->
                        Mono.error(new RuntimeException("视频任务创建失败: " + b)))
                )
                .bodyToMono(String.class)
                .map(this::extractVideoTaskId)
                .flatMap(this::pollVideoResult);
    }

    private String extractVideoTaskId(String response) {
        try {
            JsonNode root = objectMapper.readTree(response);
            // 查询需要 video_id；id/task_id 是任务 ID
            JsonNode vid = root.get("video_id");
            if (vid == null) vid = root.get("id");
            if (vid == null) vid = root.get("task_id");
            return vid != null && !vid.isNull() ? vid.asText() : null;
        } catch (Exception e) {
            log.error("Failed to parse video task response: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 递归轮询：每 5s 一次，最多 60 次（5 分钟）
     * 注：用 Mono.delay 异步等待，不占线程栈，避免 stack overflow
     */
    private Mono<String> pollVideoResult(String taskId) {
        return pollVideoRecursive(taskId, 0);
    }

    private Mono<String> pollVideoRecursive(String videoId, int attempt) {
        if (attempt > 120) {
            return Mono.error(new RuntimeException("视频生成超时（已轮询 10 分钟，Agnes 队列积压）"));
        }
        // 查询端点（文档）：GET /agnesapi?video_id=...&model_name=...
        // baseUrl 是 https://apihub.agnes-ai.com/v1，查询端点在根路径 /agnesapi
        String queryUrl = baseUrl.replace("/v1", "") + "/agnesapi?video_id="
                + java.net.URLEncoder.encode(videoId, java.nio.charset.StandardCharsets.UTF_8)
                + "&model_name=agnes-video-2.5-flash";
        return webClient.get()
                .uri(queryUrl)
                .header("Authorization", "Bearer " + apiKey)
                .retrieve()
                .onStatus(s -> s.is4xxClientError() || s.is5xxServerError(), r ->
                    r.bodyToMono(String.class).flatMap(b ->
                        Mono.error(new RuntimeException("视频轮询失败: " + b)))
                )
                .bodyToMono(String.class)
                .flatMap(response -> {
                    try {
                        JsonNode root = objectMapper.readTree(response);
                        JsonNode statusNode = root.get("status");
                        if (statusNode == null) statusNode = root.get("state");
                        String status = statusNode != null ? statusNode.asText() : "";
                        log.debug("Video task {} status: {} (attempt {})", videoId, status, attempt);
                        if ("completed".equalsIgnoreCase(status) || "succeeded".equalsIgnoreCase(status)) {
                            JsonNode urlNode = root.get("url");
                            if (urlNode == null) urlNode = root.get("video_url");
                            if (urlNode != null && !urlNode.isNull()) {
                                return Mono.just(urlNode.asText());
                            }
                            return Mono.error(new RuntimeException("视频已完成但 URL 为空: " + response));
                        } else if ("failed".equalsIgnoreCase(status) || "error".equalsIgnoreCase(status)) {
                            return Mono.error(new RuntimeException("视频生成失败: " + response));
                        } else {
                            return Mono.delay(java.time.Duration.ofSeconds(5))
                                    .then(pollVideoRecursive(videoId, attempt + 1));
                        }
                    } catch (Exception e) {
                        return Mono.error(new RuntimeException("轮询视频结果失败: " + e.getMessage()));
                    }
                });
    }

    /**
     * 从图像 API 响应中提取图片 URL
     */
    private String extractImageUrl(String response) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode data = root.get("data");
            if (data != null && data.isArray() && !data.isEmpty()) {
                JsonNode first = data.get(0);
                JsonNode urlNode = first.get("url");
                if (urlNode != null && !urlNode.isNull()) {
                    return urlNode.asText();
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse image response: {}", e.getMessage());
        }
        return response;
    }

    public Mono<String> callChatApi(String prompt) {
        return callChatWithRetry(prompt, "agnes-3.0-flash");
    }

    /**
     * 带空响应重试的调用：AI 偶尔会返回空字符串（服务端不稳定或内容策略拦截），
     * 重试 3 次，每次间隔递增。降级到 agnes-2.5-flash 作为最后一次重试（注：agnes-1.5-flash 不存在会 404）。
     * 注：Agnes API 上下文窗口 512K，最大输出 65K，不需要设置 max_tokens
     */
    private Mono<String> callChatWithRetry(String prompt, String model) {
        return callChatWithModel(prompt, model)
                .flatMap(content -> {
                    if (content == null || content.trim().isEmpty()) {
                        log.warn("AI 返回空响应，触发重试 (model={})", model);
                        return Mono.error(new RuntimeException("AI returned empty response"));
                    }
                    return Mono.just(content);
                })
                .retryWhen(reactor.util.retry.Retry.backoff(3, java.time.Duration.ofSeconds(3))
                    .maxBackoff(java.time.Duration.ofSeconds(20))
                    .filter(t -> {
                        String m = t.getMessage() == null ? "" : t.getMessage();
                        // 空响应 + 免费额度限流(429/rate limit) 都退避重试（限流是每分钟瞬时的，等一会即恢复）
                        return m.contains("empty response") || m.contains("rate limit")
                                || m.contains("429") || m.contains("TOO_MANY_REQUESTS");
                    }))
                .onErrorResume(error -> {
                    log.warn("{} 重试仍失败，降级到 agnes-2.5-flash: {}", model, error.getMessage());
                    return callChatWithModel(prompt, "agnes-2.5-flash")
                        .flatMap(content -> {
                            if (content == null || content.trim().isEmpty()) {
                                return Mono.error(new RuntimeException("AI 2.5 也返回空响应"));
                            }
                            return Mono.just(content);
                        });
                });
    }

    private Mono<String> callChatWithModel(String prompt, String model) {
        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", java.util.List.of(
                Map.of("role", "user", "content", prompt)
        ));
        // 不设置 max_tokens，Agnes API 上下文窗口 512K，最大输出 65K
        requestBody.put("temperature", 0.7);
        log.debug("Agnes Chat API (model={}) prompt length: {}", model, prompt != null ? prompt.length() : 0);

        return webClient.post()
                .uri(baseUrl + "/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .bodyValue(requestBody)
                .retrieve()
                .onStatus(status -> status.is5xxServerError(), response -> 
                    response.bodyToMono(String.class)
                            .flatMap(body -> Mono.error(new RuntimeException("AI服务暂时不可用，请稍后重试。状态码: " + response.statusCode().value())))
                )
                .onStatus(status -> status.is4xxClientError(), response ->
                    response.bodyToMono(String.class)
                            .flatMap(body -> Mono.error(new RuntimeException("请求参数错误: " + body)))
                )
                .bodyToMono(String.class)
                .timeout(java.time.Duration.ofSeconds(180))
                .map(this::extractContent)
                .doOnSuccess(response -> log.debug("Agnes Chat API (model={}) response length: {}", model, response != null ? response.length() : 0))
                .doOnError(error -> log.error("Agnes Chat API (model={}) error: {}", model, error.getMessage()));
    }

    private String extractContent(String response) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode choices = root.get("choices");
            if (choices != null && choices.isArray() && !choices.isEmpty()) {
                // 记录 finish_reason，检测是否被截断
                JsonNode finishReason = choices.get(0).get("finish_reason");
                if (finishReason != null && !"stop".equals(finishReason.asText())) {
                    log.warn("AI response truncated! finish_reason={} (expected 'stop')", finishReason.asText());
                }
                JsonNode message = choices.get(0).get("message");
                if (message != null) {
                    return message.get("content").asText();
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse Agnes response: {}", e.getMessage());
        }
        return response;
    }

    private String buildStoryPrompt(Map<String, String> config) {
        return """
                你是一位深耕抖音/视频号等短视频平台、操盘过数百部千万播放量爆款漫剧的金牌创作总监。
                请根据以下配置创作一部爆款漫剧小说：
                
                主角进入方式：%s
                金手指类型：%s
                核心爽点：%s
                故事基调：%s
                主角性别：%s
                篇幅类型：%s
                
                要求：
                1. 开篇即钩子，零铺垫炸场
                2. 正文 800-1000 字，适配竖屏漫剧
                3. 五感暴击开场，至少触发3种感官体验
                4. 每个主角必须有暗面人设
                5. 对白要有粗粝感、生活味
                6. 所有对白可直接人声配音，天生适配漫剧怼脸特写
                
                请直接输出小说正文。
                """.formatted(
                config.getOrDefault("entryMode", "重生回溯"),
                config.getOrDefault("cheatType", "血脉系"),
                config.getOrDefault("hook", "解谜探秘"),
                config.getOrDefault("tone", "热血燃向"),
                config.getOrDefault("gender", "无CP"),
                config.getOrDefault("length", "短篇30章内")
        );
    }

    public String buildAssetExtractionPrompt(String storyText, String style) {
        // 注：不用 String.formatted()，避免小说正文里的 % 字符触发 UnknownFormatConversionException
        // 视觉风格 token：来自需求卡（如"高对比硬科幻漫风"），强制所有素材描述服从该风格
        String styleDirective = (style != null && !style.isBlank())
                ? "\n\n【全局视觉风格锚定（强制）】本片统一视觉风格为：" + style
                    + "。所有角色/场景/道具的视觉描述、材质、色调、光影、风格词必须严格服从此风格；"
                    + "严禁出现与该风格冲突的超写实 UE5 / PBR / 3D 次世代等描述，除非该风格本身即写实。\n"
                : "";
        return """
                你是 seedance-20 美术总监。从小说正文中提取可生成图像的素材卡。每张卡必须是一个"可独立生成图像的凝固瞬间描述"，而不是叙事过程。
                """ + styleDirective + """
                【小说正文】
                """ + storyText + """

                【12 Gate 级核心铁则——违反任何一条即为提取失败】

                G3 标签=文字 · 去重铁则：
                同一人物在原文中的多个称呼（"女主"="影刃"、"男主"="xxx"、"那人"=已命名角色）必须识别为同一人，只输出该角色在原文中最正式的名字。
                代词（她/他/那人/姑娘/少年/身影）不是独立角色名。禁止将同一人的不同称呼提取为不同角色。
                ⚠ 所有别名必须在 aliases 字段中列出，用逗号分隔（如 aliases:"女主,刺客,月下孤影"）。输出前逐角色核对。

                G1 主体保护 · 场景纯净化（空镜原则）：
                场景是纯空镜环境图，画面中绝不容许任何角色出现。coreElements、layout、lightDirection、ambient 四个字段严禁出现角色名、人物动作、人物剪影、人称代词（潜影/独坐/站立/翻越/剪影/她/他/某人/天子/侠客）。
                layout 描述的是纯粹的物理空间布局（前景有什么物体,中景有什么建筑结构,远景有什么自然元素），不是角色的空间坐标。
                场景=可复用的拍摄空间。包含固定建筑结构、自然元素，以及构成空间内部的固定陈设（柱/瓦/墙/窗/门/阶梯/云/雪/树/石阶/地面/天花板/座椅/中控台/出风口）。
                交通工具的【内部空间】（豪车内部/车厢/船舱/机舱）是合法场景，可作为scene提取，coreElements描述内饰构件（座椅/车窗/中控台）。
                但交通工具【本身作为物件】（豪车外观/整车/船/轿子）属于道具，归props数组，不作为scene。
                以下严禁出现在scenes中：①作为独立物件的整车/船/轿（→归props） ②武器/手持道具（→归props） ③任何角色穿戴物（→归角色字段）。

                G2 物理对账 · 道具去重（仅合并同一实体的不同名称）：
                同一件武器/物品在原文中使用多个名称描述时，合并为一个道具。判断标准：
                - 两个名称被同一角色持有/使用 → 大概率是同一件
                - 一个描述材质/颜色（"银刃""寒铁"），另一个描述形状/功能（"短刃""袖刃"）→ 是同一件
                - 文中用泛指回指（"这把剑""收刃入鞘"）→ 和最近的具名武器是同一件
                合并时取**首次出现的最具体名称**，将其他名称的关键描述合并到字段中。
                ⚠ 注意：不同角色的不同武器（如影刃的短刃 vs 皇帝提及的"那把剑"）不要合并。

                G5 实体容量 · 可生成性：
                角色必须有≥2项视觉描述字段（costume/faceShape/hairstyle/bodyType 任二有值）才可作为独立角色提取。仅名字出场、无任何外貌描写的角色不应独立提取——如关键，只保留 name+role+darkSide，其余填"未知"。

                G6 产物=凝固瞬间 · 字段必须是定格的具象视觉描述，不是动作过程：
                - vibe: ❌"孤雁掠入"（过程）→ ✅"冷峻孤傲,身形矫健如影,目光锐利"
                - vibe: ❌"不惊不怒"（过程）→ ✅"气定神闲,威仪深藏,眼神深不可测"
                - signature: ❌"指尖摩挲袖中短刃,冷喝"（动态+道具）→ ✅"左眼角下方一道细微刀痕,指节突出的剑客之手"

                G9 每帧真实元素 · signature 必须是角色自身视觉特征（疤痕/纹身/白发/胎记/突出的手型），不是道具或动作。

                G12 第四面墙 · 去掉"缓缓""渐渐""忽然""似乎""仿佛"等叙事修饰词，直接用状态词。

                字段完整铁则：
                - 所有字段必填，严禁 "" 空字符串
                - 原文未写=根据角色身份/性格/时代背景合理补全，直接输出最终值，不标注"推断"

                【JSON 结构】
                {"characters":[...],"scenes":[...],"props":[...],"costumes":[...],"shotSequence":[...],"soundPlan":{}}

                【一、characters 每角色 20 字段，逐一填写≥最低字数】
                name(原文最正式名≥1字), characterType(人形/兽类/灵体/魔物/其他), role(主角/配角/反派),
                gender(男/女), ageRange("青年约20岁"≥4字), bodyType("高挑纤细"≥3字),
                faceShape("鹅蛋脸""棱角分明"≥3字), features("丹凤眼,剑眉入鬓,高挺鼻梁,薄唇紧抿"≥10字),
                skinColor("白皙""冷白"≥2字), hairColor("乌黑""霜白"≥2字),
                hairstyle("及腰长发半束半散""高马尾过肩"≥4字), hairAccessory("白玉簪斜插""无"≥1字),
                costume("玄色夜行服""黑色龙袍金线绣龙"≥4字), costumeColor("玄色""主白辅青"≥2字),
                costumeMaterial("黑缎暗纹""丝绸"≥2字), accessory("银色细腰带""无"≥1字),
                footwear("黑皮长靴""云纹皂靴"≥2字), vibe("冷峻孤傲,锋芒内敛"≥3词逗号分隔≥6字),
                signature(角色自身视觉特征≥6字), darkSide("背负灭门血仇""暂未揭示"≥4字),
                aliases("女主,刺客,影""男主,少主,公子"≥1字 逗号分隔,列出原文中该角色的所有代称/别名,无则填"无"),
                transformed(若角色在剧情中有明显外观变化/觉醒/变身/换装，填写变化后的视觉描述对象：{"costume":"变化后服装≥4字","hairstyle":"变化后发型≥4字","vibe":"变化后气质≥6字","features":"变化后面部/体态特征≥6字","trigger":"触发变化的剧情节点≥4字"}；若无明显外观变化则填"无")

                【二、scenes 每场景 11 字段 · 纯环境、无人物、无道具】
                场景定义：场景=可复用的拍摄地点/布景，不是剧情节拍。同一地点在不同剧情时刻出现只建一个场景卡（如"暴雨夜街道"覆盖所有该街道的剧情）。
                G4 场景去重铁则：地点相同或高度相似（如"暴雨街头泥潭"与"暴雨夜街道"）必须合并为一个场景，取更具代表性的名称，合并两者的细节描述。禁止输出两个视觉构成>70%重叠的场景。
                季节一致性：season 从故事整体时代背景/时间线推导，全片统一。若原文未明确季节则根据天气/氛围合理推断一个，所有场景共用，禁止同一故事内季节矛盾。
                name(≥2字 取最具辨识度的地点名), type("室内宫殿""室外宫墙"≥4字), time(清晨/黄昏/子时), weather(晴/雪/雾),
                season(春/秋/冬 全片统一), coreElements("琉璃瓦,雕花柱,石阶,摇曳壁灯,拱门,青苔石壁"≥10字 仅固定建筑结构+自然元素,严禁车辆/家具/道具),
                layout("前景雕花立柱半掩,中景殿堂纵深幽暗,远景殿门微敞透光"≥10字 仅物理空间排列,严禁人物动作),
                lightDirection("殿门侧逆光射入""冷月顶光洒落"≥3字), ambient("烛火在柱间投下晃动暗影""冷白月光铺满石阶"≥6字),
                colorTone("暗金与深紫低饱和""冷银白高对比"≥6字), styleKeywords("古风权谋 interior""留白武侠 night"≥6字)

                【三、props 每道具 8 字段 · 仅提取推动剧情的关键物件】
                提取标准（必须同时满足）：①角色主动持握/使用/交接的物件，或反复出现/有身份象征意义的物件（武器/暗器/信物/文书/钥匙/毒药/载具） ②对剧情转折有推动作用或反复出现。G2去重后再输出。
                载具说明：豪车/座驾/船/轿等交通工具，若在剧情中反复出现或象征角色身份（如反派的豪车），作为道具提取（type=载具）；其【内部空间】另在scenes中作为场景提取，二者不冲突。
                G7 穿戴物铁则（绝对排除 props）：凡是角色穿在身上/戴在身上/踩在脚下的物品（高跟鞋/靴子/鞋/帽子/首饰/耳环/项链/戒指/手表/腰带/发簪/服装/披风/眼镜/手套），无论剧情中多重要（哪怕碾手指、挡刀、下毒），一律不作为props提取。角色「这个人怎么穿」的细节归 characters 的 costume/footwear/accessory/hairAccessory 字段；「这一套衣服本身」作为可复用美术资产归 costumes 数组（见第六节）。剧情作用通过shotSequence体现。违反「穿戴物进 props」=输出无效。
                name(G2去重后唯一名), type(武器/信物/文书/暗器/机关/毒物/钥匙/载具), shape("三尺修长剑身"≥6字),
                material("寒铁""紫檀"≥2字), colorScheme("黑铁色暗红剑柄"≥3字),
                pattern("剑身根部刻血色符文""无纹理"≥2字),
                signatureDetail(道具自身特征≥6字), ownerRelation("影刃持于袖中"≥4字)

                【四、costumes 每套服装 8 字段 · 可复用的成套美术资产】
                定义：costumes 是「这套衣服本身」，独立于穿它的人，用于单独出服装设定板并被多角色/多场次复用。
                与 characters 的 costume 字段不冲突：characters 描述「这个人怎么穿」（贴合这个人的体态与气质），costumes 描述「这套衣服的版型与工艺」。
                只在两种情况下输出：①该套装扮在剧情中反复出现或跨场次复用 ②该套装扮有身份/权力象征意义（官服/铠甲/大婚礼服/囚服/工装）。
                name(整套服装的辨识名≥2字，如"玄色劲装""白大褂" 不用人名), type(剧装/官服/铠甲/日常/职业装/礼服/囚服/工装),
                silhouette("交领右衽收腰长身版型"≥6字 版型轮廓), primaryColor("玄色"≥2字),
                material("黑缎暗纹，袖口起绒"≥4字), pattern("胸前金线云纹，袖口单线暗纹"≥4字),
                accessorySet("银色细腰带,铜铃挂饰,护腕"≥2字 逗号分隔，无则"无"), wearer("陈默"或"陈默,林小满" 对应 characters.name，多人用逗号)

                【五、shotSequence 每镜 6 字段】
                frameId(1,2,3...), storyBeat("开场建境""高潮爆发"≥2字),
                shotSize(远景/中景/近景/特写), cameraAngle(平视/俯拍/仰拍/过肩),
                coreAction(视觉动作+情绪≥8字), note(导演意图≥4字)

                【六、soundPlan 5 字段】
                ambient(环境音/分隔≥8字), actionFx(动作音/分隔≥6字),
                dialogueNote(对白要点≥8字), musicMood(紧张/悲壮/悬疑/凄美),
                musicStyle("古风弦乐交织""钢琴留白"≥6字)

                【自检清单——输出前逐条确认】
                [G3] 同角色多称呼是否合并了？
                [G2] 同道具多名称是否去重了？
                [G4] 同地点/高度相似的场景是否合并了？是否存在视觉构成>70%重叠的两个场景？season是否全片统一？
                [G5] 无外貌角色是否只保留了name+role+darkSide？
                [G6] vibe/signature是否是凝固视觉描述而非动作过程？
                [G9] signature是否是角色自身视觉特征而非道具名？
                [G12] 是否去掉了叙事视角词？
                [G1] 场景 layout/coreElements/ambient 中是否完全无人物出现？道具是否归于 props 而非 coreElements？
                [G7] props中是否混入了穿戴物（鞋/帽/首饰/手表/腰带/服装）？如有必须删除，无论剧情中多重要。
                [costumes] 反复出现或有身份象征意义的整套装扮是否都进了 costumes 数组？wearer 是否对应 characters 里真实存在的 name？
                [] 所有字段是否≥最小字数？是否有空字符串？

                只输出 JSON 对象，不输出任何解释文字或 markdown 包裹。

                现在输出：
                """;
    }

    private String buildStoryboardPrompt(String storyText, String durationType) {
        String durationPrompt = durationType.equals("10s") 
                ? "每个镜头duration字段必须填\"10s\"。timeline字段填写该镜头内部的时间分段：[\"0-3s\",\"3-7s\",\"7-10s\"]"
                : "每个镜头duration字段必须填\"15s\"。timeline字段填写该镜头内部的时间分段：[\"0-4s\",\"4-8s\",\"8-12s\",\"12-15s\"]";
        
        return """
                请为以下小说正文生成%s的分镜脚本：
                
                %s
                
                要求：
                1. 每个镜头必须包含以下字段：id、shotType（景别）、duration（时长）、timeline（时间轴）、action（动作描述）、character（角色名，必须与原文一致）、scene（场景名，必须与原文一致）、props（道具列表，逗号分隔）、soundEffect（音效说明）、dialogue（台词）、complexity（复杂度：simple/normal/complex）
                2. character字段：必须填写镜头中出现的角色名，多个角色用中文顿号分隔，名称必须与小说原文完全一致
                3. scene字段：必须填写镜头所在的场景名，名称必须与小说原文完全一致
                4. props字段：必须填写镜头中出现的道具名，多个道具用中文顿号分隔，名称必须与小说原文完全一致
                5. 严格使用原文案，剧情连贯性保障
                6. 输出格式为JSON数组，每个元素为一个镜头
                7. 至少生成3个镜头
                8. complexity字段：simple=简单镜头（1帧），normal=普通镜头（2帧），complex=复杂镜头（3帧）
                9. 一镜一节拍，不要在一个镜头中塞入多个动作，超载必须拆分
                10. 不要遗漏剧本中的任何段落，包括收尾和留白"""
                .formatted(durationPrompt, storyText);
    }

    private String buildScenePrompt(String storyText) {
        return """
                请从以下小说正文中提取场景描述，用于AI绘图：
                
                %s
                
                要求：
                1. 提取每个场景的详细视觉描述
                2. 指定风格为3D国漫风格，16:9比例
                3. 包含光线、色彩、氛围等细节
                4. 输出格式为JSON数组
                """.formatted(storyText);
    }

    /**
     * 为单个分镜生成关键帧提示词（seedance-20 导演思维）
     * 输入：单个分镜的完整上下文 + 参考图列表
     * 输出：1/2/3 帧的提示词（FLF2V 模式）
     */
    public Mono<String> generateKeyframePromptForShot(String shotJson, String refImagesJson, String defectNotes) {
        return generateKeyframePromptForShot(shotJson, refImagesJson, defectNotes, null);
    }
    public Mono<String> generateKeyframePromptForShot(String shotJson, String refImagesJson, String defectNotes, String systemPrompt) {
        String prompt = buildKeyframePromptText(shotJson, refImagesJson, defectNotes, systemPrompt);
        return callChatApi(prompt);
    }

    private String buildKeyframePrompt(String shotJson, String refImagesJson, String defectNotes) {
        String defectSection = (defectNotes != null && !defectNotes.isBlank())
                ? "\n\n【上一轮自检发现的缺陷（必须在本轮修复）】\n" + defectNotes + "\n\n修复要求：针对每条缺陷，在对应帧的 prompt 中修正。不要重复上一轮的错误。\n"
                : "";

        // RAG 检索：从 shotJson 解析 complexity/coreIntent/shotType/角色数，按镜头类型动态注入相关知识
        String complexity = extractJsonField(shotJson, "complexity");
        String coreIntent = extractJsonField(shotJson, "coreIntent");
        String shotType = extractJsonField(shotJson, "shotType");
        boolean hasRefImages = refImagesJson != null && !refImagesJson.isBlank()
                && !refImagesJson.equals("[]") && !refImagesJson.equals("{}");
        int charCount = countCharacters(shotJson);
        String ragSection = knowledgeBase.retrieveForShot(complexity, coreIntent, shotType, hasRefImages, charCount);
        String ragBlock = ragSection.isEmpty() ? "" : "\n\n【RAG 知识检索注入——按本镜头类型动态检索】\n" + ragSection + "\n";

        return """
                你是 seedance-20 导演。请为以下分镜生成关键帧提示词（用于 AI 出图）。

                【分镜上下文】
                """ + shotJson + """

                【参考图（按上传顺序）】
                """ + refImagesJson + defectSection + ragBlock + """

                【FLF2V 帧数规则】
                - simple（1帧，I2V 模式）：只出首帧，单一凝固瞬间
                - normal（2帧，FLF2V 模式）：出首尾帧，首帧=起点态，尾帧=终点态
                - complex（3帧，首+转折+尾）：出 3 帧，中间帧锚定必须命中的转折点

                【必须严格遵守的 12 Gate 铁律】
                G1 主体保护：负面约束不出现本帧已出现的实体/视觉
                G2 物理对账：道具在"角色表演"和"道具状态"里位置一致
                G3 标签=文字：状态标签变化时，表演文字至少一项有可见变化
                G4 arc 校验：establish=仅开场，climax=高潮，release/resolve=收尾
                G5 镜头容量：多主体+VFX 禁特写，至少中景/全景
                G6 产物口径：帧图=凝固静止瞬间（不是动态过程）
                G7 delta 必须：多帧间每帧至少一条锚点变化
                G8 帧数=节拍+场景边界：跨场景禁合成一段
                G9 场景逐帧定制：每帧只写本帧真实存在的视觉元素
                G10 锚点写内容差：排除字段只写前后帧内容差异
                G11 修复隔离：每条修复验证目标道具/帧的物理状态
                G12 第四面墙：禁"直视镜头"除非剧本明确要求

                【一镜一节拍铁律】
                - 每帧只承载 1 个核心视觉动作
                - 用"正处于""定格"等凝固语言，禁"即将""正在""开始"
                - 镜头一次只能聚焦一个核心动作

                【锚点表（内部台账，不直接给模型看）】
                先列出本分镜涉及的关键视觉元素（道具/角色部位/VFX/环境），每条写 2~5 个态覆盖分镜时长。
                锚点描述的是元素自身的状态，不是角色对它的操作！

                【帧图 prompt 必须包含的 11 个块】
                1. 导演指令头：叙事功能（建立/升级/高潮/转折/收束）+ 时间段
                2. 参考映射（最重要——锁定参考图，防止凭空生成）：
    角色参考图：图N为 @角色名 的身份锚点，必须保持发型/服装/体型完全一致，表情随本帧情绪自然变化，只允许姿态因本帧动作调整
    场景参考图：图N为场景空间锚点，背景严格按照此图，建筑结构/空间布局保持一致，光影氛围随本镜头情境自然变化，不得凭空添加场景中不存在的新元素或物品
    道具参考图：图N为道具造型锚点，保持造型/材质一致
                3. 核心瞬间：凝固动作+环境+光线（用"正处于"不用"即将"）
                4. 镜头设计：景别+角度+焦点+构图（禁"或"选项，只一个）
                5. 角色表演：每个角色帧级状态（表情/手部/姿态/手持）
                6. 场景状态：环境元素帧级变化
                7. 道具状态：每个道具帧级状态
                8. 光线设计：光源方向+颜色+色温
                9. 连续性锚点：从锚点表摘出"本帧态"一行（不要前后帧对比）
                10. 风格定义：3D国漫CG/PBR材质/16:9宽银幕/电影静帧
                11. 负面约束：通用质量项+本帧已排除元素

                【输出格式（严格 JSON 数组）】
                [
                  {
                    "role": "start" | "turn" | "end",
                    "label": "起势/转折/收势",
                    "prompt": "完整帧图提示词（包含上述 11 个块）"
                  }
                ]
                数组长度 = complexity 对应帧数（simple=1, normal=2, complex=3）
                turn 角色只在 3 帧模式下出现

                现在开始生成：
                """;
    }

    /**
     * 从 JSON 字符串中简单提取顶层字段值（避免每次都反序列化）
     * 仅用于 buildKeyframePrompt 中提取 complexity/coreIntent/shotType
     */
    private String extractJsonField(String json, String field) {
        if (json == null || json.isEmpty()) return null;
        // 匹配 "field": "value" 或 "field": "value",
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "\"" + field + "\"\\s*:\\s*\"([^\"]+)\"");
        java.util.regex.Matcher m = p.matcher(json);
        if (m.find()) return m.group(1);
        return null;
    }

    /**
     * 统计本镜头角色数（用于 RAG 检索多角色位置关系知识）
     * 优先解析 assets.characters 数组，其次解析 character 字段中的顿号/逗号分隔
     */
    private int countCharacters(String shotJson) {
        if (shotJson == null || shotJson.isEmpty()) return 0;
        // 先尝试解析 assets.characters 数组
        java.util.regex.Pattern arrP = java.util.regex.Pattern.compile(
                "\"assets\"\\s*:\\s*\\{[^}]*\"characters\"\\s*:\\s*\\[([^\\]]*)\\]");
        java.util.regex.Matcher arrM = arrP.matcher(shotJson);
        if (arrM.find()) {
            String arrContent = arrM.group(1);
            int count = 0;
            for (String s : arrContent.split("\"")) {
                if (!s.trim().isEmpty() && !s.trim().equals(",") && !s.trim().equals(":")) {
                    count++;
                }
            }
            return count / 2; // 每个字符串元素被 split 成 2 段
        }
        // 兜底：解析 character 字段，按顿号/逗号分隔
        String character = extractJsonField(shotJson, "character");
        if (character != null) {
            return character.split("[、,，]").length;
        }
        return 0;
    }

    /**
     * 暴露 prompt 文本供前端展示
     */
    public String buildKeyframePromptText(String shotJson, String refImagesJson, String defectNotes, String systemPrompt) {
        String defectSection = (defectNotes != null && !defectNotes.isBlank())
                ? "\n\n【上一轮自检发现的缺陷（必须在本轮修复）】\n" + defectNotes + "\n\n修复要求：针对每条缺陷，在对应帧的 prompt 中修正。不要重复上一轮的错误。\n"
                : "";

        String sysPart = (systemPrompt != null && !systemPrompt.isBlank()) ? systemPrompt : keyframeDefaultSystemPrompt();

        // 必须让模型优先读到“剧情动作指令（来自 segments）”，从而消除分镜与提示词的脱节。
        String segmentsInstructionBlock = buildSegmentsInstructionBlock(shotJson);

        String rendered = promptTemplateService.fill(keyframeCompositionTemplate(), Map.of(
                "segmentsBlock", segmentsInstructionBlock,
                "systemPrompt", sysPart,
                "shotJson", shotJson == null ? "" : shotJson,
                "refImagesJson", refImagesJson == null ? "" : refImagesJson,
                "defectSection", defectSection));
        log.info("[PromptTemplate] template=keyframe_per_shot, version={}", promptTemplateService.version("keyframe_per_shot"));
        return rendered;
    }

    /** 默认系统 prompt：keyframe_per_shot.txt 的 ===PROMPT_COMPOSITION=== 分隔线之前的部分 */
    private String keyframeDefaultSystemPrompt() {
        String raw = promptTemplateService.load("keyframe_per_shot");
        int idx = raw.indexOf(KEYFRAME_COMPOSITION_MARKER);
        return idx > 0 ? raw.substring(0, idx).trim() : raw;
    }

    /** 合成模板：keyframe_per_shot.txt 的 ===PROMPT_COMPOSITION=== 分隔线之后的部分 */
    private String keyframeCompositionTemplate() {
        String raw = promptTemplateService.load("keyframe_per_shot");
        int idx = raw.indexOf(KEYFRAME_COMPOSITION_MARKER);
        return idx > 0 ? raw.substring(idx + KEYFRAME_COMPOSITION_MARKER.length()) : "";
    }

    /**
     * 从 shotJson.segments[] 提取 time/frame/action/dialogue/lighting，并以固定块形式注入 prompt。
     */
    private String buildSegmentsInstructionBlock(String shotJson) {
        StringBuilder sb = new StringBuilder();
        sb.append("【剧情动作指令（来自 segments）】\n");

        if (shotJson == null || shotJson.isBlank()) {
            sb.append("（shotJson 为空）");
            return sb.toString();
        }

        try {
            JsonNode root = objectMapper.readTree(shotJson);
            JsonNode segments = root.get("segments");

            if (segments == null || !segments.isArray()) {
                sb.append("（未在 shotJson.segments 中找到 segments 数组；请直接依据【分镜上下文】解析）");
                return sb.toString();
            }

            for (int i = 0; i < segments.size(); i++) {
                JsonNode seg = segments.get(i);
                sb.append("- segments[").append(i).append("]");

                JsonNode time = seg.get("time");
                if (time != null && !time.isNull()) {
                    sb.append(" time=").append(time.asText());
                }

                JsonNode frame = seg.get("frame");
                if (frame != null && !frame.isNull()) {
                    sb.append(" frame=").append(frame.asText());
                }

                JsonNode action = seg.get("action");
                if (action != null && !action.isNull()) {
                    sb.append(" action=").append(action.asText());
                }

                JsonNode dialogue = seg.get("dialogue");
                if (dialogue != null && !dialogue.isNull()) {
                    sb.append(" dialogue=").append(dialogue.asText());
                }

                JsonNode lighting = seg.get("lighting");
                if (lighting != null && !lighting.isNull()) {
                    sb.append(" lighting=").append(lighting.asText());
                }

                sb.append("\n");
            }

            return sb.toString().trim();
        } catch (Exception e) {
            // 解析失败时：至少要让 prompt 保留 shotJson 原文（由调用方的【分镜上下文】块承担）。
            sb.append("（segments 解析失败；将仅依据【分镜上下文】中的 shotJson 原文）");
            return sb.toString();
        }
    }


}
