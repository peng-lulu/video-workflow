package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.service.TemplateAiService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 动效模板 AI 生成端点。
 *
 *   POST /api/templates/ai-generate            {requirement, images?, duration?, aspect?}
 *                                              → 生成模板包 → 落盘 → 3s 预览
 *   POST /api/templates/{id}/refine            {instruction, texts?, images?}
 *                                              → 改 motion.js/文案/schema → 重渲预览
 *
 * 生成/预览都是阻塞重活（模型 + Chrome 逐帧），整体放在 boundedElastic 上跑；
 * 结构化错误：参数/模型输出问题 → 400，模型网关不可用 → 502，其余 → 500。
 */
@RestController
@RequestMapping("/api/templates")
public class TemplateAiController {

    private static final Logger log = LoggerFactory.getLogger(TemplateAiController.class);

    private final TemplateAiService ai;

    public TemplateAiController(TemplateAiService ai) {
        this.ai = ai;
    }

    /** 一句话需求 → 完整动效模板包（含 3s 预览 mp4） */
    @PostMapping("/ai-generate")
    public Mono<ResponseEntity<Map<String, Object>>> generate(@RequestBody Map<String, Object> body) {
        String requirement = string(body.get("requirement"));
        List<String> images = images(body.get("images"));
        Integer duration = intOrNull(body.get("duration"));
        String aspect = string(body.get("aspect"));
        return ai.generate(requirement, images, duration, aspect)
                .map(r -> ResponseEntity.ok(ok(r)))
                .onErrorResume(e -> Mono.just(error(e)));
    }

    /** 对话微调：改源码/文案并重渲预览（id 不变，catalog upsert） */
    @PostMapping("/{id}/refine")
    public Mono<ResponseEntity<Map<String, Object>>> refine(@PathVariable String id,
                                                           @RequestBody Map<String, Object> body) {
        String instruction = string(body.get("instruction"));
        Map<String, String> texts = new LinkedHashMap<>();
        if (body.get("texts") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> texts.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        List<String> images = images(body.get("images"));
        return ai.refine(id, instruction, texts, images)
                .map(r -> ResponseEntity.ok(ok(r)))
                .onErrorResume(e -> Mono.just(error(e)));
    }

    // ==================== 工具 ====================

    private String string(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private Integer intOrNull(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v == null) return null;
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private List<String> images(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
            }
        }
        return out;
    }

    private Map<String, Object> ok(Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.putAll(data);
        return m;
    }

    private ResponseEntity<Map<String, Object>> error(Throwable e) {
        String message = e.getMessage() == null || e.getMessage().isBlank()
                ? "AI 服务暂时不可用，稍后再试" : e.getMessage();
        HttpStatus status;
        if (e instanceof IllegalArgumentException) {
            status = HttpStatus.BAD_REQUEST;
        } else if (e instanceof IllegalStateException) {
            status = HttpStatus.BAD_GATEWAY;
        } else if (message.contains("magpie") || message.contains("超时") || message.contains("timeout")) {
            status = HttpStatus.BAD_GATEWAY;
        } else {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        log.warn("[template-ai] {} {}: {}", status.value(), e.getClass().getSimpleName(), message);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", message);
        return ResponseEntity.status(status).body(m);
    }
}
