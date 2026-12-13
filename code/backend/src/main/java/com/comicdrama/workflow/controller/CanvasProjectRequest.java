package com.comicdrama.workflow.controller;

import java.util.Map;

/**
 * 画布 v2 创建/更新请求体（对应 canvas_projects）。
 *
 * castData / clipsData / timeline 用 Object 接收：前端可以传 JSON 字符串（沿用现有
 * axios 直存 JSON.stringify 的习惯），也可以直接传对象，controller 统一序列化落 TEXT。
 * structure* 只服务于「复刻导入」入口，创建/导入时把 structure.json 转成 clipsData。
 */
public class CanvasProjectRequest {
    private String title;
    private String source;
    private String status;
    private Object castData;
    private Object clipsData;
    private Object timeline;
    private Long linkedProjectId;
    /** 复刻导入：内联 structure 对象（前端解析上传的 structure.json 后直接传） */
    private Map<String, Object> structure;
    /** 防覆盖守卫：true 时允许空图覆盖非空画布（PUT /{id} 用） */
    private Boolean force;
    /** 复刻导入：structure.json 原文字符串 */
    private String structureJson;
    /** 复刻导入：structure.json 的本地绝对路径 */
    private String structurePath;
    /** 复刻导入：/api/replicate/teardown 返回的 jobId，服务端自己读 media/replicate/&lt;job&gt;/structure.json */
    private String jobId;

    public CanvasProjectRequest() {}

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Object getCastData() { return castData; }
    public void setCastData(Object castData) { this.castData = castData; }

    public Object getClipsData() { return clipsData; }
    public void setClipsData(Object clipsData) { this.clipsData = clipsData; }

    public Object getTimeline() { return timeline; }
    public void setTimeline(Object timeline) { this.timeline = timeline; }

    public Long getLinkedProjectId() { return linkedProjectId; }
    public void setLinkedProjectId(Long linkedProjectId) { this.linkedProjectId = linkedProjectId; }

    public Map<String, Object> getStructure() { return structure; }
    public void setStructure(Map<String, Object> structure) { this.structure = structure; }

    public Boolean getForce() { return force; }
    public void setForce(Boolean force) { this.force = force; }

    public String getStructureJson() { return structureJson; }
    public void setStructureJson(String structureJson) { this.structureJson = structureJson; }

    public String getStructurePath() { return structurePath; }
    public void setStructurePath(String structurePath) { this.structurePath = structurePath; }

    public String getJobId() { return jobId; }
    public void setJobId(String jobId) { this.jobId = jobId; }
}
