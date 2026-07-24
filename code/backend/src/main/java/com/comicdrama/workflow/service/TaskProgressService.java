package com.comicdrama.workflow.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.comicdrama.workflow.dto.TaskProgress;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 任务进度服务（sub-step 进度跟踪）
 *
 * 用法：
 *   1. controller 调用 createTask(type, total) 获取 taskId
 *   2. 异步执行时调用 increment(taskId, label) 更新进度
 *   3. 前端轮询 get(taskId) 拿最新进度
 *   4. 完成后调 complete(taskId, results)，失败调 fail(taskId, error)
 *
 * 注意：内存 Map，重启会清空。对短任务（< 5 分钟）足够。
 */
@Service
public class TaskProgressService {

    private static final Logger log = LoggerFactory.getLogger(TaskProgressService.class);

    private final ConcurrentMap<String, TaskProgress> tasks = new ConcurrentHashMap<>();

    /** 创建任务并返回 taskId */
    public String createTask(String type, int total) {
        String taskId = UUID.randomUUID().toString();
        TaskProgress tp = new TaskProgress();
        tp.setTaskId(taskId);
        tp.setType(type);
        tp.setTotal(total);
        tp.setDone(0);
        tp.setStatus("pending");
        tp.setCurrentStep("准备中...");
        tasks.put(taskId, tp);
        log.info("Task created: type={}, total={}, taskId={}", type, total, taskId);
        return taskId;
    }

    /** 标记任务开始执行 */
    public TaskProgress markRunning(String taskId) {
        TaskProgress tp = requireTask(taskId);
        tp.setStatus("running");
        touch(tp);
        return tp;
    }

    /** 完成一步（done + 1，更新 currentStep，可选追加 result） */
    public TaskProgress increment(String taskId, String currentStepLabel, Object result) {
        TaskProgress tp = requireTask(taskId);
        tp.setDone(tp.getDone() + 1);
        tp.setCurrentStep(currentStepLabel);
        if (result != null) {
            tp.getResults().add(result);
        }
        touch(tp);
        return tp;
    }

    /** 完成任务 */
    public TaskProgress complete(String taskId) {
        TaskProgress tp = requireTask(taskId);
        tp.setStatus("completed");
        tp.setCurrentStep("已完成");
        touch(tp);
        log.info("Task completed: taskId={}, done={}/{}", taskId, tp.getDone(), tp.getTotal());
        return tp;
    }

    /** 任务失败 */
    public TaskProgress fail(String taskId, String error) {
        TaskProgress tp = requireTask(taskId);
        tp.setStatus("failed");
        tp.setError(error);
        touch(tp);
        log.error("Task failed: taskId={}, error={}", taskId, error);
        return tp;
    }

    /** 拿当前进度（前端轮询用） */
    public TaskProgress get(String taskId) {
        return tasks.get(taskId);
    }

    private TaskProgress requireTask(String taskId) {
        TaskProgress tp = tasks.get(taskId);
        if (tp == null) {
            throw new IllegalArgumentException("Task not found: " + taskId);
        }
        return tp;
    }

    private void touch(TaskProgress tp) {
        tp.setUpdatedAt(System.currentTimeMillis());
    }
}
