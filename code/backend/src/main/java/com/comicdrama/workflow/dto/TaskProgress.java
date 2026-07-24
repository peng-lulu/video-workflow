package com.comicdrama.workflow.dto;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 任务进度（sub-step 进度轮询用）
 * 灵感来自 Pavo 的 "X steps" 进度可视化
 */
public class TaskProgress {
    /** 任务 ID（UUID） */
    private String taskId;
    /** 任务类型（image-batch / video-batch / keyframe-batch 等） */
    private String type;
    /** 总步骤数 */
    private int total;
    /** 已完成步骤数 */
    private int done;
    /** 当前正在执行的步骤描述（例：'机甲手环'、'分镜 #3/11'） */
    private String currentStep;
    /** 状态：pending / running / completed / failed */
    private String status;
    /** 错误信息（失败时） */
    private String error;
    /** 已完成步骤的结果列表（例：每个 image 的 URL） */
    private List<Object> results = new ArrayList<>();
    /** 开始时间（毫秒） */
    private long startedAt = Instant.now().toEpochMilli();
    /** 最后更新时间（毫秒） */
    private long updatedAt = Instant.now().toEpochMilli();

    public TaskProgress() {}

    public TaskProgress(String taskId, String type, int total, int done, String currentStep,
                        String status, String error, List<Object> results) {
        this.taskId = taskId;
        this.type = type;
        this.total = total;
        this.done = done;
        this.currentStep = currentStep;
        this.status = status;
        this.error = error;
        this.results = results != null ? results : new ArrayList<>();
    }

    public String getTaskId() { return taskId; }
    public void setTaskId(String taskId) { this.taskId = taskId; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public int getTotal() { return total; }
    public void setTotal(int total) { this.total = total; }

    public int getDone() { return done; }
    public void setDone(int done) { this.done = done; }

    public String getCurrentStep() { return currentStep; }
    public void setCurrentStep(String currentStep) { this.currentStep = currentStep; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getError() { return error; }
    public void setError(String error) { this.error = error; }

    public List<Object> getResults() { return results; }
    public void setResults(List<Object> results) { this.results = results; }

    public long getStartedAt() { return startedAt; }
    public void setStartedAt(long startedAt) { this.startedAt = startedAt; }

    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }
}
