package com.comicdrama.workflow.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 爆款复刻（方向3）最小后端：包装 replicate_mvp.py 管线。
 *   POST /api/replicate/teardown  上传短片 → 拆解（scene detect + 抽帧 + 切段 + 视觉描述）
 *   POST /api/replicate/replace   换某镜 keyframe（multipart）→ 更新 structure.json
 * 装配出片复用现有：POST /api/projects → PUT canvasData → POST /api/projects/{id}/canvas/render。
 */
@RestController
@RequestMapping("/api/replicate")
public class ReplicateController {

    private static final Logger log = LoggerFactory.getLogger(ReplicateController.class);
    private static final String PYTHON = "D:/Python/python.exe";
    private static final String SCRIPT = "D:/Alma Workspace/视频制作/replicate/replicate_mvp.py";

    private final ObjectMapper objectMapper;
    private final com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs;

    public ReplicateController(ObjectMapper objectMapper,
                               com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs) {
        this.objectMapper = objectMapper;
        this.mediaDirs = mediaDirs;
    }

    /** 上传短片并拆解；vision=true 时跑视觉描述（慢，前端应提示预计时长） */
    @PostMapping(value = "/teardown", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> teardown(@RequestParam("file") MultipartFile file,
                                                        @RequestParam(defaultValue = "true") boolean vision) {
        try {
            Path root = mediaDirs.getBase().resolve("replicate");
            String job = "job_" + System.currentTimeMillis();
            Path dir = root.resolve(job);
            Files.createDirectories(dir);
            Path video = dir.resolve("input.mp4");
            file.transferTo(video.toFile());

            List<String> cmd = new ArrayList<>(List.of(PYTHON, SCRIPT, "teardown", video.toString(),
                    "--outdir", dir.toString()));
            if (vision) { cmd.add("--vision"); }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean done = p.waitFor(1200, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return ResponseEntity.internalServerError()
                    .body(Map.of("error", "拆解超时")); }
            if (p.exitValue() != 0) return ResponseEntity.internalServerError()
                    .body(Map.of("error", "拆解失败: " + tail(out, 1500)));

            JsonNode structure = objectMapper.readTree(dir.resolve("structure.json").toFile());
            return ResponseEntity.ok(Map.of(
                    "jobId", job,
                    "structure", withDisplayUrls(structure, job),
                    "log", tail(out, 800)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "拆解异常: " + e.getMessage()));
        }
    }

    /** 换某镜 keyframe：上传新图 → 覆盖 shot_NNN_replaced.png → 更新 structure.json */
    @PostMapping(value = "/replace", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> replace(@RequestParam("jobId") String jobId,
                                                       @RequestParam("shotIndex") int shotIndex,
                                                       @RequestParam("file") MultipartFile file) {
        try {
            Path dir = mediaDirs.getBase().resolve("replicate").resolve(jobId);
            Path kf = dir.resolve("keyframes").resolve(String.format("shot_%03d_replaced.png", shotIndex));
            Files.createDirectories(kf.getParent());
            file.transferTo(kf.toFile());

            Path sp = dir.resolve("structure.json");
            JsonNode structure = objectMapper.readTree(sp.toFile());
            for (JsonNode shot : structure.path("shots")) {
                if (shot.path("index").asInt() == shotIndex) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) shot)
                            .put("keyframeUrl", kf.toString().replace("\\", "/"))
                            .put("replaced", true);
                }
            }
            objectMapper.writeValue(sp.toFile(), structure);
            return ResponseEntity.ok(Map.of("jobId", jobId,
                    "structure", withDisplayUrls(structure, jobId)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "换图失败: " + e.getMessage()));
        }
    }

    /** structure 的本地路径 → 前端可加载的 /media/replicate/<job>/... URL（只改返回副本，不动落盘 JSON） */
    private JsonNode withDisplayUrls(JsonNode structure, String job) {
        JsonNode copy = structure.deepCopy();
        for (JsonNode shot : copy.path("shots")) {
            com.fasterxml.jackson.databind.node.ObjectNode o =
                    (com.fasterxml.jackson.databind.node.ObjectNode) shot;
            o.put("keyframeUrl", toUrl(o.path("keyframeUrl").asText(""), job));
            o.put("segmentUrl", toUrl(o.path("segmentUrl").asText(""), job));
        }
        return copy;
    }

    private String toUrl(String local, String job) {
        if (local == null || local.isBlank()) return local;
        String marker = "/replicate/" + job + "/";
        int i = local.replace("\\", "/").indexOf(marker);
        return i >= 0 ? "/media" + local.replace("\\", "/").substring(i) : local;
    }

    private String tail(String s, int n) {
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
}
