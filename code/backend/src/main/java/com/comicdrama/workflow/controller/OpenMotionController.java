package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.OpenMotionClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.service.TaskProgressService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * OpenMotion 模板出片端点。
 *
 *   POST /api/video/openmotion/render
 *     入参：{ templateId, texts: {角色: 文案, ...} }
 *     出参：{ taskId, total, status, pollUrl } —— 异步出片，前端轮询 /api/task/{taskId}
 *
 * 异步链路：create_project → edit_project(文案) → export(轮询) → 下载成片到
 * media/openmotion/（走 MediaDirs.getBase().resolve("openmotion")，禁止硬拼 user.dir）。
 *
 * 结构化错误：
 *   - templateId/texts 缺失 → 400 {"error": "..."}
 *   - OPENMOTION_PAT 未配置 → 503 {"error":"OPENMOTION_PAT not configured"}（验收标准之一）
 *   - 服务端模板错误等 → 落入 task 进度的 error 字段（非 500 裸堆栈）
 */
@RestController
@RequestMapping("/api/video/openmotion")
public class OpenMotionController {

    private static final Logger log = LoggerFactory.getLogger(OpenMotionController.class);

    @Autowired
    private OpenMotionClient openMotionClient;

    @Autowired
    private TaskProgressService taskService;

    @Autowired
    private MediaDirs mediaDirs;

    private Path openmotionDir;

    @PostConstruct
    public void init() throws IOException {
        openmotionDir = mediaDirs.getBase().resolve("openmotion");
        Files.createDirectories(openmotionDir);
        log.info("OpenMotionController media dir: {}", openmotionDir);
    }

    @PostMapping("/render")
    public Mono<ResponseEntity<Map<String, Object>>> render(@RequestBody Map<String, Object> request) {
        String templateId = request.get("templateId") != null
                ? String.valueOf(request.get("templateId")) : null;

        // ---- 同步校验：结构化错误，不进异步任务 ----
        if (templateId == null || templateId.isBlank()) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(Map.of("error", "templateId 不能为空")));
        }
        Map<String, String> texts = new HashMap<>();
        Object rawTexts = request.get("texts");
        if (rawTexts instanceof Map<?, ?> m) {
            m.forEach((k, v) -> texts.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        if (texts.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(Map.of("error", "texts 不能为空")));
        }
        if (!openMotionClient.isPatConfigured()) {
            // PAT 缺失 → 结构化 503（验收标准 1）
            return Mono.just(ResponseEntity.status(503)
                    .body(Map.of("error", "OPENMOTION_PAT not configured")));
        }

        // ---- 异步出片（与现有 batch 端点同款 taskId + 轮询风格）----
        // 4 个子步骤：建项目 → 提交文案 → 导出 → 下载成片（前端展示 X/4 进度）
        String taskId = taskService.createTask("openmotion-render", 4);
        taskService.markRunning(taskId);

        openMotionClient.createProject(templateId)
                .flatMap(projectId -> {
                    log.info("OpenMotion task {}: 项目已创建 projectId={}", taskId, projectId);
                    taskService.increment(taskId, "项目已创建",
                            Map.of("projectId", projectId));
                    return openMotionClient.editProject(projectId, texts)
                            .doOnNext(ignored -> taskService.increment(taskId, "文案已提交",
                                    Map.of("projectId", projectId)))
                            .map(ignored -> projectId);
                })
                .flatMap(projectId -> openMotionClient.exportProject(projectId)
                        .doOnNext(exportUrl -> taskService.increment(taskId, "导出完成",
                                Map.of("projectId", projectId, "exportUrl", exportUrl)))
                        .flatMap(exportUrl -> {
                            String fileName = "openmotion_" + sanitize(templateId)
                                    + "_" + UUID.randomUUID().toString().substring(0, 8) + ".mp4";
                            Path target = openmotionDir.resolve(fileName);
                            return openMotionClient.download(exportUrl, target)
                                    .doOnNext(p -> {
                                        Map<String, Object> result = new HashMap<>();
                                        result.put("projectId", projectId);
                                        result.put("url", "/media/openmotion/" + fileName);
                                        result.put("fileName", fileName);
                                        result.put("size", safeSize(p));
                                        taskService.increment(taskId, "成片已下载", result);
                                        taskService.complete(taskId);
                                        log.info("OpenMotion 出片完成 taskId={}, file={}, size={}",
                                                taskId, fileName, result.get("size"));
                                    });
                        }))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnError(err -> {
                    String msg = err.getMessage() == null ? err.toString() : err.getMessage();
                    log.error("OpenMotion 出片任务 {} 失败: {}", taskId, msg);
                    taskService.fail(taskId, msg);
                })
                .onErrorResume(err -> Mono.empty())
                .subscribe();

        return Mono.just(ResponseEntity.ok(Map.of(
                "taskId", taskId,
                "total", 4,
                "status", "running",
                "pollUrl", "/api/task/" + taskId
        )));
    }

    /** 模板 ID 进文件名前做安全化（只保留字母数字/-/_） */
    private static String sanitize(String templateId) {
        return templateId.replaceAll("[^A-Za-z0-9-_]", "_");
    }

    private static long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return -1;
        }
    }
}
