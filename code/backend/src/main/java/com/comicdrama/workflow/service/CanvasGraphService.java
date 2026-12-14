package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.controller.AiController;
import com.comicdrama.workflow.dto.ContinuityState;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.entity.CanvasProject;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 画布 v2 节点图执行器（ComfyUI / 麻衣画布形态）。
 *
 * 职责边界（owner 定调）：
 *   - 存储层「只存图不解释」：canvas_projects.clipsData 原样存 nodeGraph，
 *     CRUD 不解析节点语义；解释只发生在这里——按节点类型执行。
 *   - 执行复用现有接口：帧图走 AiController.generateImage（= POST /api/ai/image/generate），
 *     视频走 AiController.generateVideo（= POST /api/ai/video/generate），
 *     分镜走 magpie 文本模型 + 老李 director 方法论，拼接走 ffmpeg。
 *   - 一致性：cast 节点是全局资产节点；keyframe/video 节点只要连上 cast，
 *     就自动注入角色卡/场景锚点作参考图，并在提示词末尾拼【参考图使用情况】接线单。
 */
@Service
public class CanvasGraphService {

    private static final Logger log = LoggerFactory.getLogger(CanvasGraphService.class);
    private static final String FFMPEG = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg.exe";
    private static final String FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe.exe";

    /** 节点类型 → 允许的输入 handle（前端连线校验 + 后端取数顺序都以此为准） */
    public static final Map<String, List<String>> INPUT_HANDLES = Map.ofEntries(
            Map.entry("text", List.of()),
            Map.entry("cast", List.of("story")),
            Map.entry("director", List.of("story", "cast")),
            Map.entry("storyboard", List.of("story", "cast")),
            Map.entry("board", List.of("shots", "cast")),
            Map.entry("preview", List.of("shots", "cast")),
            Map.entry("keyframe", List.of("shot", "cast", "prompt", "image")),
            Map.entry("video", List.of("firstFrame", "shot", "cast", "prompt", "board", "image")),
            Map.entry("render", List.of("clips")),
            Map.entry("skill", List.of("story", "prompt", "image", "cast")),
            Map.entry("image", List.of("cast"))
    );

    public static final Map<String, List<String>> OUTPUT_HANDLES = Map.ofEntries(
            Map.entry("text", List.of("story")),
            Map.entry("cast", List.of("cast")),
            Map.entry("director", List.of("shots")),
            Map.entry("storyboard", List.of("shots")),
            Map.entry("board", List.of("board")),
            Map.entry("preview", List.of("preview")),
            Map.entry("keyframe", List.of("image", "prompt")),
            Map.entry("video", List.of("video")),
            Map.entry("render", List.of("film")),
            Map.entry("skill", List.of("story", "prompt", "image")),
            Map.entry("image", List.of("pic"))
    );

    /**
     * 类型约束（画布节点交互设计 §3）：source 输出 handle → 允许的 target 类型 + target handle。
     *   text→storyboard→keyframe→video→render；cast→keyframe/video（注入一致性参考）
     * 前端连线校验与后端 /schema 端点共用这一张表，避免两处漂移。
     */
    public static final List<Map<String, String>> EDGE_RULES = List.of(
            rule("text", "story", "cast", "story"),
            rule("text", "story", "storyboard", "story"),
            rule("text", "story", "director", "story"),
            rule("cast", "cast", "storyboard", "cast"),
            rule("cast", "cast", "director", "cast"),
            rule("cast", "cast", "board", "cast"),
            rule("cast", "cast", "keyframe", "cast"),
            rule("cast", "cast", "video", "cast"),
            rule("storyboard", "shots", "board", "shots"),
            rule("director", "shots", "board", "shots"),
            rule("storyboard", "shots", "preview", "shots"),
            rule("director", "shots", "preview", "shots"),
            rule("cast", "cast", "preview", "cast"),
            rule("storyboard", "shots", "keyframe", "shot"),
            rule("storyboard", "shots", "video", "shot"),
            rule("director", "shots", "keyframe", "shot"),
            rule("director", "shots", "video", "shot"),
            rule("board", "board", "video", "board"),
            rule("keyframe", "image", "video", "firstFrame"),
            rule("keyframe", "prompt", "video", "prompt"),
            rule("video", "video", "render", "clips"),
            // Skill 节点：上游注入 剧情/提示词/首帧/资产，下游可接分镜或视频
            rule("text", "story", "skill", "story"),
            rule("cast", "cast", "skill", "cast"),
            rule("keyframe", "image", "skill", "image"),
            rule("keyframe", "prompt", "skill", "prompt"),
            rule("skill", "story", "storyboard", "story"),
            rule("skill", "story", "director", "story"),
            rule("skill", "prompt", "video", "prompt"),
            rule("skill", "image", "video", "firstFrame"),
            // 图像节点：资产台账 → 一张资产图一个节点；图像 → 帧图/视频/Skill 作参考图
            rule("cast", "cast", "image", "cast"),
            rule("image", "pic", "keyframe", "image"),
            rule("image", "pic", "video", "image"),
            rule("image", "pic", "skill", "image")
    );

