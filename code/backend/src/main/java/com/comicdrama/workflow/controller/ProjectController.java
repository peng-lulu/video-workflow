
package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.entity.Project;
import com.comicdrama.workflow.repository.ProjectRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private final ProjectRepository projectRepository;
    private final ObjectMapper objectMapper;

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
