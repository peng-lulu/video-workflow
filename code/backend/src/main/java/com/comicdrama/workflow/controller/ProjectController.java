
package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.entity.Project;
import com.comicdrama.workflow.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private final ProjectRepository projectRepository;

    @GetMapping
    public ResponseEntity<java.util.List<Project>> getAllProjects() {
        return ResponseEntity.ok(projectRepository.findAllByOrderByUpdatedAtDesc());
    }

    @GetMapping("/{id}")
    public ResponseEntity<Project> getProjectById(@PathVariable Long id) {
        return projectRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public ResponseEntity<Project> createProject(@RequestBody ProjectRequest req) {
        Project project = new Project();
        project.setName(req.getName());
        project.setDescription(req.getDescription() != null ? req.getDescription() : "");
        if (req.getCurrentStep() != null) {
            project.setCurrentStep(req.getCurrentStep());
        }
        project.setStoryContent(req.getStoryContent());
        project.setAssetsData(req.getAssetsData());
        project.setStoryboardData(req.getStoryboardData());
        project.setVideoData(req.getVideoData());
        project.setImageData(req.getImageData());
        project.setLibraryData(req.getLibraryData());
        project.setRequirementData(req.getRequirementData());
        applyStatus(project, req.getStatus());
        return ResponseEntity.ok(projectRepository.save(project));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Project> updateProject(
            @PathVariable Long id,
            @RequestBody ProjectRequest req) {
        return projectRepository.findById(id)
                .map(project -> {
                    if (req.getName() != null) {
                        project.setName(req.getName());
                    }
                    if (req.getDescription() != null) {
                        project.setDescription(req.getDescription());
                    }
                    applyStatus(project, req.getStatus());
                    if (req.getCurrentStep() != null) {
                        project.setCurrentStep(req.getCurrentStep());
                    }
                    if (req.getStoryContent() != null) {
                        project.setStoryContent(req.getStoryContent());
                    }
                    if (req.getAssetsData() != null) {
                        project.setAssetsData(req.getAssetsData());
                    }
                    if (req.getStoryboardData() != null) {
                        project.setStoryboardData(req.getStoryboardData());
                    }
                    if (req.getVideoData() != null) {
                        project.setVideoData(req.getVideoData());
                    }
                    if (req.getImageData() != null) {
                        project.setImageData(req.getImageData());
                    }
                    if (req.getLibraryData() != null) {
                        project.setLibraryData(req.getLibraryData());
                    }
                    if (req.getRequirementData() != null) {
                        project.setRequirementData(req.getRequirementData());
                    }
                    return ResponseEntity.ok(projectRepository.save(project));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private void applyStatus(Project project, String status) {
        if (status == null || status.isBlank()) {
            return;
        }
        try {
            project.setStatus(Project.ProjectStatus.valueOf(status));
        } catch (IllegalArgumentException ignored) {
            // 非法状态值直接忽略，保留原值
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteProject(@PathVariable Long id) {
        if (projectRepository.existsById(id)) {
            projectRepository.deleteById(id);
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.notFound().build();
    }
}
