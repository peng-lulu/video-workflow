package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.entity.CanvasProject;
import com.comicdrama.workflow.entity.CanvasVersion;
import com.comicdrama.workflow.entity.Project;
import com.comicdrama.workflow.repository.CanvasProjectRepository;
import com.comicdrama.workflow.repository.ProjectRepository;
import com.comicdrama.workflow.service.CanvasVersionService;
import com.comicdrama.workflow.service.SceneViews;
import com.comicdrama.workflow.service.ScriptDoctorService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 画布 v2（独立创作空间）后端：C1 数据层 + C2 三种创建入口 + C3 cast 台账注入。
 *
 * 独立性纪律（owner 定调，画布产品规划 v2 §1）：
 *   - 只操作 canvas_projects 表，绝不写 projects 表（linkedProjectId 仅溯源）；
 *   - 「从项目转入」是快照复制：读 projects.storyboardData 一次，转成自己的 clipsData；
 *   - 一句话剧情不复用 POST /api/projects/{id}/canvas/generate（那个写 projects 表），
 *     这里读同一份老李 director SKILL.md 方法论，经 magpie 文本模型直出画布结构。
 */
@RestController
@RequestMapping("/api/canvas-projects")
public class CanvasProjectController {

    private static final Logger log = LoggerFactory.getLogger(CanvasProjectController.class);

    /** 老李 director 方法论（与 ProjectController 同一份 skill 原文，只读前 6000 字） */
    private static final String DIRECTOR_SKILL =
            "D:/AgentDirs/.agents/skills/manju-laoli-skill/short-drama-director/SKILL.md";

    /** 复刻拆解产物目录（structure.json 所在） */
    private static final String REPLICATE_SUBDIR = "replicate";

    private final CanvasProjectRepository canvasRepository;
    private final ProjectRepository projectRepository;
    private final ObjectMapper objectMapper;
    private final MagpieClient magpieClient;
    private final com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs;
    private final com.comicdrama.workflow.service.CanvasGraphService graphService;
    private final CanvasVersionService versionService;
    private final com.comicdrama.workflow.service.FilmReviewService filmReviewService;
    private final com.comicdrama.workflow.service.ContinuityService continuityService;
    private final ScriptDoctorService scriptDoctorService;

    /** 409 守卫的固定文案（前端按 error 显示 + 「查看历史版本」入口） */
    static final String EMPTY_OVERWRITE_ERROR = "检测到空图覆盖非空画布，已拒绝；如确认覆盖请带 force=true";

    public CanvasProjectController(CanvasProjectRepository canvasRepository,
                                   ProjectRepository projectRepository,
                                   ObjectMapper objectMapper,
                                   MagpieClient magpieClient,
                                   com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs,
                                   com.comicdrama.workflow.service.CanvasGraphService graphService,
                                   CanvasVersionService versionService,
                                   com.comicdrama.workflow.service.FilmReviewService filmReviewService,
                                   com.comicdrama.workflow.service.ContinuityService continuityService,
                                   ScriptDoctorService scriptDoctorService) {
        this.canvasRepository = canvasRepository;
        this.projectRepository = projectRepository;
        this.objectMapper = objectMapper;
        this.magpieClient = magpieClient;
        this.mediaDirs = mediaDirs;
        this.graphService = graphService;
        this.versionService = versionService;
        this.filmReviewService = filmReviewService;
        this.continuityService = continuityService;
        this.scriptDoctorService = scriptDoctorService;
    }

    // ==================== C1-C3 节点画布（React Flow） ====================

    /** 连线约束 / handle 表：前端启动时拉一次，本地即时校验非法连接 */
    @GetMapping("/schema")
    public ResponseEntity<Map<String, Object>> schema() {
        return ResponseEntity.ok(graphService.schema());
    }

