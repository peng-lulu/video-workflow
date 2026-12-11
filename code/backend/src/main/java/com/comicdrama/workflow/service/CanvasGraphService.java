package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.controller.AiController;
import com.comicdrama.workflow.entity.CanvasProject;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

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
    public static final Map<String, List<String>> INPUT_HANDLES = Map.of(
            "text", List.of(),
            "cast", List.of(),
            "director", List.of("story", "cast"),
            "storyboard", List.of("story", "cast"),
            "keyframe", List.of("shot", "cast", "prompt"),
            "video", List.of("firstFrame", "shot", "cast", "prompt"),
            "render", List.of("clips")
    );

    public static final Map<String, List<String>> OUTPUT_HANDLES = Map.of(
            "text", List.of("story"),
            "cast", List.of("cast"),
            "director", List.of("shots"),
            "storyboard", List.of("shots"),
            "keyframe", List.of("image", "prompt"),
            "video", List.of("video"),
            "render", List.of("film")
    );

    /**
     * 类型约束（画布节点交互设计 §3）：source 输出 handle → 允许的 target 类型 + target handle。
     *   text→storyboard→keyframe→video→render；cast→keyframe/video（注入一致性参考）
     * 前端连线校验与后端 /schema 端点共用这一张表，避免两处漂移。
     */
    public static final List<Map<String, String>> EDGE_RULES = List.of(
            rule("text", "story", "storyboard", "story"),
            rule("text", "story", "director", "story"),
            rule("cast", "cast", "storyboard", "cast"),
            rule("cast", "cast", "director", "cast"),
            rule("cast", "cast", "keyframe", "cast"),
            rule("cast", "cast", "video", "cast"),
            rule("storyboard", "shots", "keyframe", "shot"),
            rule("storyboard", "shots", "video", "shot"),
            rule("director", "shots", "keyframe", "shot"),
            rule("director", "shots", "video", "shot"),
            rule("keyframe", "image", "video", "firstFrame"),
            rule("keyframe", "prompt", "video", "prompt"),
            rule("video", "video", "render", "clips")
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
        boolean ok = false;
        for (Map<String, String> r : EDGE_RULES) {
            if (r.get("sourceType").equals(st) && r.get("targetType").equals(tt)
                    && r.get("sourceHandle").equals(sh) && r.get("targetHandle").equals(th)) { ok = true; break; }
        }
        if (!ok) {
            return "类型不匹配：" + st + "[" + sh + "] 不能连到 " + tt + "[" + th + "]（允许 "
                    + allowedFrom(st) + "）";
        }
        for (JsonNode e : graph.path("edges")) {
            if (sourceId.equals(e.path("source").asText()) && targetId.equals(e.path("target").asText())
                    && sh.equals(e.path("sourceHandle").asText("")) && th.equals(e.path("targetHandle").asText(""))) {
                return "重复连线：这条已经存在了";
            }
        }
        if (createsCycle(graph, sourceId, targetId)) return "会形成环：画布只接受单向数据流";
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

    public CanvasGraphService(ObjectMapper objectMapper, MagpieClient magpieClient,
                              AiController aiController,
                              com.comicdrama.workflow.config.MediaConfig.MediaDirs mediaDirs) {
        this.objectMapper = objectMapper;
        this.magpieClient = magpieClient;
        this.aiController = aiController;
        this.mediaDirs = mediaDirs;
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
     * 旧卡片流（version 2 的 {clips:[...]} + cast_data）→ 等价节点画布。
     * 让 C2/C3 时期建的画布（如「一句话剧情」样例）打开就是节点图，不必重建。
     * 只在 clipsData 不是图时调用；产物与原 clips 一一对应，shotIndex 保留镜序。
     */
    public ObjectNode graphFromLegacy(CanvasProject canvas) {
        ObjectNode g = emptyGraph();
        com.fasterxml.jackson.databind.node.ArrayNode nodes = (com.fasterxml.jackson.databind.node.ArrayNode) g.get("nodes");
        com.fasterxml.jackson.databind.node.ArrayNode edges = (com.fasterxml.jackson.databind.node.ArrayNode) g.get("edges");
        JsonNode cast = readTree(canvas.getCastData());
        JsonNode clipsDoc = readTree(canvas.getClipsData());
        List<JsonNode> clips = new ArrayList<>();
        for (JsonNode c : clipsDoc.path("clips")) clips.add(c);

        int x = 0;
        // ① 资产节点（cast）
        ObjectNode castNode = objectMapper.createObjectNode();
        castNode.put("id", "cast1");
        castNode.put("type", "cast");
        castNode.set("position", pos(x, 0));
        ObjectNode cd = castNode.putObject("data");
        cd.put("title", "cast 台账");
        cd.set("characters", cast.path("characters").isArray() ? cast.path("characters").deepCopy() : objectMapper.createArrayNode());
        cd.set("scenes", cast.path("scenes").isArray() ? cast.path("scenes").deepCopy() : objectMapper.createArrayNode());
        cd.put("status", clips.isEmpty() ? "idle" : "done");
        nodes.add(castNode);
        x += 320;

        // ② 分镜节点：把旧 clips 当已完成的 shots 输出，节点动作可直接复用
        ObjectNode sb = objectMapper.createObjectNode();
        sb.put("id", "sb1");
        sb.put("type", "storyboard");
        sb.set("position", pos(x, -60));
        ObjectNode sd = sb.putObject("data");
        sd.put("title", "分镜（从旧卡片流导入）");
        sd.put("status", clips.isEmpty() ? "idle" : "done");
        sd.put("duration", clipsDoc.path("timeline").path("totalDuration").asInt(20));
        sd.put("maxShots", Math.max(8, clips.size()));
        sd.put("minShots", Math.max(3, Math.min(4, clips.size())));
        sd.put("style", clipsDoc.path("locks").path("style").asText("写实电影感"));
        ObjectNode outs = sb.putObject("outputs");
        com.fasterxml.jackson.databind.node.ArrayNode shots = outs.putArray("shots");
        int total = 0;
        for (JsonNode c : clips) {
            shots.add(c.deepCopy());
            total += c.path("duration").asInt(0);
        }
        outs.put("clipCount", clips.size());
        outs.put("totalDuration", total);
        nodes.add(sb);
        if (!cd.get("characters").isEmpty() || !cd.get("scenes").isEmpty()) {
            edges.add(edge("e_cast1_sb1", "cast1", "cast", "sb1", "cast"));
        }
        x += 340;

        // ③ 每镜一个帧图节点 + 一个视频节点（保留已有首帧/成片 URL）
        int i = 0;
        for (JsonNode c : clips) {
            i++;
            String clipId = c.path("id").asText("S01_C" + String.format("%02d", i));
            ObjectNode kf = objectMapper.createObjectNode();
            kf.put("id", "kf" + i);
            kf.put("type", "keyframe");
            kf.set("position", pos(x, (i - 1) * 220 - 60));
            ObjectNode kd = kf.putObject("data");
            kd.put("title", "首帧 " + clipId);
            kd.put("clipId", clipId);
            kd.put("shotIndex", i);
            kd.put("prompt", c.path("prompt").asText(""));
            kd.put("model", c.path("model").asText("doubao"));
            kd.put("status", c.path("startFrameUrl").asText("").isBlank() ? "idle" : "done");
            if (!c.path("startFrameUrl").asText("").isBlank()) {
                kd.put("note", c.path("startFrameUrl").asText(""));
                ObjectNode ko = kf.putObject("outputs");
                ko.put("url", c.path("startFrameUrl").asText(""));
                ko.put("image", c.path("startFrameUrl").asText(""));
            }
            nodes.add(kf);
            edges.add(edge("e_sb1_kf" + i, "sb1", "shots", "kf" + i, "shot"));
            edges.add(edge("e_cast1_kf" + i, "cast1", "cast", "kf" + i, "cast"));

            ObjectNode vd = objectMapper.createObjectNode();
            vd.put("id", "vd" + i);
            vd.put("type", "video");
            vd.set("position", pos(x + 320, (i - 1) * 220 - 60));
            ObjectNode vdd = vd.putObject("data");
            vdd.put("title", "视频 " + clipId);
            vdd.put("clipId", clipId);
            vdd.put("shotIndex", i);
            vdd.put("prompt", c.path("prompt").asText(""));
            vdd.put("model", c.path("model").asText("doubao"));
            vdd.put("duration", c.path("duration").asInt(5));
            vdd.put("status", c.path("videoUrl").asText("").isBlank() ? "idle" : "done");
            if (!c.path("videoUrl").asText("").isBlank()) {
                vdd.put("note", c.path("videoUrl").asText(""));
                ObjectNode vo = vd.putObject("outputs");
                vo.put("url", c.path("videoUrl").asText(""));
                vo.put("video", c.path("videoUrl").asText(""));
            }
            nodes.add(vd);
            edges.add(edge("e_kf" + i + "_vd" + i, "kf" + i, "image", "vd" + i, "firstFrame"));
            edges.add(edge("e_vd" + i + "_render", "vd" + i, "video", "render1", "clips"));
        }
        x += 320;

        ObjectNode rn = objectMapper.createObjectNode();
        rn.put("id", "render1");
        rn.put("type", "render");
        rn.set("position", pos(x, clips.size() > 1 ? (clips.size() - 1) * 110 - 60 : 0));
        ObjectNode rd = rn.putObject("data");
        rd.put("title", "拼接成片");
        rd.put("status", "idle");
        nodes.add(rn);
        // 上面已经按 video→render 连了线，这里补上 render 节点存在性校验（edges 指向不存在的节点会被前端忽略）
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

    /** 汇总画布上所有 cast 节点的角色/场景（按 id 去重），得到全局台账 */
    public Map<String, Object> collectCast(ObjectNode graph) {
        List<Map<String, Object>> characters = new ArrayList<>();
        List<Map<String, Object>> scenes = new ArrayList<>();
        Set<String> seenCh = new LinkedHashSet<>();
        Set<String> seenSc = new LinkedHashSet<>();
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
        }
        Map<String, Object> cast = new LinkedHashMap<>();
        cast.put("characters", characters);
        cast.put("scenes", scenes);
        return cast;
    }

    /** 台账 → canvas_projects.cast_data 镜像（列表页与旧接口用；图仍是唯一真源） */
    public String castMirror(Map<String, Object> cast) {
        try {
            return objectMapper.writeValueAsString(cast);
        } catch (Exception e) {
            return "{\"characters\":[],\"scenes\":[]}";
        }
    }

    // ==================== 一致性注入（接线单） ====================

    /**
     * 为某个镜头（director 输出的 shot，或节点自带的 prompt）组装注入后的生图请求。
     * 返回 {prompt, refImages, mode, size, wiringSheet, castNames, needCast}。
     */
    public Map<String, Object> buildFrameRequest(Map<String, Object> shot, Map<String, Object> cast, String size) {
        List<Map<String, Object>> characters = asMaps(cast.get("characters"));
        List<Map<String, Object>> scenes = asMaps(cast.get("scenes"));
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
            String cardUrl = str(ch.get("cardUrl"));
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
        if (sc != null) {
            String name = strOr(sc.get("name"), sceneRef);
            String anchor = str(sc.get("anchor"));
            String lighting = str(sc.get("lighting"));
            String anchorUrl = str(sc.get("anchorUrl"));
            if (!anchorUrl.isBlank()) {
                refImages.add(anchorUrl);
                sheet.add("图" + refImages.size() + "（场景 " + name + "）：控制场景空间结构、固定物与光线氛围，"
                        + "不控制人物外观与镜头运动，强度0.8");
            } else {
                sheet.add("（场景 " + name + " 缺锚点图，仅用文字约束：" + anchor + " " + lighting + "）");
            }
            if (!anchor.isBlank() || !lighting.isBlank()) {
                textLock.append("场景").append(name).append("：").append(anchor).append(" ").append(lighting).append("；");
            }
        }

        boolean hasCast = !castNames.isEmpty() || sc != null;
        StringBuilder prompt = new StringBuilder(str(shot.get("prompt")));
        if (hasCast && textLock.length() > 0) prompt.append(" 【台账锁】").append(textLock);
        if (hasCast && !sheet.isEmpty()) {
            prompt.append("\n【参考图使用情况】").append(String.join("；", sheet)).append("。");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("needCast", !hasCast);
        out.put("prompt", prompt.toString());
        out.put("refImages", refImages);
        out.put("wiringSheet", sheet);
        out.put("castNames", castNames);
        out.put("size", strOr(size, "1024x576"));
        out.put("mode", refImages.isEmpty() ? "t2i" : "i2i");
        return out;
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
            switch (type) {
                case "text" -> outputs = runText(data);
                case "cast" -> outputs = runCast(graph, data);
                // storyboard 是设计文档里的类型名，director 是历史实现名，两者同一执行器
                case "director", "storyboard" -> outputs = runDirector(graph, node, data);
                case "keyframe" -> outputs = runKeyframe(graph, node, data);
                case "video" -> outputs = runVideo(graph, node, data);
                case "render" -> outputs = runRender(graph, node, data);
                default -> throw new IllegalArgumentException("未知节点类型: " + type);
            }
            ((ObjectNode) node).set("outputs", objectMapper.valueToTree(outputs));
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

    private Map<String, Object> runCast(ObjectNode graph, ObjectNode data) {
        Map<String, Object> cast = new LinkedHashMap<>();
        cast.put("characters", objectMapper.convertValue(data.path("characters"), List.class));
        cast.put("scenes", objectMapper.convertValue(data.path("scenes"), List.class));
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> c : asMaps(cast.get("characters"))) {
            if (str(c.get("cardUrl")).isBlank()) missing.add(strOr(c.get("name"), str(c.get("id"))) + " 缺角色卡图");
        }
        for (Map<String, Object> s : asMaps(cast.get("scenes"))) {
            if (str(s.get("anchorUrl")).isBlank()) missing.add(strOr(s.get("name"), str(s.get("id"))) + " 缺场景锚点图");
        }
        cast.put("missingImages", missing);
        return cast;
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
        int maxShots = data.path("maxShots").asInt(6);
        int minShots = Math.max(3, data.path("minShots").asInt(4));
        String aspect = data.path("aspect").asText("16:9");
        String style = data.path("style").asText("写实电影感");

        String director = CanvasPrompts.loadDirectorMethodology();
        String prompt = CanvasPrompts.buildDirectorPrompt(story, director, targetDuration, maxShots,
                minShots, aspect, style, data.path("audio").asBoolean(false), chIds, scIds,
                data.path("brief").asText(""));

        JsonNode model = null;
        String lastError = "";
        for (int attempt = 1; attempt <= 2 && model == null; attempt++) {
            String p = attempt == 1 ? prompt
                    : prompt + "\n\n【上一次输出无法解析为规定 JSON（" + tail(lastError, 160)
                            + "）】这次只输出一个 JSON 对象，第一个字符必须是 {，最后一个字符必须是 }。";
            try {
                String raw = magpieClient.chat(p, magpieClient.getTextModel()).block();
                model = CanvasPrompts.parseJsonObject(objectMapper, raw);
            } catch (Exception e) {
                model = null;
                lastError = e.getMessage() == null ? "" : e.getMessage();
                log.warn("[canvas-director] 第 {} 次解析失败: {}", attempt, lastError);
            }
        }
        if (model == null) throw new IllegalStateException("导演模型未返回可解析 JSON：" + tail(lastError, 200));

        return CanvasPrompts.shotsFromModel(objectMapper, model, characters, scenes, maxShots, minShots, targetDuration);
    }

    private String pickStory(ObjectNode graph, JsonNode node, ObjectNode data) {
        for (JsonNode src : upstream(graph, node.path("id").asText(), "story")) {
            String s = src.path("outputs").path("story").asText("");
            if (s.isBlank()) s = src.path("data").path("story").asText("");
            if (!s.isBlank()) return s;
        }
        return data.path("story").asText("").trim();
    }

    /** 帧图节点：上游 shot（director 输出）+ 上游 cast → 注入 → 现有生图接口 */
    private Map<String, Object> runKeyframe(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        Map<String, Object> shot = resolveShot(graph, node, data);
        Map<String, Object> cast = collectCast(graph);
        Map<String, Object> inj = buildFrameRequest(shot, cast, data.path("size").asText("1024x576"));
        if (Boolean.TRUE.equals(inj.get("needCast"))) {
            throw new IllegalStateException("先配置 cast：本镜未连任何资产(cast)节点，禁止裸生成首帧");
        }
        String model = data.path("model").asText("");
        List<String> refs = asStringList(inj.get("refImages"));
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
        out.put("clipId", str(shot.get("id")));
        out.put("image", url);
        return out;
    }

    /** 视频节点：上游帧图作首帧 + 上游 cast 注入 + 上游 shot 提示词 */
    private Map<String, Object> runVideo(ObjectNode graph, JsonNode node, ObjectNode data) {
        String nodeId = node.path("id").asText();
        Map<String, Object> shot = resolveShot(graph, node, data);
        Map<String, Object> cast = collectCast(graph);
        Map<String, Object> inj = buildFrameRequest(shot, cast, data.path("size").asText("1024x576"));
        if (Boolean.TRUE.equals(inj.get("needCast"))) {
            throw new IllegalStateException("先配置 cast：本镜未连任何资产(cast)节点，禁止裸生成视频");
        }
        String firstFrame = data.path("firstFrameUrl").asText("");
        for (JsonNode src : upstream(graph, nodeId, "firstFrame")) {
            String u = src.path("outputs").path("url").asText("");
            if (!u.isBlank()) { firstFrame = u; break; }
        }
        if (firstFrame.isBlank()) firstFrame = strOr(shot.get("startFrameUrl"), "");

        int duration = (int) Math.max(1, Math.round(num(shot.get("duration"), data.path("duration").asDouble(5))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", inj.get("prompt"));
        body.put("numFrames", duration * 24);
        body.put("frameRate", 24);
        body.put("firstFrameUrl", firstFrame);
        body.put("model", data.path("model").asText("magpie"));
        List<String> refs = asStringList(inj.get("refImages"));
        if (!refs.isEmpty()) body.put("refImages", refs);

        ResponseEntity<Map<String, Object>> res = aiController.generateVideo(body).block();
        if (res == null || res.getBody() == null) throw new IllegalStateException("生视频无响应");
        if (!res.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("视频生成失败: " + str(res.getBody().getOrDefault("error", res.getStatusCode())));
        }
        String url = str(res.getBody().get("url"));
        if (url.isBlank()) throw new IllegalStateException("视频生成未返回 url");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("video", url);
        out.put("duration", res.getBody().getOrDefault("duration", duration));
        out.put("firstFrameUrl", firstFrame);
        out.put("clipId", str(shot.get("id")));
        out.put("wiringSheet", inj.get("wiringSheet"));
        return out;
    }

    /** 拼接输出：上游 video 节点的 url 顺序拼接（ffmpeg 归一化后 concat） */
    private Map<String, Object> runRender(ObjectNode graph, JsonNode node, ObjectNode data) {
        List<String> urls = new ArrayList<>();
        // 上游 video 节点按 edge 声明顺序拼接（画布上从左到右连线的顺序即成片顺序）
        for (JsonNode src : upstream(graph, node.path("id").asText(), "clips")) {
            String u = src.path("outputs").path("url").asText("");
            if (!u.isBlank() && !urls.contains(u)) urls.add(u);
        }
        if (urls.isEmpty()) {
            // 兜底：整图扫一遍已完成的 video 节点，按节点顺序拼
            for (JsonNode n : graph.path("nodes")) {
                if (!"video".equals(n.path("type").asText())) continue;
                String u = n.path("outputs").path("url").asText("");
                if (!u.isBlank() && !urls.contains(u)) urls.add(u);
            }
        }
        if (urls.isEmpty()) throw new IllegalStateException("没有可拼接的视频片段：先执行上游视频节点");

        List<String> locals = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String u : urls) {
            String local = resolveMediaToLocal(u);
            if (local == null) missing.add(u); else locals.add(local);
        }
        if (!missing.isEmpty()) throw new IllegalStateException("以下视频地址取不到本地文件: " + missing);

        try {
            Path merged = mediaDirs.getMerged();
            java.nio.file.Files.createDirectories(merged);
            String ts = String.valueOf(System.currentTimeMillis());
            Path work = merged.resolve("tmp-nodegraph-" + ts);
            java.nio.file.Files.createDirectories(work);
            List<String> listLines = new ArrayList<>();
            double expected = 0;
            int i = 0;
            for (String local : locals) {
                i++;
                double dur = probeDuration(Path.of(local));
                if (dur <= 0) dur = 5;
                expected += dur;
                Path norm = work.resolve(String.format("c%03d.mp4", i));
                runProcess(List.of(FFMPEG, "-y", "-i", local,
                        "-vf", "fps=24,scale=1280:720:force_original_aspect_ratio=decrease,"
                                + "pad=1280:720:(ow-iw)/2:(oh-ih)/2",
                        "-an", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                        norm.toString()), 300);
                listLines.add("file '" + norm.toString().replace("\\", "/") + "'");
            }
            Path listFile = work.resolve("list.txt");
            java.nio.file.Files.write(listFile, listLines);
            Path out = merged.resolve("nodegraph-" + ts + ".mp4");
            runProcess(List.of(FFMPEG, "-y", "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-an", out.toString()), 600);
            double actual = probeDuration(out);
            try { deleteRecursively(work); } catch (Exception ignored) {}

            Map<String, Object> o = new LinkedHashMap<>();
            o.put("url", "/media/merged/" + out.getFileName());
            o.put("film", "/media/merged/" + out.getFileName());
            o.put("clips", locals.size());
            o.put("expectedDuration", Math.round(expected * 100) / 100.0);
            o.put("actualDuration", actual);
            o.put("durationMatch", actual > 0 && Math.abs(actual - expected) < 1.0);
            return o;
        } catch (Exception e) {
            throw new RuntimeException("拼接失败: " + e.getMessage(), e);
        }
    }

    /** 取本节点对应的镜头：优先上游 director 输出（按 clipId/shotIndex），否则用节点自带 data */
    private Map<String, Object> resolveShot(ObjectNode graph, JsonNode node, ObjectNode data) {
        String clipId = data.path("clipId").asText("");
        int shotIndex = data.path("shotIndex").asInt(0);
        for (JsonNode src : upstream(graph, node.path("id").asText(), "shot")) {
            List<Map<String, Object>> shots = asMaps(src.path("outputs").path("shots"));
            for (Map<String, Object> s : shots) {
                if (!clipId.isBlank() && clipId.equals(str(s.get("id")))) return s;
            }
            if (shotIndex > 0 && shotIndex <= shots.size()) return shots.get(shotIndex - 1);
            if (!shots.isEmpty()) return shots.get(0);
        }
        // 也支持 director 的 shots handle（连到 prompt 时兜底）
        for (JsonNode src : upstream(graph, node.path("id").asText(), "shots")) {
            List<Map<String, Object>> shots = asMaps(src.path("outputs").path("shots"));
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
            case "keyframe", "video" -> str(outputs.get("url"));
            case "render" -> outputs.get("clips") + " 段";
            case "cast" -> asMaps(outputs.get("characters")).size() + " 角色 / "
                    + asMaps(outputs.get("scenes")).size() + " 场景";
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
        out.put("nodeTypes", List.of("text", "storyboard", "cast", "keyframe", "video", "render"));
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
            for (Map<String, Object> shot : asMaps(n.path("outputs").path("shots"))) {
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
        return sb.toString();
    }

    private String shotsDigest(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : asMaps(node.path("outputs").path("shots"))) {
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

    private void runProcess(List<String> cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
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
