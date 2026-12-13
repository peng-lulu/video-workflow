package com.comicdrama.workflow.service;

import com.comicdrama.workflow.entity.CanvasVersion;
import com.comicdrama.workflow.repository.CanvasVersionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 画布版本历史服务：保存前快照旧图、列表摘要、按版本回滚，每个画布只保留最近 20 版。
 *
 * 多画布 / 多端并发时，历史列表按 id 倒序（id 单调递增，比 createdAt 可靠），
 * 超出上限的版本从最旧开始删。
 */
@Service
public class CanvasVersionService {

    private static final Logger log = LoggerFactory.getLogger(CanvasVersionService.class);

    /** 每个画布保留的版本数上限 */
    public static final int KEEP = 20;

    /** 标准工作流模板（空 cast、空镜）的节点数：不超过它且无内容才算「空图」 */
    public static final int DEFAULT_TEMPLATE_NODES = 6;

    private final CanvasVersionRepository repository;
    private final ObjectMapper objectMapper;

    public CanvasVersionService(CanvasVersionRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    // ==================== 快照 / 清理 ====================

    /** 保存前快照：与最新一版完全相同（自动保存的重复 PUT）时不重复入库 */
    @Transactional
    public CanvasVersion snapshot(Long canvasId, String graphJson) {
        return snapshot(canvasId, graphJson, false);
    }

    /**
     * @param always true 时即使与最新版相同也入库（恢复操作要求「先把当前图存进历史再覆盖」）
     */
    @Transactional
    public CanvasVersion snapshot(Long canvasId, String graphJson, boolean always) {
        if (canvasId == null || graphJson == null || graphJson.isBlank()) return null;
        List<CanvasVersion> existing = repository.findByCanvasIdOrderByIdDesc(canvasId);
        if (!always && !existing.isEmpty() && sameJson(existing.get(0).getGraphJson(), graphJson)) {
            return null;
        }
        CanvasVersion saved = repository.save(new CanvasVersion(canvasId, graphJson));
        prune(canvasId);
        log.info("[canvas-version] 快照 canvas={} version={} bytes={}", canvasId, saved.getId(), graphJson.length());
        return saved;
    }

    /** 只留最近 KEEP 版：id 倒序后从第 KEEP 条起全部删除 */
    private void prune(Long canvasId) {
        List<CanvasVersion> all = repository.findByCanvasIdOrderByIdDesc(canvasId);
        if (all.size() <= KEEP) return;
        List<CanvasVersion> stale = new ArrayList<>(all.subList(KEEP, all.size()));
        repository.deleteAll(stale);
        log.info("[canvas-version] 清理 canvas={} 旧版本 {} 条（保留 {}）", canvasId, stale.size(), KEEP);
    }

    // ==================== 查询 ====================

    /** 版本列表摘要：id / createdAt / 类型 / 节点数 / 是否含内容 / 字节数 */
    public List<Map<String, Object>> list(Long canvasId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CanvasVersion v : repository.findByCanvasIdOrderByIdDesc(canvasId)) {
            JsonNode n = parse(v.getGraphJson());
            boolean graph = isNodeGraph(n);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", v.getId());
            m.put("createdAt", v.getCreatedAt());
            m.put("kind", graph ? "nodeGraph" : n == null ? "unknown" : "legacyClips");
            m.put("nodeCount", graph ? n.path("nodes").size() : n == null ? 0 : n.path("clips").size());
            m.put("hasContent", hasContent(n));
            m.put("bytes", v.getGraphJson() == null ? 0 : v.getGraphJson().length());
            out.add(m);
        }
        return out;
    }

    /** 取版本并校验归属（防止用别的画布的 versionId 恢复） */
    public CanvasVersion find(Long canvasId, Long versionId) {
        if (canvasId == null || versionId == null) return null;
        CanvasVersion v = repository.findById(versionId).orElse(null);
        if (v == null || !canvasId.equals(v.getCanvasId())) return null;
        return v;
    }

    public long count(Long canvasId) {
        return repository.countByCanvasId(canvasId);
    }

    // ==================== 内容判定 ====================

    public JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonNode n = objectMapper.readTree(raw);
            if (n.isTextual()) n = objectMapper.readTree(n.asText());
            return n;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isNodeGraph(JsonNode n) {
        return n != null && n.isObject() && n.has("nodes") && n.get("nodes").isArray();
    }

    /**
     * 是否含真实内容（防覆盖守卫 / 版本摘要共用）：
     * 有 story、有 cast 条目、有 prompt、有产物（shots/url/image/video/film/clips），
     * 或节点数超过标准模板（说明用户自己加了结构）。两者都兼容 nodeGraph 与旧卡片流。
     */
    public boolean hasContent(JsonNode n) {
        if (n == null) return false;
        if (isNodeGraph(n)) {
            if (n.path("nodes").size() > DEFAULT_TEMPLATE_NODES) return true;
            for (JsonNode node : n.path("nodes")) {
                JsonNode d = node.path("data");
                if (!d.path("story").asText("").isBlank()) return true;
                for (String k : new String[]{"characters", "scenes", "props"}) {
                    if (d.path(k).isArray() && d.path(k).size() > 0) return true;
                }
                if (!d.path("prompt").asText("").isBlank()) return true;
                if (d.path("shots").isArray() && d.path("shots").size() > 0) return true;
                JsonNode o = node.path("outputs");
                if (o.path("shots").isArray() && o.path("shots").size() > 0) return true;
                if (o.path("clips").isArray() && o.path("clips").size() > 0) return true;
                for (String k : new String[]{"url", "image", "video", "film", "prompt", "story"}) {
                    if (!o.path(k).asText("").isBlank()) return true;
                }
            }
            return false;
        }
        // 旧卡片流：{clips:[...], story, timeline}
        if (!n.path("story").asText("").isBlank()) return true;
        if (n.path("clips").isArray() && n.path("clips").size() > 0) {
            for (JsonNode c : n.path("clips")) {
                if (!c.path("prompt").asText("").isBlank()) return true;
                for (String k : new String[]{"startFrameUrl", "endFrameUrl", "videoUrl"}) {
                    if (!c.path(k).asText("").isBlank()) return true;
                }
            }
            return true;
        }
        return false;
    }

    public boolean hasContent(String raw) {
        return hasContent(parse(raw));
    }

    private boolean sameJson(String a, String b) {
        if (a == null || b == null) return a == b;
        if (a.equals(b)) return true;
        try {
            JsonNode na = objectMapper.readTree(a);
            JsonNode nb = objectMapper.readTree(b);
            return na != null && na.equals(nb);
        } catch (Exception e) {
            return false;
        }
    }
}
