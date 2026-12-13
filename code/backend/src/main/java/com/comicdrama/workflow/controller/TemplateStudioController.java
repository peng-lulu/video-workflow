package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.service.LocalTemplateRenderer;
import com.comicdrama.workflow.service.TemplateStudioService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模板工作台：我的模板 CRUD + 源码读写 + AI 草稿 + 对话填参。
 *
 * 内置模板只读；所有写操作都限定在 _user/<id> 下（LocalTemplateRenderer 校验）。
 */
@RestController
@RequestMapping("/api/templates/openmotion")
@RequiredArgsConstructor
public class TemplateStudioController {

    private static final Logger log = LoggerFactory.getLogger(TemplateStudioController.class);

    private final LocalTemplateRenderer renderer;
    private final TemplateStudioService studio;

    @GetMapping("/categories")
    public Map<String, Object> categories() {
        return Map.of("categories", LocalTemplateRenderer.CATEGORIES);
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return save(body, false);
    }

    /**
     * 一站式创建：把表单生成的模板目录写入正式模板库
     * assets/templates/openmotion/&lt;id&gt;/（index.html + motion.js + TEMPLATE.md + preview.png），
     * 并在 catalog.json 中局部插入/更新条目（不整体重排）。
     *
     * 路径用 /library 区分于上面的「我的模板」创建（POST /api/templates/openmotion）。
     */
    @PostMapping("/library")
    public ResponseEntity<Map<String, Object>> createInLibrary(@RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(ok(renderer.saveOpenMotionTemplate(body)));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            log.error("[template-studio] 写入模板库失败", e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "写入模板库失败: " + e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        body.put("id", id);
        return save(body, true);
    }

    private ResponseEntity<Map<String, Object>> save(Map<String, Object> body, boolean update) {
        try {
            Map<String, Object> saved = renderer.saveUserTemplate(body);
            return ResponseEntity.status(update ? HttpStatus.OK : HttpStatus.CREATED).body(ok(saved));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            log.error("[template-studio] 保存失败", e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "保存失败: " + e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        try {
            renderer.deleteUserTemplate(id);
            return ResponseEntity.ok(ok(Map.of("id", id, "deleted", true)));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.FORBIDDEN, e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "删除失败: " + e.getMessage());
        }
    }

    @GetMapping("/{id}/source")
    public ResponseEntity<Map<String, Object>> source(@PathVariable String id) {
        try {
            return ResponseEntity.ok(ok(Map.of("id", id, "html", renderer.readTemplateSource(id),
                    "editable", renderer.isUserTemplate(id))));
        } catch (Exception e) {
            return error(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    @PostMapping("/draft")
    public Mono<ResponseEntity<Map<String, Object>>> draft(@RequestBody Map<String, Object> body) {
        String description = body.get("description") == null ? "" : String.valueOf(body.get("description"));
        return studio.draft(description)
                .map(d -> ResponseEntity.ok(ok(d)))
                .onErrorResume(e -> Mono.just(error(HttpStatus.BAD_REQUEST, friendly(e))));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/{id}/chat")
    public Mono<ResponseEntity<Map<String, Object>>> chat(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message"));
        List<Map<String, Object>> history = body.get("history") instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();
        Map<String, String> texts = new LinkedHashMap<>();
        if (body.get("texts") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> { if (v != null) texts.put(String.valueOf(k), String.valueOf(v)); });
        }
        return studio.chat(id, message, history, texts)
                .map(r -> ResponseEntity.ok(ok(r)))
                .onErrorResume(e -> Mono.just(error(
                        e instanceof IllegalArgumentException ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY,
                        friendly(e))));
    }

    private String friendly(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? "AI 服务暂时不可用，稍后再试" : m;
    }

    private Map<String, Object> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        if (data instanceof Map<?, ?> map) map.forEach((k, v) -> m.put(String.valueOf(k), v));
        else m.put("data", data);
        return m;
    }

    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", message);
        return ResponseEntity.status(status).body(m);
    }
}
