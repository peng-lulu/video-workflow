package com.comicdrama.workflow.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "projects")
public class Project {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ProjectStatus status = ProjectStatus.IN_PROGRESS;

    @Column(columnDefinition = "TEXT")
    private String storyContent;

    @Column(columnDefinition = "TEXT")
    private String assetsData;

    @Column(columnDefinition = "TEXT")
    private String storyboardData;

    @Column(columnDefinition = "TEXT")
    private String videoData;

    @Column(name = "current_step")
    private Integer currentStep = 0;

    @Column(name = "requirement_data", columnDefinition = "TEXT")
    private String requirementData;

    @Column(name = "image_data", columnDefinition = "TEXT")
    private String imageData;

    @Column(name = "library_data", columnDefinition = "TEXT")
    private String libraryData;

    @Column(name = "canvas_data", columnDefinition = "TEXT")
    private String canvasData;

    /** 所属剧组（series.id）；为空 = 独立项目。 */
    @Column(name = "series_id")
    private Long seriesId;

    /** 在剧组里的集数（1 起）；同一 series_id 下唯一由业务层保证。 */
    @Column(name = "episode_no")
    private Integer episodeNo;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();

    public Project() {}

    public Project(Long id, String name, String description, ProjectStatus status,
                   String storyContent, String assetsData, String storyboardData,
                   String videoData, Integer currentStep, String requirementData,
                   String imageData, String libraryData,
                   LocalDateTime createdAt, LocalDateTime updatedAt) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.status = status;
        this.storyContent = storyContent;
        this.assetsData = assetsData;
        this.storyboardData = storyboardData;
        this.videoData = videoData;
        this.currentStep = currentStep;
        this.requirementData = requirementData;
        this.imageData = imageData;
        this.libraryData = libraryData;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public ProjectStatus getStatus() { return status; }
    public void setStatus(ProjectStatus status) { this.status = status; }

    public String getStoryContent() { return storyContent; }
    public void setStoryContent(String storyContent) { this.storyContent = storyContent; }

    public String getAssetsData() { return assetsData; }
    public void setAssetsData(String assetsData) { this.assetsData = assetsData; }

    public String getStoryboardData() { return storyboardData; }
    public void setStoryboardData(String storyboardData) { this.storyboardData = storyboardData; }

    public String getVideoData() { return videoData; }
    public void setVideoData(String videoData) { this.videoData = videoData; }

    public Integer getCurrentStep() { return currentStep; }
    public void setCurrentStep(Integer currentStep) { this.currentStep = currentStep; }

    public String getRequirementData() { return requirementData; }
    public void setRequirementData(String requirementData) { this.requirementData = requirementData; }

    public String getImageData() { return imageData; }
    public void setImageData(String imageData) { this.imageData = imageData; }

    public String getLibraryData() { return libraryData; }
    public void setLibraryData(String libraryData) { this.libraryData = libraryData; }

    public String getCanvasData() { return canvasData; }
    public void setCanvasData(String canvasData) { this.canvasData = canvasData; }

    public Long getSeriesId() { return seriesId; }
    public void setSeriesId(Long seriesId) { this.seriesId = seriesId; }

    public Integer getEpisodeNo() { return episodeNo; }
    public void setEpisodeNo(Integer episodeNo) { this.episodeNo = episodeNo; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public static ProjectBuilder builder() {
        return new ProjectBuilder();
    }

    public static class ProjectBuilder {
        private Long id;
        private String name;
        private String description;
        private ProjectStatus status = ProjectStatus.IN_PROGRESS;
        private String storyContent;
        private String assetsData;
        private String storyboardData;
        private String videoData;
        private Integer currentStep = 0;
        private String requirementData;
        private String imageData;
        private String libraryData;
        private LocalDateTime createdAt = LocalDateTime.now();
        private LocalDateTime updatedAt = LocalDateTime.now();

        ProjectBuilder() {}

        public ProjectBuilder id(Long id) { this.id = id; return this; }
        public ProjectBuilder name(String name) { this.name = name; return this; }
        public ProjectBuilder description(String description) { this.description = description; return this; }
        public ProjectBuilder status(ProjectStatus status) { this.status = status; return this; }
        public ProjectBuilder storyContent(String storyContent) { this.storyContent = storyContent; return this; }
        public ProjectBuilder assetsData(String assetsData) { this.assetsData = assetsData; return this; }
        public ProjectBuilder storyboardData(String storyboardData) { this.storyboardData = storyboardData; return this; }
        public ProjectBuilder videoData(String videoData) { this.videoData = videoData; return this; }
        public ProjectBuilder currentStep(Integer currentStep) { this.currentStep = currentStep; return this; }
        public ProjectBuilder requirementData(String requirementData) { this.requirementData = requirementData; return this; }
        public ProjectBuilder imageData(String imageData) { this.imageData = imageData; return this; }
        public ProjectBuilder libraryData(String libraryData) { this.libraryData = libraryData; return this; }
        public ProjectBuilder createdAt(LocalDateTime createdAt) { this.createdAt = createdAt; return this; }
        public ProjectBuilder updatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; return this; }

        public Project build() {
            return new Project(id, name, description, status, storyContent, assetsData,
                    storyboardData, videoData, currentStep, requirementData,
                    imageData, libraryData, createdAt, updatedAt);
        }
    }

    public enum ProjectStatus {
        IN_PROGRESS, COMPLETED, PAUSED
    }
}
