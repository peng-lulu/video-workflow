package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 magpie 网关客户端（OpenAI 兼容，默认 127.0.0.1:3425）。
 * 文本：/v1/chat/completions；生图：/v1/images/generations；视频：/v1/videos（提交/轮询/下载）。
 */
@Component
public class MagpieClient {

    private static final Logger log = LoggerFactory.getLogger(MagpieClient.class);
    private final WebClient webClient;
    private final ObjectMapper objectMapper;

    @Value("${magpie.base-url:http://127.0.0.1:3425}")
    private String baseUrl;

    @Value("${magpie.text-model:subq/subq-savant-latest}")
    private String textModel;

    /** 文本生成 max_tokens（长 JSON 输出必须给足；12-14 默认 3000 不够 14 镜分镜） */
    @Value("${magpie.chat-max-tokens:16000}")
    private int chatMaxTokens;

    @Value("${magpie.vision-chain:subq/subq-savant-latest,siliconflow/THUDM/GLM-Z1-9B-0414,auto/minimax-m3.1-flash}")
    private String visionChain;

    @Value("${magpie.image-model:teleai-maas/Xing-Image2.0}")
    private String defaultImageModel;

    @Value("${magpie.video-model:teleai-maas/Xing-Video2.1}")
    private String defaultVideoModel;

    @Value("${magpie.speech-model:minimax-code/MiniMax-Speech}")
    private String defaultSpeechModel;

    @Value("${magpie.video-daily-limit:10}")
    private int videoDailyLimit;

    // ===== 运行时模型配置（/api/settings/models 读写，立即生效） =====
    public String getTextModel() { return textModel; }
    public void setTextModel(String m) { if (m != null && !m.isBlank()) textModel = m.trim(); }
    public String getVisionChain() { return visionChain; }
    public void setVisionChain(String m) { if (m != null && !m.isBlank()) visionChain = m.trim(); }
    public String getImageModel() { return defaultImageModel; }
    public void setImageModel(String m) { if (m != null && !m.isBlank()) defaultImageModel = m.trim(); }
    public String getVideoModel() { return defaultVideoModel; }
    public void setVideoModel(String m) { if (m != null && !m.isBlank()) defaultVideoModel = m.trim(); }
    public String getSpeechModel() { return defaultSpeechModel; }
    public void setSpeechModel(String m) { if (m != null && !m.isBlank()) defaultSpeechModel = m.trim(); }

    public MagpieClient(WebClient webClient, ObjectMapper objectMapper) {
        this.webClient = webClient;
        this.objectMapper = objectMapper;
    }

    public String getBaseUrl() { return baseUrl; }
    public String getDefaultImageModel() { return defaultImageModel; }
    public String getDefaultVideoModel() { return defaultVideoModel; }

    /** 网关模型清单（原样透传 JSON） */
    public Mono<String> listModels() {
        return webClient.get().uri(baseUrl + "/v1/models")
                .retrieve().bodyToMono(String.class)
                .timeout(Duration.ofSeconds(20));
    }

    /** 文本生成：model 为网关内模型 id（如 doubao/qwen3-8-max） */
    public Mono<String> chat(String prompt, String modelId) {
        return chat(prompt, modelId, chatMaxTokens);
    }

