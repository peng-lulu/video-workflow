package com.comicdrama.workflow.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * 画布版本历史：每次图保存前把「旧图」快照进 canvas_versions。
 *
 * 一个 canvas 只保留最近 {@code CanvasVersionService.KEEP} 版（默认 20），
 * 超出按 id 从旧到新删除。graphJson 存 nodeGraph 原文（也兼容旧卡片流 clips 文档），
 * 恢复时原样写回 canvas_projects.clips_data。
 */
@Entity
@Table(name = "canvas_versions", indexes = {
        @Index(name = "idx_canvas_versions_canvas", columnList = "canvas_id")
})
public class CanvasVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属画布（canvas_projects.id，不做外键约束，画布删除后历史可独立留存/清理） */
    @Column(name = "canvas_id", nullable = false)
    private Long canvasId;

    /** 保存前的图原文（nodeGraph 的 {nodes,edges} 或旧版 {clips:[...]} 文档） */
    @Column(name = "graph_json", columnDefinition = "TEXT")
    private String graphJson;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    public CanvasVersion() {}

    public CanvasVersion(Long canvasId, String graphJson) {
        this.canvasId = canvasId;
        this.graphJson = graphJson;
        this.createdAt = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getCanvasId() { return canvasId; }
    public void setCanvasId(Long canvasId) { this.canvasId = canvasId; }

    public String getGraphJson() { return graphJson; }
    public void setGraphJson(String graphJson) { this.graphJson = graphJson; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (canvasId == null) throw new IllegalStateException("canvasId 不能为空");
    }
}
