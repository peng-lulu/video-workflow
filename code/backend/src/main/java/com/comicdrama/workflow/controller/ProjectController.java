
package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.entity.Project;
import com.comicdrama.workflow.repository.ProjectRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private static final String FFMPEG = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg.exe";
    private static final String FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe.exe";

    private final ProjectRepository projectRepository;
    private final ObjectMapper objectMapper;
    private final com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs;
    private final com.comicdrama.workflow.client.MagpieClient magpieClient;
    private final com.comicdrama.workflow.service.FilmReviewService filmReviewService;

    /** 老李 director skill 的提示词目录（独立模式分镜生成用；不存在时用内置兜底提示） */
    private static final String DIRECTOR_SKILL = "D:/AgentDirs/.agents/skills/manju-laoli-skill/short-drama-director/SKILL.md";

    @GetMapping
    public ResponseEntity<java.util.List<Project>> getAllProjects() {
        return ResponseEntity.ok(projectRepository.findAllByOrderByUpdatedAtDesc());
    }

    @GetMapping("/{id}")
    public ResponseEntity<Project> getProjectById(@PathVariable Long id) {
        return projectRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public ResponseEntity<Project> createProject(@RequestBody ProjectRequest req) {
        Project project = new Project();
        project.setName(req.getName());
        project.setDescription(req.getDescription() != null ? req.getDescription() : "");
        if (req.getCurrentStep() != null) {
            project.setCurrentStep(req.getCurrentStep());
        }
        project.setStoryContent(req.getStoryContent());
        project.setAssetsData(req.getAssetsData());
        project.setStoryboardData(req.getStoryboardData());
        project.setVideoData(req.getVideoData());
        project.setImageData(req.getImageData());
        project.setLibraryData(req.getLibraryData());
        project.setRequirementData(req.getRequirementData());
        project.setCanvasData(req.getCanvasData());
        project.setSeriesId(req.getSeriesId());
        project.setEpisodeNo(req.getEpisodeNo());
        applyStatus(project, req.getStatus());
        return ResponseEntity.ok(projectRepository.save(project));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Project> updateProject(
            @PathVariable Long id,
            @RequestBody ProjectRequest req) {
        return projectRepository.findById(id)
                .map(project -> {
                    if (req.getName() != null) {
                        project.setName(req.getName());
                    }
                    if (req.getDescription() != null) {
                        project.setDescription(req.getDescription());
                    }
                    applyStatus(project, req.getStatus());
                    if (req.getCurrentStep() != null) {
                        project.setCurrentStep(req.getCurrentStep());
                    }
                    if (req.getStoryContent() != null) {
                        project.setStoryContent(req.getStoryContent());
                    }
                    if (req.getAssetsData() != null) {
                        project.setAssetsData(req.getAssetsData());
                    }
                    if (req.getStoryboardData() != null) {
                        project.setStoryboardData(req.getStoryboardData());
                    }
                    if (req.getVideoData() != null) {
                        project.setVideoData(req.getVideoData());
                    }
                    if (req.getImageData() != null) {
                        project.setImageData(req.getImageData());
                    }
                    if (req.getLibraryData() != null) {
                        project.setLibraryData(req.getLibraryData());
                    }
                    if (req.getRequirementData() != null) {
                        project.setRequirementData(req.getRequirementData());
                    }
                    if (req.getCanvasData() != null) {
                        project.setCanvasData(req.getCanvasData());
                    }
                    if (req.getSeriesId() != null) {
                        project.setSeriesId(req.getSeriesId());
                    }
                    if (req.getEpisodeNo() != null) {
                        project.setEpisodeNo(req.getEpisodeNo());
                    }
                    return ResponseEntity.ok(projectRepository.save(project));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    // ============ W3-1 画布数据（canvas.json，S<场>_C<镜> 命名贯穿）============
    // 写：沿用工程习惯走 PUT /api/projects/{id} 的 canvasData 字段（ProjectRequest DTO）；
    // 读：GET /{id}/canvas 便捷端点；初始化：POST /{id}/canvas/init 从 storyboardData 幂等生成。

    @GetMapping("/{id}/canvas")
    public ResponseEntity<Map<String, Object>> getCanvas(@PathVariable Long id) {
        return projectRepository.findById(id)
                .map(p -> ResponseEntity.ok(Map.<String, Object>of("canvasData",
                        p.getCanvasData() == null ? "" : p.getCanvasData())))
                .orElse(ResponseEntity.notFound().build());
    }

    /** 从 storyboardData 一键生成初始 canvas。幂等：已有 canvas 不覆盖。 */
    @PostMapping("/{id}/canvas/init")
    public ResponseEntity<Map<String, Object>> initCanvas(@PathVariable Long id) {
        return projectRepository.findById(id).map(project -> {
            if (project.getCanvasData() != null && !project.getCanvasData().isBlank()) {
                return ResponseEntity.ok(Map.<String, Object>of(
                        "initialized", false, "reason", "canvas 已存在，不覆盖",
                        "canvasData", project.getCanvasData()));
            }
            try {
                JsonNode sb = objectMapper.readTree(
                        project.getStoryboardData() == null ? "[]" : project.getStoryboardData());
                if (sb.isTextual()) sb = objectMapper.readTree(sb.asText());
                List<Map<String, Object>> clips = new ArrayList<>();
                int order = 0;
                int mappedFrames = 0;
                for (JsonNode shot : sb) {
                    long shotId = shot.path("id").asLong();
                    JsonNode frames = shot.path("frames");
                    if (frames.isTextual()) frames = objectMapper.readTree(frames.asText());
                    List<Map<String, String>> frameRefs = new ArrayList<>();
                    String startUrl = null, endUrl = null;
                    if (frames.isObject()) {
                        for (String role : new String[]{"start", "turn", "end"}) {
                            JsonNode f = frames.path(role);
                            String u = f.path("url").asText("");
                            if (f.isObject() && !u.isBlank()) {
                                frameRefs.add(Map.of("role", role, "url", u));
                                if ("start".equals(role)) startUrl = u;
                                if ("end".equals(role)) endUrl = u;
                            }
                        }
                    }
                    if (frameRefs.isEmpty()) continue;
                    mappedFrames += frameRefs.size();
                    Map<String, Object> clip = new LinkedHashMap<>();
                    clip.put("id", String.format("S01_C%02d", shotId));
                    clip.put("shotId", shotId);
                    clip.put("name", "镜" + shotId + "-" + shot.path("coreIntent").asText(""));
                    clip.put("order", ++order);
                    clip.put("mode", startUrl != null && endUrl != null ? "firstlast" : "omniref");
                    clip.put("frameRefs", frameRefs);
                    clip.put("startFrameUrl", startUrl);
                    clip.put("endFrameUrl", endUrl);
                    clip.put("prompt", buildCanvasPrompt(shot));
                    clip.put("duration", shot.path("duration").asInt(5));
                    clip.put("transitionMs", 500);
                    clip.put("status", "draft");
                    clip.put("videoUrl", null);
                    clip.put("model", "doubao");
                    clips.add(clip);
                }
                int totalDuration = 0;
                for (Map<String, Object> c : clips) totalDuration += (int) c.get("duration");
                Map<String, Object> canvas = new LinkedHashMap<>();
                canvas.put("version", 1);
                canvas.put("generatedFrom", "storyboardData");
                canvas.put("generatedAt", java.time.LocalDateTime.now().toString());
                canvas.put("clips", clips);
                canvas.put("timeline", Map.of("totalDuration", totalDuration));
                String json = objectMapper.writeValueAsString(canvas);
                project.setCanvasData(json);
                project.setUpdatedAt(java.time.LocalDateTime.now());
                projectRepository.save(project);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("initialized", true);
                resp.put("clipCount", clips.size());
                resp.put("mappedFrames", mappedFrames);
                resp.put("totalDuration", totalDuration);
                resp.put("canvasData", json);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(
                        Map.<String, Object>of("error", "生成 canvas 失败: " + e.getMessage()));
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    /** canvas 里的 videoUrl（/media/xxx/ 或绝对路径）→ 本地文件路径 */
    private String resolveCanvasVideo(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.replace('\\', '/');
        String[][] maps = {
                {"/media/doubao-video/", "doubao-video"},
                {"/media/xing-video/", "xing-video"},
                {"/media/qwen-video/", "qwen-video"},
                {"/media/merged/", "merged"},
                {"/media/uploads/", "uploads"},
                {"/media/downloads/", "downloads"},
                {"/media/replicate/", "replicate"},
                {"/media/doubao/", "doubao"},
        };
        for (String[] m : maps) {
            if (u.startsWith(m[0])) {
                Path p = mediaDirs.getBase().resolve(m[1]).resolve(u.substring(m[0].length()));
                return java.nio.file.Files.exists(p) ? p.toString() : null;
            }
        }
        java.io.File f = new java.io.File(u);
        return f.exists() ? f.getAbsolutePath() : null;
    }

    /** W3-3：按 canvas 时间轴拼接成片（ffmpeg；每镜按 duration 归一化后 concat）。 */
    @PostMapping("/{id}/canvas/render")
    public ResponseEntity<Map<String, Object>> renderCanvas(@PathVariable Long id) {
        return projectRepository.findById(id).map(project -> {
            Path work = null;
            try {
                String raw = project.getCanvasData();
                if (raw == null || raw.isBlank()) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "canvas 为空，先生成画布"));
                }
                JsonNode canvas = objectMapper.readTree(raw);
                JsonNode clipsNode = canvas.path("clips");
                if (!clipsNode.isArray() || clipsNode.size() == 0) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "canvas.clips 为空"));
                }
                List<JsonNode> ordered = new ArrayList<>();
                for (JsonNode c : clipsNode) ordered.add(c);
                ordered.sort(Comparator.comparingInt(c -> c.path("order").asInt(0)));

                List<String> missing = new ArrayList<>();
                for (JsonNode c : ordered) {
                    String vu = c.path("videoUrl").asText("");
                    if (vu.isBlank() || resolveCanvasVideo(vu) == null) missing.add(c.path("id").asText("?"));
                }
                if (!missing.isEmpty()) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of(
                            "error", "以下镜头缺少可用 videoUrl，请先生成视频或删除该镜",
                            "missing", missing));
                }

                Path mergedDir = mediaDirs.getMerged();
                java.nio.file.Files.createDirectories(mergedDir);
                String ts = String.valueOf(System.currentTimeMillis());
                work = mergedDir.resolve("tmp-canvas-" + id + "-" + ts);
                java.nio.file.Files.createDirectories(work);

                List<String> listLines = new ArrayList<>();
                double expected = 0;
                int idx = 0;
                for (JsonNode c : ordered) {
                    idx++;
                    String local = resolveCanvasVideo(c.path("videoUrl").asText());
                    double dur = c.path("duration").asDouble(5);
                    if (dur <= 0) dur = 5;
                    expected += dur;
                    Path norm = work.resolve(String.format("c%03d.mp4", idx));
                    // 归一化 24fps/1280x720/统一编码：超长截断，不足尾帧定格补足
                    runProcess(List.of(FFMPEG, "-y", "-i", local,
                            "-t", String.valueOf(dur),
                            "-vf", "fps=24,scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2,tpad=stop_mode=clone:stop_duration=" + dur,
                            "-an", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                            norm.toString()), 300);
                    listLines.add("file '" + norm.toString().replace("\\", "/").replace("'", "'\\''") + "'");
                }
                Path listFile = work.resolve("list.txt");
                java.nio.file.Files.write(listFile, listLines);
                Path out = mergedDir.resolve(id + "-canvas-" + ts + ".mp4");
                runProcess(List.of(FFMPEG, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-an",
                        out.toString()), 600);

                double actual = probeDuration(out);
                String url = "/media/merged/" + out.getFileName();
                ObjectNode canvasObj = (ObjectNode) canvas;
                ObjectNode tlNode = canvasObj.with("timeline");
                tlNode.put("renderedUrl", url);
                tlNode.put("renderedAt", java.time.LocalDateTime.now().toString());
                project.setCanvasData(objectMapper.writeValueAsString(canvasObj));
                project.setUpdatedAt(java.time.LocalDateTime.now());
                projectRepository.save(project);

                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("url", url);
                resp.put("clips", idx);
                resp.put("expectedDuration", Math.round(expected * 100) / 100.0);
                resp.put("actualDuration", actual);
                resp.put("durationMatch", actual > 0 && Math.abs(actual - expected) < 1.0);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "拼接失败: " + e.getMessage()));
            } finally {
                if (work != null) {
                    try { deleteRecursively(work); } catch (Exception ignored) {}
                }
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    /**
     * 审片评估（项目画布）：POST /api/projects/{id}/canvas/review
     *
     * 对 canvasData.timeline.renderedUrl 指向的成片做技术检测 + 视觉评分；body 可选 {url?}
     * 直接指定成片（节点画布是独立实体，前端用 /api/canvas-projects/{id}/review）。
     * 只调视觉理解，不生图/生视频，不消耗生图生视频额度。
     */
    @PostMapping("/{id}/canvas/review")
    public ResponseEntity<Map<String, Object>> reviewCanvas(@PathVariable Long id,
                                                            @RequestBody(required = false) Map<String, Object> req) {
        return projectRepository.findById(id).map(project -> {
            try {
                JsonNode canvas = null;
                String raw = project.getCanvasData();
                if (raw != null && !raw.isBlank()) canvas = objectMapper.readTree(raw);
                String url = req != null && req.get("url") != null ? String.valueOf(req.get("url")).trim() : "";
                if (url.isEmpty() && canvas != null) url = canvas.path("timeline").path("renderedUrl").asText("");
                if (url.isEmpty()) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error",
                            "该画布还没有成片地址：先拼接成片，或在 body 里传 url"));
                }
                Map<String, Object> context = new LinkedHashMap<>();
                if (canvas != null) {
                    context.put("expectedDuration", canvas.path("timeline").path("totalDuration").asDouble(0));
                    context.put("clipCount", canvas.path("timeline").path("clipCount").asInt(canvas.path("clips").size()));
                    List<String> prompts = new ArrayList<>();
                    for (JsonNode c : canvas.path("clips")) {
                        String p = c.path("prompt").asText("");
                        if (!p.isBlank()) prompts.add(p);
                        if (prompts.size() >= 12) break;
                    }
                    context.put("shotPrompts", prompts);
                }
                Map<String, Object> review = filmReviewService.review(url, context);
                if (canvas instanceof ObjectNode canvasObj) {
                    ObjectNode tl = canvasObj.with("timeline");
                    tl.set("review", objectMapper.valueToTree(review));
                    project.setCanvasData(objectMapper.writeValueAsString(canvasObj));
                    project.setUpdatedAt(java.time.LocalDateTime.now());
                    projectRepository.save(project);
                }
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("review", review);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "审片失败: " + e.getMessage()));
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    private void runProcess(List<String> cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        boolean ok = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
        if (!ok) {
            p.destroyForcibly();
            throw new RuntimeException("ffmpeg 超时(" + timeoutSec + "s)");
        }
        if (p.exitValue() != 0) {
            throw new RuntimeException("ffmpeg 失败: " + out.substring(Math.max(0, out.length() - 600)));
        }
    }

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

    private void deleteRecursively(Path dir) throws java.io.IOException {
        if (dir == null || !java.nio.file.Files.exists(dir)) return;
        try (var stream = java.nio.file.Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { java.nio.file.Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }
    }

    /** 独立模式：一句话剧情 → 老李 director 流程 → 分镜结构 → canvas clips（文字占位，frameRefs 可空）。 */
    @PostMapping("/{id}/canvas/generate")
    public ResponseEntity<Map<String, Object>> generateCanvasFromStory(@PathVariable Long id,
                                                                       @RequestBody Map<String, Object> req) {
        String story = req.get("story") != null ? String.valueOf(req.get("story")).trim() : "";
        if (story.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "story 不能为空"));
        }
        // 锁台账：关键参数生成前锁定，内容不得偏离（可被请求覆盖，缺省即锁定）
        int targetDuration = req.get("duration") != null ? ((Number) req.get("duration")).intValue() : 15;
        String aspectLock = req.get("aspect") != null ? String.valueOf(req.get("aspect")) : "16:9";
        int maxShots = req.get("maxShots") != null ? ((Number) req.get("maxShots")).intValue() : 8;
        String styleLock = req.get("style") != null ? String.valueOf(req.get("style")) : "写实电影感";
        boolean withAudio = req.get("audio") != null && Boolean.parseBoolean(String.valueOf(req.get("audio")));
        return projectRepository.findById(id).map(project -> {
            try {
                // 1. 老李 director 提示词（读 skill 原文前 6000 字作系统提示；缺失用内置兜底）
                String director = "";
                try {
                    if (java.nio.file.Files.exists(Path.of(DIRECTOR_SKILL))) {
                        String s = java.nio.file.Files.readString(Path.of(DIRECTOR_SKILL),
                                java.nio.charset.StandardCharsets.UTF_8);
                        director = s.length() > 6000 ? s.substring(0, 6000) : s;
                    }
                } catch (Exception ignored) {}

                String prompt = "你是漫剧导演（遵循以下导演方法论）。\n\n【导演方法论】\n"
                        + (director.isBlank() ? "一镜一个完整动作；景别要有节奏；慢、小、自然的动作最出效果；禁相邻同姿态复读。" : director)
                        + "\n\n【锁台账（已锁定，生成内容不得偏离）】\n"
                        + "- 总时长：" + targetDuration + "s（各镜 duration 之和必须落在 ±15% 内）\n"
                        + "- 画幅：" + aspectLock + "\n"
                        + "- 镜数上限：" + maxShots + " 镜\n"
                        + "- 风格：" + styleLock + "\n"
                        + "- 音轨：" + (withAudio ? "有（需要声音设计）" : "无") + "\n"
                        + "\n【硬规则·动态与景别（违反即不合格）】\n"
                        + "- 每镜必须有一个【动作】动词短语（人物做什么：抬头/攥紧/转身/后退/伸手/推门…），禁止只写静态画面或纯表情。\n"
                        + "- 每镜必须写【运镜】（推近/拉远/摇镜/横移/跟拍/升/降，单一方向+幅度），禁止只写「固定」。\n"
                        + "- 景别必须多样：相邻两镜不得同景别；每 3 镜至少 1 个中景或更宽（中景/中远景/全景），不得连续特写。\n"
                        + "- 动作要「慢、小、自然」，一镜只含一个完整主动作，禁复合物理动作（翻跟头同时转圈）。\n"
                        + "\n【任务】根据一句话剧情生成分镜结构，输出严格 JSON 数组（不要任何解释/代码块以外文字），每元素："
                        + "{\"shotType\":\"景别(特写/近景/中景/中远景/全景)\",\"duration\":秒(整数4-15),"
                        + "\"coreIntent\":\"该镜核心意图4-8字\",\"prompt\":\"该镜画面与动作描述60-120字，含主体/动作/场景/光线/运镜\","
                        + "\"action\":\"【动作】动词短语(如：缓缓抬头看向钟面)\",\"cameraMove\":\"【运镜】方向+幅度(如：极缓推近)\","
                        + "\"characters\":[\"出场角色名\"],\"sound\":\"声音设计(雨声/脚步/环境音等)\","
                        + "\"sceneAnchor\":\"场景锚点(固定物/光源/站位)\",\"lens\":\"焦段(如35mm)\","
                        + "\"actionOneLine\":\"一镜一完整动作(一句话，只含一个主动作)\"}。"
                        + "镜数不超过上限，总时长必须守锁台账。\n\n【剧情】\n" + story;

                // 2. 调 magpie 文本模型
                String raw = magpieClient.chat(prompt, magpieClient.getTextModel()).block();
                String text = raw == null ? "" : raw.trim();
                text = text.replaceAll("(?s)^```[a-zA-Z]*\\s*", "").replaceAll("(?s)\\s*```$", "").trim();
                int a0 = text.indexOf('['), a1 = text.lastIndexOf(']');
                if (a0 == -1 || a1 <= a0) {
                    return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                            "error", "模型未返回 JSON 数组", "raw", text.length() > 500 ? text.substring(0, 500) : text));
                }
                JsonNode arr = objectMapper.readTree(text.substring(a0, a1 + 1));

                // 3. 映射为 canvas clips（独立模式：文字占位，可后续补图/出视频）
                List<Map<String, Object>> clips = new ArrayList<>();
                int idx = 0;
                for (JsonNode s : arr) {
                    idx++;
                    Map<String, Object> clip = new LinkedHashMap<>();
                    clip.put("id", String.format("S01_C%02d", idx));
                    clip.put("shotId", idx);
                    clip.put("name", "镜" + idx + "-" + s.path("coreIntent").asText(""));
                    clip.put("order", idx);
                    clip.put("mode", "omniref");
                    clip.put("frameRefs", List.of());
                    clip.put("startFrameUrl", null);
                    clip.put("endFrameUrl", null);
                    clip.put("prompt", s.path("prompt").asText(""));
                    clip.put("duration", Math.max(4, Math.min(15, s.path("duration").asInt(5))));
                    clip.put("transitionMs", 500);
                    clip.put("status", "draft");
                    clip.put("videoUrl", null);
                    clip.put("model", "doubao");
                    List<String> chars = new ArrayList<>();
                    for (JsonNode c : s.path("characters")) chars.add(c.asText());
                    clip.put("characterRefs", chars);
                    clip.put("shotType", s.path("shotType").asText(""));
                    clip.put("sound", s.path("sound").asText(""));
                    clip.put("sceneAnchor", s.path("sceneAnchor").asText(""));
                    clip.put("lens", s.path("lens").asText(""));
                    clip.put("actionOneLine", s.path("actionOneLine").asText(""));
                    String act = s.path("action").asText("");
                    String cam = s.path("cameraMove").asText("");
                    clip.put("action", act);
                    clip.put("cameraMove", cam);
                    if (!act.isBlank() || !cam.isBlank()) {
                        String base = String.valueOf(clip.get("prompt"));
                        clip.put("prompt", (base + (act.isBlank() ? "" : " 动作：" + act)
                                + (cam.isBlank() ? "" : " 运镜：" + cam)).trim());
                    }
                    clips.add(clip);
                }
                int total = 0;
                for (Map<String, Object> c : clips) total += (int) c.get("duration");
                // durationPlan：每镜时长 + 总和 vs 目标，超差 ±15% 则 WARN
                double deltaPct = targetDuration > 0 ? (total - targetDuration) * 100.0 / targetDuration : 0;
                boolean durWarn = Math.abs(deltaPct) > 15;
                List<Map<String, Object>> perShot = new ArrayList<>();
                for (Map<String, Object> c : clips) {
                    Map<String, Object> ps = new LinkedHashMap<>();
                    ps.put("id", c.get("id"));
                    ps.put("duration", c.get("duration"));
                    perShot.add(ps);
                }
                Map<String, Object> durationPlan = new LinkedHashMap<>();
                durationPlan.put("targetDuration", targetDuration);
                durationPlan.put("plannedDuration", total);
                durationPlan.put("deltaPct", Math.round(deltaPct * 10) / 10.0);
                durationPlan.put("warn", durWarn);
                durationPlan.put("perShot", perShot);
                // sequencePlan：景别多样性机检（相邻不同景别 / 每3镜至少1个中景以上）
                List<String> shotTypes = new ArrayList<>();
                for (Map<String, Object> c : clips) shotTypes.add(String.valueOf(c.get("shotType")).trim());
                List<String> seqIssues = new ArrayList<>();
                for (int i = 1; i < shotTypes.size(); i++) {
                    if (shotTypes.get(i).equals(shotTypes.get(i - 1))) {
                        seqIssues.add("相邻同景别：镜" + i + "/" + (i + 1) + "（" + shotTypes.get(i) + "）");
                    }
                }
                for (int i = 0; i + 2 < shotTypes.size(); i += 3) {
                    boolean wide = false;
                    for (int j = i; j <= i + 2; j++) {
                        String t = shotTypes.get(j);
                        if (t.contains("中景") || t.contains("全景") || t.contains("中远景")) wide = true;
                    }
                    if (!wide) seqIssues.add("每3镜无中景以上：镜" + (i + 1) + "-" + (i + 3));
                }
                Map<String, Object> sequencePlan = new LinkedHashMap<>();
                sequencePlan.put("shotTypes", shotTypes);
                sequencePlan.put("warn", !seqIssues.isEmpty());
                sequencePlan.put("issues", seqIssues);
                Map<String, Object> locks = new LinkedHashMap<>();
                locks.put("duration", targetDuration);
                locks.put("aspect", aspectLock);
                locks.put("maxShots", maxShots);
                locks.put("style", styleLock);
                locks.put("audio", withAudio);
                Map<String, Object> canvas = new LinkedHashMap<>();
                canvas.put("version", 1);
                canvas.put("generatedFrom", "manju-laoli-director");
                canvas.put("sourceMode", "independent");
                canvas.put("generatedAt", java.time.LocalDateTime.now().toString());
                canvas.put("locks", locks);
                canvas.put("clips", clips);
                canvas.put("timeline", Map.of("totalDuration", total, "durationPlan", durationPlan,
                        "sequencePlan", sequencePlan));
                project.setCanvasData(objectMapper.writeValueAsString(canvas));
                project.setUpdatedAt(java.time.LocalDateTime.now());
                projectRepository.save(project);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("clipCount", clips.size());
                resp.put("totalDuration", total);
                resp.put("durationPlan", durationPlan);
                resp.put("sequencePlan", sequencePlan);
                resp.put("locks", locks);
                resp.put("canvasData", project.getCanvasData());
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "独立模式生成失败: " + e.getMessage()));
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    /** 从分镜字段合成镜头卡提示词（核心意图 + 动作 + 运镜），供后续视频生成提示词编辑。 */
    private String buildCanvasPrompt(JsonNode shot) {
        StringBuilder sb = new StringBuilder();
        String intent = shot.path("coreIntent").asText("");
        if (!intent.isBlank()) sb.append("核心意图：").append(intent).append("；");
        String action = shot.path("action").asText("");
        if (!action.isBlank()) sb.append("动作：").append(action).append("；");
        JsonNode segs = shot.path("segments");
        if (segs.isArray() && segs.size() > 0) {
            String mv = segs.get(0).path("movement").asText("");
            if (!mv.isBlank()) sb.append("运镜：").append(mv).append("；");
        }
        return sb.toString();
    }

    private void applyStatus(Project project, String status) {
        if (status == null || status.isBlank()) {
            return;
        }
        try {
            project.setStatus(Project.ProjectStatus.valueOf(status));
        } catch (IllegalArgumentException ignored) {
            // 非法状态值直接忽略，保留原值
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteProject(@PathVariable Long id) {
        if (projectRepository.existsById(id)) {
            projectRepository.deleteById(id);
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.notFound().build();
    }
}
