package com.comicdrama.workflow.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;

/**
 * 剧组（一部剧）：多集共享的容器。
 *
 * episodes 不建关联表，而是在 projects 上记 series_id + episode_no（多集管理），
 * 这样每一集仍是普通 Project，原有创作/画布链路完全不变。
 * globalLibraryData 是全剧资产库（人物/场景/道具/服装/音色），各集同步取用。
 */
@Entity
@Table(name = "series")
public class Series {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "global_library_data", columnDefinition = "TEXT")
    private String globalLibraryData;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();

    public Series() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getGlobalLibraryData() { return globalLibraryData; }
    public void setGlobalLibraryData(String globalLibraryData) { this.globalLibraryData = globalLibraryData; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
