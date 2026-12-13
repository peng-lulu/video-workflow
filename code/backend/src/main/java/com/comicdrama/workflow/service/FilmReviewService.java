package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 成片审片评估（画布 render 节点的「审片评估」）。
 *
 * 两层评分，缺一层也能出结果：
 *   1 技术检测（确定性）：ffprobe 元数据 + 抽帧 + 画面差异剪辑点，核对时长/分辨率/帧率/音轨；
 *   2 内容评估（模型）：均匀抽帧交给 magpie 视觉链（chatVision）按五个维度打分并给问题清单。
 * 只调用视觉理解，不生图、不生视频，不消耗生图/生视频额度。
 *
 * 输出结构（前端评分卡直接消费）：
 *   {ok, film{}, technical{score,checks[]}, scores[{id,label,weight,score,comment}],
 *    contentScore, total, grade, verdict, summary, issues[], highlights[],
 *    sampledFrames, aiError, elapsedMs, reviewedAt}
 */
@Service
public class FilmReviewService {

    private static final Logger log = LoggerFactory.getLogger(FilmReviewService.class);

    private static final String DEFAULT_FFMPEG = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg.exe";
    private static final String DEFAULT_FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe.exe";
    private static final int SAMPLE_FRAMES = 8;
    private static final double DURATION_TOLERANCE = 1.0;

    /** 评分维度（权重之和 = 1）：与前端评分卡的条目一一对应 */
    private static final List<Dim> DIMENSIONS = List.of(
            new Dim("narrative", "叙事完整", 0.25),
            new Dim("visual", "画面质量", 0.25),
            new Dim("rhythm", "节奏剪辑", 0.20),
            new Dim("consistency", "角色场景一致", 0.20),
            new Dim("prompt_fit", "意图贴合", 0.10)
    );

    private final MediaConfig.MediaDirs mediaDirs;
    private final MagpieClient magpieClient;
    private final ObjectMapper objectMapper;

    public FilmReviewService(MediaConfig.MediaDirs mediaDirs, MagpieClient magpieClient, ObjectMapper objectMapper) {
        this.mediaDirs = mediaDirs;
        this.magpieClient = magpieClient;
        this.objectMapper = objectMapper;
    }

    // ==================== 对外入口 ====================

    /**
     * 审一部成片。
     *
     * @param filmUrl /media/merged/xxx.mp4、绝对路径或 file: URL
     * @param context 可选：expectedDuration / clipCount / shotPrompts / upstreamDigest
     */
    public Map<String, Object> review(String filmUrl, Map<String, Object> context) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> ctx = context == null ? Map.of() : context;
        Path local = resolveLocal(filmUrl);
        if (local == null) throw new IllegalArgumentException("成片文件不存在: " + filmUrl);

        Probe probe;
        try {
            probe = probe(local);
        } catch (Exception e) {
            throw new IllegalStateException("ffprobe 读取成片失败: " + e.getMessage(), e);
        }
        if (probe.duration <= 0 && probe.frames <= 0) {
            throw new IllegalStateException("成片没有可读的视频流: " + local.getFileName());
        }

        Path frameDir = null;
        List<Path> frames = List.of();
        int cuts = -1;
        try {
            frameDir = Files.createTempDirectory("film-review-");
            frames = sampleFrames(local, probe.duration, frameDir);
            cuts = detectSceneCuts(local);
        } catch (Exception e) {
            log.warn("[film-review] 抽帧/剪辑点检测失败: {}", e.getMessage());
        }

        Map<String, Object> technical = technical(probe, frames, cuts, ctx);

