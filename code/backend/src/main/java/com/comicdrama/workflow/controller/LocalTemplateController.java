package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.service.LocalTemplateRenderer;
import com.comicdrama.workflow.service.TaskProgressService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地模板库端点（W1-phase3）。
 *
 *   GET  /api/templates/openmotion          → 返回 catalog.json 内容
 *   POST /api/video/localtemplate/render    → { templateId, texts, images, preview } 异步出片
 *                                            images: 真图（本地路径 / /media/... / URL / data URL），
 *                                            按顺序替换模板里的 __IMG_1__、__IMG_2__…
 *
 * 零 PAT 依赖：不调云端 MCP，本地 headless Chrome + ffmpeg 渲染。
 * 结构化错误：templateId/texts 缺失 → 400；必填字段缺失 → 400；
 * chrome/ffmpeg 未配置 → 503；渲染失败 → task 进度 error 字段（非 500 裸堆栈）。
 */
@RestController
@RequestMapping("/api")
public class LocalTemplateController {

    private static final Logger log = LoggerFactory.getLogger(LocalTemplateController.class);

    @Autowired
    private LocalTemplateRenderer renderer;

    @Autowired
    private TaskProgressService taskService;

    @Value("${localtemplate.chrome-executable:C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe}")
    private String chromeExecutable;

    @Value("${localtemplate.ffmpeg-executable:}")
    private String ffmpegExecutable;

    /** 返回模板目录 catalog */
    @GetMapping("/templates/openmotion")
    public Mono<ResponseEntity<Map<String, Object>>> listTemplates() {
        return Mono.fromCallable(() -> {
            Map<String, Object> catalog = renderer.getCatalog();
            return ResponseEntity.ok(catalog);
        })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(err -> Mono.just(ResponseEntity.status(503)
                        .body(Map.of("error", "读取模板目录失败: " + err.getMessage()))));
    }

    /** 本地模板渲染出片 */
    @PostMapping("/video/localtemplate/render")
    public Mono<ResponseEntity<Map<String, Object>>> render(@RequestBody Map<String, Object> request) {
        // ---- 同步校验：结构化错误 ----
        String templateId = request.get("templateId") != null
                ? String.valueOf(request.get("templateId")) : null;
        if (templateId == null || templateId.isBlank()) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(Map.of("error", "templateId 不能为空")));
        }
        Map<String, String> texts = new HashMap<>();
        Object rawTexts = request.get("texts");
        if (rawTexts instanceof Map<?, ?> m) {
            m.forEach((k, v) -> texts.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        // 真图：本地路径 / /media/... / http(s) URL / data:image base64，按顺序对应 __IMG_1__、__IMG_2__…
        List<String> images = new ArrayList<>();
        Object rawImages = request.get("images");
        if (rawImages instanceof List<?> l) {
            for (Object o : l) {
                if (o != null && !String.valueOf(o).isBlank()) images.add(String.valueOf(o));
            }
        }
        // 预览模式：渲 3s 短样片（模板市场 hover 预览用），跳过必填字段校验（用 catalog 默认值）
        boolean preview = Boolean.TRUE.equals(request.get("preview"));
        if (texts.isEmpty() && images.isEmpty() && !preview) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(Map.of("error", "texts 不能为空")));
        }

        // 校验必填字段（预览模式跳过：用 catalog 默认值渲样片）
        if (!preview) {
            try {
                List<String> required = renderer.getRequiredFields(templateId);
                List<String> missing = required.stream().filter(f -> !texts.containsKey(f)).toList();
                if (!missing.isEmpty()) {
                    return Mono.just(ResponseEntity.badRequest()
                            .body(Map.of("error", "缺少必填字段: " + String.join(", ", missing))));
                }
            } catch (Exception e) {
                return Mono.just(ResponseEntity.badRequest()
                        .body(Map.of("error", "模板不存在或 catalog 读取失败: " + e.getMessage())));
            }
        }

        // 校验渲染依赖
        if (chromeExecutable == null || chromeExecutable.isBlank()) {
            return Mono.just(ResponseEntity.status(503)
                    .body(Map.of("error", "Chrome 可执行路径未配置 (localtemplate.chrome-executable)")));
        }
        if (ffmpegExecutable == null || ffmpegExecutable.isBlank()) {
            return Mono.just(ResponseEntity.status(503)
                    .body(Map.of("error", "ffmpeg 可执行路径未配置 (localtemplate.ffmpeg-executable)")));
        }

        // ---- 异步出片（4 步：复制模板 → 文案替换 → 帧渲染 → 成片合成）----
        String taskId = taskService.createTask("localtemplate-render", 4);
        taskService.markRunning(taskId);

        Mono.fromCallable(() -> renderer.render(templateId, texts, images, preview ? 3 : 0))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnNext(result -> {
                    taskService.increment(taskId, "成片已生成", result);
                    taskService.complete(taskId);
                    log.info("本地模板出片完成 taskId={}, templateId={}", taskId, templateId);
                })
                .doOnError(err -> {
                    String msg = err.getMessage() == null ? err.toString() : err.getMessage();
                    log.error("本地模板出片任务 {} 失败: {}", taskId, msg);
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
}
