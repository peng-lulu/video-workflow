package com.comicdrama.workflow.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * 画布 v2 · C1 数据层：独立创作空间（画布产品规划 v2 §1/§4）。
 *
 * 与 projects 表完全解耦——画布有自己的角色台账（castData）、镜头序列（clipsData）
 * 与时间轴（timeline），不复用、不回写现有「需求→故事→素材→分镜」流程的任何字段。
 * linkedProjectId 仅作来源溯源（source=continue 时记录来源项目），不做双向同步。
 *
 * 大字段统一 TEXT 存 JSON 字符串（与 Project 的 storyboardData/canvasData 同风格），
 * 由前端/controller 负责序列化，避免 JSON 列类型在 Postgres 上的迁移差异。
 * ddl-auto=update 会自动建表。
 */
@Entity
@Table(name = "canvas_projects")
public class CanvasProject {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String title;

    /** 来源：continue（从项目转入）| idea（一句话剧情）| replicate（爆款复刻导入） */
    @Column(nullable = false)
    private String source = "idea";

    /** 状态：draft | ready | rendering | done */
    @Column(nullable = false)
    private String status = "draft";

    /**
     * cast 台账 JSON：
     * {"characters":[{"id":"CH01","name":"","cardUrl":"","identity":"","locked":true}],
     *  "scenes":[{"id":"SC01","name":"","anchorUrl":"","lighting":"","locked":true}]}
     */
    @Column(name = "cast_data", columnDefinition = "TEXT")
    private String castData;

    /** 镜头序列 JSON：{"version":1,"clips":[{...castRefs/sceneRef...}],"timeline":{...}} */
    @Column(name = "clips_data", columnDefinition = "TEXT")
    private String clipsData;

    /** 时间轴 JSON：{"totalDuration":20,"renderedUrl":null} */
    @Column(columnDefinition = "TEXT")
    private String timeline;

    /** 来源项目 id（仅溯源，可空；绝不双向同步） */
    @Column(name = "linked_project_id")
    private Long linkedProjectId;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();

    public CanvasProject() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getCastData() { return castData; }
    public void setCastData(String castData) { this.castData = castData; }

    public String getClipsData() { return clipsData; }
    public void setClipsData(String clipsData) { this.clipsData = clipsData; }

    public String getTimeline() { return timeline; }
    public void setTimeline(String timeline) { this.timeline = timeline; }

    public Long getLinkedProjectId() { return linkedProjectId; }
    public void setLinkedProjectId(Long linkedProjectId) { this.linkedProjectId = linkedProjectId; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (updatedAt == null) updatedAt = LocalDateTime.now();
        if (source == null || source.isBlank()) source = "idea";
        if (status == null || status.isBlank()) status = "draft";
    }
}
