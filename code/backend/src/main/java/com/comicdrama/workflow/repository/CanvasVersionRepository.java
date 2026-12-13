package com.comicdrama.workflow.repository;

import com.comicdrama.workflow.entity.CanvasVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CanvasVersionRepository extends JpaRepository<CanvasVersion, Long> {

    /** 新 → 旧（id 单调递增，比 createdAt 更可靠：同一秒内多次保存也不乱序） */
    List<CanvasVersion> findByCanvasIdOrderByIdDesc(Long canvasId);

    long countByCanvasId(Long canvasId);

    void deleteByCanvasId(Long canvasId);
}
