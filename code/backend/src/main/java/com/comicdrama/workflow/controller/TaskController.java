package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.dto.TaskProgress;
import com.comicdrama.workflow.service.TaskProgressService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 任务进度查询（sub-step 进度轮询 API）
 *
 * 前端流程：
 *   1. 调批量端点（如 /api/ai/image/batch）→ 立即返回 {taskId}
 *   2. 每 1.5-2s 轮询 GET /api/task/{taskId} 拿 {done, total, currentStep, status, results}
 */
@RestController
@RequestMapping("/api/task")
@RequiredArgsConstructor
public class TaskController {

    private static final Logger log = LoggerFactory.getLogger(TaskController.class);

    private final TaskProgressService taskService;

    @GetMapping("/{taskId}")
    public ResponseEntity<Map<String, Object>> getProgress(@PathVariable String taskId) {
        TaskProgress tp = taskService.get(taskId);
        Map<String, Object> response = new HashMap<>();
        if (tp == null) {
            response.put("found", false);
            response.put("error", "任务不存在或已过期");
            return ResponseEntity.status(404).body(response);
        }
        response.put("found", true);
        response.put("taskId", tp.getTaskId());
        response.put("type", tp.getType());
        response.put("total", tp.getTotal());
        response.put("done", tp.getDone());
        response.put("currentStep", tp.getCurrentStep());
        response.put("status", tp.getStatus());
        response.put("error", tp.getError());
        response.put("results", tp.getResults());
        response.put("progress", tp.getTotal() > 0 ? (double) tp.getDone() / tp.getTotal() : 0.0);
        return ResponseEntity.ok(response);
    }
}
