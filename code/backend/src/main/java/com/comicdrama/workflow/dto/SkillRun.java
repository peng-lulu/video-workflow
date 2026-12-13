package com.comicdrama.workflow.dto;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 Skill 执行（运行记录）。
 *
 * MVP 存储：media/skills/runs/&lt;runId&gt;.json + index.jsonl（不引数据库迁移）。
 */
public class SkillRun {

    private String runId;
    private String skillId;
    /** running | done | failed */
    private String status = "running";
    private Map<String, Object> params = new LinkedHashMap<>();
    private Map<String, Object> outputs;
    private String error;
    private String startedAt;
    private String finishedAt;
    private long elapsedMs;

    /** 进程内计时用，不参与序列化 */
    private final transient long startedMs = System.currentTimeMillis();

    public SkillRun() {
    }

    public SkillRun(String runId, String skillId, Map<String, Object> params) {
        this.runId = runId;
        this.skillId = skillId;
        this.params = params == null ? new LinkedHashMap<>() : params;
        this.startedAt = OffsetDateTime.now().toString();
    }

    public void complete(Map<String, Object> outputs) {
        this.outputs = outputs;
        this.status = "done";
        finish();
    }

    public void fail(String error) {
        this.error = error;
        this.status = "failed";
        finish();
    }

    private void finish() {
        this.finishedAt = OffsetDateTime.now().toString();
        this.elapsedMs = System.currentTimeMillis() - startedMs;
    }

    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }

    public String getSkillId() { return skillId; }
    public void setSkillId(String skillId) { this.skillId = skillId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Map<String, Object> getParams() { return params; }
    public void setParams(Map<String, Object> params) { this.params = params; }

    public Map<String, Object> getOutputs() { return outputs; }
    public void setOutputs(Map<String, Object> outputs) { this.outputs = outputs; }

    public String getError() { return error; }
    public void setError(String error) { this.error = error; }

    public String getStartedAt() { return startedAt; }
    public void setStartedAt(String startedAt) { this.startedAt = startedAt; }

    public String getFinishedAt() { return finishedAt; }
    public void setFinishedAt(String finishedAt) { this.finishedAt = finishedAt; }

    public long getElapsedMs() { return elapsedMs; }
    public void setElapsedMs(long elapsedMs) { this.elapsedMs = elapsedMs; }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("skillId", skillId);
        m.put("status", status);
        m.put("params", params);
        m.put("outputs", outputs);
        m.put("error", error);
        m.put("startedAt", startedAt);
        m.put("finishedAt", finishedAt);
        m.put("elapsedMs", elapsedMs);
        return m;
    }
}
