
package com.comicdrama.workflow.repository;

import com.comicdrama.workflow.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ProjectRepository extends JpaRepository<Project, Long> {
    
    List<Project> findByStatus(Project.ProjectStatus status);
    
    List<Project> findAllByOrderByUpdatedAtDesc();

    /** 剧组下的全部集，按集数排序（多集管理）。 */
    List<Project> findBySeriesIdOrderByEpisodeNoAsc(Long seriesId);

    long countBySeriesId(Long seriesId);
}
