package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.entity.Project;
import com.comicdrama.workflow.entity.Series;
import com.comicdrama.workflow.repository.ProjectRepository;
import com.comicdrama.workflow.repository.SeriesRepository;
import com.comicdrama.workflow.service.SeriesLibraryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 剧组 + 多集管理 + 全剧资产库。
 *
 * 一部剧 = series 一行；每一集仍是普通 projects 行（series_id / episode_no），
 * 因此单集的创作、素材、分镜、画布链路完全复用，不需要第二套流程。
 */
@RestController
@RequestMapping("/api/series")
@RequiredArgsConstructor
public class SeriesController {

    private final SeriesRepository seriesRepository;
    private final ProjectRepository projectRepository;
    private final SeriesLibraryService libraryService;

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Series s : seriesRepository.findAllByOrderByUpdatedAtDesc()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("name", s.getName());
            m.put("description", s.getDescription());
            m.put("episodeCount", projectRepository.countBySeriesId(s.getId()));
            m.put("assetCount", libraryService.assetCount(s.getGlobalLibraryData()));
            m.put("createdAt", s.getCreatedAt());
            m.put("updatedAt", s.getUpdatedAt());
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable Long id) {
        return seriesRepository.findById(id).map(s -> {
            Map<String, Object> m = base(s);
            List<Map<String, Object>> episodes = new ArrayList<>();
            for (Project p : projectRepository.findBySeriesIdOrderByEpisodeNoAsc(id)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", p.getId());
                e.put("name", p.getName());
                e.put("episodeNo", p.getEpisodeNo());
                e.put("currentStep", p.getCurrentStep());
                e.put("status", p.getStatus());
                e.put("libraryAssetCount", libraryService.assetCount(p.getLibraryData()));
                e.put("updatedAt", p.getUpdatedAt());
                episodes.add(e);
            }
            m.put("episodes", episodes);
            return ResponseEntity.ok(m);
        }).orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        String name = str(body.get("name"));
        if (name.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "剧组名不能为空"));
        }
        Series s = new Series();
        s.setName(name);
        s.setDescription(str(body.get("description")));
        s.setGlobalLibraryData(str(body.get("globalLibraryData")));
        s = seriesRepository.save(s);
        return ResponseEntity.ok(base(s));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id,
                                                      @RequestBody Map<String, Object> body) {
        return seriesRepository.findById(id).map(s -> {
            if (body.containsKey("name") && !str(body.get("name")).isBlank()) s.setName(str(body.get("name")));
            if (body.containsKey("description")) s.setDescription(str(body.get("description")));
            if (body.containsKey("globalLibraryData")) s.setGlobalLibraryData(str(body.get("globalLibraryData")));
            s.setUpdatedAt(LocalDateTime.now());
            return ResponseEntity.ok(base(seriesRepository.save(s)));
        }).orElse(ResponseEntity.notFound().build());
    }

    /** 删除剧组：各集项目保留，只解除归属（不删用户的创作内容）。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id) {
        return seriesRepository.findById(id).map(s -> {
            List<Project> episodes = projectRepository.findBySeriesIdOrderByEpisodeNoAsc(id);
            for (Project p : episodes) {
                p.setSeriesId(null);
                p.setEpisodeNo(null);
                projectRepository.save(p);
            }
            seriesRepository.delete(s);
            return ResponseEntity.ok(Map.<String, Object>of("deleted", id, "detached", episodes.size()));
        }).orElse(ResponseEntity.notFound().build());
    }

    /** 新建一集：自动取下一集号，并继承全剧资产库。 */
    @PostMapping("/{id}/episodes")
    public ResponseEntity<Map<String, Object>> createEpisode(@PathVariable Long id,
                                                             @RequestBody(required = false) Map<String, Object> body) {
        return seriesRepository.findById(id).map(s -> {
            List<Project> episodes = projectRepository.findBySeriesIdOrderByEpisodeNoAsc(id);
            int next = episodes.stream()
                    .map(Project::getEpisodeNo)
                    .filter(n -> n != null)
                    .max(Integer::compareTo).orElse(0) + 1;
            String name = body == null ? "" : str(body.get("name"));
            Project p = new Project();
            p.setName(name.isBlank() ? "第" + next + "集" : name);
            p.setDescription(s.getDescription() == null ? "" : s.getDescription());
            p.setSeriesId(id);
            p.setEpisodeNo(next);
            p.setLibraryData(s.getGlobalLibraryData());
            p = projectRepository.save(p);
            return ResponseEntity.ok(Map.<String, Object>of(
                    "id", p.getId(), "name", p.getName(), "episodeNo", p.getEpisodeNo(),
                    "seriesId", id));
        }).orElse(ResponseEntity.notFound().build());
    }

    /**
     * 全剧同步：把全剧资产库合并进每一集，返回变更集数与资产数。
     * 各集独有的资产保留；同 id/同名条目以全剧库为准。
     */
    @PostMapping("/{id}/sync")
    public ResponseEntity<Map<String, Object>> sync(@PathVariable Long id) {
        return seriesRepository.findById(id).map(s -> {
            List<Project> episodes = projectRepository.findBySeriesIdOrderByEpisodeNoAsc(id);
            int changed = 0;
            for (Project p : episodes) {
                String merged = libraryService.mergeJson(s.getGlobalLibraryData(), p.getLibraryData());
                if (!merged.equals(p.getLibraryData())) {
                    p.setLibraryData(merged);
                    p.setUpdatedAt(LocalDateTime.now());
                    projectRepository.save(p);
                    changed++;
                }
            }
            return ResponseEntity.ok(Map.<String, Object>of(
                    "synced", episodes.size(), "changed", changed,
                    "assets", libraryService.assetCount(s.getGlobalLibraryData())));
        }).orElse(ResponseEntity.notFound().build());
    }

    private Map<String, Object> base(Series s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("name", s.getName());
        m.put("description", s.getDescription());
        m.put("globalLibraryData", s.getGlobalLibraryData());
        m.put("assetCount", libraryService.assetCount(s.getGlobalLibraryData()));
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