    /**
     * 文本生成（可指定 max_tokens）。
     * ⚠️ 12-14 实测：不传 max_tokens 时，推理型模型输出长 JSON（分镜 14 镜）会
     * finish_reason=length → content 为空 → 下游解析失败。必须给足预算。
     */
    public Mono<String> chat(String prompt, String modelId, int maxTokens) {
        Map<String, Object> body = Map.of(
                "model", modelId,
                "messages", new Object[]{Map.of("role", "user", "content", prompt)},
                "max_tokens", maxTokens);
        log.info("[Magpie] chat model={}, promptLen={}, maxTokens={}", modelId, prompt.length(), maxTokens);
        return webClient.post().uri(baseUrl + "/v1/chat/completions")
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .retrieve().bodyToMono(String.class)
                .timeout(Duration.ofSeconds(600))
                .map(json -> {
                    try {
                        JsonNode n = objectMapper.readTree(json);
                        JsonNode choice = n.path("choices").path(0);
                        JsonNode c = choice.path("message").path("content");
                        if (c.isMissingNode() || c.isNull() || c.asText().isBlank()) {
                            String fr = choice.path("finish_reason").asText("");
                            String reasoning = choice.path("message").path("reasoning_content").asText("");
                            log.warn("[Magpie] 空 content：model={}, finish_reason={}, reasoningLen={}, rawHead={}",
                                    modelId, fr, reasoning.length(),
                                    json == null ? "null" : json.substring(0, Math.min(300, json.length())));
                            // 推理型模型把预算烧在 reasoning 上时，正文可能为空 → 抛错让上层换模型/重试
                            throw new RuntimeException("magpie 返回空内容（finish_reason=" + fr + "）");
                        }
                        return c.asText();
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new RuntimeException("magpie 返回解析失败: " + e.getMessage());
                    }
                });
    }

    /**
     * 视觉理解（多图 + 文本）：图片按顺序转 base64 data URL 塞进 OpenAI 兼容的 content 数组。
     * 按 magpie.vision-chain 逐个模型试（subq/subq-savant-1.4 → auto/minimax-m3.1-flash → auto/glm-5.4），
     * 第一个成功的即返回；全链失败才抛错，错误信息里带上每个模型的失败原因。
     */
    public String chatVision(List<Path> images, String prompt) {
        List<String> chain = new ArrayList<>();
        for (String m : visionChain.split(",")) if (!m.isBlank()) chain.add(m.trim());
        if (chain.isEmpty()) chain.add(textModel);
        List<String> errors = new ArrayList<>();
        for (String model : chain) {
            try {
                return chatVision(images, prompt, model);
            } catch (Exception e) {
                errors.add(model + ": " + e.getMessage());
                log.warn("[Magpie] vision 失败 model={} err={}", model, e.getMessage());
            }
        }
        throw new RuntimeException("视觉链全部失败（" + errors + "）");
    }