    private static Map<String, String> rule(String st, String sh, String tt, String th) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("sourceType", st);
        m.put("sourceHandle", sh);
        m.put("targetType", tt);
        m.put("targetHandle", th);
        return m;
    }

    /** 连线是否合法：返回 null 表示放行，否则返回给用户的拒绝原因。 */
    public String connectionError(ObjectNode graph, String sourceId, String sourceHandle,
                                  String targetId, String targetHandle) {
        if (sourceId == null || targetId == null) return "连线不完整";
        if (sourceId.equals(targetId)) return "不允许自环：节点不能连到自己";
        JsonNode src = findNode(graph, sourceId);
        JsonNode dst = findNode(graph, targetId);
        if (src == null || dst == null) return "连线端点节点不存在";
        String st = src.path("type").asText();
        String tt = dst.path("type").asText();
        String sh = sourceHandle == null || sourceHandle.isBlank() ? first(OUTPUT_HANDLES.get(st)) : sourceHandle;
        String th = targetHandle == null || targetHandle.isBlank() ? first(INPUT_HANDLES.get(tt)) : targetHandle;
        String ruleErr = typeRuleError(st, sh, tt, th);
        if (ruleErr != null) return ruleErr;
        for (JsonNode e : graph.path("edges")) {
            if (sourceId.equals(e.path("source").asText()) && targetId.equals(e.path("target").asText())
                    && sh.equals(e.path("sourceHandle").asText("")) && th.equals(e.path("targetHandle").asText(""))) {
                return "重复连线：这条已经存在了";
            }
        }
        if (createsCycle(graph, sourceId, targetId)) return "会形成环：画布只接受单向数据流";
        return null;
    }

    /** 只查类型/handle 规则（EDGE_RULES）；合法返回 null。单条连线与整图保存共用一套判定。 */
    private String typeRuleError(String st, String sh, String tt, String th) {
        for (Map<String, String> r : EDGE_RULES) {
            if (r.get("sourceType").equals(st) && r.get("targetType").equals(tt)
                    && r.get("sourceHandle").equals(sh) && r.get("targetHandle").equals(th)) return null;
        }
        return "类型不匹配：" + st + "[" + sh + "] 不能连到 " + tt + "[" + th + "]（允许 " + allowedFrom(st) + "）";
    }

    /**
     * 保存整图前逐条校验 edges（PUT /{id}/graph 用）：返回 null 表示全合法，否则第一条非法连线原因。
     * 只按 EDGE_RULES + 句柄表校验类型（另查端点存在/自环/完全重复），不查环：
     * 整图里已有边会被 connectionError 当成「重复连线」，所以不能直接复用单条连线校验。
     */
    public String edgeErrors(ObjectNode graph) {
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode e : graph.path("edges")) {
            String sid = e.path("source").asText("");
            String tid = e.path("target").asText("");
            JsonNode src = findNode(graph, sid);
            JsonNode dst = findNode(graph, tid);
            if (src == null || dst == null) return "连线端点节点不存在：" + sid + " → " + tid;
            if (sid.equals(tid)) return "不允许自环：" + sid;
            String st = src.path("type").asText();
            String tt = dst.path("type").asText();
            String sh = e.path("sourceHandle").asText("");
            if (sh.isBlank()) sh = first(OUTPUT_HANDLES.get(st));
            String th = e.path("targetHandle").asText("");
            if (th.isBlank()) th = first(INPUT_HANDLES.get(tt));
            String err = typeRuleError(st, sh, tt, th);
            if (err != null) {
                return err + "（边 " + sid + "." + (sh.isBlank() ? "-" : sh)
                        + " → " + tid + "." + (th.isBlank() ? "-" : th) + "）";
            }
            if (!seen.add(sid + "|" + sh + "|" + tid + "|" + th)) {
                return "重复连线：" + sid + "." + sh + " → " + tid + "." + th;
            }
        }
        return null;
    }

    private String allowedFrom(String sourceType) {
        List<String> out = new ArrayList<>();
        for (Map<String, String> r : EDGE_RULES) {
            if (r.get("sourceType").equals(sourceType)) out.add(r.get("targetType") + "[" + r.get("targetHandle") + "]");
        }
        return out.isEmpty() ? "无" : String.join(" / ", out);
    }

    private static String first(List<String> list) {
        return list == null || list.isEmpty() ? "" : list.get(0);
    }

    /** target→source 反向可达即成环 */
    private boolean createsCycle(ObjectNode graph, String sourceId, String targetId) {
        Set<String> seen = new LinkedHashSet<>();
        return reaches(graph, targetId, sourceId, seen);
    }

    private boolean reaches(ObjectNode graph, String from, String target, Set<String> seen) {
        if (from.equals(target)) return true;
        if (!seen.add(from)) return false;
        for (String d : downstreamIds(graph, from)) {
            if (reaches(graph, d, target, seen)) return true;
        }
        return false;
    }

    private final ObjectMapper objectMapper;
    private final MagpieClient magpieClient;
    private final AiController aiController;
    private final com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs;
    private final AssetLedgerService assetLedger;
    private final SkillRegistry skillRegistry;
    private final SkillRunService skillRunService;
    private final ContinuityService continuity;
    /** 节点能力注册表：节点类型的唯一真源（2026-12-14，照 BeefTV capability registry 引入） */
    private final com.comicdrama.workflow.canvas.capability.CapabilityRegistry capabilities =
            com.comicdrama.workflow.canvas.capability.BuiltinCapabilities.registry();

    public CanvasGraphService(ObjectMapper objectMapper, MagpieClient magpieClient,
                              AiController aiController,
                              com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs,
                              AssetLedgerService assetLedger,
                              SkillRegistry skillRegistry,
                              SkillRunService skillRunService,
                              ContinuityService continuity) {
        this.objectMapper = objectMapper;
        this.magpieClient = magpieClient;
        this.aiController = aiController;
        this.mediaDirs = mediaDirs;
        this.assetLedger = assetLedger;
        this.skillRegistry = skillRegistry;
        this.skillRunService = skillRunService;
        this.continuity = continuity;
    }

    /** 能力注册表（供 /schema 端点与执行器查表用） */
    public com.comicdrama.workflow.canvas.capability.CapabilityRegistry capabilities() {
        return capabilities;
    }

    // ==================== 图读写 ====================

    /** 空图（节点画布的初始形态） */
    public ObjectNode emptyGraph() {
        ObjectNode g = objectMapper.createObjectNode();
        g.put("version", 3);
        g.put("kind", "nodeGraph");
        g.set("nodes", objectMapper.createArrayNode());
        g.set("edges", objectMapper.createArrayNode());
        return g;
    }

    /** 解析 clipsData；不是图（旧卡片流/空）时返回 null，由调用方决定回落 */
    public ObjectNode parseGraph(String clipsData) {
        if (clipsData == null || clipsData.isBlank()) return null;
        try {
            JsonNode n = objectMapper.readTree(clipsData);
            if (n.isTextual()) n = objectMapper.readTree(n.asText());
            if (n.isObject() && n.has("nodes") && n.get("nodes").isArray()) return (ObjectNode) n;
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    public String write(ObjectNode graph) throws Exception {
        return objectMapper.writeValueAsString(graph);
    }

    /**
     * 标准工作流模板：剧情 → 资产 → 分镜 → 帧图 → 视频 → 成片。
     * 新建画布、一句话剧情出分镜、旧 canvasData 迁移都用这一张布局，节点上带「下一步」提示。
     * 没有镜时也保留一组帧图/视频/成片占位节点，让模板结构完整可读。
     */
    public ObjectNode standardGraph(Map<String, Object> cast, List<Map<String, Object>> shots, String story) {
        return standardGraph(cast, shots, story, "写实电影感");
    }

    /** 带风格锁的版本：资产提示词里的风格 token 跟随分镜节点的画风。 */
    public ObjectNode standardGraph(Map<String, Object> cast, List<Map<String, Object>> shots, String story, String style) {
        ObjectNode g = emptyGraph();
        com.fasterxml.jackson.databind.node.ArrayNode nodes = (com.fasterxml.jackson.databind.node.ArrayNode) g.get("nodes");
        com.fasterxml.jackson.databind.node.ArrayNode edges = (com.fasterxml.jackson.databind.node.ArrayNode) g.get("edges");
        Map<String, Object> ledger = assetLedger.normalize(cast, style);
        List<Map<String, Object>> characters = asMaps(ledger.get("characters"));
        List<Map<String, Object>> scenes = asMaps(ledger.get("scenes"));
        List<Map<String, Object>> props = asMaps(ledger.get("props"));
        List<Map<String, Object>> shotList = shots == null ? List.of() : shots;
        boolean hasStory = story != null && !story.isBlank();
        // 顺序即管线顺序：剧情 → 资产 → 分镜 → 帧图 → 视频 → 成片
        final int cText = 0, cCast = 380, cSb = 760, cKf = 1140, cVd = 1520, cRender = 1900;
        final int rowH = 250;

        // ① 剧情
        ObjectNode text = templateNode("n_text", "text", cText, 0, "剧情");
        ObjectNode td = (ObjectNode) text.path("data");
        td.put("story", hasStory ? story : "");
        td.put("status", hasStory ? "done" : "idle");
        td.put("next", "下一步：连到「资产台账」自动跑资产提取，或直接连「分镜」节点");
        nodes.add(text);

        // ② 资产台账（人物 / 场景 / 道具）：吃上游剧情，产出资产提示词与参考图
        ObjectNode castNode = templateNode("n_cast", "cast", cCast, 0, "资产台账");
        ObjectNode cd = (ObjectNode) castNode.path("data");
        cd.set("characters", objectMapper.valueToTree(characters));
        cd.set("scenes", objectMapper.valueToTree(scenes));
        cd.set("props", objectMapper.valueToTree(props));
        boolean hasCast = !characters.isEmpty() || !scenes.isEmpty() || !props.isEmpty();
        cd.put("status", hasCast ? "done" : "idle");
        cd.put("next", "下一步：核对每条资产的提示词与参考图（可点「生成资产图」），再连到分镜/帧图/视频");
        nodes.add(castNode);

        // ③ 分镜
        int totalDuration = 0;
        for (Map<String, Object> s : shotList) totalDuration += (int) num(s.get("duration"), 0);
        ObjectNode sb = templateNode("n_sb", "storyboard", cSb, 0, "分镜");
        ObjectNode sd = (ObjectNode) sb.path("data");
        sd.put("duration", totalDuration > 0 ? totalDuration : 20);
        sd.put("maxShots", Math.max(8, shotList.size()));
        sd.put("minShots", Math.max(3, Math.min(4, Math.max(1, shotList.size()))));
        sd.put("style", style);
        sd.put("next", shotList.isEmpty()
                ? "下一步：点「生成分镜」"
                : "下一步：连「板图」出多格板图，或直接连「帧图」补首帧");
        if (!shotList.isEmpty()) {
            ObjectNode outs = sb.putObject("outputs");
            outs.set("shots", objectMapper.valueToTree(shotList));
            outs.put("clipCount", shotList.size());
            outs.put("totalDuration", totalDuration);
            sd.put("status", "done");
            sd.put("note", shotList.size() + " 镜");
        }
        nodes.add(sb);
        // 主线：剧情 →（资产提取）→ 分镜；资产同时供帧图/视频注入参考图
        edges.add(edge("e_text_cast", "n_text", "story", "n_cast", "story"));
        edges.add(edge("e_cast_sb", "n_cast", "cast", "n_sb", "cast"));

        // ④ 每镜一组 帧图 → 视频；没有镜时留一组占位，保证模板六段齐全
        int pairCount = Math.max(1, shotList.size());
        for (int i = 1; i <= pairCount; i++) {
            Map<String, Object> shot = i <= shotList.size() ? shotList.get(i - 1) : Map.of();
            String clipId = strOr(shot.get("id"), i <= shotList.size() ? "S01_C" + String.format("%02d", i) : "");
            String firstFrame = str(shot.get("startFrameUrl"));
            String videoUrl = str(shot.get("videoUrl"));
            int y = (i - 1) * rowH;

            ObjectNode kf = templateNode("kf" + i, "keyframe", cKf, y, clipId.isBlank() ? "首帧" : "首帧 " + clipId);
            ObjectNode kd = (ObjectNode) kf.path("data");
            kd.put("clipId", clipId);
            kd.put("shotIndex", i);
            kd.put("prompt", str(shot.get("prompt")));
            kd.put("model", strOr(shot.get("model"), "doubao"));
            kd.put("next", "下一步：首帧连到「视频」节点作前置输入（补首帧 = 提示词 + 资产参考 → 首帧图）");
            kd.put("status", firstFrame.isBlank() ? "idle" : "done");
            if (!firstFrame.isBlank()) {
                ObjectNode ko = kf.putObject("outputs");
                ko.put("url", firstFrame);
                ko.put("image", firstFrame);
            }
            nodes.add(kf);
            edges.add(edge("e_sb_kf" + i, "n_sb", "shots", "kf" + i, "shot"));
            edges.add(edge("e_cast_kf" + i, "n_cast", "cast", "kf" + i, "cast"));

            ObjectNode vd = templateNode("vd" + i, "video", cVd, y, clipId.isBlank() ? "视频" : "视频 " + clipId);
            ObjectNode vdd = (ObjectNode) vd.path("data");
            vdd.put("clipId", clipId);
            vdd.put("shotIndex", i);
            vdd.put("prompt", str(shot.get("prompt")));
            vdd.put("model", strOr(shot.get("model"), "doubao"));
            vdd.put("duration", (int) num(shot.get("duration"), 5));
            vdd.put("next", "下一步：连到「成片」节点，按连线顺序拼接");
            vdd.put("status", videoUrl.isBlank() ? "idle" : "done");
            if (!videoUrl.isBlank()) {
                ObjectNode vo = vd.putObject("outputs");
                vo.put("url", videoUrl);
                vo.put("video", videoUrl);
            }
            nodes.add(vd);
            edges.add(edge("e_kf_vd" + i, "kf" + i, "image", "vd" + i, "firstFrame"));
            edges.add(edge("e_sb_vd" + i, "n_sb", "shots", "vd" + i, "shot"));
            edges.add(edge("e_cast_vd" + i, "n_cast", "cast", "vd" + i, "cast"));
            edges.add(edge("e_vd_render" + i, "vd" + i, "video", "n_render", "clips"));
        }

        // ⑤ 成片
        ObjectNode rn = templateNode("n_render", "render", cRender, 0, "成片");
        ObjectNode rd = (ObjectNode) rn.path("data");
        rd.put("next", "最后一步：点「拼接成片」（上游视频按连线顺序拼接）");
        nodes.add(rn);
        return g;
    }

    private ObjectNode templateNode(String id, String type, double x, double y, String title) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("id", id);
        n.put("type", type);
        n.set("position", pos(x, y));
        ObjectNode d = n.putObject("data");
        d.put("title", title);
        d.put("status", "idle");
        return n;
    }

    /**
     * 旧 canvasData（version 2 的 {clips:[...]} + cast_data）→ 标准工作流节点图。
     * 这是兼容入口：独立画布项目本身不依赖它；只在 clipsData 不是图时调用。
     * 已有首帧/成片 URL 会合进对应帧图/视频节点，打开不丢产物。
     */
    public ObjectNode graphFromLegacy(CanvasProject canvas) {
        JsonNode cast = readTree(canvas.getCastData());
        JsonNode clipsDoc = readTree(canvas.getClipsData());
        Map<String, Object> castMap = new LinkedHashMap<>();
        castMap.put("characters", asMaps(cast.path("characters")));
        castMap.put("scenes", asMaps(cast.path("scenes")));
        castMap.put("props", asMaps(cast.path("props")));
        List<Map<String, Object>> shots = new ArrayList<>();
        List<JsonNode> clips = new ArrayList<>();
        for (JsonNode c : clipsDoc.path("clips")) {
            clips.add(c);
            shots.add(objectMapper.convertValue(c, Map.class));
        }
        ObjectNode g = standardGraph(castMap, shots, clipsDoc.path("story").asText(""));
        ObjectNode sd = (ObjectNode) findNode(g, "n_sb").path("data");
        sd.put("title", "分镜（旧 canvasData 兼容导入）");
        sd.put("style", clipsDoc.path("locks").path("style").asText("写实电影感"));
        for (int i = 1; i <= clips.size(); i++) {
            JsonNode c = clips.get(i - 1);
            String firstFrame = c.path("startFrameUrl").asText("");
            String videoUrl = c.path("videoUrl").asText("");
            ObjectNode kf = (ObjectNode) findNode(g, "kf" + i);
            if (kf != null && !firstFrame.isBlank()) {
                ((ObjectNode) kf.path("data")).put("note", firstFrame);
                ObjectNode ko = kf.putObject("outputs");
                ko.put("url", firstFrame);
                ko.put("image", firstFrame);
            }
            ObjectNode vd = (ObjectNode) findNode(g, "vd" + i);
            if (vd != null && !videoUrl.isBlank()) {
                ((ObjectNode) vd.path("data")).put("note", videoUrl);
                ObjectNode vo = vd.putObject("outputs");
                vo.put("url", videoUrl);
                vo.put("video", videoUrl);
            }
        }
        return g;
    }

    private ObjectNode pos(double x, double y) {
        ObjectNode p = objectMapper.createObjectNode();
        p.put("x", x);
        p.put("y", y);
        return p;
    }

    private ObjectNode edge(String id, String source, String sourceHandle, String target, String targetHandle) {
        ObjectNode e = objectMapper.createObjectNode();
        e.put("id", id);
        e.put("source", source);
        e.put("sourceHandle", sourceHandle);
        e.put("target", target);
        e.put("targetHandle", targetHandle);
        return e;
    }

    private JsonNode readTree(String raw) {
        if (raw == null || raw.isBlank()) return objectMapper.createObjectNode();
        try {
            JsonNode n = objectMapper.readTree(raw);
            if (n.isTextual()) {
                JsonNode inner = objectMapper.readTree(n.asText());
                return inner == null ? objectMapper.createObjectNode() : inner;
            }
            return n;
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    public JsonNode findNode(ObjectNode graph, String nodeId) {
        for (JsonNode n : graph.path("nodes")) {
            if (nodeId.equals(n.path("id").asText())) return n;
        }
        return null;
    }

    /** 上游节点（可按 handle 过滤） */
    public List<JsonNode> upstream(ObjectNode graph, String nodeId, String handle) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode e : graph.path("edges")) {
            if (!nodeId.equals(e.path("target").asText())) continue;
            if (handle != null && !handle.isBlank() && e.has("targetHandle")
                    && !handle.equals(e.path("targetHandle").asText(""))) continue;
            JsonNode src = findNode(graph, e.path("source").asText());
            if (src != null) out.add(src);
        }
        return out;
    }

    /** 下游节点 id（拓扑排序用） */
    public List<String> downstreamIds(ObjectNode graph, String nodeId) {
        List<String> out = new ArrayList<>();
        for (JsonNode e : graph.path("edges")) {
            if (nodeId.equals(e.path("source").asText())) out.add(e.path("target").asText());
        }
        return out;
    }

    /** 从 fromId 出发，按拓扑序（入度归零）返回要执行的节点链 */
    public List<JsonNode> topoFrom(ObjectNode graph, String fromId) {
        Set<String> reachable = new LinkedHashSet<>();
        collect(graph, fromId, reachable);
        List<JsonNode> nodes = new ArrayList<>();
        for (JsonNode n : graph.path("nodes")) {
            if (reachable.contains(n.path("id").asText())) nodes.add(n);
        }
        // Kahn 拓扑排序，只在可达子图内进行
        Map<String, Integer> indeg = new LinkedHashMap<>();
        for (JsonNode n : nodes) indeg.put(n.path("id").asText(), 0);
        for (JsonNode e : graph.path("edges")) {
            String s = e.path("source").asText(), t = e.path("target").asText();
            if (indeg.containsKey(s) && indeg.containsKey(t)) indeg.merge(t, 1, Integer::sum);
        }
        List<JsonNode> sorted = new ArrayList<>();
        List<String> queue = new ArrayList<>();
        for (String id : indeg.keySet()) if (indeg.get(id) == 0) queue.add(id);
        if (fromId != null && !queue.contains(fromId) && indeg.containsKey(fromId)) queue.add(0, fromId);
        while (!queue.isEmpty()) {
            String id = queue.remove(0);
            JsonNode n = findNode(graph, id);
            if (n != null) sorted.add(n);
            for (String d : downstreamIds(graph, id)) {
                if (!indeg.containsKey(d)) continue;
                indeg.merge(d, -1, Integer::sum);
                if (indeg.get(d) <= 0) queue.add(d);
            }
        }
        // 环或不可达兜底：至少保证 fromId 自己排在最前
        if (sorted.isEmpty() && fromId != null) {
            JsonNode n = findNode(graph, fromId);
            if (n != null) sorted.add(n);
        }
        return sorted;
    }

    private void collect(ObjectNode graph, String id, Set<String> acc) {
        if (id == null || !acc.add(id)) return;
        for (String d : downstreamIds(graph, id)) collect(graph, d, acc);
    }

    // ==================== cast 台账（全局资产节点） ====================

    /** 汇总画布上所有 cast 节点的角色/场景/道具（按 id 去重），得到全局台账 */
    public Map<String, Object> collectCast(ObjectNode graph) {
        List<Map<String, Object>> characters = new ArrayList<>();
        List<Map<String, Object>> scenes = new ArrayList<>();
        List<Map<String, Object>> props = new ArrayList<>();
        Set<String> seenCh = new LinkedHashSet<>();
        Set<String> seenSc = new LinkedHashSet<>();
        Set<String> seenPr = new LinkedHashSet<>();
        for (JsonNode n : graph.path("nodes")) {
            if (!"cast".equals(n.path("type").asText())) continue;
            JsonNode data = n.path("data");
            for (JsonNode c : data.path("characters")) {
                String key = c.path("id").asText(c.path("name").asText(""));
                if (key.isBlank() || !seenCh.add(key)) continue;
                characters.add(objectMapper.convertValue(c, Map.class));
            }
            for (JsonNode s : data.path("scenes")) {
                String key = s.path("id").asText(s.path("name").asText(""));
                if (key.isBlank() || !seenSc.add(key)) continue;
                scenes.add(objectMapper.convertValue(s, Map.class));
            }
            for (JsonNode p : data.path("props")) {
                String key = p.path("id").asText(p.path("name").asText(""));
                if (key.isBlank() || !seenPr.add(key)) continue;
                props.add(objectMapper.convertValue(p, Map.class));
            }
        }
        Map<String, Object> cast = new LinkedHashMap<>();
        cast.put("characters", characters);
        cast.put("scenes", scenes);
        cast.put("props", props);
        // 服化道也进全局台账（合并/写回时不丢）
        List<Map<String, Object>> costumes = new ArrayList<>();
        Set<String> seenCs = new LinkedHashSet<>();
        for (JsonNode n : graph.path("nodes")) {
            if (!"cast".equals(n.path("type").asText())) continue;
            for (JsonNode c : n.path("data").path("costumes")) {
                String key = c.path("id").asText(c.path("name").asText(""));
                if (key.isBlank() || !seenCs.add(key)) continue;
                costumes.add(objectMapper.convertValue(c, Map.class));
            }
        }
        cast.put("costumes", costumes);
        return cast;
    }

    /** 台账 → canvas_projects.cast_data 镜像（列表页与旧接口用；图仍是唯一真源） */
    public String castMirror(Map<String, Object> cast) {
        try {
            return objectMapper.writeValueAsString(cast);
        } catch (Exception e) {
            return "{\"characters\":[],\"scenes\":[],\"props\":[]}";
        }
    }

    // ==================== 资产提取（老李三清单 → 台账） ====================

    /**
     * 剧情 / 分镜文本 → 三清单 → 资产提示词，合并进 cast 节点。
     * 已有条目只补空字段（identity / prompt / cardUrl），用户编辑过的提示词与参考图不会被覆盖。
     */
    public Map<String, Object> extractAssets(ObjectNode graph, String story,
                                             List<Map<String, Object>> shots, String style) {
        Map<String, Object> existing = collectCast(graph);
        Map<String, Object> extracted = assetLedger.extract(story, shots, existing, style);
        return writeLedger(graph, extracted, null);
    }

    /** 把一段台账（模型新立的人物/场景等）并进 cast 节点：与现有条目按名称合并后统一规范化。 */
    public Map<String, Object> mergeAssets(ObjectNode graph, Map<String, Object> partial, String style) {
        Map<String, Object> existing = collectCast(graph);
        Map<String, Object> combined = new LinkedHashMap<>();
        for (String key : new String[]{"characters", "scenes", "props", "costumes"}) {
            List<Map<String, Object>> list = new ArrayList<>(asMaps(existing.get(key)));
            // 12-14 标准方案：AI 来源条目显式标 origin=AI（准入判定只拦 RULE 来源）
            for (Map<String, Object> it : asMaps(partial.get(key))) {
                Map<String, Object> m = new LinkedHashMap<>(it);
                m.putIfAbsent("origin", "AI");
                m.putIfAbsent("confidence", 0.8);
                list.add(m);
            }
            combined.put(key, list);
        }
        return writeLedger(graph, assetLedger.normalize(combined, style), null);
    }

    /**
     * 台账写回：默认写第一个 cast 节点（没有就补一个）。
     * 多个 cast 节点时按名称归属：本节点原有的留在这里，别的节点的条目不被搬走，
     * 新条目只进目标节点。
     */
    private Map<String, Object> writeLedger(ObjectNode graph, Map<String, Object> ledger, String castNodeId) {
        ObjectNode target = null;
        for (JsonNode n : graph.path("nodes")) {
            if (!"cast".equals(n.path("type").asText())) continue;
            if (castNodeId != null && !castNodeId.isBlank() && !castNodeId.equals(n.path("id").asText())) continue;
            target = (ObjectNode) n;
            break;
        }
        if (target == null) {
            target = templateNode("n_cast", "cast", 380, 0, "资产台账");
            ((com.fasterxml.jackson.databind.node.ArrayNode) graph.get("nodes")).add(target);
        }
        Set<String> inTarget = new LinkedHashSet<>();
        Set<String> elsewhere = new LinkedHashSet<>();
        for (JsonNode n : graph.path("nodes")) {
            if (!"cast".equals(n.path("type").asText())) continue;
            boolean self = n.path("id").asText().equals(target.path("id").asText());
            for (String key : new String[]{"characters", "scenes", "props", "costumes"}) {
                for (Map<String, Object> it : asMaps(n.path("data").path(key))) {
                    (self ? inTarget : elsewhere).add(key + ":" + str(it.get("name")));
                }
            }
        }
        ObjectNode data = (ObjectNode) target.path("data");
        Map<String, Object> summary = new LinkedHashMap<>();
        int added = 0;
        for (String key : new String[]{"characters", "scenes", "props", "costumes"}) {
            List<Map<String, Object>> keep = new ArrayList<>();
            for (Map<String, Object> it : asMaps(ledger.get(key))) {
                String tag = key + ":" + str(it.get("name"));
                if (inTarget.contains(tag) || !elsewhere.contains(tag)) {
                    if (!inTarget.contains(tag)) added++;
                    keep.add(it);
                }
            }
            data.set(key, objectMapper.valueToTree(keep));
            summary.put(key, keep.size());
        }
        data.put("status", "done");
        data.put("note", added > 0 ? "自动提取新增 " + added + " 项" : "台账已同步");
        summary.put("added", added);
        return summary;
    }

    // ==================== 画风（canvas 级 style 锁） ====================

    /**
     * 画布画风：图根上的 style 字段（{id,label,token,refImage}）。
     * 新建画布/生成前选定，分镜与帧图/视频提示词都注入同一个 token，保证整片画风一致。
     */
    public Map<String, Object> styleOf(ObjectNode graph) {
        Map<String, Object> out = new LinkedHashMap<>();
        JsonNode s = graph == null ? null : graph.path("style");
        if (s == null || !s.isObject()) return out;
        for (String k : new String[]{"id", "label", "token", "refImage"}) {
            String v = s.path(k).asText("");
            if (!v.isBlank()) out.put(k, v);
        }
        return out;
    }

    /** 画风提示词片段：【画风】label：token（没有画风返回空串） */
    public String styleClause(Map<String, Object> style) {
        if (style == null || style.isEmpty()) return "";
        String label = str(style.get("label")).trim();
        String token = str(style.get("token")).trim();
        if (token.isBlank()) return "";
        return "【画风】" + (label.isBlank() ? "" : label + "：") + token;
    }

    /** 画风目录（8 种内置风格）：画布风格选择器用 */
    public List<Map<String, Object>> styleCatalog() {
        return assetLedger.styleCatalog();
    }

    /** 按 id / label 取画风条目（没命中返回 null）。 */
    public Map<String, Object> styleById(String idOrLabel) {
        return assetLedger.styleById(idOrLabel);
    }

    /** 风格名 → 风格 token（资产提示词、参考图提取兜底共用）。 */
    public String styleTokenOf(String label) {
        return assetLedger.styleToken(label);
    }

    /** 写画风到图根并同步到分镜/资产节点（data.style + data.styleToken） */
    public Map<String, Object> applyStyleToGraph(ObjectNode graph, Map<String, Object> style) {
        if (style == null || style.isEmpty()) return Map.of();
        graph.set("style", objectMapper.valueToTree(style));
        String label = str(style.get("label"));
        String token = str(style.get("token"));
        for (JsonNode n : graph.path("nodes")) {
            String t = n.path("type").asText();
            if (!"storyboard".equals(t) && !"director".equals(t) && !"cast".equals(t)) continue;
            ObjectNode d = (ObjectNode) n.path("data");
            if (!label.isBlank()) d.put("style", label);
            d.put("styleToken", token);
        }
        return style;
    }

    // ==================== 一致性注入（接线单） ====================

    /**
     * 为某个镜头（director 输出的 shot，或节点自带的 prompt）组装注入后的生图请求。
     * 返回 {prompt, refImages, mode, size, wiringSheet, castNames, needCast}。
     */
    public Map<String, Object> buildFrameRequest(Map<String, Object> shot, Map<String, Object> cast, String size) {
        return buildFrameRequest(shot, cast, size, Map.of());
    }

    /** 带画风锁的版本：风格 token 追加到提示词末尾（【画风】段）。 */
    public Map<String, Object> buildFrameRequest(Map<String, Object> shot, Map<String, Object> cast, String size,
                                                 Map<String, Object> style) {
        return buildFrameRequest(shot, cast, size, style, "keyframe");
    }

    /** refBudgetType：参考图预算按目标节点类型从能力注册表取（keyframe=8 / video=4 / preview=6） */
    public Map<String, Object> buildFrameRequest(Map<String, Object> shot, Map<String, Object> cast, String size,
                                                 Map<String, Object> style, String refBudgetType) {
        List<Map<String, Object>> characters = asMaps(cast.get("characters"));
        List<Map<String, Object>> scenes = asMaps(cast.get("scenes"));
        List<Map<String, Object>> props = asMaps(cast.get("props"));
        List<String> castRefs = asStringList(shot.get("castRefs"));
        String sceneRef = str(shot.get("sceneRef"));
        // 兜底：上游 cast 节点已连入（cast 节点=全局资产）时，shot 没带 castRefs/sceneRef 就用台账全集
        if (castRefs.isEmpty() && !characters.isEmpty()) {
            castRefs = new ArrayList<>();
            for (Map<String, Object> ch : characters) castRefs.add(str(ch.get("id")));
        }
        if (sceneRef.isBlank() && !scenes.isEmpty()) {
            sceneRef = str(scenes.get(0).get("id"));
        }
        // 道具：镜头显式指定 propRefs 就只取这些，否则沿用「台账全集」语义（与角色一致）
        List<String> propRefs = asStringList(shot.get("propRefs"));
        if (propRefs.isEmpty() && !props.isEmpty()) {
            propRefs = new ArrayList<>();
            for (Map<String, Object> p : props) propRefs.add(str(p.get("id")));
        }

        List<String> refImages = new ArrayList<>();
        List<String> sheet = new ArrayList<>();
        List<String> castNames = new ArrayList<>();
        StringBuilder textLock = new StringBuilder();

        for (String id : castRefs) {
            Map<String, Object> ch = findById(characters, id);
            if (ch == null) continue;
            String name = strOr(ch.get("name"), id);
            castNames.add(name);
            String identity = str(ch.get("identity"));
            String cardUrl = urlOf(ch);
            // 年龄段变体：本镜引用某个年龄（shot.ageVariant，或提示词里出现变体名）时换对应参考图与描述
            Map<String, Object> age = pickAgeVariant(ch, shot);
            if (age != null) {
                String ageUrl = str(age.get("refUrl")).trim();
                if (ageUrl.isBlank()) ageUrl = str(age.get("cardUrl")).trim();
                if (!ageUrl.isBlank()) cardUrl = ageUrl;
                String agePrompt = str(age.get("prompt")).trim();
                String label = strOr(age.get("label"), "变体");
                identity = identity + "（" + label + (agePrompt.isBlank() ? "" : "：" + agePrompt) + "）";
            }
            if (!cardUrl.isBlank()) {
                refImages.add(cardUrl);
                sheet.add("图" + refImages.size() + "（角色 " + name + "）：控制人物长相、发型、服装与体态一致性，"
                        + "不控制镜头角度、构图与背景环境，强度0.8");
            } else {
                sheet.add("（角色 " + name + " 缺角色卡图，仅用文字特征约束：" + identity + "）");
            }
            if (!identity.isBlank()) textLock.append(name).append("：").append(identity).append("；");
        }
        Map<String, Object> sc = sceneRef.isBlank() ? null : findById(scenes, sceneRef);
        String sceneViewKey = "";
        String sceneViewLabel = "";
        String sceneViewUrl = "";
        if (sc != null) {
            String name = strOr(sc.get("name"), sceneRef);
            String anchor = str(sc.get("anchor"));
            if (anchor.isBlank()) anchor = str(sc.get("identity"));
            String lighting = str(sc.get("lighting"));
            // 多视角场景图：按本镜镜别挑机位（全景→45°斜俯视、俯拍→正顶、平视/近景→平视、正反打→反向）
            sceneViewKey = SceneViews.keyForShotType(str(shot.get("shotType")));
            sceneViewLabel = SceneViews.labelOf(sceneViewKey);
            sceneViewUrl = SceneViews.viewUrl(sc, sceneViewKey);
            String anchorUrl = !sceneViewUrl.isBlank() ? sceneViewUrl : urlOf(sc);
            if (!anchorUrl.isBlank()) {
                refImages.add(anchorUrl);
                sheet.add("图" + refImages.size() + "（场景 " + name
                        + (sceneViewUrl.isBlank() ? "" : " · " + sceneViewLabel + "视角") + "）："
                        + "控制场景空间结构、固定物与光线氛围，"
                        + "不控制人物外观与镜头运动，强度0.8");
            } else {
                sheet.add("（场景 " + name + " 缺锚点图"
                        + (sceneViewUrl.isBlank() ? "" : "（" + sceneViewLabel + "视角）")
                        + "，仅用文字约束：" + anchor + " " + lighting + "）");
            }
            if (!anchor.isBlank() || !lighting.isBlank()) {
                textLock.append("场景").append(name).append("：").append(anchor).append(" ").append(lighting).append("；");
            }
        }
        for (String id : propRefs) {
            Map<String, Object> pr = findById(props, id);
            if (pr == null) continue;
            String name = strOr(pr.get("name"), id);
            castNames.add(name);
            String identity = str(pr.get("identity"));
            String img = urlOf(pr);
            if (!img.isBlank()) {
                refImages.add(img);
                sheet.add("图" + refImages.size() + "（道具 " + name + "）：控制道具外形、材质与颜色，"
                        + "不控制人物与构图，强度0.75");
            } else {
                sheet.add("（道具 " + name + " 缺参考图，仅用文字特征约束：" + identity + "）");
            }
            if (!identity.isBlank()) textLock.append("道具").append(name).append("：").append(identity).append("；");
        }

        // 参考图预算来自能力注册表（keyframe=8 / video=4 / board=6…），不再硬编码常量
        // 超出部分丢弃，并在接线单里说明（宁可少参考，不要整条失败）
        final int MAX_REF_IMAGES = Math.max(0, capabilities.maxReferenceInputs(refBudgetType));
        int refsUsed = refImages.size();
        int refsDropped = 0;
        if (refsUsed > MAX_REF_IMAGES) {
            refsDropped = refsUsed - MAX_REF_IMAGES;
            refImages = new ArrayList<>(refImages.subList(0, MAX_REF_IMAGES));
            sheet.add("（参考图超出上限，已丢弃 " + refsDropped + " 张，仅用文字台账约束）");
            log.warn("[canvas-frame] 参考图 {} 张超过上限 {}，丢弃 {}", refsUsed, MAX_REF_IMAGES, refsDropped);
        }

        boolean hasCast = !castNames.isEmpty() || sc != null;
        StringBuilder prompt = new StringBuilder(str(shot.get("prompt")));
        if (hasCast && textLock.length() > 0) prompt.append(" 【台账锁】").append(textLock);
        if (hasCast && !sheet.isEmpty()) {
            prompt.append("\n【参考图使用情况】").append(String.join("；", sheet)).append("。");
        }
        // 画风锁：canvas 级 style token 追加在最后，帧图/视频与分镜保持同一画风
        String styleText = styleClause(style);
        if (!styleText.isBlank()) prompt.append("\n").append(styleText);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("needCast", !hasCast);
        out.put("prompt", prompt.toString());
        out.put("refImages", refImages);
        out.put("wiringSheet", sheet);
        out.put("castNames", castNames);
        out.put("size", strOr(size, "1024x576"));
        out.put("mode", refImages.isEmpty() ? "t2i" : "i2i");
        if (!styleText.isBlank()) out.put("style", style);
        if (!sceneViewKey.isBlank()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("key", sceneViewKey);
            view.put("label", sceneViewLabel);
            view.put("url", sceneViewUrl);
            view.put("selected", !sceneViewUrl.isBlank());
            out.put("sceneView", view);
        }
        return out;
    }

    /**
     * 本镜该用哪个年龄段变体：优先 shot.ageVariant（精确/包含匹配 label），
     * 否则看提示词里有没有写变体名（如「童年版」「老年」）。
     */
    private Map<String, Object> pickAgeVariant(Map<String, Object> ch, Map<String, Object> shot) {
        List<Map<String, Object>> variants = asMaps(ch.get("ageVariants"));
        if (variants.isEmpty()) return null;
        String want = str(shot.get("ageVariant")).trim();
        String prompt = str(shot.get("prompt"));
        for (Map<String, Object> v : variants) {
            String label = str(v.get("label")).trim();
            if (label.isEmpty()) continue;
            if (!want.isEmpty() && (label.equals(want) || label.contains(want) || want.contains(label))) return v;
            if (want.isEmpty() && !prompt.isEmpty() && prompt.contains(label)) return v;
        }
        return null;
    }

    /**
     * 本镜出场角色的音色参考（cast 人物 voiceRef）：视频 / TTS 环节带上。
     * 有 shot.castRefs 时只取本镜出场的人，取不到再回落全台账。
     */
    private List<String> voiceRefsOf(Map<String, Object> cast, Map<String, Object> shot) {
        List<String> out = new ArrayList<>();
        List<Map<String, Object>> characters = asMaps(cast.get("characters"));
        for (String id : asStringList(shot == null ? null : shot.get("castRefs"))) {
            Map<String, Object> ch = findById(characters, id);
            if (ch == null) continue;
            String v = str(ch.get("voiceRef")).trim();
            if (!v.isBlank() && !out.contains(v)) out.add(v);
        }
        if (!out.isEmpty()) return out;
        for (Map<String, Object> ch : characters) {
            String v = str(ch.get("voiceRef")).trim();
            if (!v.isBlank() && !out.contains(v)) out.add(v);
        }
        return out;
    }

    // ==================== 连续性台账（跨镜状态继承） ====================

    /**
     * 一镜的连续性继承：镜 N 的 startState 默认取同分镜镜 N-1 的 endState，
     * 注入【起始状态继承】到提示词，冲突写进 continuityWarnings。
     */
    private ContinuityService.Inheritance inheritContinuity(ObjectNode graph, JsonNode node, Map<String, Object> shot) {
        // 节点卡片上手填的 continuity 优先于上游镜的同名字段（起始/结束都叠加）
        JsonNode nodeCont = node.path("data").path("continuity");
        Map<String, Object> merged = shot;
        if (nodeCont.isObject() || nodeCont.isTextual()) {
            Map<String, Object> base = new LinkedHashMap<>();
            base.put("continuity", shot.get("continuity"));
            Map<String, ContinuityState> fromShot = continuity.states(base);
            Map<String, ContinuityState> fromNode = continuity.states(Map.of("continuity", nodeCont));
            Map<String, Object> combined = new LinkedHashMap<>();
            combined.put("startState", continuity.overlay(fromShot.get("startState"), fromNode.get("startState")));
            combined.put("endState", continuity.overlay(fromShot.get("endState"), fromNode.get("endState")));
            merged = new LinkedHashMap<>(shot);
            merged.put("continuity", combined);
        }
        return continuity.inherit(merged, prevShotOf(graph, node, merged));
    }

    /**
     * 节点的镜列表：以 node.outputs 为准，没有就回落到 data.outputs。
     * 前端把执行结果同步塞进 data.outputs（节点卡片直接读它），用户在卡片里改过的镜
     * 只存在于 data.outputs，所以后端读上游时必须两级都看。
     */
    private List<Map<String, Object>> shotsOf(JsonNode node) {
        List<Map<String, Object>> shots = asMaps(node.path("outputs").path("shots"));
        if (shots.isEmpty()) shots = asMaps(node.path("data").path("outputs").path("shots"));
        return shots;
    }

    /**
     * 同分镜的上一镜（shot N-1）：沿本节点的 shot 上游找到分镜镜列表，按 clipId / order / shotId 定位本镜。
     * 找不到（首镜、无上游分镜）返回 null。
     */
    private Map<String, Object> prevShotOf(ObjectNode graph, JsonNode node, Map<String, Object> shot) {
        String clipId = str(shot.get("id"));
        for (JsonNode src : shotSources(graph, node)) {
            List<Map<String, Object>> shots = shotsOf(src);
            int idx = shotIndexIn(shots, shot, clipId);
            if (idx > 0) return shots.get(idx - 1);
            if (idx == 0) return null;
        }
        return null;
    }

    /**
     * 本节点可读的镜来源：直接连在 shot / shots handle 上的上游分镜。
     * 没有时沿上游再走一层——视频节点通常经帧图节点间接接分镜，
     * 镜别（场景视角）与连续性继承仍要取到同一镜，不能退回节点自带字段。
     */
    private List<JsonNode> shotSources(ObjectNode graph, JsonNode node) {
        String nodeId = node.path("id").asText();
        List<JsonNode> direct = new ArrayList<>();
        direct.addAll(upstream(graph, nodeId, "shot"));
        direct.addAll(upstream(graph, nodeId, "shots"));
        if (!direct.isEmpty()) return direct;
        List<JsonNode> deeper = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode up : upstream(graph, nodeId, null)) {
            String upId = up.path("id").asText();
            for (JsonNode src : upstream(graph, upId, "shot")) {
                if (seen.add(src.path("id").asText())) deeper.add(src);
            }
            for (JsonNode src : upstream(graph, upId, "shots")) {
                if (seen.add(src.path("id").asText())) deeper.add(src);
            }
        }
        return deeper;
    }

    /** 本镜在镜列表里的下标：优先 id，其次 order / shotId（1 起）。 */
    private int shotIndexIn(List<Map<String, Object>> shots, Map<String, Object> shot, String clipId) {
        for (int i = 0; i < shots.size(); i++) {
            if (!clipId.isBlank() && clipId.equals(str(shots.get(i).get("id")))) return i;
            if (!clipId.isBlank() && clipId.equals(str(shots.get(i).get("shotId")))) return i;
        }
        int order = (int) num(shot.get("order"), 0);
        if (order > 0 && order <= shots.size()) return order - 1;
        int shotId = (int) num(shot.get("shotId"), 0);
        if (shotId > 0 && shotId <= shots.size()) return shotId - 1;
        return -1;
    }

    /**
     * 整组分镜的连续性：按镜序逐镜继承（镜 N 起始 = 镜 N-1 结束），
     * 并把每镜 endState 的道具持有人/位置回写 cast 台账。返回汇总后的冲突警告。
     */
    private List<String> applyShotContinuity(ObjectNode graph, List<Map<String, Object>> shots) {
        List<String> warnings = new ArrayList<>();
        Map<String, Object> prev = null;
        int i = 0;
        for (Map<String, Object> shot : shots) {
            i++;
            ContinuityService.Inheritance inh = continuity.inherit(shot, prev);
            shot.put("prompt", inh.getPrompt());
            shot.put("continuity", objectMapper.convertValue(inh.getContinuity(), Map.class));
            if (!inh.getWarnings().isEmpty()) {
                shot.put("continuityWarnings", inh.getWarnings());
                for (String w : inh.getWarnings()) warnings.add("镜" + i + "：" + w);
            }
            applyPropStates(graph, continuity.states(shot).get("endState"));
            prev = shot;
        }
        return warnings;
    }

    /**
     * 道具台账带状态：endState.propPos 的持有人/位置/朝向/损坏 合并进 cast 节点 props[].state。
     * 返回已应用的更新项（写进节点 outputs 便于核对）。
     */
    private List<Map<String, Object>> applyPropStates(ObjectNode graph, ContinuityState end) {
        List<Map<String, Object>> updates = continuity.propStateUpdates(end);
        if (updates.isEmpty()) return updates;
        List<Map<String, Object>> applied = new ArrayList<>();
        for (JsonNode n : graph.path("nodes")) {
            if (!"cast".equals(n.path("type").asText())) continue;
            ObjectNode data = (ObjectNode) n.path("data");
            for (JsonNode p : data.path("props")) {
                String name = p.path("name").asText("");
                for (Map<String, Object> u : updates) {
                    if (name.isBlank() || !name.equals(str(u.get("name")))) continue;
                    ObjectNode state = p.path("state").isObject()
                            ? (ObjectNode) p.path("state") : ((ObjectNode) p).putObject("state");
                    Object st = u.get("state");
                    if (st instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> state.put(String.valueOf(k), String.valueOf(v)));
                    }
                    applied.add(u);
                }
            }
        }
        return applied;
    }

    // ==================== 节点执行 ====================

    /**
     * 执行单个节点：取上游 outputs → 按类型跑 → 写回 node.outputs + node.data.status。
     * 返回 {nodeId, type, ok, outputs, error?}（图由调用方负责保存）。
     */
    public Map<String, Object> executeNode(ObjectNode graph, String nodeId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("nodeId", nodeId);
        JsonNode node = findNode(graph, nodeId);
        if (node == null) {
            resp.put("ok", false);
            resp.put("error", "节点不存在: " + nodeId);
            return resp;
        }
        String type = node.path("type").asText();
        resp.put("type", type);
        ObjectNode data = (ObjectNode) node.path("data");
        setStatus(data, "running", "");
        try {
            Map<String, Object> outputs;
            // 2026-14：执行器查表（能力注册表），不再 switch 类型 —— 加节点只改描述符
            String executorKey = capabilities.require(type).executorKey();
            switch (executorKey) {
                case "text" -> outputs = runText(data);
                case "cast" -> outputs = runCast(graph, node, data);
                // storyboard 是设计文档里的类型名，director 是历史实现名，两者同一执行器
                case "director", "storyboard" -> outputs = runDirector(graph, node, data);
                case "board" -> outputs = runBoard(graph, node, data);
                case "preview" -> outputs = runPreview(graph, node, data);
                case "keyframe" -> outputs = runKeyframe(graph, node, data);
                case "video" -> outputs = runVideo(graph, node, data);
                case "render" -> outputs = runRender(graph, node, data);
                case "skill" -> outputs = runSkill(graph, node, data);
                case "image" -> outputs = runImage(node, data);
                default -> throw new IllegalArgumentException("未知节点执行器: " + executorKey);
            }
            ((ObjectNode) node).set("outputs", objectMapper.valueToTree(outputs));
            // 12-14 修复：前端读 data.outputs，而后端只写 node.outputs → 界面永远看到空产物
            // 两处都写，保证前端（data.outputs）与后端读 node.outputs 都能拿到
            data.set("outputs", objectMapper.valueToTree(outputs));
            setStatus(data, "done", summarize(type, outputs));
            resp.put("ok", true);
            resp.put("outputs", outputs);
        } catch (Exception e) {
            log.warn("[canvas-node] {} {} 执行失败: {}", type, nodeId, e.getMessage());
            setStatus(data, "failed", "");
            ((ObjectNode) node).set("error", objectMapper.createObjectNode().put("message", nz(e.getMessage())));
            resp.put("ok", false);
            resp.put("error", nz(e.getMessage()));
        }
        return resp;
    }

    /** 从 fromId 起按拓扑序执行整条链（剧情 → 分镜 → 帧图 → 视频 → 拼接） */
    public List<Map<String, Object>> executeChain(ObjectNode graph, String fromId) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (JsonNode n : topoFrom(graph, fromId)) {
            results.add(executeNode(graph, n.path("id").asText()));
        }
        return results;
    }

    // ---------- 各类型实现 ----------

    private Map<String, Object> runText(ObjectNode data) {
        String story = data.path("story").asText("").trim();
        if (story.isEmpty()) throw new IllegalArgumentException("剧情输入节点没有内容");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("story", story);
        return out;
    }

    /**
     * 资产台账节点：吃上游剧情 → 跑资产提取（三清单 + 资产提示词）→ 校验缺图项。
     * 提取只补空字段，用户手改过的提示词/参考图不会被覆盖。
     */
    private Map<String, Object> runCast(ObjectNode graph, JsonNode node, ObjectNode data) {
        String story = pickStory(graph, node, data);
        String style = data.path("style").asText("写实电影感");
        if (!story.isBlank()) {
            // 首选 AI 通用提示词提取（与「素材提取」页同一套 buildAssetExtractionPrompt）：
            // 产出带身份锚点/外观/资产提示词的结构化台账，质量远高于正则拼装。
            Map<String, Object> ai = aiExtractAssets(graph, story, style);
            if (ai != null) {
                writeLedger(graph, ai, node.path("id").asText());
            } else {
                // AI 不可用时回退规则提取（正则三清单），保证节点不空转
                Map<String, Object> extracted = assetLedger.extract(story, List.of(), collectCast(graph), style);
                writeLedger(graph, extracted, node.path("id").asText());
            }
        } else {
            // 没有剧情可提取时至少规范化一遍：老数据补 prompt/cardUrl，保证下游注入字段齐全
            writeLedger(graph, assetLedger.normalize(
                    Map.of("characters", asMaps(data.path("characters")),
                            "scenes", asMaps(data.path("scenes")),
                            "props", asMaps(data.path("props"))), style),
                    node.path("id").asText());
        }
        Map<String, Object> cast = new LinkedHashMap<>();
        cast.put("characters", asMaps(data.path("characters")));
        cast.put("scenes", asMaps(data.path("scenes")));
        cast.put("props", asMaps(data.path("props")));
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> c : asMaps(cast.get("characters"))) {
            if (urlOf(c).isBlank()) missing.add(strOr(c.get("name"), str(c.get("id"))) + " 缺角色卡图");
        }
        for (Map<String, Object> s : asMaps(cast.get("scenes"))) {
            if (urlOf(s).isBlank()) missing.add(strOr(s.get("name"), str(s.get("id"))) + " 缺场景锚点图");
        }
        for (Map<String, Object> p : asMaps(cast.get("props"))) {
            if (urlOf(p).isBlank()) missing.add(strOr(p.get("name"), str(p.get("id"))) + " 缺道具参考图");
        }
        cast.put("missingImages", missing);
        return cast;
    }

    /**
     * 只补空字段，不新增条目：把已有台账条目的空 identity/prompt 补上，
     * 但绝不因规则匹配引入新角色/场景/道具（规则会把「村民/优秀志愿者/村口草垛」当新资产）。
     */
    private void backfillLedgerOnly(ObjectNode graph, String story,
                                    List<Map<String, Object>> shots, String style) {
        Map<String, Object> existing = collectCast(graph);
        Map<String, Object> rule = assetLedger.extract(story, shots, existing, style);
        Map<String, Object> keep = new LinkedHashMap<>();
        for (String key : new String[]{"characters", "scenes", "props", "costumes"}) {
            Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
            for (Map<String, Object> it : asMaps(existing.get(key))) {
                byName.put(str(it.get("name")), it);
            }
            List<Map<String, Object>> merged = new ArrayList<>();
            for (Map<String, Object> it : asMaps(rule.get(key))) {
                Map<String, Object> cur = byName.get(str(it.get("name")));
                if (cur == null) continue;                 // ← 规则新增的一律丢弃
                Map<String, Object> m = new LinkedHashMap<>(cur);
                for (String f : new String[]{"identity", "prompt", "anchor", "lighting"}) {
                    if (str(m.get(f)).isBlank() && !str(it.get(f)).isBlank()) m.put(f, str(it.get(f)));
                }
                merged.add(m);
            }
            // 台账里有、规则没提到的也保留
            for (Map<String, Object> it : asMaps(existing.get(key))) {
                if (!merged.stream().anyMatch(x -> str(x.get("name")).equals(str(it.get("name"))))) {
                    merged.add(it);
                }
            }
            keep.put(key, merged);
        }
        writeLedger(graph, keep, null);
    }

    /**
     * AI 通用提示词提取资产（与「素材提取」页同一链路：buildAssetExtractionPrompt → 模型 → JSON 台账）。
     * 返回合并后的台账；任何失败返回 null，由调用方回退规则提取。
     */
    private Map<String, Object> aiExtractAssets(ObjectNode graph, String story, String style) {
        try {
            Map<String, String> req = new LinkedHashMap<>();
            req.put("storyText", story);
            req.put("style", style);
            ResponseEntity<Map<String, Object>> res = aiController.extractAssets(req).block();
            if (res == null || res.getBody() == null) return null;
            String content = str(res.getBody().get("content"));
            if (content.isBlank()) return null;
            @SuppressWarnings("unchecked")
            Map<String, Object> partial = objectMapper.readValue(content, Map.class);
            return mergeAssets(graph, partial, style);
        } catch (Exception e) {
            log.warn("[canvas-cast] AI 资产提取失败，回退规则提取: {}", e.getMessage());
            return null;
        }
    }

    /** 导演分镜：上游 text 的剧情 + 上游 cast 的台账 → 老李 director → shots */
    private Map<String, Object> runDirector(ObjectNode graph, JsonNode node, ObjectNode data) {
        String story = pickStory(graph, node, data);
        if (story.isBlank()) throw new IllegalArgumentException("导演节点缺少剧情：请连一个剧情输入节点，或在节点里直接填写");

        Map<String, Object> cast = CanvasGraphService.this.collectCast(graph);
        List<Map<String, Object>> characters = asMaps(cast.get("characters"));
        List<Map<String, Object>> scenes = asMaps(cast.get("scenes"));
        // 台账已存在时把 id 清单塞进提示词，模型必须引用既有编号（锁台账）
        List<String> chIds = new ArrayList<>();
        for (Map<String, Object> c : characters) chIds.add(str(c.get("id")));
        List<String> scIds = new ArrayList<>();
        for (Map<String, Object> s : scenes) scIds.add(str(s.get("id")));

        int targetDuration = data.path("duration").asInt(20);
        // 12-14：默认镜数放宽到 14（两分钟短片需要），前端可调 1-24
        int maxShots = Math.max(1, data.path("maxShots").asInt(14));
        int minShots = Math.max(3, data.path("minShots").asInt(4));
        if (minShots > maxShots) minShots = maxShots;
        String aspect = data.path("aspect").asText("16:9");
        // 画风：节点上的 style 优先，其次画布级 style；有 token 时把 token 一起锁进分镜提示词
        Map<String, Object> canvasStyle = styleOf(graph);
        String style = data.path("style").asText("");
        if (style.isBlank()) style = strOr(canvasStyle.get("label"), "写实电影感");
        String styleToken = data.path("styleToken").asText("");
        if (styleToken.isBlank()) styleToken = str(canvasStyle.get("token"));
        if (!styleToken.isBlank() && !style.contains(styleToken)) style = style + "；风格 token：" + styleToken;

        String director = CanvasPrompts.loadDirectorMethodology();
        String prompt = CanvasPrompts.buildDirectorPrompt(story, director, targetDuration, maxShots,
                minShots, aspect, style, data.path("audio").asBoolean(false), chIds, scIds,
                data.path("brief").asText(""));

        // 12-14 两段式：一次出「台账+长 prompt」的完整 JSON 会被网关输出上限截断
        //（实测 column 9288 处 Unexpected end-of-input）→ 改为：①短镜纲 ②逐批补长 prompt
        JsonNode outline = null;
        String lastError = "";
        String outlinePrompt = CanvasPrompts.buildShotOutlinePrompt(story, minShots, maxShots,
                targetDuration, aspect, style, chIds, scIds);
        for (int attempt = 1; attempt <= 2 && outline == null; attempt++) {
            String p = attempt == 1 ? outlinePrompt
                    : outlinePrompt + "\n\n【上一次输出无法解析（" + tail(lastError, 160)
                            + "）】这次只输出一个 JSON 对象，第一个字符必须是 {，最后一个字符必须是 }。";
            try {
                String raw = magpieClient.chat(p, magpieClient.getTextModel()).block();
                outline = CanvasPrompts.parseJsonObject(objectMapper, raw);
            } catch (Exception e) {
                outline = null;
                lastError = rootCause(e);
                log.warn("[canvas-director] 镜纲第 {} 次解析失败: {}", attempt, lastError);
            }
        }
        if (outline == null) throw new IllegalStateException("导演模型未返回可解析镜纲 JSON：" + tail(lastError, 200));

        // 镜数不够 → 续写镜纲（仍走短格式）
        int got = outline.path("shots").size();
        if (got < minShots) {
            log.warn("[canvas-director] 镜纲只出 {} 镜（要求 ≥{}），启动续写轮", got, minShots);
            outline = fillShots(outline, outlinePrompt, minShots, maxShots, targetDuration);
        }

        // 第二段：把长 prompt（画面描述 60-120 字）分批补进镜纲
        JsonNode model = fillShotPrompts(outline, style, aspect);
        log.info("[canvas-director] 两段式完成：镜纲 {} 镜 → 最终 {} 镜", outline.path("shots").size(),
                model.path("shots").size());

        Map<String, Object> shotsOut = CanvasPrompts.shotsFromModel(objectMapper, model, characters, scenes,
                maxShots, minShots, targetDuration);

        // 分镜出完立刻回写资产台账（老李：资产先于分镜）
        // 12-14 修正：规则提取只用来「补空字段」，不再新增条目 ——
        // 之前每跑一次分镜就把「村民/金角崩溃/村口草垛/优秀志愿者」这类碎片灌进台账（19 条无图资产）
        try {
            mergeAssets(graph, modelCast(model), style);
            backfillLedgerOnly(graph, story, asMaps(shotsOut.get("shots")), style);
        } catch (Exception e) {
            // 资产提取失败不阻断分镜产出
            log.warn("[canvas-director] 资产提取失败: {}", e.getMessage());
        }
        // 连续性台账：镜 N 起始状态继承镜 N-1 结束状态，并把冲突写进 continuityWarnings
        List<String> contWarnings = applyShotContinuity(graph, asMaps(shotsOut.get("shots")));
        if (!contWarnings.isEmpty()) shotsOut.put("continuityWarnings", contWarnings);
        return shotsOut;
    }

    /** 异常根因链（Reactor 会包一层，message 可能为 null） */
    private String rootCause(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                sb.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()).append(" | ");
            } else {
                sb.append(t.getClass().getSimpleName()).append(" | ");
            }
            t = t.getCause();
        }
        return sb.toString();
    }

    /**
     * 分镜两段式·第二段：给镜纲补长 prompt（画面描述 60-120 字）。
     * 分批（每批 4 镜）问模型，避免单次输出被网关上限截断。
     */
    private JsonNode fillShotPrompts(JsonNode outline, String style, String aspect) {
        com.fasterxml.jackson.databind.node.ArrayNode shots =
                (com.fasterxml.jackson.databind.node.ArrayNode) outline.withArray("shots");
        log.info("[canvas-director] fillShotPrompts 入口：outline 类型={}，镜数={}", outline.getClass().getSimpleName(), shots.size());
        if (shots.size() == 0) return outline;
        final int BATCH = 4;
        for (int start = 0; start < shots.size(); start += BATCH) {
            int end = Math.min(shots.size(), start + BATCH);
            StringBuilder ask = new StringBuilder();
            ask.append("给下面这几个镜头各写一段 60-120 字的中文画面描述（提示词），包含：主体外观、动作、场景、光线、运镜。风格：")
                    .append(style).append("，画幅 ").append(aspect).append("。\n");
            for (int i = start; i < end; i++) {
                JsonNode s = shots.get(i);
                ask.append("镜号 ").append(s.path("id").asText("")).append("（").append(s.path("name").asText(""))
                        .append("｜").append(s.path("shotType").asText("")).append("｜动作：")
                        .append(s.path("action").asText("")).append("｜台词：")
                        .append(s.path("dialogue").asText("")).append("）\n");
            }
            ask.append("\n只输出 JSON 数组，每个元素形如 {\"id\":\"镜号\",\"prompt\":\"60-120字画面描述\"}，")
                    .append("数组长度必须等于 ").append(end - start).append("，顺序一致，不要输出其它内容。");
            try {
                String raw = magpieClient.chat(ask.toString(), magpieClient.getTextModel()).block();
                JsonNode arr = CanvasPrompts.parseJsonArray(objectMapper, raw);
                int k = 0;
                for (JsonNode p : arr) {
                    if (start + k >= end) break;
                    String pid = p.path("id").asText("");
                    String pv = p.path("prompt").asText("");
                    if (pv.isBlank()) { k++; continue; }
                    for (int i = start; i < end; i++) {
                        if (shots.get(i).path("id").asText("").equals(pid)) {
                            ((ObjectNode) shots.get(i)).put("prompt", pv);
                            break;
                        }
                    }
                    k++;
                }
                log.info("[canvas-director] 已补写第 {}-{} 镜的画面描述", start + 1, end);
            } catch (Exception e) {
                log.warn("[canvas-director] 补写画面描述失败（{}-{} 镜）: {}", start + 1, end, rootCause(e));
            }
        }
        return outline;
    }

    /**
     * 补足镜数：首轮模型只吐出几镜时，用续写轮把缺的镜头补出来。
     * 续写轮只要求补 N 镜的精简 JSON（不含 continuity），合并回首轮结果。
     */
    private JsonNode fillShots(JsonNode model, String prompt, int minShots, int maxShots, int targetDuration) {
        ObjectNode merged = (ObjectNode) model.deepCopy();
        com.fasterxml.jackson.databind.node.ArrayNode shots =
                (com.fasterxml.jackson.databind.node.ArrayNode) merged.withArray("shots");
        log.info("[canvas-director] 续写轮开始：已有 {} 镜，目标 ≥{} 镜", shots.size(), minShots);
        String lastErr = "";
        for (int round = 1; round <= 4 && shots.size() < minShots; round++) {
            int need = Math.min(maxShots, minShots + 2) - shots.size();
            if (need <= 0) break;
            // 已出的镜头摘要（让续写接得上）
            StringBuilder done = new StringBuilder();
            for (JsonNode s : shots) {
                done.append("- ").append(s.path("id").asText("")).append(" ")
                        .append(s.path("name").asText("")).append("：")
                        .append(tail(s.path("prompt").asText(""), 60)).append("\n");
            }
            String p = "【续写分镜】上面已经写好的镜头如下：\n" + done
                    + "\n请接着往下写 " + need + " 个新镜头（镜号接在最后之后），只输出 JSON 数组，"
                    + "每个元素格式：{\"shotType\":\"特写|近景|中景|中远景|全景\",\"duration\":整数4-15,"
                    + "\"coreIntent\":\"核心意图4-8字\",\"prompt\":\"画面描述60-120字，含主体/动作/场景/光线/运镜\","
                    + "\"action\":\"动作动词短语\",\"cameraMove\":\"运镜方向+幅度\","
                    + "\"characterIds\":[\"CH01\"],\"sceneId\":\"SC01\",\"sound\":\"声音设计\","
                    + "\"dialogue\":\"台词（无则空串）\",\"lens\":\"如35mm\"}。"
                    + "\n不要重复已有镜头，不要输出 JSON 对象外的内容，不要写 continuity。";
            try {
                String raw = magpieClient.chat(p, magpieClient.getTextModel()).block();
                JsonNode arr = CanvasPrompts.parseJsonArray(objectMapper, raw);
                int added = 0;
                for (JsonNode s : arr) {
                    if (shots.size() >= maxShots) break;
                    ObjectNode copy = (ObjectNode) s.deepCopy();
                    copy.put("id", "S01_C" + String.format("%02d", shots.size() + 1));
                    shots.add(copy);
                    added++;
                }
                log.info("[canvas-director] 续写第 {} 轮：补 {} 镜，累计 {}", round, added, shots.size());
                if (added == 0) break;
            } catch (Exception e) {
                lastErr = rootCause(e);
                log.warn("[canvas-director] 续写第 {} 轮失败: {}", round, lastErr);
            }
        }
        if (shots.size() < minShots) {
            log.warn("[canvas-director] 续写后仍只有 {} 镜（目标 ≥{}）", shots.size(), minShots);
        }
        return merged;
    }

    /** 导演模型输出的人物/场景 → 台账片段（道具由文本提取补） */
    private Map<String, Object> modelCast(JsonNode model) {
        List<Map<String, Object>> characters = new ArrayList<>();
        for (JsonNode c : model.path("characters")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.path("id").asText(""));
            m.put("name", c.path("name").asText(""));
            m.put("identity", c.path("identity").asText(""));
            m.put("cardUrl", c.path("cardUrl").asText(""));
            characters.add(m);
        }
        List<Map<String, Object>> scenes = new ArrayList<>();
        for (JsonNode s : model.path("scenes")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.path("id").asText(""));
            m.put("name", s.path("name").asText(""));
            m.put("anchor", s.path("anchor").asText(""));
            m.put("lighting", s.path("lighting").asText(""));
            m.put("anchorUrl", s.path("anchorUrl").asText(""));
            scenes.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("characters", characters);
        out.put("scenes", scenes);
        out.put("props", List.of());
        return out;
    }

    /**
     * 板图节点：上游分镜镜列表 + 台账 → 一张多格故事板图（magpie 生图，t2i）。
     * 输出 board=板图 URL，供视频节点作参考图（video[board] handle）。
     * 说明：网关生图只支持纯文生图，所以角色/场景/道具用【台账锁】文字约束，不注入参考图。
     */
    private Map<String, Object> runBoard(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        List<Map<String, Object>> shots = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (JsonNode src : upstream(graph, nodeId, "shots")) {
            for (Map<String, Object> s : shotsOf(src)) {
                String key = strOr(s.get("id"), str(s.get("prompt")));
                if (key.isBlank() || seen.contains(key)) continue;
                seen.add(key);
                shots.add(s);
            }
        }
        if (shots.isEmpty()) {
            throw new IllegalStateException("板图节点没有上游分镜：先连一个分镜(storyboard)节点并点「生成分镜」");
        }
        Map<String, Object> cast = collectCast(graph);
        int n = shots.size();
        int cols = n == 1 ? 1 : n <= 4 ? 2 : n <= 9 ? 3 : 4;
        int rows = (n + cols - 1) / cols;
        List<Map<String, Object>> frameRefs = new ArrayList<>();
        List<String> shotIds = new ArrayList<>();
        StringBuilder prompt = new StringBuilder();
        prompt.append("多格故事板（storyboard sheet），").append(cols).append(" 列 × ").append(rows)
                .append(" 行共 ").append(n).append(" 格，从左到右从上到下按镜序排列，")
                .append("每格下方标注镜号；统一画风，人物与场景在各格保持一致。")
                .append("每格的构图、出场角色、对白气泡位置都必须按下面逐格说明来画。");
        int i = 0;
        for (Map<String, Object> s : shots) {
            i++;
            int row = (i - 1) / cols + 1;
            int col = (i - 1) % cols + 1;
            String shotId = strOr(s.get("id"), "S01_C" + String.format("%02d", i));
            shotIds.add(shotId);
            String shotType = strOr(s.get("shotType"), "镜");
            List<String> names = characterNames(s, cast);
            String dialogue = str(s.get("dialogue"));
            String anchor = bubbleAnchor(i);
            prompt.append("\n格").append(i).append("（第").append(row).append("行第").append(col)
                    .append("列，").append(shotId).append("）【").append(shotType).append("】构图：")
                    .append(composition(s, shotType))
                    .append("；角色：").append(names.isEmpty() ? "无人物" : String.join("、", names))
                    .append("；对白气泡：")
                    .append(dialogue.isBlank() ? "无（本格不画气泡）"
                            : anchor + "，圆角白底黑字，尖角指向"
                            + (names.isEmpty() ? "说话方向" : names.get(0)) + "，文字「" + tail(dialogue, 60) + "」")
                    .append("。画面：").append(tail(str(s.get("prompt")), 180));

            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("index", i);
            frame.put("shotId", shotId);
            frame.put("shotType", shotType);
            frame.put("row", row);
            frame.put("col", col);
            frame.put("characters", names);
            frame.put("dialogue", dialogue);
            if (!dialogue.isBlank()) {
                Map<String, Object> bubble = new LinkedHashMap<>();
                bubble.put("anchor", anchor);
                bubble.put("tailTo", names.isEmpty() ? "" : names.get(0));
                bubble.put("text", dialogue);
                frame.put("bubble", bubble);
            }
            Map<String, Object> rect = new LinkedHashMap<>();
            rect.put("x", round3((col - 1) / (double) cols));
            rect.put("y", round3((row - 1) / (double) rows));
            rect.put("w", round3(1.0 / cols));
            rect.put("h", round3(1.0 / rows));
            frame.put("rect", rect);
            frameRefs.add(frame);
        }
        StringBuilder lock = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (Map<String, Object> c : asMaps(cast.get("characters"))) {
            names.add(strOr(c.get("name"), str(c.get("id"))));
            if (!str(c.get("identity")).isBlank()) lock.append(strOr(c.get("name"), "")).append("：").append(str(c.get("identity"))).append("；");
        }
        for (Map<String, Object> s : asMaps(cast.get("scenes"))) {
            names.add(strOr(s.get("name"), str(s.get("id"))));
            if (!str(s.get("anchor")).isBlank() || !str(s.get("lighting")).isBlank()) {
                lock.append("场景").append(strOr(s.get("name"), "")).append("：")
                        .append(str(s.get("anchor"))).append(" ").append(str(s.get("lighting"))).append("；");
            }
        }
        for (Map<String, Object> p : asMaps(cast.get("props"))) {
            names.add(strOr(p.get("name"), str(p.get("id"))));
            if (!str(p.get("identity")).isBlank()) lock.append("道具").append(strOr(p.get("name"), "")).append("：").append(str(p.get("identity"))).append("；");
        }
        if (lock.length() > 0) prompt.append("\n【台账锁】").append(lock);
        if (!data.path("note").asText("").isBlank()) {
            prompt.append("\n【补充要求】").append(data.path("note").asText(""));
        }

        String size = data.path("size").asText("1024x576");
        String model = "magpie:" + magpieClient.getImageModel();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", prompt.toString());
        body.put("size", size);
        body.put("mode", "t2i");
        body.put("model", model);
        ResponseEntity<Map<String, Object>> res = aiController.generateImage(body).block();
        if (res == null || res.getBody() == null) throw new IllegalStateException("板图生图无响应");
        if (!res.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("板图生图失败: " + str(res.getBody().getOrDefault("error", res.getStatusCode())));
        }
        String url = str(res.getBody().get("url"));
        if (url.isBlank()) throw new IllegalStateException("板图生图未返回 url");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("board", url);
        out.put("panels", shots.size());
        out.put("grid", Map.of("cols", cols, "rows", rows));
        out.put("shotIds", shotIds);
        out.put("frameRefs", frameRefs);
        out.put("prompt", prompt.toString());
        out.put("model", model);
        out.put("refImages", List.of());
        out.put("castNames", names);
        out.put("wiringSheet", List.of("板图 " + shots.size() + " 格（" + cols + "×" + rows
                + "）：以文字台账锁约束人物/场景/道具一致性（网关生图不支持参考图）；"
                + "frameRefs 记录每格镜号/构图/角色/对白气泡位置；下游视频节点接收板图作参考"));
        return out;
    }

    /** 本镜出场角色名：优先 shot.castRefs，其次镜头自带 characters 文本。 */
    private List<String> characterNames(Map<String, Object> shot, Map<String, Object> cast) {
        List<String> out = new ArrayList<>();
        for (String id : asStringList(shot.get("castRefs"))) {
            Map<String, Object> ch = findById(asMaps(cast.get("characters")), id);
            String name = ch == null ? "" : strOr(ch.get("name"), id);
            if (!name.isBlank() && !out.contains(name)) out.add(name);
        }
        if (out.isEmpty() && shot.get("characters") instanceof List<?> list) {
            for (Object o : list) {
                String name = o instanceof Map<?, ?> m
                        ? strOr(m.get("name"), str(m.get("id")))
                        : str(o);
                if (!name.isBlank() && !out.contains(name)) out.add(name);
            }
        }
        return out;
    }

    /** 单格构图：景别 + 运镜 + 镜头 + 动作，全部取自分镜字段。 */
    private String composition(Map<String, Object> shot, String shotType) {
        List<String> parts = new ArrayList<>();
        parts.add(shotType);
        String cam = str(shot.get("cameraMove"));
        if (!cam.isBlank()) parts.add("运镜 " + cam);
        String lens = str(shot.get("lens"));
        if (!lens.isBlank()) parts.add("镜头 " + lens);
        String action = str(shot.get("action"));
        if (!action.isBlank()) parts.add("动作 " + action);
        return String.join("，", parts);
    }

    /** 对白气泡位：按格序轮换四个角，保证多格板图里气泡不打架。 */
    private String bubbleAnchor(int index) {
        return switch (index % 4) {
            case 1 -> "画格底部靠左";
            case 2 -> "画格底部靠右";
            case 3 -> "画格顶部靠左";
            default -> "画格顶部靠右";
        };
    }

    private double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /**
     * 取本节点可用的剧情：先看直接上游（任意 handle），没有再沿上游多跳一层。
     * 多跳是必要的：剧情 → 资产 → 分镜 之后，分镜的直接上游是资产节点，它不产出 story。
     */
    private String pickStory(ObjectNode graph, JsonNode node, ObjectNode data) {
        String s = storyFromUpstream(graph, node, 0);
        return s.isBlank() ? data.path("story").asText("").trim() : s;
    }

    private String storyFromUpstream(ObjectNode graph, JsonNode node, int depth) {
        if (depth > 3) return "";
        List<JsonNode> ups = upstream(graph, node.path("id").asText(), null);
        for (JsonNode src : ups) {
            String s = src.path("outputs").path("story").asText("");
            if (s.isBlank()) s = src.path("data").path("story").asText("");
            if (!s.isBlank()) return s;
        }
        for (JsonNode src : ups) {
            String s = storyFromUpstream(graph, src, depth + 1);
            if (!s.isBlank()) return s;
        }
        return "";
    }

    /**
     * 智能预演节点：分镜 → 每镜低清帧图（512x288）→ 低帧预演片段（12fps）。
     * 先验证运镜/走位/节奏，满意再把同一批镜出高清，避免无效高清抽卡。
     */
    private Map<String, Object> runPreview(ObjectNode graph, JsonNode node, ObjectNode data) {
        List<Map<String, Object>> shots = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode src : shotSources(graph, node)) {
            for (Map<String, Object> s : shotsOf(src)) {
                String id = str(s.get("id"));
                Map<String, Object> copy = new LinkedHashMap<>(s);
                if (id.isBlank()) id = "shot-" + (shots.size() + 1);
                copy.put("id", id);
                if (seen.add(id)) shots.add(copy);
            }
        }
        if (shots.isEmpty()) {
            throw new IllegalArgumentException("预演节点缺少分镜：请连一个分镜/导演节点的「镜列表」");
        }
        int maxShots = data.path("maxShots").asInt(PreviewPlanner.DEFAULT_MAX_SHOTS);
        boolean dryRun = data.path("dryRun").asBoolean(false);
        Map<String, Object> cast = collectCast(graph);
        Map<String, String> images = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (!dryRun) {
            int index = 0;
            for (Map<String, Object> shot : shots) {
                if (index >= Math.max(1, Math.min(12, maxShots))) break;
                index++;
                String clipId = str(shot.get("id"));
                try {
                    Map<String, Object> inj = buildFrameRequest(shot, cast, "512x288", styleOf(graph), "preview");
                    if (Boolean.TRUE.equals(inj.get("needCast"))) {
                        throw new IllegalStateException("未连资产(cast)，禁止裸生成");
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("prompt", inj.get("prompt"));
                    body.put("size", inj.get("size"));
                    body.put("mode", inj.get("mode"));
                    List<String> refs = asStringList(inj.get("refImages"));
                    if (!refs.isEmpty()) body.put("refImages", refs);
                    ResponseEntity<Map<String, Object>> res = aiController.generateImage(body).block();
                    if (res == null || res.getBody() == null) throw new IllegalStateException("生图无响应");
                    if (!res.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("生图失败: " + str(res.getBody().getOrDefault("error", res.getStatusCode())));
                    }
                    String url = str(res.getBody().get("url"));
                    if (url.isBlank()) throw new IllegalStateException("生图未返回 url");
                    images.put(clipId, url);
                } catch (Exception e) {
                    errors.add(strOr(shot.get("name"), clipId) + ": " + nz(e.getMessage()));
                }
            }
        }
        Map<String, Object> plan = PreviewPlanner.plan(shots, images, maxShots);
        plan.put("dryRun", dryRun);
        plan.put("errors", errors);
        if (dryRun) return plan;
        String url = buildPreviewAnimatic(plan);
        plan.put("url", url);
        plan.put("video", url);
        return plan;
    }

    /** 把预演帧图按镜时长拼成低帧预演片段（12fps，854x480，无音轨）。 */
    private String buildPreviewAnimatic(Map<String, Object> plan) {
        List<Map<String, Object>> rows = asMaps(objectMapper.valueToTree(plan.get("shots")));
        if (rows.isEmpty()) return "";
        Path work = null;
        try {
            Path merged = mediaDirs.getMerged();
            Files.createDirectories(merged);
            long stamp = System.currentTimeMillis();
            work = merged.resolve("preview-work-" + stamp);
            Files.createDirectories(work);
            List<Path> clips = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String image = str(row.get("imageUrl"));
                if (image.isBlank()) continue;
                String local = resolveMediaToLocal(image);
                if (local == null) continue;
                int duration = (int) Math.max(1, Math.min(10, num(row.get("duration"), 3)));
                Path clip = work.resolve("p" + row.get("index") + ".mp4");
                runProcess(List.of(FFMPEG, "-y", "-loop", "1", "-i", local,
                        "-t", String.valueOf(duration),
                        "-vf", "scale=" + PreviewPlanner.PREVIEW_WIDTH + ":" + PreviewPlanner.PREVIEW_HEIGHT
                                + ":force_original_aspect_ratio=decrease,pad=" + PreviewPlanner.PREVIEW_WIDTH + ":"
                                + PreviewPlanner.PREVIEW_HEIGHT + ":(ow-iw)/2:(oh-ih)/2,setsar=1",
                        "-r", String.valueOf(PreviewPlanner.PREVIEW_FPS),
                        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                        clip.toString()), 120);
                if (Files.exists(clip)) clips.add(clip);
            }
            if (clips.isEmpty()) return "";
            Path list = work.resolve("list.txt");
            StringBuilder sb = new StringBuilder();
            for (Path c : clips) sb.append("file '").append(c.toAbsolutePath().toString().replace('\\', '/')).append("'\n");
            Files.writeString(list, sb.toString());
            Path out = merged.resolve("preview-" + stamp + ".mp4");
            runProcess(List.of(FFMPEG, "-y", "-f", "concat", "-safe", "0", "-i", list.toString(),
                    "-c", "copy", out.toString()), 120);
            return Files.exists(out) ? "/media/merged/" + out.getFileName() : "";
        } catch (Exception e) {
            log.warn("[preview] 预演片段拼接失败: {}", e.getMessage());
            return "";
        } finally {
            if (work != null) {
                try (var walk = Files.walk(work)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
                } catch (Exception ignored) {}
            }
        }
    }

    /** 帧图节点：上游 shot（director 输出）+ 上游 cast → 注入 → 现有生图接口 */
    private Map<String, Object> runKeyframe(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        Map<String, Object> resolved = resolveShot(graph, node, data);
        // 连续性台账：上一镜 endState → 本镜 startState（注入提示词 + 冲突检测）
        ContinuityService.Inheritance cont = inheritContinuity(graph, node, resolved);
        Map<String, Object> shot = new LinkedHashMap<>(resolved);
        shot.put("prompt", cont.getPrompt());
        // 年龄变体：节点上选了就覆盖本镜的 ageVariant（cast 人物 ageVariants 里同名变体的参考图优先）
        if (!data.path("ageVariant").asText("").isBlank()) {
            shot.put("ageVariant", data.path("ageVariant").asText(""));
        }
        Map<String, Object> cast = collectCast(graph);
        // 智能预演：低清帧图只验证构图/走位，通过后再出高清
        boolean preview = data.path("preview").asBoolean(false);
        String size = preview ? "512x288" : data.path("size").asText("1024x576");
        Map<String, Object> inj = buildFrameRequest(shot, cast, size, styleOf(graph), "keyframe");
        if (Boolean.TRUE.equals(inj.get("needCast"))) {
            throw new IllegalStateException("先配置 cast：本镜未连任何资产(cast)节点，禁止裸生成首帧");
        }
        String model = data.path("model").asText("");
        List<String> refs = asStringList(inj.get("refImages"));
        // 上游「图像」节点的图 → 追加参考图（与 cast 卡片图并列，去重）
        for (JsonNode src : upstream(graph, nodeId, "image")) {
            String u = src.path("outputs").path("url").asText("");
            if (!u.isBlank() && !refs.contains(u)) refs.add(u);
        }
        // 接线自检：dryRun 只组装请求、不调生图（不耗额度），用来核对连续性继承是否真的进了提示词
        if (data.path("dryRun").asBoolean(false)) {
            Map<String, Object> dry = new LinkedHashMap<>();
            dry.put("dryRun", true);
            dry.put("prompt", inj.get("prompt"));
            dry.put("clipId", str(shot.get("id")));
            dry.put("size", inj.get("size"));
            dry.put("preview", preview);
            dry.put("mode", inj.get("mode"));
            dry.put("refImages", refs);
            dry.put("castNames", inj.get("castNames"));
            dry.put("wiringSheet", inj.get("wiringSheet"));
            dry.put("sceneView", inj.get("sceneView"));
            dry.put("continuity", cont.getContinuity());
            dry.put("continuityInheritedFrom", cont.getPrevShotId());
            dry.put("continuityWarnings", cont.getWarnings());
            dry.put("propStateUpdates", applyPropStates(graph, continuity.states(shot).get("endState")));
            dry.put("url", "");
            dry.put("image", "");
            return dry;
        }
        // 星辰网关不支持 i2i：带参考图时明确报错，让用户改选豆包（而不是静默丢参考图）
        if (model.startsWith("magpie:") && !refs.isEmpty()) {
            throw new IllegalStateException("星辰网关不支持参考图（i2i）。要按 cast 参考图出图请把本节点模型切成 doubao；"
                    + "或清空角色卡/场景锚点图，仅用文字台账锁（当前注入 " + refs.size() + " 张参考图）");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", inj.get("prompt"));
        body.put("size", inj.get("size"));
        body.put("mode", inj.get("mode"));
        if (!model.isBlank()) body.put("model", model);
        if (!refs.isEmpty()) body.put("refImages", refs);

        ResponseEntity<Map<String, Object>> res = aiController.generateImage(body).block();
        if (res == null || res.getBody() == null) throw new IllegalStateException("生图无响应");
        if (!res.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("生图失败: " + str(res.getBody().getOrDefault("error", res.getStatusCode())));
        }
        String url = str(res.getBody().get("url"));
        if (url.isBlank()) throw new IllegalStateException("生图未返回 url");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("prompt", inj.get("prompt"));
        out.put("refImages", refs);
        out.put("wiringSheet", inj.get("wiringSheet"));
        out.put("castNames", inj.get("castNames"));
        out.put("sceneView", inj.get("sceneView"));
        out.put("clipId", str(shot.get("id")));
        out.put("image", url);
        out.put("preview", preview);
        out.put("size", inj.get("size"));
        out.put("continuity", cont.getContinuity());
        out.put("continuityInheritedFrom", cont.getPrevShotId());
        out.put("continuityWarnings", cont.getWarnings());
        out.put("propStateUpdates", applyPropStates(graph, continuity.states(shot).get("endState")));
        return out;
    }

    /** 视频节点：上游帧图作首帧 + 上游 cast 注入 + 上游 shot 提示词 */
    private Map<String, Object> runVideo(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        Map<String, Object> resolved = resolveShot(graph, node, data);
        // 连续性台账：上一镜 endState → 本镜 startState（注入提示词 + 冲突检测）
        ContinuityService.Inheritance cont = inheritContinuity(graph, node, resolved);
        Map<String, Object> shot = new LinkedHashMap<>(resolved);
        shot.put("prompt", cont.getPrompt());
        // 年龄变体：节点上选了就覆盖本镜的 ageVariant（cast 人物 ageVariants 里同名变体的参考图优先）
        if (!data.path("ageVariant").asText("").isBlank()) {
            shot.put("ageVariant", data.path("ageVariant").asText(""));
        }
        Map<String, Object> cast = collectCast(graph);
        Map<String, Object> inj = buildFrameRequest(shot, cast, data.path("size").asText("1024x576"), styleOf(graph), "video");
        if (Boolean.TRUE.equals(inj.get("needCast"))) {
            throw new IllegalStateException("先配置 cast：本镜未连任何资产(cast)节点，禁止裸生成视频");
        }
        String firstFrame = data.path("firstFrameUrl").asText("");
        for (JsonNode src : upstream(graph, nodeId, "firstFrame")) {
            String u = src.path("outputs").path("url").asText("");
            if (!u.isBlank()) { firstFrame = u; break; }
        }
        if (firstFrame.isBlank()) firstFrame = strOr(shot.get("startFrameUrl"), "");

        // 时长固定档：只做 ≤10s 收敛，不按模型能力动态改档（durationPlan 随 outputs 回传，仅作提示）
        String videoModel = data.path("model").asText("magpie");
        // 节点上显式填的时长优先（时间轴与节点卡片都以 data.duration 为准），没填才用分镜计划时长
        int requested = (int) Math.max(1, Math.round(data.path("duration").isNumber()
                ? data.path("duration").asDouble()
                : num(shot.get("duration"), 5)));
        // 智能预演：低帧短片段（12fps、≤4s）先验证运镜/走位/节奏，通过后再出高清
        boolean preview = data.path("preview").asBoolean(false);
        int previewFps = preview ? PreviewPlanner.PREVIEW_FPS : 24;
        Map<String, Object> durationPlan;
        int duration;
        if (preview) {
            duration = Math.max(1, Math.min(4, requested));
            durationPlan = new LinkedHashMap<>();
            durationPlan.put("requested", requested);
            durationPlan.put("duration", duration);
            durationPlan.put("preview", true);
            durationPlan.put("fps", previewFps);
            durationPlan.put("note", "智能预演：低帧短片段，验证分镜后再出高清");
        } else {
            durationPlan = AiController.videoDurationPlan(requested);
            duration = (int) num(durationPlan.get("duration"), requested);
        }
        // 板图参考：上游 board 节点的板图加入参考图（排在首帧/资产之后）
        List<String> refs = new ArrayList<>(asStringList(inj.get("refImages")));
        // 上游「图像」节点的图 → 追加参考图（与 cast 卡片图并列，去重）
        for (JsonNode src : upstream(graph, nodeId, "image")) {
            String u = src.path("outputs").path("url").asText("");
            if (!u.isBlank() && !refs.contains(u)) refs.add(u);
        }
        List<String> boardRefs = new ArrayList<>();
        for (JsonNode src : upstream(graph, nodeId, "board")) {
            String u = src.path("outputs").path("url").asText("");
            if (u.isBlank()) u = src.path("outputs").path("board").asText("");
            if (!u.isBlank() && !refs.contains(u) && !boardRefs.contains(u)) boardRefs.add(u);
        }
        refs.addAll(boardRefs);
        // 音色绑定：出场人物绑了 voiceRef 参考音频就随视频请求带上（口型/配音环节用）
        List<String> voiceRefs = voiceRefsOf(cast, shot);
        // 接线自检：dryRun 只组装请求、不调生视频（不耗额度），用来验证 board handle 等上游是否被真正引用
        if (data.path("dryRun").asBoolean(false)) {
            Map<String, Object> dry = new LinkedHashMap<>();
            dry.put("dryRun", true);
            dry.put("prompt", inj.get("prompt"));
            dry.put("duration", duration);
            dry.put("durationPlan", durationPlan);
            dry.put("preview", preview);
            dry.put("frameRate", previewFps);
            dry.put("numFrames", duration * previewFps);
            dry.put("firstFrameUrl", firstFrame);
            dry.put("refImages", refs);
            dry.put("boardRefs", boardRefs);
            dry.put("voiceRefs", voiceRefs);
            dry.put("castNames", inj.get("castNames"));
            dry.put("wiringSheet", inj.get("wiringSheet"));
            dry.put("sceneView", inj.get("sceneView"));
            dry.put("continuity", cont.getContinuity());
            dry.put("continuityInheritedFrom", cont.getPrevShotId());
            dry.put("continuityWarnings", cont.getWarnings());
            dry.put("propStateUpdates", applyPropStates(graph, continuity.states(shot).get("endState")));
            dry.put("url", "");
            dry.put("video", "");
            return dry;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", inj.get("prompt"));
        body.put("numFrames", duration * previewFps);
        body.put("frameRate", previewFps);
        if (preview) {
            body.put("width", PreviewPlanner.PREVIEW_WIDTH);
            body.put("height", PreviewPlanner.PREVIEW_HEIGHT);
        }
        body.put("firstFrameUrl", firstFrame);
        body.put("model", videoModel);
        if (!refs.isEmpty()) body.put("refImages", refs);
        if (!voiceRefs.isEmpty()) body.put("voiceRefs", voiceRefs);

        ResponseEntity<Map<String, Object>> res = aiController.generateVideo(body).block();
        if (res == null || res.getBody() == null) throw new IllegalStateException("生视频无响应");
        if (!res.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("视频生成失败: " + str(res.getBody().getOrDefault("error", res.getStatusCode())));
        }
        String url = str(res.getBody().get("url"));
        if (url.isBlank()) throw new IllegalStateException("视频生成未返回 url");
        if (preview) url = downscalePreviewClip(url);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("video", url);
        out.put("preview", preview);
        out.put("frameRate", previewFps);
        out.put("duration", res.getBody().getOrDefault("duration", duration));
        out.put("durationPlan", durationPlan);
        out.put("firstFrameUrl", firstFrame);
        out.put("clipId", str(shot.get("id")));
        out.put("wiringSheet", inj.get("wiringSheet"));
        out.put("sceneView", inj.get("sceneView"));
        out.put("boardRefs", boardRefs);
        out.put("voiceRefs", voiceRefs);
        out.put("continuity", cont.getContinuity());
        out.put("continuityInheritedFrom", cont.getPrevShotId());
        out.put("continuityWarnings", cont.getWarnings());
        out.put("propStateUpdates", applyPropStates(graph, continuity.states(shot).get("endState")));
        return out;
    }

    /**
     * 成片输出：上游视频按顺序拼接（ffmpeg 归一化后 concat），并可选：
     *   ① 字幕轨：从各段对白生成 SRT 并烧入画面；
     *   ② BGM：本地音频文件循环铺底 + 音量控制；
     *   ③ 配音：对白经 magpie /v1/audio/speech 合成（音色取节点设置或角色 voiceRef）。
     * data.segments 存在时按它剪辑（order 排序、deleted 跳过），成片节点列表据此可删/可排。
     */
    private Map<String, Object> runRender(ObjectNode graph, JsonNode node, ObjectNode data) {
        List<Map<String, Object>> segments = renderSegments(graph, node, data);
        if (segments.isEmpty()) throw new IllegalStateException("没有可拼接的视频片段：先执行上游视频节点");
        Map<String, Map<String, Object>> shotsByClip = shotsByClipId(graph);
        Map<String, Object> cast = collectCast(graph);
        boolean withSubtitles = data.path("subtitles").asBoolean(false);
        boolean withTts = data.path("tts").asBoolean(false);
        String bgmUrl = data.path("bgm").asText("").trim();
        double bgmVolume = data.path("bgmVolume").isNumber() ? data.path("bgmVolume").asDouble() : 0.25;

        try {
            Path merged = mediaDirs.getMerged();
            java.nio.file.Files.createDirectories(merged);
            Path thumbs = merged.resolve("thumbs");
            java.nio.file.Files.createDirectories(thumbs);
            String ts = String.valueOf(System.currentTimeMillis());
            Path work = merged.resolve("tmp-nodegraph-" + ts);
            java.nio.file.Files.createDirectories(work);

            // ① 逐段归一化（1280x720/24fps）+ 探实测时长 + 首帧缩略图 + 对白
            List<Map<String, Object>> resolved = new ArrayList<>();
            List<String> listLines = new ArrayList<>();
            double total = 0;
            int i = 0;
            for (Map<String, Object> seg : segments) {
                i++;
                String url = str(seg.get("url"));
                String local = resolveMediaToLocal(url);
                if (local == null) throw new IllegalStateException("片段地址取不到本地文件: " + url);
                double dur = probeDuration(Path.of(local));
                if (dur <= 0) dur = Math.max(1, num(seg.get("duration"), 5));
                Path norm = work.resolve(String.format("c%03d.mp4", i));
                runProcess(List.of(FFMPEG, "-y", "-i", local,
                        "-vf", "fps=24,scale=1280:720:force_original_aspect_ratio=decrease,"
                                + "pad=1280:720:(ow-iw)/2:(oh-ih)/2",
                        "-an", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                        norm.toString()), 300);
                String thumbName = "thumb-" + ts + "-" + String.format("%03d", i) + ".jpg";
                runProcess(List.of(FFMPEG, "-y", "-ss", "0", "-i", norm.toString(),
                        "-frames:v", "1", "-q:v", "3", thumbs.resolve(thumbName).toString()), 60);
                listLines.add("file '" + norm.getFileName() + "'");
                String clipId = str(seg.get("clipId"));
                Map<String, Object> shot = shotsByClip.get(clipId);
                Map<String, Object> r = new LinkedHashMap<>(seg);
                r.put("order", i);
                r.put("start", Math.round(total * 100) / 100.0);
                r.put("duration", Math.round(dur * 100) / 100.0);
                r.put("thumb", "/media/merged/thumbs/" + thumbName);
                r.put("dialogue", shot == null ? "" : str(shot.get("dialogue")).trim());
                resolved.add(r);
                total += dur;
            }

            // ② 静音底片：归一化片段按顺序 concat
            Path listFile = work.resolve("list.txt");
            java.nio.file.Files.write(listFile, listLines);
            Path silent = work.resolve("silent.mp4");
            runProcess(List.of(FFMPEG, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-an",
                    silent.toString()), 600);

            // ③ 字幕轨：每段对白一条 cue，时间轴按实测时长累计
            Path srt = null;
            int cues = 0;
            if (withSubtitles) {
                StringBuilder sb = new StringBuilder();
                int cue = 1;
                for (Map<String, Object> r : resolved) {
                    String dlg = str(r.get("dialogue")).trim();
                    if (dlg.isEmpty()) continue;
                    double start = num(r.get("start"), 0);
                    double end = start + num(r.get("duration"), 5);
                    sb.append(cue++).append("\n").append(srtTime(start)).append(" --> ").append(srtTime(end))
                            .append("\n").append(dlg).append("\n\n");
                }
                if (cue > 1) {
                    srt = work.resolve("sub.srt");
                    java.nio.file.Files.writeString(srt, sb.toString(), java.nio.charset.StandardCharsets.UTF_8);
                    cues = cue - 1;
                }
            }

            // ④ 配音：逐段对白 → magpie /v1/audio/speech，记录起始时间用于对齐
            List<Map<String, Object>> ttsSegs = new ArrayList<>();
            List<String> ttsNotes = new ArrayList<>();
            String ttsVoiceUsed = "";
            if (withTts) {
                int k = 0;
                for (Map<String, Object> r : resolved) {
                    String dlg = str(r.get("dialogue")).trim();
                    if (dlg.isEmpty()) continue;
                    Map<String, Object> shot = shotsByClip.get(str(r.get("clipId")));
                    String voice = voiceFor(cast, data, shot, ttsNotes);
                    try {
                        byte[] audio = magpieClient.speech(dlg, voice, null);
                        String fname = String.format("v%02d.mp3", ++k);
                        java.nio.file.Files.write(work.resolve(fname), audio);
                        Map<String, Object> t = new LinkedHashMap<>();
                        t.put("file", fname);
                        t.put("clipId", str(r.get("clipId")));
                        t.put("text", dlg);
                        t.put("voice", voice);
                        t.put("start", r.get("start"));
                        ttsSegs.add(t);
                        if (!voice.isBlank()) ttsVoiceUsed = voice;
                    } catch (Exception e) {
                        ttsNotes.add("配音失败（沿用无配音）: " + tail(nz(e.getMessage()), 120));
                        log.warn("[canvas-render] 配音失败 clip={}: {}", r.get("clipId"), e.getMessage());
                    }
                }
            }

            // ⑤ BGM：本地文件复制进工作目录（避免 filter 里转义 Windows 路径）
            String bgmLocal = bgmUrl.isBlank() ? null : resolveMediaToLocal(bgmUrl);
            String bgmFile = "";
            if (bgmLocal != null) {
                String ext = Path.of(bgmLocal).getFileName().toString();
                int dot = ext.lastIndexOf('.');
                bgmFile = "bgm" + (dot >= 0 ? ext.substring(dot) : ".mp3");
                java.nio.file.Files.copy(Path.of(bgmLocal), work.resolve(bgmFile),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else if (!bgmUrl.isBlank()) {
                ttsNotes.add("BGM 取不到本地文件: " + bgmUrl);
            }

            // ⑥ 最终合成：烧字幕（可选）+ 混音（BGM / 配音）
            Path out = merged.resolve("nodegraph-" + ts + ".mp4");
            String outName = out.getFileName().toString();
            boolean hasAudio = bgmFile.length() > 0 || !ttsSegs.isEmpty();
            if (!hasAudio && srt == null) {
                java.nio.file.Files.copy(silent, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else if (!hasAudio) {
                runProcess(work, List.of(FFMPEG, "-y", "-i", "silent.mp4",
                        "-vf", subtitlesFilter("sub.srt"),
                        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-an", outName), 600);
            } else {
                List<String> cmd = new ArrayList<>(List.of(FFMPEG, "-y", "-i", "silent.mp4"));
                int idx = 1;
                StringBuilder fc = new StringBuilder();
                List<String> labels = new ArrayList<>();
                for (Map<String, Object> t : ttsSegs) {
                    cmd.add("-i");
                    cmd.add(str(t.get("file")));
                    int startMs = (int) Math.round(num(t.get("start"), 0) * 1000);
                    String lab = "a" + idx;
                    fc.append("[").append(idx).append(":a]adelay=").append(startMs).append("|").append(startMs)
                            .append("[").append(lab).append("];");
                    labels.add(lab);
                    idx++;
                }
                if (bgmFile.length() > 0) {
                    cmd.add("-stream_loop");
                    cmd.add("-1");
                    cmd.add("-i");
                    cmd.add(bgmFile);
                    fc.append("[").append(idx).append(":a]atrim=0:").append(String.format("%.3f", total))
                            .append(",volume=").append(bgmVolume).append("[abg];");
                    labels.add("abg");
                }
                fc.append("[").append(String.join("][", labels)).append("]amix=inputs=").append(labels.size())
                        .append(":duration=longest:normalize=0,alimiter=limit=0.95[aout];");
                fc.append(srt != null ? "[0:v]" + subtitlesFilter("sub.srt") + "[vout]" : "[0:v]null[vout]");
                cmd.add("-filter_complex");
                cmd.add(fc.toString());
                cmd.add("-map");
                cmd.add("[vout]");
                cmd.add("-map");
                cmd.add("[aout]");
                cmd.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                        "-c:a", "aac", "-b:a", "192k", "-t", String.format("%.3f", total), outName));
                runProcess(work, cmd, 600);
            }

            // ⑥ 后置：最终文件可能是在工作目录里用相对文件名生成的，统一搬到 merged
            if (!java.nio.file.Files.exists(out)) {
                java.nio.file.Files.copy(work.resolve(outName), out,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }

            // ⑦ 字幕文件另存一份到 merged，前端可直接预览/下载
            String srtUrl = "";
            if (srt != null) {
                String srtName = outName.replaceAll("\\.mp4$", "") + ".srt";
                java.nio.file.Files.copy(srt, merged.resolve(srtName), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                srtUrl = "/media/merged/" + srtName;
            }
            double actual = probeDuration(out);
            try { deleteRecursively(work); } catch (Exception ignored) {}

            Map<String, Object> o = new LinkedHashMap<>();
            o.put("url", "/media/merged/" + outName);
            o.put("film", "/media/merged/" + outName);
            o.put("clips", resolved.size());
            o.put("expectedDuration", Math.round(total * 100) / 100.0);
            o.put("actualDuration", actual);
            o.put("durationMatch", actual > 0 && Math.abs(actual - total) < 1.0);
            o.put("segments", resolved);
            Map<String, Object> sub = new LinkedHashMap<>();
            sub.put("enabled", srt != null);
            sub.put("url", srtUrl);
            sub.put("cues", cues);
            o.put("subtitles", sub);
            Map<String, Object> bgm = new LinkedHashMap<>();
            bgm.put("url", bgmUrl);
            bgm.put("applied", bgmFile.length() > 0);
            bgm.put("volume", bgmVolume);
            o.put("bgm", bgm);
            Map<String, Object> tts = new LinkedHashMap<>();
            tts.put("enabled", withTts);
            tts.put("voice", ttsVoiceUsed);
            tts.put("segments", ttsSegs);
            tts.put("notes", ttsNotes);
            o.put("tts", tts);
            return o;
        } catch (Exception e) {
            throw new RuntimeException("拼接失败: " + e.getMessage(), e);
        }
    }

    /** 字幕滤镜：相对路径（进程工作目录 = 片段目录），中文字体用雅黑。 */
    private String subtitlesFilter(String srtName) {
        return "subtitles=" + srtName
                + ":force_style='FontName=Microsoft YaHei,FontSize=20,Outline=1,Shadow=0,MarginV=24'";
    }

    /** 秒 → SRT 时间戳 00:00:00,000 */
    private String srtTime(double seconds) {
        long ms = Math.max(0, Math.round(seconds * 1000));
        long h = ms / 3600000, m = (ms % 3600000) / 60000, s = (ms % 60000) / 1000;
        return String.format("%02d:%02d:%02d,%03d", h, m, s, ms % 1000);
    }

    /**
     * 成片片段来源：data.segments（剪辑视角的覆盖：order 排序、deleted 跳过）优先；
     * 否则按上游 clips 连线的声明顺序，最后兜底扫全图已完成的 video 节点。
     */
    private List<Map<String, Object>> renderSegments(ObjectNode graph, JsonNode node, ObjectNode data) {
        List<Map<String, Object>> out = new ArrayList<>();
        JsonNode overrides = data.path("segments");
        if (overrides.isArray() && overrides.size() > 0) {
            List<Map<String, Object>> list = asMaps(overrides);
            list.sort(Comparator.comparingInt(m -> (int) num(m.get("order"), 0)));
            for (Map<String, Object> m : list) {
                if (Boolean.TRUE.equals(m.get("deleted")) || "true".equals(String.valueOf(m.get("deleted")))) continue;
                String u = str(m.get("url"));
                if (u.isBlank()) continue;
                out.add(new LinkedHashMap<>(m));
            }
            return out;
        }
        int i = 0;
        for (JsonNode src : upstream(graph, node.path("id").asText(), "clips")) {
            String u = src.path("outputs").path("url").asText("");
            if (u.isBlank()) u = src.path("data").path("outputs").path("url").asText("");
            if (u.isBlank()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("order", ++i);
            m.put("nodeId", src.path("id").asText());
            m.put("clipId", src.path("outputs").path("clipId").asText(src.path("data").path("clipId").asText("")));
            m.put("url", u);
            out.add(m);
        }
        if (out.isEmpty()) {
            for (JsonNode n : graph.path("nodes")) {
                if (!"video".equals(n.path("type").asText())) continue;
                String u = n.path("outputs").path("url").asText("");
                if (u.isBlank()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("order", ++i);
                m.put("nodeId", n.path("id").asText());
                m.put("clipId", n.path("outputs").path("clipId").asText(n.path("data").path("clipId").asText("")));
                m.put("url", u);
                out.add(m);
            }
        }
        return out;
    }

    /** 全图镜头索引：clipId / shotId → shot（成片取对白与角色用） */
    private Map<String, Map<String, Object>> shotsByClipId(ObjectNode graph) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (JsonNode n : graph.path("nodes")) {
            String t = n.path("type").asText();
            if (!"storyboard".equals(t) && !"director".equals(t)) continue;
            for (Map<String, Object> s : shotsOf(n)) {
                String id = str(s.get("id"));
                if (!id.isBlank()) out.putIfAbsent(id, s);
                String sid = str(s.get("shotId"));
                if (!sid.isBlank()) out.putIfAbsent(sid, s);
            }
        }
        return out;
    }

    /**
     * 本段配音音色：节点 ttsVoice 优先；否则取本镜出场角色 voiceRef（音色 id 直接用，
     * 参考音频路径记进 notes 不冒充音色 id）。
     */
    private String voiceFor(Map<String, Object> cast, ObjectNode data, Map<String, Object> shot, List<String> notes) {
        String v = data.path("ttsVoice").asText("").trim();
        if (!v.isBlank()) return v;
        for (String id : asStringList(shot == null ? null : shot.get("castRefs"))) {
            Map<String, Object> ch = findById(asMaps(cast.get("characters")), id);
            if (ch == null) continue;
            String ref = str(ch.get("voiceRef")).trim();
            if (ref.isBlank()) continue;
            if (ref.startsWith("http") || ref.startsWith("/") || ref.contains(".wav") || ref.contains(".mp3")) {
                notes.add(strOr(ch.get("name"), id) + " voiceRef=" + ref + "（参考音频，语音接口只收音色 id，未直接使用）");
                continue;
            }
            return ref;
        }
        return "";
    }
    /**
     * 图像节点：独立留档的图片（资产图/帧图/板图）。不调模型，只把 data.url 原样转成 outputs，
     * 下游帧图/视频通过 image 输入 handle 取它的 url 作参考图。
     */
    private Map<String, Object> runImage(JsonNode node, ObjectNode data) {
        String url = data.path("url").asText("");
        if (url.isBlank()) throw new IllegalArgumentException("图像节点还没有图片：粘贴 URL、上传或从上游拖入");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("pic", url);
        out.put("title", data.path("title").asText("图像"));
        return out;
    }

    /**
     * Skill 节点：读 data.skillId + data.params，上游 story/prompt/image 注入缺失参数，
     * 调 SkillRunService 同步执行（MVP 只允许文本/图像），产物写回节点 outputs。
     */
    private Map<String, Object> runSkill(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        String skillId = data.path("skillId").asText("");
        if (skillId.isBlank()) throw new IllegalArgumentException("skill 节点还没选 Skill");
        SkillManifest manifest = skillRegistry.get(skillId);
        if (manifest == null) throw new IllegalArgumentException("Skill 不存在: " + skillId);
        String execType = manifest.getExecutor() == null ? "" : manifest.getExecutor().getType();
        if (!"text".equals(execType) && !"image".equals(execType)) {
            throw new IllegalArgumentException("画布 MVP 只支持文本/图像 Skill，当前执行器: " + execType);
        }

        Map<String, Object> params = new LinkedHashMap<>();
        JsonNode p = data.path("params");
        if (p.isObject()) {
            p.fields().forEachRemaining(e -> params.put(e.getKey(), e.getValue().isTextual()
                    ? e.getValue().asText()
                    : objectMapper.convertValue(e.getValue(), Object.class)));
        }
        // 上游注入：story → story/prompt；prompt → prompt；image → image（已手填的参数不覆盖）
        for (JsonNode src : upstream(graph, nodeId, null)) {
            JsonNode o = src.path("outputs");
            String story = o.path("story").asText("");
            String prompt = o.path("prompt").asText("");
            String image = o.path("image").asText("");
            if (manifest.input("story") != null && blank(params.get("story")) && !story.isBlank()) {
                params.put("story", story);
            }
            if (manifest.input("prompt") != null && blank(params.get("prompt"))) {
                if (!story.isBlank()) params.put("prompt", story);
                else if (!prompt.isBlank()) params.put("prompt", prompt);
            }
            if (manifest.input("image") != null && blank(params.get("image")) && !image.isBlank()) {
                params.put("image", image);
            }
        }
        // 音色绑定：TTS 类技能若声明了 voiceRef / voice 入参，用台账里人物的音色参考自动补
        if (blank(params.get("voiceRef")) && blank(params.get("voice"))) {
            List<String> voices = voiceRefsOf(collectCast(graph), null);
            if (!voices.isEmpty()) {
                if (manifest.input("voiceRef") != null) params.put("voiceRef", voices.get(0));
                else if (manifest.input("voice") != null) params.put("voice", voices.get(0));
            }
        }

        SkillRun run = skillRunService.run(manifest, params);
        Map<String, Object> out = new LinkedHashMap<>();
        if (run.getOutputs() != null) out.putAll(run.getOutputs());
        out.put("runId", run.getRunId());
        // 文本产物同时挂 story/prompt 两个输出 handle，保证下游分镜或视频节点都能接
        Object primaryText = out.containsKey("text") ? out.get("text") : out.get("polished");
        if (primaryText instanceof String t) {
            out.putIfAbsent("prompt", t);
            out.putIfAbsent("story", t);
        }
        return out;
    }

    private boolean blank(Object v) {
        return v == null || String.valueOf(v).isBlank();
    }

    /** 取本节点对应的镜头：优先上游 director 输出（按 clipId/shotIndex），否则用节点自带 data */
    private Map<String, Object> resolveShot(ObjectNode graph, JsonNode node, ObjectNode data) {
        String clipId = data.path("clipId").asText("");
        int shotIndex = data.path("shotIndex").asInt(0);
        for (JsonNode src : shotSources(graph, node)) {
            List<Map<String, Object>> shots = shotsOf(src);
            for (Map<String, Object> s : shots) {
                if (!clipId.isBlank() && clipId.equals(str(s.get("id")))) return s;
            }
            if (shotIndex > 0 && shotIndex <= shots.size()) return shots.get(shotIndex - 1);
            if (!shots.isEmpty()) return shots.get(0);
        }
        Map<String, Object> shot = new LinkedHashMap<>();
        shot.put("id", clipId.isBlank() ? node.path("id").asText() : clipId);
        shot.put("prompt", data.path("prompt").asText(""));
        shot.put("duration", data.path("duration").asInt(5));
        shot.put("castRefs", objectMapper.convertValue(data.path("castRefs"), List.class));
        shot.put("sceneRef", data.path("sceneRef").asText(""));
        shot.put("startFrameUrl", data.path("startFrameUrl").asText(""));
        return shot;
    }

    // ==================== 工具 ====================

    private void setStatus(ObjectNode data, String status, String note) {
        data.put("status", status);
        if (note != null && !note.isBlank()) data.put("note", note);
    }

    private String summarize(String type, Map<String, Object> outputs) {
        return switch (type) {
            case "director", "storyboard" -> outputs.get("shots") instanceof List<?> l ? l.size() + " 镜" : "";
            case "board" -> outputs.getOrDefault("panels", 0) + " 格板图";
            case "preview" -> "预演 " + outputs.getOrDefault("readyCount", 0) + "/"
                    + outputs.getOrDefault("shotCount", 0) + " 镜";
            case "keyframe", "video" -> str(outputs.get("url"));
            case "render" -> outputs.get("clips") + " 段";
            case "cast" -> asMaps(outputs.get("characters")).size() + " 角色 / "
                    + asMaps(outputs.get("scenes")).size() + " 场景 / "
                    + asMaps(outputs.get("props")).size() + " 道具";
            case "skill" -> "run " + outputs.getOrDefault("runId", "");
            default -> "";
        };
    }

    // ==================== 派生数据（右侧面板 / 时间轴镜像） ====================

    /** 节点画布的连线约束与 handle 表，前端启动时拉一次做本地校验 */
    public Map<String, Object> schema() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inputHandles", INPUT_HANDLES);
        out.put("outputHandles", OUTPUT_HANDLES);
        out.put("edgeRules", EDGE_RULES);
        out.put("nodeTypes", List.of("text", "storyboard", "cast", "board", "preview", "keyframe", "video", "render", "skill"));
        // 2026-14：能力注册表（节点类型的唯一真源；前端据此渲染面板/连线校验，不再硬编码四份表）
        out.putAll(capabilities.toSchema());
        return out;
    }

    /**
     * storyboard 节点 → 旧 clips 结构（镜像进 timeline 字段，列表页/成片顺序仍按 clip 数显示）。
     * 真源永远是 nodes/edges，这里只做只读派生，绝不回写 nodes。
     */
    public List<Map<String, Object>> clipsMirror(ObjectNode graph) {
        List<Map<String, Object>> clips = new ArrayList<>();
        for (JsonNode n : graph.path("nodes")) {
            String t = n.path("type").asText();
            if (!"storyboard".equals(t) && !"director".equals(t)) continue;
            for (Map<String, Object> shot : shotsOf(n)) {
                Map<String, Object> clip = new LinkedHashMap<>(shot);
                clip.put("mode", "omniref");
                clip.put("transitionMs", 500);
                clip.put("status", n.path("data").path("status").asText("draft"));
                clips.add(clip);
            }
        }
        return clips;
    }

    /** 节点画布 → 全局台账镜像（canvas_projects.cast_data 仍要有值，列表页与旧接口靠它） */
    public Map<String, Object> castMirrorOf(ObjectNode graph) {
        return collectCast(graph);
    }

    /**
     * 右侧对话面板：把「节点上下文 + 上游摘要 + 用户指令」交给文本模型，返回改写后的内容。
     * 只返回建议，不落图——用户点「应用到节点」时前端才写 data 并保存。
     * 支持节点：text（改写剧情）、storyboard（把要求塞进 brief 重出分镜）、
     * keyframe/video（改写 prompt）、cast（补写 identity/anchor 文本）。
     */
    public Map<String, Object> chatOnNode(ObjectNode graph, String nodeId, String instruction) {
        Map<String, Object> resp = new LinkedHashMap<>();
        JsonNode node = findNode(graph, nodeId);
        if (node == null) {
            resp.put("ok", false);
            resp.put("error", "节点不存在: " + nodeId);
            return resp;
        }
        if (instruction == null || instruction.isBlank()) {
            resp.put("ok", false);
            resp.put("error", "先说一句要怎么改");
            return resp;
        }
        String type = node.path("type").asText();
        ObjectNode data = (ObjectNode) node.path("data");
        String current = switch (type) {
            case "text" -> data.path("story").asText("");
            case "keyframe", "video" -> data.path("prompt").asText("");
            case "cast" -> castDigest(data);
            case "storyboard", "director" -> shotsDigest(node);
            default -> data.path("content").asText("");
        };
        String upstream = upstreamDigest(graph, nodeId);

        String prompt;
        if ("storyboard".equals(type) || "director".equals(type)) {
            // 分镜节点不是「改写一段文字」，而是带补充要求重出一次结构 —— 交给 brief
            prompt = "你是漫剧导演。下面是一版分镜，按用户要求给出修改后的完整分镜 JSON。\n"
                    + "【语言锁】全部使用简体中文。\n"
                    + "【现有分镜】\n" + (current.isBlank() ? "（还没有分镜，按剧情新写）" : tail(current, 3000)) + "\n"
                    + (upstream.isBlank() ? "" : "【上游剧情】\n" + tail(upstream, 1200) + "\n")
                    + "【用户要求】" + instruction.trim() + "\n"
                    + "【输出】只输出 JSON 对象，结构与原分镜一致："
                    + "{\"shots\":[{\"id\":\"S01_C01\",\"name\":\"\",\"prompt\":\"\",\"duration\":整数,"
                    + "\"castRefs\":[\"CH01\"],\"sceneRef\":\"SC01\",\"shotType\":\"\",\"action\":\"\",\"cameraMove\":\"\"}]}";
        } else {
            prompt = "你是漫剧创作助手，按用户要求改写节点内容。"
                    + "【语言锁】简体中文，只输出改写后的正文，不要解释、不要代码块、不要加引号。\n"
                    + "【节点类型】" + type + "\n"
                    + (upstream.isBlank() ? "" : "【上游上下文】\n" + tail(upstream, 1200) + "\n")
                    + "【当前内容】\n" + (current.isBlank() ? "（空）" : tail(current, 3000)) + "\n"
                    + "【用户要求】" + instruction.trim() + "\n"
                    + "【硬约束】保持原有结构（如【台账锁】【参考图使用情况】等方括号段落）不被破坏；"
                    + "长度与原文同量级，除非要求明确扩写。";
        }

        try {
            String raw = magpieClient.chat(prompt, magpieClient.getTextModel()).block();
            if (raw == null || raw.isBlank()) throw new IllegalStateException("模型返回空");
            String cleaned = raw.trim()
                    .replaceAll("(?s)^```[a-zA-Z]*\\s*", "")
                    .replaceAll("(?s)\\s*```$", "")
                    .trim();
            resp.put("ok", true);
            resp.put("type", type);
            resp.put("original", current);
            resp.put("suggestion", cleaned);
            resp.put("model", magpieClient.getTextModel());
            if ("storyboard".equals(type) || "director".equals(type)) {
                try {
                    JsonNode parsed = CanvasPrompts.parseJsonObject(objectMapper, cleaned);
                    List<Map<String, Object>> cast = new ArrayList<>(asMaps(collectCast(graph).get("characters")));
                    resp.put("shots", CanvasPrompts.shotsFromModel(objectMapper, parsed,
                            cast, asMaps(collectCast(graph).get("scenes")),
                            data.path("maxShots").asInt(12), 1,
                            data.path("duration").asInt(20)).get("shots"));
                } catch (Exception e) {
                    resp.put("parseError", "分镜 JSON 解析失败，可复制文本手动回填：" + tail(nz(e.getMessage()), 120));
                }
            }
        } catch (Exception e) {
            log.warn("[canvas-chat] 节点 {} 对话失败: {}", nodeId, e.getMessage());
            resp.put("ok", false);
            resp.put("error", nz(e.getMessage()));
        }
        return resp;
    }

    /** 快捷指令 chips 走同一通道，只是把指令模板化 */
    public static String quickInstruction(String chip, String extra) {
        String base = switch (chip == null ? "" : chip) {
            case "expand" -> "扩写这段内容，补主体动作、空间层次与光线细节，长度约翻倍";
            case "shrink" -> "精简到 60 字以内，只保留主体、动作、场景、运镜";
            case "shot" -> "把景别改成更有张力的选择，并同步调整运镜描述";
            case "style" -> "按「" + (extra == null || extra.isBlank() ? "写实电影感" : extra.trim()) + "」重写风格描述";
            case "wiring" -> "检查这段提示词的【参考图使用情况】接线单是否完整，缺什么补什么";
            default -> extra == null ? "" : extra.trim();
        };
        return base;
    }

    private String castDigest(ObjectNode data) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> c : asMaps(data.path("characters"))) {
            sb.append(strOr(c.get("id"), "?")).append(" ").append(strOr(c.get("name"), ""))
                    .append("：").append(str(c.get("identity"))).append("\n");
        }
        for (Map<String, Object> s : asMaps(data.path("scenes"))) {
            sb.append(strOr(s.get("id"), "?")).append(" ").append(strOr(s.get("name"), ""))
                    .append("：").append(str(s.get("anchor"))).append(" ").append(str(s.get("lighting"))).append("\n");
        }
        for (Map<String, Object> p : asMaps(data.path("props"))) {
            sb.append(strOr(p.get("id"), "?")).append(" ").append(strOr(p.get("name"), ""))
                    .append("：").append(str(p.get("identity"))).append("\n");
        }
        return sb.toString();
    }

    private String shotsDigest(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : shotsOf(node)) {
            sb.append(strOr(s.get("id"), "?")).append(" ").append(strOr(s.get("shotType"), ""))
                    .append(" ").append(strOr(s.get("duration"), "")).append("s ")
                    .append(str(s.get("prompt"))).append("\n");
        }
        return sb.toString();
    }

    /** 上游节点摘要（右侧面板显示 + 对话上下文） */
    public String upstreamDigest(ObjectNode graph, String nodeId) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode src : graph.path("edges")) {
            if (!nodeId.equals(src.path("target").asText())) continue;
            JsonNode n = findNode(graph, src.path("source").asText());
            if (n == null) continue;
            String t = n.path("type").asText();
            ObjectNode d = (ObjectNode) n.path("data");
            String brief = switch (t) {
                case "text" -> d.path("story").asText("");
                case "cast" -> castDigest(d);
                case "keyframe", "video" -> d.path("note").asText("") + " " + d.path("prompt").asText("");
                case "storyboard", "director" -> shotsDigest(n);
                default -> d.path("title").asText("");
            };
            sb.append("[").append(t).append(" ").append(n.path("id").asText()).append("] ")
                    .append(tail(brief.trim(), 400)).append("\n");
        }
        return sb.toString().trim();
    }

    private String resolveMediaToLocal(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.replace('\\', '/');
        String[][] maps = {
                {"/media/doubao/", "doubao"},
                {"/media/xing-image/", "xing-image"},
                {"/media/uploads/", "uploads"},
                {"/media/downloads/", "downloads"},
                {"/media/merged/", "merged"},
                {"/media/replicate/", "replicate"},
                {"/media/doubao-video/", "doubao-video"},
                {"/media/qwen-video/", "qwen-video"},
                {"/media/xing-video/", "xing-video"},
        };
        for (String[] m : maps) {
            if (u.startsWith(m[0])) {
                Path p = mediaDirs.getBase().resolve(m[1]).resolve(u.substring(m[0].length()));
                return java.nio.file.Files.exists(p) ? p.toString() : null;
            }
        }
        java.io.File f = new java.io.File(u);
        return f.exists() ? f.getAbsolutePath() : null;
    }

    /** 预演视频落成低清低帧：先验证分镜，再决定是否出高清。失败时保留原片。 */
    private String downscalePreviewClip(String url) {
        String local = resolveMediaToLocal(url);
        if (local == null) return url;
        try {
            Path merged = mediaDirs.getMerged();
            Files.createDirectories(merged);
            String name = "preview-video-" + System.currentTimeMillis() + ".mp4";
            Path out = merged.resolve(name);
            runProcess(List.of(FFMPEG, "-y", "-i", local,
                    "-vf", "fps=" + PreviewPlanner.PREVIEW_FPS + ",scale=" + PreviewPlanner.PREVIEW_WIDTH + ":"
                            + PreviewPlanner.PREVIEW_HEIGHT + ":force_original_aspect_ratio=decrease,pad="
                            + PreviewPlanner.PREVIEW_WIDTH + ":" + PreviewPlanner.PREVIEW_HEIGHT
                            + ":(ow-iw)/2:(oh-ih)/2,setsar=1",
                    "-an", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    out.toString()), 180);
            return Files.exists(out) ? "/media/merged/" + name : url;
        } catch (Exception e) {
            log.warn("[preview] 低清转码失败，保留原视频: {}", e.getMessage());
            return url;
        }
    }

    private void runProcess(List<String> cmd, int timeoutSec) throws Exception {
        runProcess(null, cmd, timeoutSec);
    }

    /** 在工作目录里跑（成片合成用：字幕/音频都用相对文件名，避开 Windows 路径转义）。 */
    private void runProcess(Path workDir, List<String> cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workDir != null) pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("ffmpeg 超时(" + timeoutSec + "s)");
        }
        if (p.exitValue() != 0) {
            throw new RuntimeException("ffmpeg 失败: " + tail(out, 500));
        }
    }

    private double probeDuration(Path file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(FFPROBE, "-v", "error",
                    "-show_entries", "format=duration", "-of", "csv=p=0", file.toString());
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            return Double.parseDouble(out);
        } catch (Exception e) {
            return -1;
        }
    }

    private void deleteRecursively(Path dir) throws java.io.IOException {
        if (dir == null || !java.nio.file.Files.exists(dir)) return;
        try (var stream = java.nio.file.Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { java.nio.file.Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> asMaps(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) if (x instanceof Map) out.add((Map<String, Object>) x);
        } else if (o instanceof JsonNode n && n.isArray()) {
            for (JsonNode e : n) out.add(objectMapper.convertValue(e, Map.class));
        }
        return out;
    }

    private List<String> asStringList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) if (x != null) out.add(String.valueOf(x));
        } else if (o instanceof JsonNode n && n.isArray()) {
            for (JsonNode e : n) out.add(e.asText());
        }
        return out;
    }

    /** 资产参考图：新台账统一 cardUrl，旧数据回落到 anchorUrl / imageUrl */
    private static String urlOf(Map<String, Object> item) {
        for (String k : new String[]{"cardUrl", "anchorUrl", "imageUrl"}) {
            String v = str(item.get(k)).trim();
            if (!v.isEmpty() && !"null".equals(v)) return v;
        }
        return "";
    }

    private Map<String, Object> findById(List<Map<String, Object>> list, String id) {
        if (id == null || id.isBlank()) return null;
        for (Map<String, Object> m : list) {
            if (id.equals(str(m.get("id")))) return m;
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String strOr(Object o, String dflt) {
        String s = str(o).trim();
        return s.isEmpty() || "null".equals(s) ? dflt : s;
    }

    private static double num(Object o, double dflt) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Exception e) {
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