    /**
     * 读节点图。clipsData 是图就直接回；是旧卡片流（version 2 的 clips）就现场派生一份等价图
     * 并标 migrated=true —— 本方法绝不写库，用户在前端保存时才落库（存储层只存图不解释）。
     */
    @GetMapping("/{id}/graph")
    public ResponseEntity<Map<String, Object>> graph(@PathVariable Long id) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            ObjectNode g = graphService.parseGraph(canvas.getClipsData());
            resp.put("migrated", false);
            if (g == null) {
                g = graphService.graphFromLegacy(canvas);
                resp.put("migrated", true);
            }
            resp.put("graph", g);
            resp.put("canvas", canvas);
            return ResponseEntity.ok(resp);
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 保存节点图（body: {graph} 或 {nodes, edges}）。写 clipsData = nodeGraph 原文，
     * 同时把 cast 节点镜像进 cast_data、storyboard 派生镜序镜像进 timeline，
     * 让列表页「N 镜」与旧接口继续可用。projects 表一个字节都不碰。
     */
    @PutMapping("/{id}/graph")
    public ResponseEntity<Map<String, Object>> saveGraph(@PathVariable Long id,
                                                         @RequestBody Map<String, Object> req,
                                                         @RequestParam(name = "force", required = false) Boolean forceParam) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            try {
                Object graphObj = req.get("graph") != null ? req.get("graph") : req;
                String raw = graphObj instanceof String s ? s : objectMapper.writeValueAsString(graphObj);
                ObjectNode g = graphService.parseGraph(raw);
                if (g == null) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of(
                            "error", "不是合法节点图（需要 {nodes:[...], edges:[...]}）"));
                }
                // 连线校验：逐条比对 EDGE_RULES/句柄表，非法连线（如 text[story] → render[clips]）直接 400
                String edgeErr = graphService.edgeErrors(g);
                if (edgeErr != null) {
                    log.warn("[canvas] 拒绝非法连线 canvas={} 原因={}", id, edgeErr);
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "非法连线: " + edgeErr));
                }
                // 防覆盖守卫：空图覆盖非空画布 → 409，除非显式 force=true
                boolean force = truthy(req.get("force")) || Boolean.TRUE.equals(forceParam);
                if (!force && !versionService.hasContent(g) && canvasHasContent(canvas)) {
                    log.warn("[canvas] 拒绝空图覆盖 canvas={} 旧节点数={}", id, nodeCount(canvas.getClipsData()));
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.<String, Object>of(
                            "error", EMPTY_OVERWRITE_ERROR));
                }
                // 保存前把旧图快照进 canvas_versions（每个画布只留最近 20 版）
                versionService.snapshot(canvas.getId(), canvas.getClipsData());
                g.remove("force");
                g.put("version", 3);
                g.put("kind", "nodeGraph");
                canvas.setClipsData(graphService.write(g));
                canvas.setCastData(graphService.castMirror(graphService.castMirrorOf(g)));
                canvas.setTimeline(objectMapper.writeValueAsString(timelineMirror(g)));
                if (req.get("status") != null && !String.valueOf(req.get("status")).isBlank()) {
                    canvas.setStatus(String.valueOf(req.get("status")).trim());
                } else if ("draft".equals(canvas.getStatus()) && g.path("nodes").size() > 0) {
                    canvas.setStatus("ready");
                }
                canvas.setUpdatedAt(LocalDateTime.now());
                CanvasProject saved = canvasRepository.save(canvas);
                resp.put("canvas", saved);
                resp.put("nodeCount", g.path("nodes").size());
                resp.put("clipCount", graphService.clipsMirror(g).size());
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "保存节点图失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 执行单个节点（body 可选 {patch:{...}} 先写 data 再跑），结果写回 node.outputs + data.status */
    @PostMapping("/{id}/nodes/{nodeId}/run")
    public ResponseEntity<Map<String, Object>> runNode(@PathVariable Long id,
                                                       @PathVariable String nodeId,
                                                       @RequestBody(required = false) Map<String, Object> req) {
        return runNodeInternal(id, nodeId, req, false);
    }

    /** 从该节点起按拓扑序执行整条链（剧情 → 分镜 → 帧图 → 视频 → 拼接） */
    @PostMapping("/{id}/nodes/{nodeId}/run-chain")
    public ResponseEntity<Map<String, Object>> runChain(@PathVariable Long id,
                                                        @PathVariable String nodeId,
                                                        @RequestBody(required = false) Map<String, Object> req) {
        return runNodeInternal(id, nodeId, req, true);
    }

    private ResponseEntity<Map<String, Object>> runNodeInternal(Long id, String nodeId,
                                                                Map<String, Object> req, boolean chain) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            try {
                ObjectNode g = graphService.parseGraph(canvas.getClipsData());
                if (g == null) g = graphService.graphFromLegacy(canvas);
                if (graphService.findNode(g, nodeId) == null) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of(
                            "error", "节点不存在: " + nodeId + "（画布可能刚被别处改过，刷新重试）"));
                }
                // 先落用户此刻的编辑，避免「后端跑完 → 前端旧图覆盖」丢改动
                if (req != null && req.get("data") instanceof Map<?, ?> patch) {
                    ObjectNode data = (ObjectNode) graphService.findNode(g, nodeId).path("data");
                    patch.forEach((k, v) -> data.set(String.valueOf(k), objectMapper.valueToTree(v)));
                }
                long t0 = System.currentTimeMillis();
                List<Map<String, Object>> results = chain
                        ? graphService.executeChain(g, nodeId)
                        : List.of(graphService.executeNode(g, nodeId));
                int failed = 0;
                for (Map<String, Object> r : results) if (!Boolean.TRUE.equals(r.get("ok"))) failed++;
                canvas.setClipsData(graphService.write(g));
                canvas.setCastData(graphService.castMirror(graphService.castMirrorOf(g)));
                canvas.setTimeline(objectMapper.writeValueAsString(timelineMirror(g)));
                if (failed == 0 && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))) {
                    canvas.setStatus("ready");
                }
                canvas.setUpdatedAt(LocalDateTime.now());
                // 实体在事务外是游离态：不显式 save 的话节点产物只回到响应里，不落库
                canvasRepository.save(canvas);
                resp.put("results", results);
                resp.put("graph", g);
                resp.put("elapsedMs", System.currentTimeMillis() - t0);
                resp.put("canvas", canvas);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                log.error("[canvas-node] 执行失败 canvas={} node={}", id, nodeId, e);
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "执行失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 审片评估：对 render 节点的成片做技术检测 + 视觉评分，结果写回节点 outputs.review。
     * body 可选 {nodeId?, url?}：不传 nodeId 时取第一个有成片的 render 节点。
     * 只调视觉理解，不生图/生视频，不消耗生图生视频额度。
     */
    @PostMapping("/{id}/review")
    public ResponseEntity<Map<String, Object>> review(@PathVariable Long id,
                                                     @RequestBody(required = false) Map<String, Object> req) {
        return canvasRepository.findById(id).map(canvas -> {
            try {
                ObjectNode g = graphService.parseGraph(canvas.getClipsData());
                if (g == null) g = graphService.graphFromLegacy(canvas);
                String nodeId = req != null && req.get("nodeId") != null ? String.valueOf(req.get("nodeId")).trim() : "";
                JsonNode node = nodeId.isEmpty() ? firstRenderNode(g) : graphService.findNode(g, nodeId);
                if (node == null) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error",
                            nodeId.isEmpty() ? "画布里没有 render 节点" : "节点不存在: " + nodeId));
                }
                String url = req != null && req.get("url") != null ? String.valueOf(req.get("url")).trim() : "";
                if (url.isEmpty()) url = node.path("outputs").path("url").asText("");
                if (url.isEmpty()) url = node.path("data").path("outputs").path("url").asText("");
                if (url.isEmpty()) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error",
                            "该节点还没有成片，先点「拼接成片」再审片"));
                }
                Map<String, Object> context = new LinkedHashMap<>();
                context.put("expectedDuration", node.path("outputs").path("expectedDuration").asDouble(0));
                context.put("clipCount", node.path("outputs").path("clips").asInt(0));
                context.put("shotPrompts", shotPrompts(g));
                context.put("upstreamDigest", graphService.upstreamDigest(g, node.path("id").asText()));
                Map<String, Object> review = filmReviewService.review(url, context);

                // 审片结果随图落库：节点 outputs.review（前端 applyGraph 后评分卡直接显示）
                ObjectNode data = (ObjectNode) node.path("data");
                ObjectNode outputs = data.path("outputs") instanceof ObjectNode o ? o : data.putObject("outputs");
                outputs.set("review", objectMapper.valueToTree(review));
                ((ObjectNode) node).set("outputs", outputs.deepCopy());
                canvas.setClipsData(graphService.write(g));
                canvas.setUpdatedAt(LocalDateTime.now());
                canvasRepository.save(canvas);

                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("review", review);
                resp.put("graph", g);
                resp.put("canvas", canvas);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                log.error("[canvas-review] 审片失败 canvas={}", id, e);
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "审片失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 第一个有成片的 render 节点；都没有成片就取第一个 render 节点（好给出「先拼接」的提示） */
    private JsonNode firstRenderNode(ObjectNode graph) {
        JsonNode fallback = null;
        for (JsonNode n : graph.path("nodes")) {
            if (!"render".equals(n.path("type").asText())) continue;
            if (!n.path("outputs").path("url").asText("").isBlank()) return n;
            if (fallback == null) fallback = n;
        }
        return fallback;
    }

    /** 分镜提示词（最多 12 条）：给审片模型当创作意图上下文 */
    private List<String> shotPrompts(ObjectNode graph) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : graph.path("nodes")) {
            String t = n.path("type").asText();
            if (!"storyboard".equals(t) && !"director".equals(t)) continue;
            for (JsonNode s : n.path("outputs").path("shots")) {
                String p = s.path("prompt").asText("");
                if (p.isBlank()) continue;
                String st = s.path("shotType").asText("");
                int dur = s.path("duration").asInt(0);
                out.add((st.isBlank() ? "" : st + "·") + (dur > 0 ? dur + "s·" : "") + p);
                if (out.size() >= 12) return out;
            }
        }
        return out;
    }

    /** 右侧对话面板：选中节点 → 带节点上下文与上游摘要问模型 → 返回建议（不落库） */
    @PostMapping("/{id}/chat")
    public ResponseEntity<Map<String, Object>> chat(@PathVariable Long id,
                                                    @RequestBody Map<String, Object> req) {
        return canvasRepository.findById(id).map(canvas -> {
            String nodeId = req.get("nodeId") == null ? "" : String.valueOf(req.get("nodeId"));
            String instruction = req.get("instruction") == null ? "" : String.valueOf(req.get("instruction"));
            if (nodeId.isBlank()) {
                return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "nodeId 不能为空（先选中节点）"));
            }
            ObjectNode g = graphService.parseGraph(canvas.getClipsData());
            if (g == null) g = graphService.graphFromLegacy(canvas);
            Map<String, Object> resp = graphService.chatOnNode(g, nodeId, instruction);
            resp.put("upstream", graphService.upstreamDigest(g, nodeId));
            return ResponseEntity.ok(resp);
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 重置为标准工作流模板（剧情→资产→分镜→帧图→视频→成片）。
     *  守卫：画布已有内容（节点或资产）时必须显式 force=true 才允许覆盖，
     *  避免「点载入模板」误触整体覆盖丢数据（12-15 事故根因）。确认覆盖前留一个回滚快照。 */
    @PostMapping("/{id}/graph/init")
    public ResponseEntity<Map<String, Object>> initGraph(@PathVariable Long id,
                                                         @RequestParam(name = "force", required = false) Boolean forceParam) {
        return canvasRepository.findById(id).map(canvas -> {
            try {
                ObjectNode cur = graphService.parseGraph(canvas.getClipsData());
                boolean force = Boolean.TRUE.equals(forceParam);
                boolean hasCur = cur != null && versionService.hasContent(cur);
                boolean hasAssets = countCast(canvas.getCastData()) > 0;
                if (!force && (hasCur || hasAssets)) {
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.<String, Object>of(
                            "error", "画布已有内容，载入模板将整体覆盖并丢失现状；确认请带 force=true"));
                }
                // 有内容且确认重置：先留回滚快照，再覆盖
                if (hasCur || hasAssets) versionService.snapshot(canvas.getId(), canvas.getClipsData());
                ObjectNode g = graphService.standardGraph(Map.of(
                        "characters", List.of(), "scenes", List.of(), "props", List.of()), List.of(), "");
                canvas.setClipsData(graphService.write(g));
                canvas.setCastData(emptyCastJson());
                canvas.setStatus("draft");
                canvas.setUpdatedAt(LocalDateTime.now());
                return ResponseEntity.ok(Map.of("canvas", canvasRepository.save(canvas), "graph", g));
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of("error", e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ==================== 画风（canvas 级 style 锁） ====================

    /** 参考图 → 风格 token 的视觉提示词（magpie 视觉模型） */
    private static final String STYLE_VISION_PROMPT =
            "你是影视画风分析器。看这张参考图，输出一句可直接拼进视频/分镜提示词的中文「风格 token」："
            + "包含媒介与质感、色彩倾向、光线氛围、笔触/材质，40-80 字。"
            + "不要解释、不要引号、不要换行。若它明显接近下列某种风格，就以「风格名：」开头："
            + "写实电影感 / 国风水墨 / 3D 动漫 / 日式 2D 动漫 / 赛博朋克 / 黑白默片 / 港式警匪 / 武侠大片。";

    /** 内置画风库（style_tokens.json 8 种）：新建画布 / 生成前的风格选择器 */
    @GetMapping("/styles")
    public ResponseEntity<Map<String, Object>> styles() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("styles", graphService.styleCatalog());
        resp.put("maxVideoSeconds", AiController.MAX_VIDEO_SECONDS);
        return ResponseEntity.ok(resp);
    }

    /**
     * 选定画风并写进画布。body 二选一：
     *   {styleId}  内置风格 id/label（复用 style_tokens.json）
     *   {refImage} 参考图（图片 URL / data URL / 本地路径）→ magpie 视觉模型看图输出风格 token
     * 结果存图根 style:{id,label,token,refImage}，并同步到分镜/资产节点的 data.style。
     */
    @PostMapping("/{id}/style")
    public ResponseEntity<Map<String, Object>> applyStyle(@PathVariable Long id,
                                                          @RequestBody Map<String, Object> req) {
        return canvasRepository.findById(id).map(canvas -> {
            try {
                ObjectNode g = graphService.parseGraph(canvas.getClipsData());
                if (g == null) g = graphService.graphFromLegacy(canvas);
                String styleId = req.get("styleId") == null ? "" : String.valueOf(req.get("styleId")).trim();
                String refImage = req.get("refImage") == null ? "" : String.valueOf(req.get("refImage")).trim();
                Map<String, Object> style = new LinkedHashMap<>();
                if (!styleId.isBlank()) {
                    Map<String, Object> entry = graphService.styleById(styleId);
                    if (entry == null) {
                        return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "未知画风: " + styleId));
                    }
                    style.put("id", entry.get("id"));
                    style.put("label", entry.get("label"));
                    style.put("token", entry.get("token"));
                    style.put("refImage", "");
                } else if (!refImage.isBlank()) {
                    Path img = saveStyleRefImage(refImage);
                    String raw = magpieClient.chatVision(List.of(img), STYLE_VISION_PROMPT);
                    String text = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
                    if (text.isBlank()) throw new IllegalStateException("视觉模型没有返回风格描述");
                    String label = "参考图风格";
                    String token = text;
                    int colon = text.indexOf('：');
                    if (colon <= 0 || colon > 20) colon = text.indexOf(':');
                    if (colon > 0 && colon <= 20) {
                        label = text.substring(0, colon).trim();
                        token = text.substring(colon + 1).trim();
                    }
                    style.put("id", "ref-image");
                    style.put("label", label);
                    style.put("token", token);
                    style.put("refImage", refImage.startsWith("data:") ? "/media/uploads/" + img.getFileName() : refImage);
                    style.put("extracted", true);
                } else {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of(
                            "error", "styleId 或 refImage 至少传一个"));
                }
                graphService.applyStyleToGraph(g, style);
                canvas.setClipsData(graphService.write(g));
                canvas.setCastData(graphService.castMirror(graphService.castMirrorOf(g)));
                canvas.setUpdatedAt(LocalDateTime.now());
                canvasRepository.save(canvas);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("style", style);
                resp.put("graph", g);
                resp.put("canvas", canvas);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                log.error("[canvas-style] 失败 canvas={}", id, e);
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "设置画风失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 参考图落到本地可读文件（data URL 解码 / 外链下载 / /media 路径 / 绝对路径）。 */
    private Path saveStyleRefImage(String ref) throws Exception {
        String v = ref.trim();
        if (v.startsWith("data:")) {
            int comma = v.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("data URL 不完整");
            String mime = v.substring(5, Math.max(5, v.indexOf(';', 5)));
            String ext = mime.contains("png") ? ".png" : mime.contains("webp") ? ".webp" : ".jpg";
            byte[] bytes = java.util.Base64.getDecoder().decode(v.substring(comma + 1));
            Path f = mediaDirs.getUploads().resolve("style-ref-" + System.currentTimeMillis() + ext);
            Files.createDirectories(f.getParent());
            Files.write(f, bytes);
            return f;
        }
        if (v.startsWith("http://") || v.startsWith("https://")) {
            java.net.http.HttpResponse<byte[]> r = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(v)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() / 100 != 2) throw new IllegalStateException("参考图下载失败 HTTP " + r.statusCode());
            String name = v.replaceAll("[?#].*$", "");
            name = name.substring(name.lastIndexOf('/') + 1);
            if (!name.contains(".")) name = name + ".jpg";
            Path f = mediaDirs.getUploads().resolve("style-ref-" + System.currentTimeMillis() + "-" + name);
            Files.createDirectories(f.getParent());
            Files.write(f, r.body());
            return f;
        }
        if (v.startsWith("/media/")) {
            Path p = mediaDirs.getBase().resolve(v.substring("/media/".length()));
            if (Files.exists(p)) return p;
            throw new IllegalArgumentException("参考图不存在: " + v);
        }
        Path p = Path.of(v);
        if (Files.exists(p)) return p;
        throw new IllegalArgumentException("参考图不存在: " + v);
    }

    // ==================== 版本历史（canvas_versions） ====================

    /** 版本列表（新 → 旧，最多 20 条）：id / createdAt / 节点数摘要 */
    @GetMapping("/{id}/versions")
    public ResponseEntity<Map<String, Object>> versions(@PathVariable Long id) {
        if (!canvasRepository.existsById(id)) return ResponseEntity.notFound().build();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("versions", versionService.list(id));
        resp.put("total", versionService.count(id));
        resp.put("keep", CanvasVersionService.KEEP);
        return ResponseEntity.ok(resp);
    }

    /** 回滚到指定版本：先把当前图存进历史，再用该版本覆盖（恢复本身也能再被恢复） */
    @PostMapping("/{id}/restore/{versionId}")
    public ResponseEntity<Map<String, Object>> restore(@PathVariable Long id,
                                                       @PathVariable Long versionId) {
        return canvasRepository.findById(id).map(canvas -> {
            CanvasVersion v = versionService.find(id, versionId);
            if (v == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.<String, Object>of(
                        "error", "版本不存在或不属于该画布: " + versionId));
            }
            try {
                versionService.snapshot(canvas.getId(), canvas.getClipsData(), true);
                canvas.setClipsData(v.getGraphJson());
                ObjectNode g = graphService.parseGraph(v.getGraphJson());
                if (g != null) {
                    canvas.setCastData(graphService.castMirror(graphService.castMirrorOf(g)));
                    canvas.setTimeline(objectMapper.writeValueAsString(timelineMirror(g)));
                }
                if ("draft".equals(canvas.getStatus())) canvas.setStatus("ready");
                canvas.setUpdatedAt(LocalDateTime.now());
                CanvasProject saved = canvasRepository.save(canvas);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("canvas", saved);
                resp.put("graph", g);
                resp.put("restoredFrom", v.getId());
                resp.put("restoredAt", v.getCreatedAt());
                log.info("[canvas] 恢复版本 canvas={} version={}", id, versionId);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "恢复版本失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** timeline 字段镜像（列表页/旧接口读镜数与成片地址；真源仍是 clipsData 的 nodeGraph） */
    private Map<String, Object> timelineMirror(ObjectNode graph) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalDuration", totalDurationOf(graph));
        m.put("clipCount", graphService.clipsMirror(graph).size());
        m.put("nodeCount", graph.path("nodes").size());
        m.put("edgeCount", graph.path("edges").size());
        m.put("renderedUrl", firstRenderUrl(graph));
        return m;
    }

    private int totalDurationOf(ObjectNode graph) {
        int total = 0;
        for (Map<String, Object> c : graphService.clipsMirror(graph)) {
            Object d = c.get("duration");
            total += d instanceof Number n ? n.intValue() : 0;
        }
        return total;
    }

    private String firstRenderUrl(ObjectNode graph) {
        for (JsonNode n : graph.path("nodes")) {
            if (!"render".equals(n.path("type").asText())) continue;
            String u = n.path("outputs").path("url").asText("");
            if (!u.isBlank()) return u;
        }
        return null;
    }

    // ==================== C1 CRUD ====================

    /** 列表：附带派生的 clipCount / castCount，前端画布卡片直接显示「N 镜」 */
    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CanvasProject c : canvasRepository.findAllByOrderByUpdatedAtDesc()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("title", c.getTitle());
            m.put("source", c.getSource());
            m.put("status", c.getStatus());
            m.put("linkedProjectId", c.getLinkedProjectId());
            m.put("createdAt", c.getCreatedAt());
            m.put("updatedAt", c.getUpdatedAt());
            m.put("clipCount", countClips(c.getClipsData()));
            m.put("castCount", countCast(c.getCastData()));
            m.put("hasTimeline", c.getTimeline() != null && !c.getTimeline().isBlank());
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    /** 详情：完整实体（含 castData / clipsData / timeline 原文） */
    @GetMapping("/{id}")
    public ResponseEntity<CanvasProject> get(@PathVariable Long id) {
        return canvasRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * 创建。三种 source 入口共用：
     *   continue  → 带 linkedProjectId，服务端把该项目 storyboardData 快照成 clipsData
     *   idea      → 只建空画布，随后 POST /{id}/generate-story 填 clips
     *   replicate → 带 structure（或 structureJson / structurePath / jobId），服务端转 clips
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CanvasProjectRequest req) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (req.getTitle() == null || req.getTitle().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "title 不能为空"));
        }
        String source = normalizeSource(req.getSource());
        CanvasProject canvas = new CanvasProject();
        canvas.setTitle(req.getTitle().trim());
        canvas.setSource(source);
        canvas.setStatus(req.getStatus() == null || req.getStatus().isBlank() ? "draft" : req.getStatus().trim());
        canvas.setCastData(normalizeJsonField(req.getCastData(), emptyCastJson(), resp, "castData"));
        // 默认带标准工作流模板；continue/replicate 入口随后会用自己的内容覆盖
        canvas.setClipsData(normalizeJsonField(req.getClipsData(), standardTemplateJson(), resp, "clipsData"));
        canvas.setTimeline(normalizeJsonField(req.getTimeline(), emptyTimelineJson(), resp, "timeline"));

        // ① 从项目转入：快照 storyboardData（只读 projects 表，绝不回写）
        if (req.getLinkedProjectId() != null) {
            canvas.setLinkedProjectId(req.getLinkedProjectId());
            boolean wantsSnapshot = req.getClipsData() == null;
            if (wantsSnapshot) {
                ResponseEntity<Map<String, Object>> fail = snapshotFromProject(req.getLinkedProjectId(), canvas, resp);
                if (fail != null) return fail;
            }
        }

        // ③ 复刻导入：structure.json → clipsData
        if (req.getStructure() != null || req.getStructureJson() != null
                || req.getStructurePath() != null || req.getJobId() != null) {
            JsonNode structure;
            try {
                structure = loadStructure(req);
            } catch (Exception e) {
                return ResponseEntity.badRequest().body(Map.of("error", "读取 structure 失败: " + e.getMessage()));
            }
            if (structure == null) {
                return ResponseEntity.badRequest().body(Map.of("error",
                        "structure 为空（支持 structure 对象 / structureJson 字符串 / structurePath 路径 / jobId）"));
            }
            try {
                applyStructure(structure, canvas, resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.of("error", "structure 转 clips 失败: " + e.getMessage()));
            }
            canvas.setSource("replicate");
        }

        CanvasProject saved = canvasRepository.save(canvas);
        resp.put("canvas", saved);
        return ResponseEntity.ok(resp);
    }

    /** 部分更新：只改传入的字段（与 ProjectController 的 PUT 习惯一致） */
    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable Long id, @RequestBody CanvasProjectRequest req,
                                    @RequestParam(name = "force", required = false) Boolean forceParam) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            // 变更前的内容判定：clipsData 被覆盖前要知道旧画布是否非空（防覆盖守卫用）
            boolean oldHasContent = canvasHasContent(canvas);
            if (req.getTitle() != null && !req.getTitle().isBlank()) {
                canvas.setTitle(req.getTitle().trim());
            }
            if (req.getSource() != null && !req.getSource().isBlank()) {
                canvas.setSource(normalizeSource(req.getSource()));
            }
            if (req.getStatus() != null && !req.getStatus().isBlank()) {
                canvas.setStatus(req.getStatus().trim());
            }
            if (req.getCastData() != null) {
                canvas.setCastData(normalizeJsonField(req.getCastData(), canvas.getCastData(), resp, "castData"));
            }
            if (req.getClipsData() != null) {
                String next = normalizeJsonField(req.getClipsData(), canvas.getClipsData(), resp, "clipsData");
                boolean force = Boolean.TRUE.equals(req.getForce()) || Boolean.TRUE.equals(forceParam);
                boolean nextEmpty = !versionService.hasContent(next) && countCast(canvas.getCastData()) == 0;
                if (!force && nextEmpty && oldHasContent) {
                    log.warn("[canvas] PUT /{} 拒绝空 clipsData 覆盖非空画布", id);
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.<String, Object>of(
                            "error", EMPTY_OVERWRITE_ERROR));
                }
                versionService.snapshot(canvas.getId(), canvas.getClipsData());
                canvas.setClipsData(next);
            }
            if (req.getTimeline() != null) {
                canvas.setTimeline(normalizeJsonField(req.getTimeline(), canvas.getTimeline(), resp, "timeline"));
            }
            if (req.getLinkedProjectId() != null) {
                canvas.setLinkedProjectId(req.getLinkedProjectId());
            }
            canvas.setUpdatedAt(LocalDateTime.now());
            CanvasProject saved = canvasRepository.save(canvas);
            resp.put("canvas", saved);
            resp.put("clipCount", countClips(saved.getClipsData()));
            return ResponseEntity.ok(resp);
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        if (canvasRepository.existsById(id)) {
            canvasRepository.deleteById(id);
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.notFound().build();
    }

    // ==================== C2 入口②：一句话剧情 → 老李 director → clips ====================

    /**
     * 一句话剧情 → cast 台账 + 分镜 clips（写回本画布，不碰 projects 表）。
     * body: {story, duration?, aspect?, maxShots?, style?, minShots?}
     */
    @PostMapping("/{id}/generate-story")
    public ResponseEntity<Map<String, Object>> generateStory(@PathVariable Long id,
                                                             @RequestBody Map<String, Object> req) {
        String story = req.get("story") != null ? String.valueOf(req.get("story")).trim() : "";
        if (story.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "story 不能为空"));
        }
        int targetDuration = intOr(req.get("duration"), 20);
        int maxShots = intOr(req.get("maxShots"), 8);
        int minShots = Math.max(3, intOr(req.get("minShots"), 4));
        String aspectLock = strOr(req.get("aspect"), "16:9");
        // 画风：styleId 是内置风格 id（也可直接传 style 文本）；解析出 label + token 一起锁进分镜
        String styleId = strOr(req.get("styleId"), "");
        Map<String, Object> styleEntry = styleId.isBlank() ? null : graphService.styleById(styleId);
        if (styleEntry == null && req.get("style") != null) styleEntry = graphService.styleById(String.valueOf(req.get("style")));
        final Map<String, Object> styleLockEntry = styleEntry;
        String styleLock = strOr(req.get("style"),
                styleLockEntry == null ? "写实电影感" : String.valueOf(styleLockEntry.get("label")));
        boolean withAudio = req.get("audio") != null && Boolean.parseBoolean(String.valueOf(req.get("audio")));
        // 视频模型只写进镜数据（出片时用），不参与时长决策：时长固定档，只 clamp ≤10s
        String videoModel = strOr(req.get("videoModel"), "doubao");
        // 剧本医生闸门（可选）：doctorGate=true 时先体检，FAIL 直接拦在分镜生成之前
        Map<String, Object> doctorReport = null;
        if (req.get("doctorGate") != null && Boolean.parseBoolean(String.valueOf(req.get("doctorGate")))) {
            doctorReport = scriptDoctorService.diagnose(story, List.of(), targetDuration);
            if (ScriptDoctorService.FAIL.equals(doctorReport.get("verdict"))) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("error", "剧本体检未通过（FAIL）：先按清单修改，或带 doctorGate=false 强制生成");
                body.put("doctor", doctorReport);
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
            }
        }
        final Map<String, Object> doctorLock = doctorReport;

        return canvasRepository.findById(id).map(canvas -> {
            try {
                String director = loadDirectorMethodology();
                String prompt = buildDirectorPrompt(story, director, targetDuration, maxShots,
                        minShots, aspectLock, styleLock, withAudio);

                JsonNode model = null;
                String lastError = "";
                List<String> attempts = new ArrayList<>();
                // 两次尝试：文本模型偶尔返回散文或空数组，第二次补一条更硬的格式约束
                for (int attempt = 1; attempt <= 2 && model == null; attempt++) {
                    String p = attempt == 1 ? prompt
                            : prompt + "\n\n【上一次输出无法解析为规定 JSON（" + tail(lastError, 160)
                                    + "）】这次只输出一个 JSON 对象，第一个字符必须是 {，最后一个字符必须是 }。";
                    attempts.add(magpieClient.getTextModel());
                    String raw = magpieClient.chat(p, magpieClient.getTextModel()).block();
                    try {
                        model = parseJsonObject(raw);
                    } catch (Exception e) {
                        lastError = e.getMessage() == null ? raw == null ? "空响应" : tail(raw, 160) : e.getMessage();
                        log.warn("[canvas-generate-story] 第 {} 次解析失败: {}", attempt, lastError);
                    }
                }
                if (model == null) {
                    return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                            "error", "导演模型未返回可解析 JSON（两次尝试）", "detail", tail(lastError, 400)));
                }

                Map<String, Object> built = buildCastAndClips(model, canvas, targetDuration,
                        maxShots, minShots, aspectLock, styleLock, withAudio, videoModel);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> issues = (List<Map<String, Object>>) built.remove("__issues");
                @SuppressWarnings("unchecked")
                Map<String, Object> castData = (Map<String, Object>) built.get("castData");
                @SuppressWarnings("unchecked")
                Map<String, Object> clipsDoc = (Map<String, Object>) built.get("clipsData");

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> clips = (List<Map<String, Object>>) clipsDoc.get("clips");
                // 出分镜后直接落标准工作流模板：剧情 → 资产 → 分镜 → 帧图 → 视频 → 成片（带布局/连线/下一步提示）
                ObjectNode graph = graphService.standardGraph(castData, clips, story, styleLock);
                // 画风锁：选定了内置风格（或 style 文本命中风格库）就写进图根 style{id,label,token,refImage}
                if (styleLockEntry != null) {
                    Map<String, Object> style = new LinkedHashMap<>();
                    style.put("id", styleLockEntry.get("id"));
                    style.put("label", styleLockEntry.get("label"));
                    style.put("token", styleLockEntry.get("token"));
                    style.put("refImage", "");
                    graphService.applyStyleToGraph(graph, style);
                }
                // 资产提取：剧情 + 分镜文本 → 三清单 → 资产提示词，写进资产节点（老李模板：锚点/外观/风格 token）
                graphService.extractAssets(graph, story, clips, styleLock);
                Map<String, Object> ledger = graphService.collectCast(graph);
                // 机检结果落库：durationPlan / sequencePlan 之前只活在 generate 的临时 clipsDoc 里，
                // 保存时被 graph 覆盖丢弃（验收 P1-2）。现在同时写进分镜节点 outputs 与 canvas.timeline。
                @SuppressWarnings("unchecked")
                Map<String, Object> generatedTimeline = clipsDoc.get("timeline") instanceof Map
                        ? (Map<String, Object>) clipsDoc.get("timeline") : Map.of();
                Object durationPlan = generatedTimeline.get("durationPlan");
                Object sequencePlan = generatedTimeline.get("sequencePlan");
                JsonNode sbNode = graphService.findNode(graph, "n_sb");
                if (sbNode instanceof ObjectNode sbObj) {
                    ObjectNode sbOut = sbObj.path("outputs") instanceof ObjectNode o ? o : sbObj.putObject("outputs");
                    if (durationPlan != null) sbOut.set("durationPlan", objectMapper.valueToTree(durationPlan));
                    if (sequencePlan != null) sbOut.set("sequencePlan", objectMapper.valueToTree(sequencePlan));
                }
                Map<String, Object> timeline = timelineMirror(graph);
                if (durationPlan != null) timeline.put("durationPlan", durationPlan);
                if (sequencePlan != null) timeline.put("sequencePlan", sequencePlan);
                canvas.setCastData(objectMapper.writeValueAsString(ledger));
                canvas.setClipsData(graphService.write(graph));
                canvas.setTimeline(objectMapper.writeValueAsString(timeline));
                if ("draft".equals(canvas.getStatus()) && !clips.isEmpty()) {
                    canvas.setStatus("ready");
                }
                canvas.setUpdatedAt(LocalDateTime.now());
                canvasRepository.save(canvas);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("clipCount", clips.size());
                resp.put("totalDuration", clipsDoc.get("timeline") instanceof Map
                        ? ((Map<?, ?>) clipsDoc.get("timeline")).get("totalDuration") : null);
                resp.put("durationPlan", durationPlan);
                resp.put("sequencePlan", sequencePlan);
                resp.put("characterCount", ((List<?>) ledger.get("characters")).size());
                resp.put("sceneCount", ((List<?>) ledger.get("scenes")).size());
                resp.put("propCount", ((List<?>) ledger.get("props")).size());
                resp.put("qualityIssues", issues);
                if (doctorLock != null) resp.put("doctor", doctorLock);
                resp.put("textModel", magpieClient.getTextModel());
                resp.put("castData", canvas.getCastData());
                resp.put("clipsData", canvas.getClipsData());
                resp.put("timeline", canvas.getTimeline());
                if (clips.size() < minShots) {
                    resp.put("warning", "镜头数 " + clips.size() + " 少于期望 " + minShots + "，可重试或调 maxShots");
                }
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                log.error("[canvas-generate-story] 失败", e);
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "生成失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ==================== C2 入口③：复刻 structure.json → clips ====================

    /** 已存在画布上单独导入 structure（body: structure / structureJson / structurePath / jobId） */
    @PostMapping("/{id}/import-structure")
    public ResponseEntity<Map<String, Object>> importStructure(@PathVariable Long id,
                                                               @RequestBody Map<String, Object> req) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            try {
                CanvasProjectRequest r = new CanvasProjectRequest();
                Object st = req.get("structure");
                if (st instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sm = (Map<String, Object>) st;
                    r.setStructure(sm);
                }
                if (req.get("structureJson") != null) r.setStructureJson(String.valueOf(req.get("structureJson")));
                if (req.get("structurePath") != null) r.setStructurePath(String.valueOf(req.get("structurePath")));
                if (req.get("jobId") != null) r.setJobId(String.valueOf(req.get("jobId")));
                JsonNode structure = loadStructure(r);
                if (structure == null) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("error",
                            "structure 为空（支持 structure 对象 / structureJson / structurePath / jobId）"));
                }
                applyStructure(structure, canvas, resp);
                canvas.setSource("replicate");
                canvas.setStatus("ready");
                canvas.setUpdatedAt(LocalDateTime.now());
                canvasRepository.save(canvas);
                resp.put("canvas", canvas);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "导入 structure 失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ==================== C3 cast 注入：补首帧图的提示词 + 参考图 ====================

    /**
     * 为某镜组装「带 cast 注入」的补首帧请求：返回 {prompt, refImages, size, mode, wiringSheet}。
     * 前端拿这个 body 直接 POST /api/ai/image/generate。
     * 无 cast（既无绑定角色又无场景锚点）时返回 400 + needCast，前端据此置灰按钮。
     */
    @PostMapping("/{id}/frame-request")
    public ResponseEntity<Map<String, Object>> frameRequest(@PathVariable Long id,
                                                            @RequestBody Map<String, Object> req) {
        return canvasRepository.findById(id).map(canvas -> {
            String clipId = req.get("clipId") != null ? String.valueOf(req.get("clipId")) : null;
            if (clipId == null || clipId.isBlank()) {
                return ResponseEntity.badRequest().body(Map.<String, Object>of("error", "clipId 不能为空"));
            }
            try {
                JsonNode cast = readJson(canvas.getCastData(), objectMapper.createObjectNode());
                JsonNode clipsDoc = readJson(canvas.getClipsData(), objectMapper.createObjectNode());
                JsonNode target = null;
                for (JsonNode c : clipsDoc.path("clips")) {
                    if (clipId.equals(c.path("id").asText())) { target = c; break; }
                }
                if (target == null) {
                    return ResponseEntity.notFound().<Map<String, Object>>build();
                }
                Map<String, Object> out = buildFrameRequest(target, cast, strOr(req.get("size"), "1024x576"));
                if (Boolean.TRUE.equals(out.get("needCast"))) {
                    out.put("error", "先配置 cast：本镜没有绑定角色卡/场景锚点，禁止裸生成首帧");
                    return ResponseEntity.badRequest().body(out);
                }
                return ResponseEntity.ok(out);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "组装补图请求失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 批量：整个画布每镜的注入后提示词（前端预览接线单 / 批量补图用） */
    @PostMapping("/{id}/frame-requests")
    public ResponseEntity<Map<String, Object>> frameRequests(@PathVariable Long id) {
        return canvasRepository.findById(id).map(canvas -> {
            Map<String, Object> resp = new LinkedHashMap<>();
            try {
                JsonNode cast = readJson(canvas.getCastData(), objectMapper.createObjectNode());
                JsonNode clipsDoc = readJson(canvas.getClipsData(), objectMapper.createObjectNode());
                List<Map<String, Object>> items = new ArrayList<>();
                int blocked = 0;
                for (JsonNode c : clipsDoc.path("clips")) {
                    Map<String, Object> fr = buildFrameRequest(c, cast, "1024x576");
                    fr.put("clipId", c.path("id").asText());
                    if (Boolean.TRUE.equals(fr.get("needCast"))) blocked++;
                    items.add(fr);
                }
                resp.put("items", items);
                resp.put("total", items.size());
                resp.put("blockedByMissingCast", blocked);
                return ResponseEntity.ok(resp);
            } catch (Exception e) {
                return ResponseEntity.internalServerError().body(Map.<String, Object>of(
                        "error", "批量组装失败: " + e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ==================== 内部实现 ====================

    /** 供 CanvasPrompts（节点画布执行器）复用的静态读取入口 */
    public static String readDirectorSkill() {
        try {
            if (Files.exists(Path.of(DIRECTOR_SKILL))) {
                String s = Files.readString(Path.of(DIRECTOR_SKILL), StandardCharsets.UTF_8);
                return s.length() > 6000 ? s.substring(0, 6000) : s;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 老李 director 方法论：skill 原文前 6000 字；缺失时用内置兜底（与 ProjectController 一致） */
    private String loadDirectorMethodology() {
        try {
            if (Files.exists(Path.of(DIRECTOR_SKILL))) {
                String s = Files.readString(Path.of(DIRECTOR_SKILL), StandardCharsets.UTF_8);
                return s.length() > 6000 ? s.substring(0, 6000) : s;
            }
        } catch (Exception e) {
            log.warn("[canvas] 读取 director skill 失败: {}", e.getMessage());
        }
        return "";
    }

    private String buildDirectorPrompt(String story, String director, int targetDuration, int maxShots,
                                       int minShots, String aspectLock, String styleLock, boolean withAudio) {
        return "你是漫剧导演（遵循以下导演方法论），先立 cast 台账再出分镜。\n\n【语言锁】"
                + "思考与输出全部使用简体中文，禁止其他语言。\n\n"
                + "【导演方法论】\n"
                + (director.isBlank()
                        ? "一镜一个完整动作；景别要有节奏；慢、小、自然的动作最出效果；禁相邻同姿态复读；先锁角色与场景资产编号再写分镜。"
                        : director)
                + "\n\n【锁台账（已锁定，生成内容不得偏离）】\n"
                + "- 总时长：" + targetDuration + "s（各镜 duration 之和必须落在 ±15% 内）\n"
                + "- 画幅：" + aspectLock + "\n"
                + "- 镜数：" + minShots + "-" + maxShots + " 镜（不得少于 " + minShots + " 镜）\n"
                + "- 风格：" + styleLock + "\n"
                + "- 音轨：" + (withAudio ? "有（需要声音设计）" : "无") + "\n"
                + "\n【硬规则·一致性（违反即不合格）】\n"
                + "- 先在 characters 里立角色台账：每人 id 用 CH01/CH02…，identity 写死发型/发色/服装/瞳色等可视特征（20-40字）。\n"
                + "- 再在 scenes 里立场景锚点：id 用 SC01/SC02…，anchor 写固定物+光源+站位，lighting 写光线方向色温。\n"
                + "- 每镜必须填 characterIds（出场角色的 id 数组，非空）与 sceneId（该镜场景 id），只能引用台账里已存在的 id。\n"
                + "- 同一角色跨镜 identity 描述必须一致，不得凭空换装改发型。\n"
                + "\n【硬规则·动态与景别（违反即不合格）】\n"
                + "- 每镜必须有一个 action 动词短语（抬头/攥紧/转身/后退/伸手/推门…），禁止只写静态画面或纯表情。\n"
                + "- 每镜必须写 cameraMove（推近/拉远/摇镜/横移/跟拍/升/降，单一方向+幅度），禁止只写「固定」。\n"
                + "- 景别必须多样：相邻两镜不得同景别；每 3 镜至少 1 个中景或更宽（中景/中远景/全景），不得连续特写。\n"
                + "- 动作要「慢、小、自然」，一镜只含一个完整主动作，禁复合物理动作。\n"
                + "\n【硬规则·连续性台账（人物账/场景账/道具账，违反即不合格）】\n"
                + "- 每镜必须填 continuity.endState：八项逐项写 charPos 站位 / pose 姿态 / facing 朝向 / gaze 视线 / "
                + "hands{left,right} 双手 / propPos 道具位置 / sceneState 场景状态 / lighting 光线。\n"
                + "- continuity.startState 写本镜开场那一刻的状态；下一镜的 startState 必须承接上一镜 endState，"
                + "不得无故重置（换手、放下道具、挪位置都要在 prompt 里写清楚）。\n"
                + "- propPos 每项写全 {holder 持有人, position 位置, direction 朝向, damaged 完好/损坏}，"
                + "与 prompt 里写的持物一致，不得一镜内前后矛盾。\n"
                + "\n【资产类型定义（sd-asset-engine 三清单提取法·人·物·场分离）】\n"
                + "- 人物 character：有独立人格、能自主行动的人（有名字、外貌六要素、言行）。\n"
                + "- 道具 prop：被人物持有/使用、能搬走的独立物件（武器/容器/信物/家具/灯具/钟表/手机/伞…），不具人格。\n"
                + "- 场景 scene：地点空间本身（搬不走的环境结构、光线、天气），不是物件。\n"
                + "- 每个候选先答三问：① 能自己行动吗？② 有外貌描述吗？③ 是人吗？三项全否→道具；是地点→场景；只有像人才进人物。\n"
                + "- 钟表、灯具、伞、刀、盒子、手机这类物件一律进 props，不得写进 characters。\n"
                + "\n【输出】只输出一个 JSON 对象（不要代码块、不要任何解释文字），结构严格为："
                + "{\"characters\":[{\"id\":\"CH01\",\"name\":\"\",\"appearance\":\"外观六要素：年龄/性别/肤色/发型发色/五官/服装\",\"identity\":\"\",\"cardUrl\":\"\"}],"
                + "\"props\":[{\"id\":\"PR01\",\"name\":\"\",\"identity\":\"材质/颜色/磨损\",\"cardUrl\":\"\"}],"
                + "\"scenes\":[{\"id\":\"SC01\",\"name\":\"\",\"anchor\":\"\",\"lighting\":\"\",\"anchorUrl\":\"\"}],"
                + "\"shots\":[{\"shotType\":\"特写|近景|中景|中远景|全景\",\"duration\":整数4-15,"
                + "\"coreIntent\":\"核心意图4-8字\",\"prompt\":\"画面描述60-120字，含主体/动作/场景/光线/运镜\","
                + "\"action\":\"动作动词短语\",\"cameraMove\":\"运镜方向+幅度\","
                + "\"characterIds\":[\"CH01\"],\"sceneId\":\"SC01\",\"sound\":\"声音设计\","
                + "\"dialogue\":\"台词（无则空串）\",\"lens\":\"如35mm\","
                + "\"continuity\":{\"startState\":{\"charPos\":\"\",\"pose\":\"\",\"facing\":\"\",\"gaze\":\"\","
                + "\"hands\":{\"left\":\"\",\"right\":\"\"},\"propPos\":{\"PR01\":{\"holder\":\"\",\"position\":\"\","
                + "\"direction\":\"\",\"damaged\":\"\"}},\"sceneState\":\"\",\"lighting\":\"\"},"
                + "\"endState\":{同上八项}}}]}\n"
                + "\n【一句话剧情】\n" + story;
    }

    /** 模型输出 → 画布 castData + clipsData（含兜底修复，保证每镜都有 castRefs） */
    private Map<String, Object> buildCastAndClips(JsonNode model, CanvasProject canvas, int targetDuration,
                                                  int maxShots, int minShots, String aspectLock,
                                                  String styleLock, boolean withAudio, String videoModel) {
        List<Map<String, Object>> characters = new ArrayList<>();
        List<Map<String, Object>> scenes = new ArrayList<>();
        List<Map<String, Object>> props = new ArrayList<>();
        List<String> characterIds = new ArrayList<>();
        List<String> sceneIds = new ArrayList<>();

        for (JsonNode c : model.path("characters")) {
            String name = c.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            String appearance = c.path("appearance").asText("").trim();
            if (appearance.isEmpty()) appearance = c.path("identity").asText("").trim();
            // 二次归类：按三清单判据，像物件的降级为道具；没有外观锚点的人也不立 CH
            String reject = com.comicdrama.workflow.service.AssetExtractor.personRejectReason(name);
            if (reject == null && appearance.isEmpty()) reject = "缺外观(appearance)";
            if (reject != null) {
                Map<String, Object> pr = new LinkedHashMap<>();
                pr.put("id", String.format("PR%02d", props.size() + 1));
                pr.put("name", name);
                pr.put("identity", appearance);
                pr.put("prompt", "");
                pr.put("cardUrl", c.path("cardUrl").asText("").trim());
                pr.put("locked", true);
                props.add(pr);
                log.info("[canvas-generate-story] 二次归类：人物→道具 {}（{}）", name, reject);
                continue;
            }
            String id = c.path("id").asText("").trim();
            if (id.isEmpty() || characterIds.contains(id)) id = String.format("CH%02d", characters.size() + 1);
            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("id", id);
            ch.put("name", name);
            ch.put("appearance", appearance);
            ch.put("identity", c.path("identity").asText("").trim());
            ch.put("cardUrl", c.path("cardUrl").asText("").trim());
            ch.put("locked", true);
            characters.add(ch);
            characterIds.add(id);
        }
        for (JsonNode pr : model.path("props")) {
            String name = pr.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            String pid = pr.path("id").asText("").trim();
            item.put("id", pid.isEmpty() ? String.format("PR%02d", props.size() + 1) : pid);
            item.put("name", name);
            item.put("identity", pr.path("identity").asText("").trim());
            item.put("prompt", "");
            item.put("cardUrl", pr.path("cardUrl").asText("").trim());
            item.put("locked", true);
            props.add(item);
        }
        if (characters.isEmpty()) {
            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("id", "CH01");
            ch.put("name", "主角");
            ch.put("identity", "");
            ch.put("cardUrl", "");
            ch.put("locked", true);
            characters.add(ch);
            characterIds.add("CH01");
        }
        for (JsonNode s : model.path("scenes")) {
            String name = s.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            String id = s.path("id").asText("").trim();
            if (id.isEmpty() || sceneIds.contains(id)) id = String.format("SC%02d", scenes.size() + 1);
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("id", id);
            sc.put("name", name);
            sc.put("anchor", s.path("anchor").asText("").trim());
            sc.put("lighting", s.path("lighting").asText("").trim());
            sc.put("anchorUrl", s.path("anchorUrl").asText("").trim());
            sc.put("locked", true);
            scenes.add(sc);
            sceneIds.add(id);
        }
        if (scenes.isEmpty()) {
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("id", "SC01");
            sc.put("name", "主场景");
            sc.put("anchor", "");
            sc.put("lighting", "");
            sc.put("anchorUrl", "");
            sc.put("locked", true);
            scenes.add(sc);
            sceneIds.add("SC01");
        }

        List<Map<String, Object>> clips = new ArrayList<>();
        List<Map<String, Object>> issues = new ArrayList<>();
        // 时长固定档：只 clamp ≤10s（不按模型能力动态改档，durationPlan 里回传 maxSeconds/clamped）
        int maxShotSeconds = AiController.MAX_VIDEO_SECONDS;
        List<Integer> clampedShots = new ArrayList<>();
        int idx = 0;
        String prevShotType = "";
        Map<String, Object> prevClip = null;
        for (JsonNode s : model.path("shots")) {
            if (idx >= maxShots) break;
            idx++;
            // 每镜必带 castRefs：引用合法 id，非法/缺失则回落全台账（保证 C3 注入有图可接）
            List<String> refs = new ArrayList<>();
            for (JsonNode cid : s.path("characterIds")) {
                String v = cid.asText("").trim();
                if (characterIds.contains(v) && !refs.contains(v)) refs.add(v);
            }
            if (refs.isEmpty()) {
                for (JsonNode cn : s.path("characters")) {
                    String nm = cn.asText("").trim();
                    for (Map<String, Object> ch : characters) {
                        if (nm.equals(ch.get("name")) && !refs.contains(ch.get("id"))) refs.add(String.valueOf(ch.get("id")));
                    }
                }
            }
            if (refs.isEmpty()) {
                refs.addAll(characterIds);
                issues.add(issue(clips.size() == 0 ? idx : idx, "castRefs 缺失，已回落为全台账角色"));
            }
            String sceneRef = s.path("sceneId").asText("").trim();
            if (!sceneIds.contains(sceneRef)) {
                sceneRef = sceneIds.get(0);
                issues.add(issue(idx, "sceneId 非法，已回落 " + sceneRef));
            }
            String shotType = s.path("shotType").asText("").trim();
            if (shotType.equals(prevShotType)) {
                issues.add(issue(idx, "相邻同景别：" + shotType));
            }
            prevShotType = shotType;

            String act = s.path("action").asText("").trim();
            String cam = s.path("cameraMove").asText("").trim();
            String base = s.path("prompt").asText("").trim();
            String prompt = (base + (act.isBlank() ? "" : " 动作：" + act)
                    + (cam.isBlank() ? "" : " 运镜：" + cam)).trim();

            Map<String, Object> clip = new LinkedHashMap<>();
            clip.put("id", String.format("S01_C%02d", idx));
            clip.put("shotId", idx);
            clip.put("name", "镜" + idx + "-" + s.path("coreIntent").asText(""));
            clip.put("order", idx);
            clip.put("mode", "omniref");
            clip.put("frameRefs", List.of());
            clip.put("startFrameUrl", null);
            clip.put("endFrameUrl", null);
            clip.put("prompt", prompt);
            int planned = Math.max(4, Math.min(15, s.path("duration").asInt(5)));
            int duration = Math.max(1, Math.min(planned, maxShotSeconds));
            if (duration < planned) clampedShots.add(idx);
            clip.put("duration", duration);
            clip.put("transitionMs", 500);
            clip.put("status", "draft");
            clip.put("videoUrl", null);
            clip.put("model", videoModel);
            clip.put("castRefs", refs);
            clip.put("sceneRef", sceneRef);
            clip.put("shotType", shotType);
            clip.put("action", act);
            clip.put("cameraMove", cam);
            clip.put("sound", s.path("sound").asText("").trim());
            clip.put("dialogue", s.path("dialogue").asText("").trim());
            clip.put("lens", s.path("lens").asText("").trim());
            // 连续性台账：每镜带 continuity{startState,endState}，本镜起始状态默认继承上一镜结束状态
            Map<String, Object> contRaw = new LinkedHashMap<>();
            JsonNode contNode = s.path("continuity");
            if (!contNode.isMissingNode() && !contNode.isNull()) {
                contRaw.put("continuity", contNode.isObject()
                        ? objectMapper.convertValue(contNode, Map.class) : contNode.asText(""));
            }
            com.comicdrama.workflow.service.ContinuityService.Inheritance inh =
                    continuityService.inherit(contRaw, prevClip);
            clip.put("continuity", continuityService.toMap(inh.getContinuity()));
            clips.add(clip);
            prevClip = clip;
        }
        if (clips.size() < minShots) {
            issues.add(issue(0, "镜数 " + clips.size() + " 少于期望 " + minShots));
        }

        int total = 0;
        for (Map<String, Object> c : clips) total += (int) c.get("duration");
        double deltaPct = targetDuration > 0 ? (total - targetDuration) * 100.0 / targetDuration : 0;

        Map<String, Object> durationPlan = new LinkedHashMap<>();
        durationPlan.put("targetDuration", targetDuration);
        durationPlan.put("plannedDuration", total);
        durationPlan.put("deltaPct", Math.round(deltaPct * 10) / 10.0);
        durationPlan.put("warn", Math.abs(deltaPct) > 15);
        // 时长固定档：单镜超过 10s 已收敛，前端按 clamped 提示「已收敛」
        durationPlan.put("maxSeconds", maxShotSeconds);
        durationPlan.put("clamped", !clampedShots.isEmpty());
        if (!clampedShots.isEmpty()) {
            durationPlan.put("clampedShots", clampedShots);
            durationPlan.put("note", "单镜上限 " + maxShotSeconds + "s，镜 " + clampedShots + " 已收敛");
        }

        Map<String, Object> sequencePlan = new LinkedHashMap<>();
        sequencePlan.put("shotTypes", clips.stream().map(c -> String.valueOf(c.get("shotType"))).toList());
        sequencePlan.put("warn", !issues.isEmpty());
        sequencePlan.put("issues", issues.stream().map(i -> String.valueOf(i.get("detail"))).toList());

        Map<String, Object> locks = new LinkedHashMap<>();
        locks.put("duration", targetDuration);
        locks.put("aspect", aspectLock);
        locks.put("maxShots", maxShots);
        locks.put("minShots", minShots);
        locks.put("style", styleLock);
        locks.put("audio", withAudio);

        Map<String, Object> castData = new LinkedHashMap<>();
        castData.put("characters", characters);
        castData.put("scenes", scenes);
        castData.put("props", props);

        Map<String, Object> timeline = new LinkedHashMap<>();
        timeline.put("totalDuration", total);
        timeline.put("durationPlan", durationPlan);
        timeline.put("sequencePlan", sequencePlan);

        Map<String, Object> clipsDoc = new LinkedHashMap<>();
        clipsDoc.put("version", 2);
        clipsDoc.put("generatedFrom", "manju-laoli-director");
        clipsDoc.put("canvasMode", "independent");
        clipsDoc.put("generatedAt", LocalDateTime.now().toString());
        clipsDoc.put("locks", locks);
        clipsDoc.put("clips", clips);
        clipsDoc.put("timeline", timeline);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("castData", castData);
        out.put("clipsData", clipsDoc);
        out.put("__issues", issues);
        return out;
    }

    private Map<String, Object> issue(int shot, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shot", shot);
        m.put("detail", detail);
        return m;
    }

    /** projects.storyboardData → canvas clips 快照（只读源项目；无帧图的镜也保留，供画布内补图） */
    private ResponseEntity<Map<String, Object>> snapshotFromProject(Long projectId, CanvasProject canvas,
                                                                    Map<String, Object> resp) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null) {
            resp.put("linkedProjectMissing", true);
            resp.put("notice", "来源项目 " + projectId + " 不存在，已建空画布");
            return null;
        }
        try {
            JsonNode sb = readJson(project.getStoryboardData(), objectMapper.createArrayNode());
            if (sb.isObject()) sb = sb.path("shots");
            List<Map<String, Object>> clips = new ArrayList<>();
            List<Map<String, Object>> characters = new ArrayList<>();
            List<Map<String, Object>> scenes = new ArrayList<>();
            int idx = 0;
            for (JsonNode shot : sb) {
                idx++;
                JsonNode frames = readJson(shot.path("frames").isTextual()
                        ? shot.path("frames").asText() : null, shot.path("frames"));
                List<Map<String, String>> frameRefs = new ArrayList<>();
                String startUrl = null, endUrl = null;
                for (String role : new String[]{"start", "turn", "end"}) {
                    JsonNode f = frames.path(role);
                    String u = f.path("url").asText("");
                    if (!u.isBlank()) {
                        frameRefs.add(Map.of("role", role, "url", u));
                        if ("start".equals(role)) startUrl = u;
                        if ("end".equals(role)) endUrl = u;
                    }
                }
                List<String> castRefs = new ArrayList<>();
                for (JsonNode c : shot.path("characters")) {
                    String name = c.isObject() ? c.path("name").asText("") : c.asText("");
                    if (name.isBlank()) continue;
                    String id = "CH" + String.format("%02d", characters.size() + 1);
                    boolean found = false;
                    for (Map<String, Object> ex : characters) {
                        if (name.equals(ex.get("name"))) { id = String.valueOf(ex.get("id")); found = true; break; }
                    }
                    if (!found) {
                        Map<String, Object> ch = new LinkedHashMap<>();
                        ch.put("id", id);
                        ch.put("name", name);
                        ch.put("identity", "");
                        ch.put("cardUrl", c.isObject() ? c.path("cardUrl").asText("") : "");
                        ch.put("locked", false);
                        characters.add(ch);
                    }
                    if (!castRefs.contains(id)) castRefs.add(id);
                }
                String sceneName = shot.path("scene").isObject()
                        ? shot.path("scene").path("name").asText("") : shot.path("scene").asText("");
                String sceneRef = "SC01";
                if (!sceneName.isBlank()) {
                    boolean found = false;
                    for (Map<String, Object> ex : scenes) {
                        if (sceneName.equals(ex.get("name"))) { sceneRef = String.valueOf(ex.get("id")); found = true; break; }
                    }
                    if (!found) {
                        sceneRef = "SC" + String.format("%02d", scenes.size() + 1);
                        Map<String, Object> sc = new LinkedHashMap<>();
                        sc.put("id", sceneRef);
                        sc.put("name", sceneName);
                        sc.put("anchor", "");
                        sc.put("lighting", "");
                        sc.put("anchorUrl", "");
                        sc.put("locked", false);
                        scenes.add(sc);
                    }
                }
                Map<String, Object> clip = new LinkedHashMap<>();
                clip.put("id", String.format("S01_C%02d", idx));
                clip.put("shotId", shot.path("id").isNumber() ? shot.path("id").asLong() : idx);
                clip.put("name", "镜" + idx + "-" + shot.path("coreIntent").asText(""));
                clip.put("order", idx);
                clip.put("mode", startUrl != null && endUrl != null ? "firstlast" : "omniref");
                clip.put("frameRefs", frameRefs);
                clip.put("startFrameUrl", startUrl);
                clip.put("endFrameUrl", endUrl);
                clip.put("prompt", buildShotPrompt(shot));
                clip.put("duration", shot.path("duration").asInt(5));
                clip.put("transitionMs", 500);
                clip.put("status", startUrl != null ? "framed" : "draft");
                clip.put("videoUrl", null);
                clip.put("model", "doubao");
                clip.put("castRefs", castRefs);
                clip.put("sceneRef", scenes.isEmpty() ? null : sceneRef);
                clip.put("shotType", shot.path("shotType").asText(""));
                clips.add(clip);
            }
            int total = 0;
            for (Map<String, Object> c : clips) total += ((Number) c.get("duration")).intValue();

            Map<String, Object> castData = new LinkedHashMap<>();
            castData.put("characters", characters);
            castData.put("scenes", scenes);
            canvas.setCastData(objectMapper.writeValueAsString(castData));

            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("version", 2);
            doc.put("generatedFrom", "project:" + projectId + ":storyboardData");
            doc.put("canvasMode", "continue");
            doc.put("snapshotAt", LocalDateTime.now().toString());
            doc.put("clips", clips);
            Map<String, Object> timeline = new LinkedHashMap<>();
            timeline.put("totalDuration", total);
            doc.put("timeline", timeline);
            canvas.setClipsData(objectMapper.writeValueAsString(doc));
            canvas.setTimeline(objectMapper.writeValueAsString(timeline));
            canvas.setSource("continue");
            resp.put("snapshotFromProject", projectId);
            resp.put("snapshotClips", clips.size());
            resp.put("snapshotCharacters", characters.size());
            resp.put("snapshotScenes", scenes.size());
            if (clips.isEmpty()) {
                resp.put("notice", "来源项目没有可用分镜，已建空画布（可在一句话剧情里生成）");
            }
        } catch (Exception e) {
            resp.put("notice", "快照来源项目失败: " + e.getMessage());
        }
        return null;
    }

    private String buildShotPrompt(JsonNode shot) {
        StringBuilder sb = new StringBuilder();
        String intent = shot.path("coreIntent").asText("");
        if (!intent.isBlank()) sb.append("核心意图：").append(intent).append("；");
        String desc = shot.path("description").asText(shot.path("prompt").asText(""));
        if (!desc.isBlank()) sb.append(desc).append("；");
        String action = shot.path("action").asText("");
        if (!action.isBlank()) sb.append("动作：").append(action).append("；");
        JsonNode segs = shot.path("segments");
        if (segs.isArray() && segs.size() > 0) {
            String mv = segs.get(0).path("movement").asText("");
            if (!mv.isBlank()) sb.append("运镜：").append(mv).append("；");
        }
        return sb.toString();
    }

    /** structure.json 定位：内联对象 > structureJson 字符串 > 路径 > jobId（media/replicate/<job>/structure.json） */
    private JsonNode loadStructure(CanvasProjectRequest req) throws Exception {
        if (req.getStructure() != null && !req.getStructure().isEmpty()) {
            return objectMapper.valueToTree(req.getStructure());
        }
        if (req.getStructureJson() != null && !req.getStructureJson().isBlank()) {
            return readJson(req.getStructureJson(), objectMapper.createObjectNode());
        }
        if (req.getStructurePath() != null && !req.getStructurePath().isBlank()) {
            Path p = Path.of(req.getStructurePath());
            if (!p.getFileName().toString().toLowerCase().endsWith(".json") || !Files.exists(p)) {
                throw new IllegalArgumentException("路径不是可读的 .json 文件: " + req.getStructurePath());
            }
            return objectMapper.readTree(Files.readString(p, StandardCharsets.UTF_8));
        }
        if (req.getJobId() != null && !req.getJobId().isBlank()) {
            String job = req.getJobId().replaceAll("[^A-Za-z0-9_.-]", "");
            Path p = mediaDirs.getBase().resolve(REPLICATE_SUBDIR).resolve(job).resolve("structure.json");
            if (!Files.exists(p)) throw new IllegalArgumentException("job 不存在: " + req.getJobId());
            return objectMapper.readTree(p.toFile());
        }
        return null;
    }

    /** 复刻 structure → clipsData + 预建 cast 台账（角色名去重成 CH 编号，供后续补图注入） */
    private void applyStructure(JsonNode structure, CanvasProject canvas, Map<String, Object> resp) throws Exception {
        JsonNode shots = structure.path("shots");
        if (!shots.isArray() || shots.isEmpty()) {
            throw new IllegalArgumentException("structure.shots 为空");
        }
        String job = structure.path("meta").path("jobId").asText("");
        List<Map<String, Object>> characters = new ArrayList<>();
        List<Map<String, Object>> scenes = new ArrayList<>();
        List<Map<String, Object>> clips = new ArrayList<>();
        int idx = 0;
        for (JsonNode s : shots) {
            idx++;
            List<String> castRefs = new ArrayList<>();
            for (JsonNode cr : s.path("characterRefs")) {
                String name = cr.isObject() ? cr.path("name").asText("") : cr.asText("");
                if (name.isBlank()) continue;
                String id = null;
                for (Map<String, Object> ex : characters) {
                    if (name.equals(ex.get("name"))) { id = String.valueOf(ex.get("id")); break; }
                }
                if (id == null) {
                    id = String.format("CH%02d", characters.size() + 1);
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("id", id);
                    ch.put("name", name);
                    ch.put("identity", cr.isObject() ? cr.path("identity").asText("") : "");
                    ch.put("cardUrl", "");
                    ch.put("locked", false);
                    characters.add(ch);
                }
                if (!castRefs.contains(id)) castRefs.add(id);
            }
            String sceneName = s.path("scene").isObject() ? s.path("scene").path("name").asText("")
                    : s.path("scene").asText(s.path("sceneName").asText(""));
            if (sceneName.isBlank()) sceneName = "复刻场景" + idx;
            String sceneRef = null;
            for (Map<String, Object> ex : scenes) {
                if (sceneName.equals(ex.get("name"))) { sceneRef = String.valueOf(ex.get("id")); break; }
            }
            if (sceneRef == null) {
                sceneRef = String.format("SC%02d", scenes.size() + 1);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("id", sceneRef);
                sc.put("name", sceneName);
                sc.put("anchor", s.path("sceneAnchor").asText(""));
                sc.put("lighting", s.path("lighting").asText(""));
                sc.put("anchorUrl", "");
                sc.put("locked", false);
                scenes.add(sc);
            }
            String keyframe = toMediaUrl(s.path("keyframeUrl").asText(""), job);
            Map<String, Object> clip = new LinkedHashMap<>();
            clip.put("id", String.format("S01_C%02d", s.path("index").asInt(idx)));
            clip.put("shotId", s.path("index").asInt(idx));
            clip.put("name", "镜" + s.path("index").asInt(idx) + "-复刻");
            clip.put("order", clips.size() + 1);
            clip.put("mode", "omniref");
            clip.put("frameRefs", keyframe.isBlank() ? List.of() : List.of(Map.of("role", "start", "url", keyframe)));
            clip.put("startFrameUrl", keyframe.isBlank() ? null : keyframe);
            clip.put("endFrameUrl", null);
            clip.put("prompt", s.path("prompt").asText(""));
            // 时长按 structure 实测值四舍五入（durationSec 优先；兼容 duration / end-start / 文本「4s」），
            // clamp 1-15。旧写法 asDouble(5) 遇到字符串或缺失字段会静默变 5s（验收 P2-3）。
            double rawDur = numOr(s.get("durationSec"), numOr(s.get("duration"),
                    s.path("endSec").asDouble(0) - s.path("startSec").asDouble(0)));
            int shotDur = rawDur > 0 ? (int) Math.round(rawDur) : 5;
            if (rawDur <= 0) log.warn("[canvas-import] 镜 {} 无时长字段，回落 5s", s.path("index").asInt(idx));
            clip.put("duration", Math.max(1, Math.min(15, shotDur)));
            clip.put("transitionMs", 500);
            clip.put("status", keyframe.isBlank() ? "draft" : "framed");
            clip.put("videoUrl", toMediaUrl(s.path("segmentUrl").asText(""), job));
            clip.put("model", "doubao");
            clip.put("castRefs", castRefs);
            clip.put("sceneRef", sceneRef);
            clip.put("shotType", s.path("shotType").asText(""));
            clip.put("dialogue", s.path("dialogue").asText(s.path("line").asText("")));
            clip.put("sound", s.path("sound").asText(""));
            clip.put("sourceStartSec", s.path("startSec").asDouble(0));
            clip.put("sourceEndSec", s.path("endSec").asDouble(0));
            clips.add(clip);
        }
        Map<String, Object> castData = new LinkedHashMap<>();
        castData.put("characters", characters);
        castData.put("scenes", scenes);
        canvas.setCastData(objectMapper.writeValueAsString(castData));

        int total = 0;
        for (Map<String, Object> c : clips) total += ((Number) c.get("duration")).intValue();
        Map<String, Object> timeline = new LinkedHashMap<>();
        timeline.put("totalDuration", total);
        timeline.put("sourceJobId", job);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("version", 2);
        doc.put("generatedFrom", "replicate:" + (job.isBlank() ? "uploaded" : job));
        doc.put("canvasMode", "replicate");
        doc.put("importedAt", LocalDateTime.now().toString());
        doc.put("clips", clips);
        doc.put("timeline", timeline);
        canvas.setClipsData(objectMapper.writeValueAsString(doc));
        canvas.setTimeline(objectMapper.writeValueAsString(timeline));
        resp.put("importedClips", clips.size());
        resp.put("importedCharacters", characters.size());
        resp.put("importedScenes", scenes.size());
        resp.put("totalDuration", total);
    }

    /** 取数值：数字节点直接取；「4」「4s」「4.2 秒」这类文本剥出数字；取不到用 fallback */
    private static double numOr(JsonNode n, double fallback) {
        if (n == null || n.isNull() || n.isMissingNode()) return fallback;
        if (n.isNumber()) return n.asDouble();
        String s = n.asText("").replaceAll("[^0-9.]", "");
        try {
            return s.isEmpty() ? fallback : Double.parseDouble(s);
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 本地绝对路径 → /media/replicate/<job>/... 可显示 URL（识别不了就原样保留） */
    private String toMediaUrl(String local, String job) {
        if (local == null || local.isBlank()) return "";
        String u = local.replace('\\', '/');
        if (u.startsWith("/media/")) return u;
        if (!job.isBlank()) {
            String marker = "/replicate/" + job + "/";
            int i = u.indexOf(marker);
            if (i >= 0) return "/media" + u.substring(i);
        }
        int i = u.indexOf("/replicate/");
        if (i >= 0) return "/media" + u.substring(i);
        return u;
    }

    /** 单镜补首帧：cast 参考图 + 接线单注入；无 cast 时 needCast=true（前端置灰按钮） */
    private Map<String, Object> buildFrameRequest(JsonNode clip, JsonNode cast, String size) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> refImages = new ArrayList<>();
        List<String> sheet = new ArrayList<>();
        List<String> boundNames = new ArrayList<>();

        for (JsonNode ref : clip.path("castRefs")) {
            String id = ref.asText("").trim();
            if (id.isBlank()) continue;
            JsonNode ch = findById(cast.path("characters"), id);
            if (ch == null) continue;
            String url = ch.path("cardUrl").asText("").trim();
            String name = ch.path("name").asText(id);
            boundNames.add(name);
            if (!url.isBlank()) {
                refImages.add(url);
                sheet.add("图" + refImages.size() + "（角色 " + name + "）：控制人物长相、发型、服装与体态一致性，"
                        + "不控制镜头角度、构图与背景环境，强度0.8");
            } else {
                sheet.add("（角色 " + name + " 缺角色卡图，仅用文字特征约束：" + nz(ch.path("identity").asText("")) + "）");
            }
        }
        String sceneRef = clip.path("sceneRef").asText("").trim();
        JsonNode sc = sceneRef.isBlank() ? null : findById(cast.path("scenes"), sceneRef);
        if (sc != null) {
            // 多视角场景图：按本镜镜别取对应机位（全景/中远景→45°斜俯视、俯拍→正顶、平视/近景→平视、正反打→反向）
            String viewKey = SceneViews.keyForShotType(clip.path("shotType").asText(""));
            String viewUrl = SceneViews.viewUrl(objectMapper.convertValue(sc, Map.class), viewKey);
            String viewNote = viewUrl.isBlank() ? "" : " · " + SceneViews.labelOf(viewKey) + "视角";
            String url = viewUrl.isBlank() ? sc.path("anchorUrl").asText("").trim() : viewUrl;
            if (!url.isBlank()) {
                refImages.add(url);
                sheet.add("图" + refImages.size() + "（场景 " + nz(sc.path("name").asText(sceneRef)) + viewNote + "）：控制场景空间结构、"
                        + "固定物与光线氛围，不控制人物外观与镜头运动，强度0.8");
            } else {
                sheet.add("（场景 " + nz(sc.path("name").asText(sceneRef)) + " 缺锚点图，仅用文字约束："
                        + nz(sc.path("anchor").asText("")) + " " + nz(sc.path("lighting").asText("")) + "）");
            }
        }

        // 已有帧引用一并带上（首尾帧模式的原图），排在 cast 参考之后
        for (JsonNode fr : clip.path("frameRefs")) {
            String u = fr.path("url").asText("").trim();
            if (!u.isBlank() && !refImages.contains(u)) refImages.add(u);
        }

        boolean hasCast = !boundNames.isEmpty() || sc != null;
        out.put("clipId", clip.path("id").asText(""));
        out.put("needCast", !hasCast);
        out.put("size", size);
        out.put("mode", refImages.isEmpty() ? "t2i" : "i2i");
        out.put("refImages", refImages);
        out.put("castNames", boundNames);

        String base = clip.path("prompt").asText("");
        StringBuilder prompt = new StringBuilder(base);
        if (hasCast) {
            // 文字锚：即使缺图，也用台账特征锁住跨镜一致性
            StringBuilder anchor = new StringBuilder();
            for (JsonNode ref : clip.path("castRefs")) {
                JsonNode ch = findById(cast.path("characters"), ref.asText("").trim());
                if (ch == null) continue;
                String identity = ch.path("identity").asText("").trim();
                if (!identity.isBlank()) anchor.append(ch.path("name").asText()).append("：").append(identity).append("；");
            }
            if (sc != null) {
                String a = sc.path("anchor").asText("").trim();
                String l = sc.path("lighting").asText("").trim();
                if (!a.isBlank() || !l.isBlank()) {
                    anchor.append("场景").append(sc.path("name").asText()).append("：").append(a).append(" ").append(l).append("；");
                }
            }
            if (anchor.length() > 0) prompt.append(" 【台账锁】").append(anchor);
            if (!sheet.isEmpty()) {
                prompt.append("\n【参考图使用情况】").append(String.join("；", sheet)).append("。");
            }
        }
        out.put("prompt", prompt.toString());
        out.put("wiringSheet", sheet);
        return out;
    }

    private JsonNode findById(JsonNode array, String id) {
        if (array == null || !array.isArray()) return null;
        for (JsonNode n : array) {
            if (id.equals(n.path("id").asText())) return n;
        }
        return null;
    }

    // ==================== 工具 ====================

    /** 旧画布是否已有可丢的内容（图内容 或 cast 台账条目） */
    private boolean canvasHasContent(CanvasProject canvas) {
        if (countCast(canvas.getCastData()) > 0) return true;
        return versionService.hasContent(canvas.getClipsData());
    }

    /** 图节点数（非图时按旧 clips 数），仅用于日志/摘要 */
    private int nodeCount(String clipsData) {
        JsonNode n = versionService.parse(clipsData);
        if (n == null) return 0;
        if (n.has("nodes") && n.get("nodes").isArray()) return n.path("nodes").size();
        return n.path("clips").size();
    }

    /** force 兼容 true / "true" / 1 三种写法（JSON body 或 query 参数） */
    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    private String normalizeSource(String s) {
        if (s == null || s.isBlank()) return "idea";
        String v = s.trim().toLowerCase();
        return List.of("continue", "idea", "replicate").contains(v) ? v : "idea";
    }

    /** 大字段允许传 JSON 字符串或 JSON 对象；非法 JSON 时报错并保留原值 */
    private String normalizeJsonField(Object value, String fallback, Map<String, Object> resp, String field) {
        if (value == null) return fallback;
        if (value instanceof String s) {
            if (s.isBlank()) return fallback;
            try {
                objectMapper.readTree(s);
                return s;
            } catch (Exception e) {
                resp.put(field + "Error", "不是合法 JSON，已忽略: " + e.getMessage());
                return fallback;
            }
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            resp.put(field + "Error", "序列化失败: " + e.getMessage());
            return fallback;
        }
    }

    private JsonNode readJson(String raw, JsonNode fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            JsonNode n = objectMapper.readTree(raw);
            if (n.isTextual()) {
                JsonNode inner = objectMapper.readTree(n.asText());
                return inner;
            }
            return n;
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 从模型散文里抠出第一个 JSON 对象（容忍 ```json 包裹与前后废话） */
    private JsonNode parseJsonObject(String raw) throws Exception {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("模型返回空");
        String t = raw.trim()
                .replaceAll("(?s)^```[a-zA-Z]*\\s*", "")
                .replaceAll("(?s)\\s*```$", "")
                .trim();
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a < 0 || b <= a) throw new IllegalArgumentException("未找到 JSON 对象：" + tail(t, 120));
        return objectMapper.readTree(t.substring(a, b + 1));
    }

    private int countClips(String clipsData) {
        JsonNode n = readJson(clipsData, objectMapper.createObjectNode());
        // 节点画布（version 3）：镜数 = storyboard 节点 outputs.shots 之和
        if (n.has("nodes") && n.get("nodes").isArray()) {
            int count = 0;
            for (JsonNode node : n.get("nodes")) {
                String t = node.path("type").asText();
                if ("storyboard".equals(t) || "director".equals(t)) {
                    count += node.path("outputs").path("shots").size();
                }
            }
            return count;
        }
        JsonNode clips = n.path("clips");
        return clips.isArray() ? clips.size() : 0;
    }

    private int countCast(String castData) {
        JsonNode n = readJson(castData, objectMapper.createObjectNode());
        return n.path("characters").size() + n.path("scenes").size() + n.path("props").size();
    }

    private String emptyCastJson() {
        try {
            return objectMapper.writeValueAsString(Map.of("characters", List.of(), "scenes", List.of(),
                    "props", List.of()));
        } catch (Exception e) {
            return "{\"characters\":[],\"scenes\":[],\"props\":[]}";
        }
    }

    /** 新画布的默认内容：标准工作流模板（剧情→资产→分镜→帧图→视频→成片），不再是空白图 */
    private String standardTemplateJson() {
        try {
            return graphService.write(graphService.standardGraph(Map.of(
                    "characters", List.of(), "scenes", List.of(), "props", List.of()), List.of(), ""));
        } catch (Exception e) {
            return emptyClipsJson();
        }
    }

    private String emptyClipsJson() {
        try {
            return objectMapper.writeValueAsString(Map.of("version", 2, "clips", List.of(),
                    "timeline", Map.of("totalDuration", 0)));
        } catch (Exception e) {
            return "{\"version\":2,\"clips\":[],\"timeline\":{\"totalDuration\":0}}";
        }
    }

    private String emptyTimelineJson() {
        return "{\"totalDuration\":0}";
    }

    private static String strOr(Object v, String dflt) {
        if (v == null) return dflt;
        String s = String.valueOf(v).trim();
        return s.isEmpty() || "null".equals(s) ? dflt : s;
    }

    private static int intOr(Object v, int dflt) {
        if (v == null) return dflt;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String tail(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
}