        Map<String, Object> ai = null;
        String aiError = null;
        if (!frames.isEmpty()) {
            try {
                ai = askModel(frames, probe, ctx, technical);
            } catch (Exception first) {
                // 视觉链偶发 502 / 截断：用前 4 帧再试一次，仍失败才降级为纯技术检测
                String firstMsg = first.getMessage() == null ? first.getClass().getSimpleName() : first.getMessage();
                log.warn("[film-review] 视觉评估失败，4 帧重试: {}", firstMsg);
                try {
                    ai = askModel(frames.subList(0, Math.min(4, frames.size())), probe, ctx, technical);
                    ai.put("retried", true);
                } catch (Exception second) {
                    String secondMsg = second.getMessage() == null ? second.getClass().getSimpleName() : second.getMessage();
                    aiError = firstMsg + "；重试失败: " + secondMsg;
                    log.warn("[film-review] 视觉评估重试仍失败: {}", secondMsg);
                }
            }
        } else {
            aiError = "没有抽到可用的画面帧";
        }

        int techScore = (int) technical.get("score");
        List<Map<String, Object>> scores = new ArrayList<>();
        double weighted = 0;
        double weightSum = 0;
        Map<String, Integer> aiScores = new LinkedHashMap<>();
        Map<String, String> aiComments = new LinkedHashMap<>();
        if (ai != null && ai.get("scores") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String id = str(m.get("id"));
                Object sc = m.get("score");
                if (id.isBlank() || !(sc instanceof Number n)) continue;
                aiScores.put(id, clamp(n.intValue()));
                aiComments.put(id, str(m.get("comment")));
            }
        }
        for (Dim d : DIMENSIONS) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", d.id());
            row.put("label", d.label());
            row.put("weight", d.weight());
            Integer score = aiScores.get(d.id());
            row.put("score", score);
            row.put("comment", aiComments.getOrDefault(d.id(), ""));
            scores.add(row);
            if (score != null) {
                weighted += score * d.weight();
                weightSum += d.weight();
            }
        }
        Integer contentScore = weightSum > 0 ? (int) Math.round(weighted / weightSum) : null;
        int total = contentScore != null
                ? (int) Math.round(techScore * 0.3 + contentScore * 0.7)
                : techScore;
        total = clamp(total);

        List<Map<String, Object>> issues = new ArrayList<>();
        List<String> highlights = new ArrayList<>();
        String summary = "";
        if (ai != null) {
            if (ai.get("issues") instanceof List<?> l) {
                for (Object o : l) if (o != null) issues.add(normalizeIssue(o));
            }
            if (ai.get("highlights") instanceof List<?> l) {
                for (Object o : l) if (o != null) highlights.add(str(o));
            }
            summary = str(ai.get("summary"));
        }
        issues.addAll(technicalIssues((List<?>) technical.get("checks")));
        if (summary.isBlank()) {
            summary = aiError != null
                    ? "AI 审片不可用，仅完成技术检测：" + aiError
                    : "成片已完成技术检测与视觉评估。";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("film", film(probe, filmUrl, local));
        out.put("technical", technical);
        out.put("scores", scores);
        out.put("contentScore", contentScore);
        out.put("total", total);
        out.put("grade", grade(total));
        out.put("verdict", verdict(total, aiError != null));
        out.put("summary", summary);
        out.put("issues", issues);
        out.put("highlights", highlights);
        out.put("shotCount", Map.of(
                "declared", (int) num(ctx.get("clipCount"), 0),
                "detected", cuts >= 0 ? cuts + 1 : -1));
        out.put("sampledFrames", frames.size());
        out.put("visionChain", magpieClient.getVisionChain());
        out.put("aiError", aiError);
        out.put("elapsedMs", System.currentTimeMillis() - t0);
        out.put("reviewedAt", LocalDateTime.now().toString());
        deleteQuietly(frameDir);
        return out;
    }

    /** 抽帧目录是中间产物：审完即删（模型已经读完图，不占磁盘） */
    private void deleteQuietly(Path dir) {
        if (dir == null) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) {
        }
    }

    // ==================== 技术检测 ====================

    private Map<String, Object> technical(Probe p, List<Path> frames, int cuts, Map<String, Object> ctx) {
        List<Map<String, Object>> checks = new ArrayList<>();
        int score = 100;

        double expected = num(ctx.get("expectedDuration"), 0);
        if (expected > 0) {
            double diff = Math.abs(p.duration - expected);
            boolean pass = diff < DURATION_TOLERANCE;
            checks.add(check("duration", "时长与上游一致", pass,
                    fmt(p.duration) + "s / 预期 " + fmt(expected) + "s",
                    "差值 " + fmt(diff) + "s（容差 " + DURATION_TOLERANCE + "s）"));
            if (!pass) score -= 20;
        } else {
            checks.add(check("duration", "成片时长", true, fmt(p.duration) + "s",
                    "上游没有预期时长，跳过核对"));
        }

        boolean resOk = p.width >= 1280 && p.height >= 720;
        checks.add(check("resolution", "分辨率 ≥ 720p", resOk, p.width + "×" + p.height,
                resOk ? "达到成片标准" : "低于 1280×720，可能模糊"));
        if (!resOk) score -= 25;

        boolean fpsOk = p.fps >= 23.5;
        checks.add(check("fps", "帧率 ≥ 24", fpsOk, fmt(p.fps) + " fps",
                fpsOk ? "帧率正常" : "低于 24fps，运动可能卡顿"));
        if (!fpsOk) score -= 15;

        checks.add(checkInfo("audio", "音轨",
                p.hasAudio ? "有（" + p.audioCodec + "）" : "无（静音成片）",
                p.hasAudio ? "含音轨" : "拼接成片默认静音（ffmpeg -an），需要声音请后期配"));

        boolean framesOk = frames.size() >= Math.min(4, SAMPLE_FRAMES);
        checks.add(check("frames", "抽帧成功", framesOk, frames.size() + " 帧",
                framesOk ? "可用于视觉评估" : "抽帧不足，视觉评估可能不完整"));
        if (!framesOk) score -= 30;

        if (cuts >= 0) {
            int detected = cuts + 1;
            int declared = (int) num(ctx.get("clipCount"), 0);
            checks.add(checkInfo("cuts", "剪辑点", "检测到 " + detected + " 个镜头"
                            + (declared > 0 ? " / 上游 " + declared + " 段" : ""),
                    "按画面差异检测（阈值 0.3），相近镜头可能被合并"));
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("score", Math.max(0, score));
        m.put("checks", checks);
        return m;
    }

    /** 技术项里不合格的检查转成问题条目（与 AI 问题同一个卡片样式） */
    private List<Map<String, Object>> technicalIssues(List<?> checks) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : checks) {
            if (!(o instanceof Map<?, ?> c)) continue;
            if (Boolean.TRUE.equals(c.get("pass")) || Boolean.TRUE.equals(c.get("info"))) continue;
            Map<String, Object> issue = new LinkedHashMap<>();
            issue.put("severity", "medium");
            issue.put("title", str(c.get("label")));
            issue.put("detail", str(c.get("value")) + " · " + str(c.get("detail")));
            issue.put("suggestion", "检查上游片段与拼接参数后重跑");
            issue.put("source", "technical");
            out.add(issue);
        }
        return out;
    }

    // ==================== 视觉评估 ====================

    private Map<String, Object> askModel(List<Path> frames, Probe p, Map<String, Object> ctx,
                                         Map<String, Object> technical) {
        String prompt = buildPrompt(frames.size(), p, ctx, technical);
        String raw = magpieClient.chatVision(frames, prompt);
        if (raw == null || raw.isBlank()) throw new IllegalStateException("视觉模型返回空");
        JsonNode json = parseJsonObject(raw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scores", objectMapper.convertValue(json.path("scores"), Object.class));
        out.put("summary", json.path("summary").asText(""));
        out.put("issues", objectMapper.convertValue(json.path("issues"), Object.class));
        out.put("highlights", objectMapper.convertValue(json.path("highlights"), Object.class));
        return out;
    }

    private String buildPrompt(int frameCount, Probe p, Map<String, Object> ctx, Map<String, Object> technical) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是资深短片审片人。下面是一部 AI 生成的短剧成片，按时间顺序均匀抽取了 ")
                .append(frameCount).append(" 帧画面。请只根据这些帧与给出的创作意图审片。\n\n");
        sb.append("【成片信息】时长 ").append(fmt(p.duration)).append("s · ")
                .append(p.width).append("×").append(p.height).append(" · ")
                .append(fmt(p.fps)).append("fps · ")
                .append(p.hasAudio ? "有音轨" : "无音轨").append(" · 技术分 ")
                .append(technical.get("score")).append("/100\n");
        int declared = (int) num(ctx.get("clipCount"), 0);
        if (declared > 0) sb.append("【计划镜头】").append(declared).append(" 段\n");
        double expected = num(ctx.get("expectedDuration"), 0);
        if (expected > 0) sb.append("【计划时长】").append(fmt(expected)).append("s\n");

        List<?> prompts = ctx.get("shotPrompts") instanceof List<?> l ? l : List.of();
        if (!prompts.isEmpty()) {
            sb.append("\n【分镜提示词（创作意图）】\n");
            for (int i = 0; i < Math.min(prompts.size(), 12); i++) {
                sb.append(i + 1).append(". ").append(tail(str(prompts.get(i)), 180)).append("\n");
            }
        }
        String digest = str(ctx.get("upstreamDigest"));
        if (!digest.isBlank()) {
            sb.append("\n【上游摘要】\n").append(tail(digest, 1200)).append("\n");
        }

        sb.append("\n【评分维度】每项 0-100 整数，必须给出：\n")
                .append("- narrative 叙事完整：起承转合是否清楚，镜头能否讲明白故事\n")
                .append("- visual 画面质量：构图、光线、清晰度、有无崩坏/变形/糊脸\n")
                .append("- rhythm 节奏剪辑：镜头长短、转场、有无拖沓或跳切\n")
                .append("- consistency 角色场景一致：人物外观/服装/场景跨镜是否稳定\n")
                .append("- prompt_fit 意图贴合：画面与分镜提示词/剧情的吻合度\n\n")
                .append("【硬要求】\n")
                .append("- 只输出一个 JSON 对象：第一个字符必须是 {，最后一个字符必须是 }，不要代码块、不要解释。\n")
                .append("- 结构严格为：{\"scores\":[{\"id\":\"narrative\",\"score\":0,\"comment\":\"不超过30字\"},")
                .append("{\"id\":\"visual\",\"score\":0,\"comment\":\"\"},{\"id\":\"rhythm\",\"score\":0,\"comment\":\"\"},")
                .append("{\"id\":\"consistency\",\"score\":0,\"comment\":\"\"},{\"id\":\"prompt_fit\",\"score\":0,\"comment\":\"\"}],")
                .append("\"summary\":\"不超过80字总评\",")
                .append("\"issues\":[{\"severity\":\"high|medium|low\",\"title\":\"问题标题\",\"detail\":\"具体表现\",\"suggestion\":\"怎么改\"}],")
                .append("\"highlights\":[\"最多3条亮点\"]}\n")
                .append("- 评分要有区分度，不要一律 85；有明显问题的维度必须低于 70。问题最多 5 条，按严重度排序。\n");
        return sb.toString();
    }

    private JsonNode parseJsonObject(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceAll("(?s)^```[a-zA-Z]*\\s*", "").replaceAll("(?s)\\s*```$", "").trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) throw new IllegalStateException("模型输出不是 JSON: " + tail(s, 120));
        try {
            return objectMapper.readTree(s.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalStateException("模型 JSON 解析失败: " + e.getMessage());
        }
    }

    // ==================== 媒体工具 ====================

    private Path resolveLocal(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.trim().replace('\\', '/');
        if (u.startsWith("file:")) {
            try {
                Path p = Path.of(java.net.URI.create(u));
                if (Files.exists(p)) return p;
            } catch (Exception ignored) {
            }
        }
        int mi = u.indexOf("/media/");
        if (mi >= 0) {
            String rest = u.substring(mi + "/media/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                Path p = mediaDirs.getBase().resolve(rest.substring(0, slash)).resolve(rest.substring(slash + 1));
                if (Files.exists(p)) return p;
            }
        }
        try {
            Path p = Path.of(u);
            if (Files.exists(p)) return p;
        } catch (Exception ignored) {
        }
        Path merged = mediaDirs.getMerged().resolve(u);
        return Files.exists(merged) ? merged : null;
    }

    private Probe probe(Path file) throws Exception {
        String out = run(List.of(ffprobe(), "-v", "error", "-print_format", "json",
                "-show_format", "-show_streams", file.toString()), 60);
        JsonNode j = objectMapper.readTree(out);
        Probe p = new Probe();
        JsonNode fmt = j.path("format");
        p.duration = fmt.path("duration").asDouble(0);
        p.sizeBytes = fmt.path("size").asLong(0);
        p.bitRate = fmt.path("bit_rate").asLong(0);
        p.format = fmt.path("format_name").asText("");
        for (JsonNode s : j.path("streams")) {
            String type = s.path("codec_type").asText();
            if ("video".equals(type) && p.width == 0) {
                p.width = s.path("width").asInt(0);
                p.height = s.path("height").asInt(0);
                p.codec = s.path("codec_name").asText("");
                p.fps = parseRate(s.path("avg_frame_rate").asText(s.path("r_frame_rate").asText("")));
                p.frames = s.path("nb_frames").asInt(0);
                if (p.duration <= 0) p.duration = s.path("duration").asDouble(0);
                if (p.bitRate <= 0) p.bitRate = s.path("bit_rate").asLong(0);
            } else if ("audio".equals(type)) {
                p.hasAudio = true;
                p.audioCodec = s.path("codec_name").asText("");
            }
        }
        return p;
    }

    private List<Path> sampleFrames(Path film, double duration, Path dir) throws Exception {
        double fps = duration > SAMPLE_FRAMES ? SAMPLE_FRAMES / duration : 1.0;
        String vf = String.format(Locale.US, "fps=%.4f,scale=640:-2", fps);
        try {
            run(List.of(ffmpeg(), "-y", "-i", film.toString(), "-vf", vf,
                    "-frames:v", String.valueOf(SAMPLE_FRAMES), "-q:v", "3",
                    dir.resolve("f_%03d.jpg").toString()), 120);
        } catch (Exception e) {
            // 部分成片首帧异常时 ffmpeg 仍可能写出了几帧：以目录里实际存在的帧为准
            log.warn("[film-review] 抽帧命令返回异常（按已生成帧继续）: {}", tail(e.getMessage(), 160));
        }
        try (var stream = Files.list(dir)) {
            return stream.filter(f -> f.getFileName().toString().endsWith(".jpg"))
                    .sorted(Comparator.comparing(f -> f.getFileName().toString()))
                    .collect(Collectors.toList());
        }
    }

    /** 画面差异 > 0.3 记一个剪辑点；失败返回 -1（不影响评分主体） */
    private int detectSceneCuts(Path film) {
        try {
            String out = run(List.of(ffmpeg(), "-i", film.toString(),
                    "-filter:v", "select='gt(scene,0.3)',metadata=print",
                    "-an", "-f", "null", "-"), 120);
            int count = 0;
            int idx = -1;
            while ((idx = out.indexOf("pts_time:", idx + 1)) >= 0) count++;
            return count;
        } catch (Exception e) {
            log.warn("[film-review] 剪辑点检测失败: {}", tail(e.getMessage(), 160));
            return -1;
        }
    }

    private String run(List<String> cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("命令超时(" + timeoutSec + "s)");
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("命令失败(" + p.exitValue() + "): " + tail(out, 400));
        }
        return out;
    }

    private static String ffmpeg() {
        String env = System.getenv("APP_FFMPEG");
        if (env != null && !env.isBlank() && Files.exists(Path.of(env))) return env;
        return Files.exists(Path.of(DEFAULT_FFMPEG)) ? DEFAULT_FFMPEG : "ffmpeg";
    }

    private static String ffprobe() {
        String env = System.getenv("APP_FFPROBE");
        if (env != null && !env.isBlank() && Files.exists(Path.of(env))) return env;
        return Files.exists(Path.of(DEFAULT_FFPROBE)) ? DEFAULT_FFPROBE : "ffprobe";
    }

    // ==================== 小工具 ====================

    private Map<String, Object> film(Probe p, String url, Path local) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", url);
        m.put("file", local.getFileName().toString());
        m.put("duration", round2(p.duration));
        m.put("width", p.width);
        m.put("height", p.height);
        m.put("fps", round2(p.fps));
        m.put("videoCodec", p.codec);
        m.put("hasAudio", p.hasAudio);
        m.put("audioCodec", p.audioCodec);
        m.put("bitrateKbps", p.bitRate > 0 ? Math.round(p.bitRate / 1000.0) : 0);
        m.put("sizeMB", round2(p.sizeBytes / 1024.0 / 1024.0));
        return m;
    }

    private static Map<String, Object> check(String id, String label, boolean pass, String value, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        m.put("pass", pass);
        m.put("value", value);
        m.put("detail", detail);
        return m;
    }

    private static Map<String, Object> checkInfo(String id, String label, String value, String detail) {
        Map<String, Object> m = check(id, label, true, value, detail);
        m.put("info", true);
        return m;
    }

    /** 模型可能按约束返回对象，也可能偷懒返回一句话：两种都收成同一张问题卡 */
    private static Map<String, Object> normalizeIssue(Object o) {
        Map<String, Object> issue = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> m) {
            String severity = str(m.get("severity")).toLowerCase(Locale.ROOT);
            if (!severity.equals("high") && !severity.equals("medium") && !severity.equals("low")) severity = "medium";
            issue.put("severity", severity);
            issue.put("title", str(m.get("title")));
            issue.put("detail", str(m.get("detail")));
            issue.put("suggestion", str(m.get("suggestion")));
        } else {
            issue.put("severity", "medium");
            issue.put("title", str(o));
            issue.put("detail", "");
            issue.put("suggestion", "");
        }
        issue.put("source", "ai");
        return issue;
    }

    private static String grade(int total) {
        if (total >= 90) return "A";
        if (total >= 80) return "B";
        if (total >= 70) return "C";
        if (total >= 60) return "D";
        return "E";
    }

    private static String verdict(int total, boolean aiUnavailable) {
        String base;
        if (total >= 90) base = "优秀，可直接发布";
        else if (total >= 80) base = "良好，小修后可发布";
        else if (total >= 70) base = "合格，建议按问题清单返工";
        else if (total >= 60) base = "勉强，必须返工";
        else base = "不合格，建议重做";
        return aiUnavailable ? base + "（仅技术分）" : base;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static double parseRate(String rate) {
        try {
            int slash = rate.indexOf('/');
            if (slash > 0) {
                double den = Double.parseDouble(rate.substring(slash + 1));
                return den == 0 ? 0 : Double.parseDouble(rate.substring(0, slash)) / den;
            }
            return Double.parseDouble(rate);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.2f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static double num(Object o, double dflt) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Exception e) {
            return dflt;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String tail(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(s.length() - n);
    }

    // ==================== 内部数据 ====================

    private record Dim(String id, String label, double weight) {
    }

    private static final class Probe {
        double duration;
        long sizeBytes;
        long bitRate;
        String format = "";
        int width;
        int height;
        double fps;
        int frames;
        String codec = "";
        boolean hasAudio;
        String audioCodec = "";
    }
}
