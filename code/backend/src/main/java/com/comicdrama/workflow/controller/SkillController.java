package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.service.SkillNotImplementedException;
import com.comicdrama.workflow.service.SkillRegistry;
import com.comicdrama.workflow.service.SkillRunService;
import com.comicdrama.workflow.service.SkillValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill 中心端点。
 *
 *   GET  /api/skills                 → 清单（?category=&q= 可选筛选）
 *   GET  /api/skills/{id}            → 详情
 *   POST /api/skills/{id}/run        → 执行（body 为参数 map，或 {params:{...}}）
 *
 * 错误约定：参数问题 400；执行器未实现 501（结构化）；执行失败 500 带 message。
 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {

    private static final Logger log = LoggerFactory.getLogger(SkillController.class);

    private final SkillRegistry registry;
    private final SkillRunService runService;

    public SkillController(SkillRegistry registry, SkillRunService runService) {
        this.registry = registry;
        this.runService = runService;
    }

    @GetMapping
    public List<SkillManifest> list(@RequestParam(required = false) String category,
                                    @RequestParam(required = false) String q) {
        List<SkillManifest> all = registry.list();
        if (category != null && !category.isBlank() && !"all".equalsIgnoreCase(category)) {
            all = all.stream().filter(m -> category.equalsIgnoreCase(m.getCategory())).toList();
        }
        if (q != null && !q.isBlank()) {
            String needle = q.trim().toLowerCase();
            all = all.stream().filter(m -> haystack(m).contains(needle)).toList();
        }
        return all;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable String id) {
        SkillManifest m = registry.get(id);
        if (m == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "skill 不存在: " + id));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("skill", m);
        body.put("executorTypes", runService.executorTypes());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/{id}/run")
    public Mono<ResponseEntity<Map<String, Object>>> run(@PathVariable String id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        SkillManifest m = registry.get(id);
        if (m == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "skill 不存在: " + id)));
        }
        Map<String, Object> params = new LinkedHashMap<>();
        if (body != null) {
            // 兼容两种 body：平铺 {prompt: "..."} 或 {params: {prompt: "..."}}
            Object nested = body.get("params");
            if (nested instanceof Map<?, ?> nm) {
                nm.forEach((k, v) -> params.put(String.valueOf(k), v));
            } else {
                params.putAll(body);
            }
        }
        log.info("[skill-api] run {} params={}", id, params.keySet());
        return Mono.fromCallable(() -> runService.run(m, params))
                .subscribeOn(Schedulers.boundedElastic())
                .map(run -> ResponseEntity.ok(run.toMap()))
                .onErrorResume(e -> Mono.just(errorResponse(e, m)));
    }

    private ResponseEntity<Map<String, Object>> errorResponse(Throwable e, SkillManifest m) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof SkillValidationException) {
            return ResponseEntity.badRequest().body(Map.of("error", msg, "skillId", m.getId()));
        }
        if (e instanceof SkillNotImplementedException nie) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", msg);
            body.put("code", "NOT_IMPLEMENTED");
            body.put("skillId", m.getId());
            body.put("executorType", nie.getExecutorType());
            body.put("implemented", List.of("text", "image", "video", "audio", "template", "qa"));
            return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(body);
        }
        log.warn("[skill-api] {} 执行失败: {}", m.getId(), msg);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", msg);
        body.put("skillId", m.getId());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    private String haystack(SkillManifest m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getId()).append(' ').append(m.getName()).append(' ')
                .append(m.getDescription() == null ? "" : m.getDescription()).append(' ')
                .append(m.getCategory() == null ? "" : m.getCategory()).append(' ');
        if (m.getTags() != null) sb.append(String.join(" ", m.getTags()));
        return sb.toString().toLowerCase();
    }
}
