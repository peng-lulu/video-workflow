package com.comicdrama.workflow.controller;

/**
 * 项目创建/更新的请求体。
 * 用类型安全的 DTO 替代原先的 Map&lt;String,Object&gt; 手工映射：
 * 新字段只需在此声明一次，Jackson 自动绑定，避免"漏写一行就静默丢字段"
 * （需求卡 requirementData 就曾因此丢失）。
 * Spring Boot 默认 Jackson 忽略未知属性，前端多传的 id/createdAt/updatedAt 不会报错。
 */
public class ProjectRequest {
    private String name;
    private String description;
    private String status;
    private Integer currentStep;
    private String storyContent;
    private String assetsData;
    private String storyboardData;
    private String videoData;
    private String imageData;
    private String libraryData;
    private String requirementData;
    private String canvasData;
    private Long seriesId;
    private Integer episodeNo;

    public ProjectRequest() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Integer getCurrentStep() { return currentStep; }
    public void setCurrentStep(Integer currentStep) { this.currentStep = currentStep; }

    public String getStoryContent() { return storyContent; }
    public void setStoryContent(String storyContent) { this.storyContent = storyContent; }

    public String getAssetsData() { return assetsData; }
    public void setAssetsData(String assetsData) { this.assetsData = assetsData; }

    public String getStoryboardData() { return storyboardData; }
    public void setStoryboardData(String storyboardData) { this.storyboardData = storyboardData; }

    public String getVideoData() { return videoData; }
    public void setVideoData(String videoData) { this.videoData = videoData; }

    public String getImageData() { return imageData; }
    public void setImageData(String imageData) { this.imageData = imageData; }

    public String getLibraryData() { return libraryData; }
    public void setLibraryData(String libraryData) { this.libraryData = libraryData; }

    public String getRequirementData() { return requirementData; }
    public void setRequirementData(String requirementData) { this.requirementData = requirementData; }

    public String getCanvasData() { return canvasData; }
    public void setCanvasData(String canvasData) { this.canvasData = canvasData; }

    public Long getSeriesId() { return seriesId; }
    public void setSeriesId(Long seriesId) { this.seriesId = seriesId; }

    public Integer getEpisodeNo() { return episodeNo; }
    public void setEpisodeNo(Integer episodeNo) { this.episodeNo = episodeNo; }
}