    /** 视觉理解单模型版本：不降级，失败直接抛错 */
    public String chatVision(List<Path> images, String prompt, String modelId) {
        String model = (modelId == null || modelId.isBlank()) ? textModel : modelId;
        List<Object> content = new ArrayList<>();
        content.add(Map.of("type", "text", "text", prompt));
        for (Path p : images) {
            try {
                String b64 = java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(p));
                content.add(Map.of("type", "image_url",
                        "image_url", Map.of("url", "data:" + mimeOf(p) + ";base64," + b64)));
            } catch (Exception e) {
                throw new RuntimeException("读图失败 " + p.getFileName() + ": " + e.getMessage());
            }
        }
        Map<String, Object> body = Map.of(
                "model", model,
                "messages", new Object[]{Map.of("role", "user", "content", content)},
                // 推理型模型会先烧 reasoning token：给足预算，避免正文还没开始就 finish_reason=length
                "max_tokens", 3000);
        log.info("[Magpie] vision model={}, images={}, promptLen={}", model, images.size(), prompt.length());
        String json = webClient.post().uri(baseUrl + "/v1/chat/completions")
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .retrieve().bodyToMono(String.class)
                .timeout(Duration.ofSeconds(300))
                .block();
        try {
            JsonNode n = objectMapper.readTree(json == null ? "{}" : json);
            JsonNode c = n.path("choices").path(0).path("message").path("content");
            if (c.isMissingNode() || c.isNull()) throw new RuntimeException("空响应: " + json);
            return c.asText();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("magpie 视觉返回解析失败: " + e.getMessage());
        }
    }

    /** 图片 MIME（data URL 前缀用） */
    private static String mimeOf(Path p) {
        String n = p.getFileName().toString().toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    /** 文生图（t2i）：magpie 返回公网 url，这里下载落盘到 outputDir，返回 /media/xing-image/<文件名> */
    public Mono<String> generateImage(String prompt, String size, String modelId, String outputDir) {
        String m = (modelId == null || modelId.isBlank()) ? defaultImageModel : modelId;
        Map<String, Object> body = Map.of("model", m, "prompt", prompt, "n", 1, "size", size == null ? "1024x576" : size);
        log.info("[Magpie] image model={}, size={}, promptLen={}", m, size, prompt.length());
        return webClient.post().uri(baseUrl + "/v1/images/generations")
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .retrieve().bodyToMono(String.class)
                .timeout(Duration.ofSeconds(180))
                .flatMap(json -> Mono.fromCallable(() -> {
                    JsonNode n = objectMapper.readTree(json);
                    JsonNode u = n.path("data").path(0).path("url");
                    if (u.isMissingNode() || u.isNull()) throw new RuntimeException("magpie 生图无 url: " + json.substring(0, Math.min(200, json.length())));
                    byte[] img = webClient.get().uri(u.asText()).retrieve().bodyToMono(byte[].class)
                            .timeout(Duration.ofSeconds(120)).block();
                    if (img == null || img.length == 0) throw new RuntimeException("magpie 生图下载为空");
                    Path dir = Path.of(outputDir);
                    Files.createDirectories(dir);
                    String name = "xing_" + System.currentTimeMillis() + ".jpg";
                    Files.write(dir.resolve(name), img);
                    log.info("[Magpie] image saved {}/{} ({} bytes)", outputDir, name, img.length);
                    return "/media/xing-image/" + name;
                }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()));
    }

    /**
     * 语音模型 id 列表（/v1/models?kind=speech）。
     *
     * 默认 /v1/models 只列文本/图像/视频模型，语音模型要走 kind=speech 才看得到；
     * 网关没有语音能力时返回空列表，由调用方决定回退策略。
     */
    public List<String> speechModelIds() {
        String json = webClient.get().uri(baseUrl + "/v1/models?kind=speech")
                .retrieve().bodyToMono(String.class)
                .timeout(Duration.ofSeconds(20)).block();
        List<String> ids = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(json == null ? "{}" : json);
            JsonNode data = root.isArray() ? root : root.path("data");
            for (JsonNode m : data) {
                String id = m.path("id").asText("");
                if (!id.isBlank()) ids.add(id);
            }
        } catch (Exception e) {
            log.warn("[Magpie] 语音模型清单解析失败: {}", e.getMessage());
        }
        return ids;
    }

    /** 语音合成：/v1/audio/speech（OpenAI 兼容），返回音频字节（默认 mp3）。 */
    public byte[] speech(String text, String voice, String modelId) {
        String m = (modelId == null || modelId.isBlank()) ? defaultSpeechModel : modelId;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", m);
        body.put("input", text);
        if (voice != null && !voice.isBlank()) body.put("voice", voice.trim());
        log.info("[Magpie] speech model={}, voice={}, textLen={}", m, voice, text.length());
        byte[] audio = webClient.post().uri(baseUrl + "/v1/audio/speech")
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .retrieve().bodyToMono(byte[].class)
                .timeout(Duration.ofSeconds(180)).block();
        if (audio == null || audio.length == 0) throw new RuntimeException("magpie 语音合成返回空");
        return audio;
    }

    /** 视频生成：提交 → 轮询 → 下载到 outputDir，返回本地文件路径。带每日次数限制。 */
    public Mono<String> generateVideo(String prompt, String firstFrameLocal, int seconds, String size, String aspect, String outputDir) {
        java.util.List<String> refs = new java.util.ArrayList<>();
        if (firstFrameLocal != null) refs.add(firstFrameLocal);
        return generateVideoMulti(prompt, refs, seconds, size, aspect, outputDir);
    }

    /** 多参考图版：refs 依次为首帧、角色卡等；input_reference 单张传字符串、多张传数组。 */
    public Mono<String> generateVideoMulti(String prompt, java.util.List<String> refImagesLocal, int seconds, String size, String aspect, String outputDir) {
        return Mono.fromCallable(() -> {
            Path dir = Path.of(outputDir);
            Files.createDirectories(dir);
            checkAndBumpDailyCounter(dir);

            // 官方语义：input_media[] 数组，type=first_frame|last_frame（各最多 1 张），url=媒体地址
            java.util.List<java.util.Map<String, Object>> inputMedia = new java.util.ArrayList<>();
            if (refImagesLocal != null) {
                int idx = 0;
                for (String p : refImagesLocal) {
                    if (idx >= 2) break;
                    if (p != null && Files.exists(Path.of(p))) {
                        byte[] b = Files.readAllBytes(Path.of(p));
                        String uri = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(b);
                        inputMedia.add(java.util.Map.of("type", idx == 0 ? "first_frame" : "last_frame", "url", uri));
                        idx++;
                    }
                }
            }
            java.util.Map<String, Object> body = new java.util.HashMap<>();
            body.put("model", defaultVideoModel);
            body.put("prompt", prompt);
            body.put("seconds", String.valueOf(seconds <= 0 ? 5 : seconds));
            body.put("size", size == null ? "720P" : size);
            body.put("aspect_ratio", aspect == null ? "16:9" : aspect);
            if (!inputMedia.isEmpty()) body.put("input_media", inputMedia);

            String submit = webClient.post().uri(baseUrl + "/v1/videos")
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .retrieve().bodyToMono(String.class)
                    .timeout(Duration.ofSeconds(60))
                    .block();
            JsonNode sn = objectMapper.readTree(submit);
            String id = sn.path("id").asText();
            if (id == null || id.isBlank()) throw new RuntimeException("magpie 视频提交无 id: " + submit);
            log.info("[Magpie] video submitted id={}", id);

            long deadline = System.currentTimeMillis() + 15 * 60 * 1000L;
            String status = "";
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(8000);
                String st = webClient.get().uri(baseUrl + "/v1/videos/" + id)
                        .retrieve().bodyToMono(String.class).timeout(Duration.ofSeconds(30)).block();
                JsonNode n = objectMapper.readTree(st);
                status = n.path("status").asText();
                log.info("[Magpie] video {} status={} progress={}", id, status, n.path("progress").asInt());
                if ("completed".equals(status)) break;
                if ("failed".equals(status) || "cancelled".equals(status)) throw new RuntimeException("magpie 视频失败: " + st);
            }
            if (!"completed".equals(status)) throw new RuntimeException("magpie 视频超时（15分钟）");

            byte[] video = webClient.get().uri(baseUrl + "/v1/videos/" + id + "/content")
                    .retrieve().bodyToMono(byte[].class)
                    .timeout(Duration.ofSeconds(180))
                    .block();
            if (video == null || video.length == 0) throw new RuntimeException("magpie 视频下载为空");
            Path out = dir.resolve("xing_" + System.currentTimeMillis() + ".mp4");
            Files.write(out, video);
            log.info("[Magpie] video saved {} ({} bytes)", out, video.length);
            return out.toString();
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    private void checkAndBumpDailyCounter(Path dir) throws Exception {
        Path f = dir.resolve("_daily_count");
        String today = LocalDate.now().toString();
        int count = 0;
        if (Files.exists(f)) {
            String[] parts = Files.readString(f).trim().split("\\s+");
            if (parts.length == 2 && parts[0].equals(today)) count = Integer.parseInt(parts[1]);
        }
        if (count >= videoDailyLimit) {
            throw new RuntimeException("星辰视频今日测试已达上限 " + videoDailyLimit + " 次（owner 定的纪律），明天再试");
        }
        Files.writeString(f, today + " " + (count + 1));
    }
}
