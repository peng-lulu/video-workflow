package com.comicdrama.workflow.repository;

import com.comicdrama.workflow.entity.CanvasProject;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CanvasProjectRepository extends JpaRepository<CanvasProject, Long> {

    List<CanvasProject> findAllByOrderByUpdatedAtDesc();

    List<CanvasProject> findBySource(String source);

    List<CanvasProject> findByLinkedProjectId(Long linkedProjectId);
}
