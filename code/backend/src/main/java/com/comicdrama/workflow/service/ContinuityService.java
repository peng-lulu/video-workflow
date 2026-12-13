package com.comicdrama.workflow.service;

import com.comicdrama.workflow.dto.ContinuityState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 连续性台账（P0 跨镜状态继承）。
 *
 * 职责：
 *   1. 统一 schema：每镜 continuity = {startState, endState}，八项字段见 {@link ContinuityState}；
 *      输入宽容（对象 / JSON 字符串 / 字段级字符串都收），输出统一为对象。
 *   2. 继承：上一镜 endState 注入本镜 startState（本镜自己填了的字段优先），
 *      并把【起始状态继承】块追加到提示词末尾。
 *   3. 冲突检测：上一镜结束状态 vs 本镜提示词/起始状态逐项比对，产出 continuityWarnings。
 *   4. 道具台账：把 endState 的 propPos 折算成 cast 台账 props[].state 的更新。
 *
 * 设计成纯逻辑（不碰节点图）：图的上下游查找留在 CanvasGraphService。
 */
@Service
public class ContinuityService {

    private final ObjectMapper objectMapper;

    /** 提示词里已有的继承块标记：重跑时先剥离再重写，避免叠加 */
    public static final String BLOCK_HEAD = "【起始状态继承】";

    private static final Pattern EMPTY_HANDS =
            Pattern.compile("双手空|两手空|空着双手|双手空空|手中无物|空手|手里没(有)?东西");
    private static final Pattern HOLD_VERBS =
            Pattern.compile("(手持|拿着|握着|提着|托着|攥着|端着|举着|垂着|拎着|抱着|持|拿|握|提|托|攥|端|举|垂|拎|抱)");

    public ContinuityService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ==================== schema：解析 / 序列化 ====================

    /** 宽容解析：JsonNode（对象或 JSON 字符串）→ ContinuityState；认不出来返回空状态。 */
    public ContinuityState parse(JsonNode raw) {
        if (raw == null || raw.isNull() || raw.isMissingNode()) return new ContinuityState();
        if (raw.isTextual()) {
            String text = raw.asText("").trim();
            if (text.isEmpty()) return new ContinuityState();
            try {
                return parse(objectMapper.readTree(text));
            } catch (Exception e) {
                // 不是 JSON：当成自由文本，落进「场景状态」这一格，不丢用户输入
                ContinuityState s = new ContinuityState();
                s.setSceneState(text);
                return s;
            }
        }
        if (!raw.isObject()) return new ContinuityState();
        ContinuityState s = new ContinuityState();
        s.setCharPos(text(raw, "charPos"));
        s.setPose(text(raw, "pose"));
        s.setFacing(text(raw, "facing"));
        s.setGaze(text(raw, "gaze"));
        s.setHands(parseHands(raw.path("hands")));
        s.setPropPos(parsePropPos(raw.path("propPos")));
        s.setSceneState(text(raw, "sceneState"));
        s.setLighting(text(raw, "lighting"));
        return s;
    }

    /** 宽容解析：Map（画布 JSON 反序列化后的常态）→ ContinuityState。 */
    public ContinuityState parse(Object raw) {
        return parse(objectMapper.valueToTree(raw == null ? objectMapper.createObjectNode() : raw));
    }

    /** 双手：对象 {left,right}、字符串「左手持伞，右手空」、或单值都收。 */
    private ContinuityState.Hands parseHands(JsonNode node) {
        ContinuityState.Hands h = new ContinuityState.Hands();
        if (node == null || node.isNull() || node.isMissingNode()) return h;
        if (node.isObject()) {
            h.setLeft(firstText(node, "left", "左手"));
            h.setRight(firstText(node, "right", "右手"));
            return h;
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) return h;
        for (String part : text.split("[，,；;、\\n]")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (p.contains("左")) h.setLeft(append(h.getLeft(), stripHandMarker(p)));
            else if (p.contains("右")) h.setRight(append(h.getRight(), stripHandMarker(p)));
            else h.setRight(append(h.getRight(), p));  // 没写左右：默认记到右手
        }
        return h;
    }

    private static String stripHandMarker(String s) {
        return s.replaceFirst("^(左手|右手|双手)", "").replaceFirst("^[：:]", "").trim();
    }

    private static String append(String a, String b) {
        if (b == null || b.isBlank()) return a == null ? "" : a;
        if (a == null || a.isBlank()) return b;
        return a + "、" + b;
    }

    /**
     * 道具位置：对象 {伞:{holder,position,direction,damaged}}、
     * 字符串「伞:右手/身前; 怀表:腰间」、或对象里值是字符串都收。
     */
    private Map<String, ContinuityState.PropState> parsePropPos(JsonNode node) {
        Map<String, ContinuityState.PropState> out = new LinkedHashMap<>();
        if (node == null || node.isNull() || node.isMissingNode()) return out;
        if (node.isTextual()) {
            for (String seg : node.asText("").split("[；;\\n]")) {
                String s = seg.trim();
                if (s.isEmpty()) continue;
                String[] kv = s.split("[：:]", 2);
                String name = kv[0].trim();
                String desc = kv.length > 1 ? kv[1].trim() : "";
                if (name.isEmpty()) continue;
                out.put(name, propFromDesc(desc));
            }
            return out;
        }
        if (!node.isObject()) return out;
        node.fields().forEachRemaining(e -> {
            String name = e.getKey() == null ? "" : e.getKey().trim();
            if (name.isEmpty()) return;
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) return;
            if (v.isObject()) {
                ContinuityState.PropState st = new ContinuityState.PropState();
                st.setHolder(firstText(v, "holder", "持有人"));
                st.setPosition(firstText(v, "position", "位置"));
                st.setDirection(firstText(v, "direction", "朝向"));
                st.setDamaged(firstText(v, "damaged", "损坏"));
                out.put(name, st);
            } else {
                out.put(name, propFromDesc(v.asText("").trim()));
            }
        });
        return out;
    }

    /** 「右手/身前/朝下」→ holder=右手 position=身前 direction=朝下 */
    private ContinuityState.PropState propFromDesc(String desc) {
        ContinuityState.PropState st = new ContinuityState.PropState();
        if (desc == null || desc.isBlank()) return st;
        String[] parts = desc.split("[/｜|]");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.isEmpty()) continue;
            switch (i) {
                case 0 -> st.setHolder(p);
                case 1 -> st.setPosition(p);
                case 2 -> st.setDirection(p);
                default -> st.setDamaged(append(st.getDamaged(), p));
            }
        }
        return st;
    }

    /** ContinuityState → 统一 schema 对象（八项字段齐全，缺的给空串/空对象）。 */
    public ObjectNode toJson(ContinuityState s) {
        ContinuityState v = s == null ? new ContinuityState() : s;
        ObjectNode n = objectMapper.createObjectNode();
        n.put("charPos", v.getCharPos());
        n.put("pose", v.getPose());
        n.put("facing", v.getFacing());
        n.put("gaze", v.getGaze());
        ObjectNode hands = n.putObject("hands");
        hands.put("left", v.getHands() == null ? "" : v.getHands().getLeft());
        hands.put("right", v.getHands() == null ? "" : v.getHands().getRight());
        ObjectNode props = n.putObject("propPos");
        if (v.getPropPos() != null) {
            v.getPropPos().forEach((name, st) -> {
                ObjectNode p = props.putObject(name);
                p.put("holder", st == null ? "" : st.getHolder());
                p.put("position", st == null ? "" : st.getPosition());
                p.put("direction", st == null ? "" : st.getDirection());
                p.put("damaged", st == null ? "" : st.getDamaged());
            });
        }
        n.put("sceneState", v.getSceneState());
        n.put("lighting", v.getLighting());
        return n;
    }

    /**
     * 一镜的 continuity 块（startState + endState）。
     * 兼容三种历史写法：{startState,endState}、只给一个状态对象、JSON 字符串。
     */
    public Map<String, ContinuityState> states(Map<String, Object> shot) {
        Map<String, ContinuityState> out = new LinkedHashMap<>();
        out.put("startState", new ContinuityState());
        out.put("endState", new ContinuityState());
        if (shot == null) return out;
        Object raw = shot.get("continuity");
        if (raw == null) return out;
        JsonNode node = objectMapper.valueToTree(raw);
        if (node.isTextual()) {
            try {
                node = objectMapper.readTree(node.asText(""));
            } catch (Exception e) {
                node = objectMapper.createObjectNode();
            }
        }
        if (!node.isObject()) return out;
        boolean structured = node.has("startState") || node.has("endState");
        if (structured) {
            out.put("startState", parse(node.path("startState")));
            out.put("endState", parse(node.path("endState")));
        } else {
            // 只给了一个状态：当作结束状态（起始状态由上一镜继承）
            out.put("endState", parse(node));
        }
        return out;
    }

    // ==================== 继承 + 冲突检测 ====================

    /**
     * 继承结果：注入后的提示词、规范化 continuity、继承块原文、冲突警告。
     */
    public static class Inheritance {
        private String prompt = "";
        private ObjectNode continuity;
        private String block = "";
        private String prevShotId = "";
        private boolean inherited;
        private final List<String> warnings = new ArrayList<>();

        public String getPrompt() { return prompt; }
        public ObjectNode getContinuity() { return continuity; }
        public String getBlock() { return block; }
        public String getPrevShotId() { return prevShotId; }
        public boolean isInherited() { return inherited; }
        public List<String> getWarnings() { return warnings; }
    }

    /**
     * 把上一镜的 endState 注入本镜：返回新提示词 + 规范化 continuity + 冲突警告。
     * 本镜自己填了的 startState 字段优先（人工核对过的值不被覆盖）。
     *
     * @param shot     本镜（不被修改，内部复制）
     * @param prevShot 同分镜的上一镜，可为 null（首镜）
     */
    public Inheritance inherit(Map<String, Object> shot, Map<String, Object> prevShot) {
        Map<String, Object> cur = shot == null ? new LinkedHashMap<>() : shot;
        Map<String, ContinuityState> mine = states(cur);
        ContinuityState ownStart = mine.get("startState");
        ContinuityState end = mine.get("endState");

        Inheritance r = new Inheritance();
        ContinuityState start = ownStart.copy();
        if (prevShot != null) {
            Map<String, ContinuityState> prev = states(prevShot);
            ContinuityState prevEnd = prev.get("endState");
            r.prevShotId = String.valueOf(prevShot.getOrDefault("id", ""));
            if (!prevEnd.isEmpty()) {
                // 逐项继承：本镜空着的字段才用上一镜的结束状态补
                mergeMissing(start, prevEnd);
                r.inherited = !start.isEmpty();
                // 冲突检测要用「本镜原始 startState」和「上一镜 endState」比，不能用合并后的
                r.warnings.addAll(detectConflicts(prevEnd, ownStart, String.valueOf(cur.getOrDefault("prompt", ""))));
            }
        }
        r.block = renderBlock(start, r.prevShotId);
        r.prompt = appendBlock(String.valueOf(cur.getOrDefault("prompt", "")), r.block);

        ObjectNode cont = objectMapper.createObjectNode();
        cont.set("startState", toJson(start));
        cont.set("endState", toJson(end));
        r.continuity = cont;
        return r;
    }

    /**
     * 叠加：top 里非空的字段覆盖 base（节点卡片上手填的 continuity 优先于上游镜）。
     * 与 mergeMissing 相反，这里 top 赢。
     */
    public ContinuityState overlay(ContinuityState base, ContinuityState top) {
        if (top == null || top.isEmpty()) return base == null ? new ContinuityState() : base.copy();
        ContinuityState out = base == null ? new ContinuityState() : base.copy();
        if (!blank(top.getCharPos())) out.setCharPos(top.getCharPos());
        if (!blank(top.getPose())) out.setPose(top.getPose());
        if (!blank(top.getFacing())) out.setFacing(top.getFacing());
        if (!blank(top.getGaze())) out.setGaze(top.getGaze());
        if (top.getHands() != null) {
            if (!blank(top.getHands().getLeft())) out.getHands().setLeft(top.getHands().getLeft());
            if (!blank(top.getHands().getRight())) out.getHands().setRight(top.getHands().getRight());
        }
        if (top.getPropPos() != null) {
            top.getPropPos().forEach((name, st) -> {
                if (st == null || st.isEmpty()) return;
                ContinuityState.PropState mine = out.getPropPos().computeIfAbsent(name,
                        k -> new ContinuityState.PropState());
                if (!blank(st.getHolder())) mine.setHolder(st.getHolder());
                if (!blank(st.getPosition())) mine.setPosition(st.getPosition());
                if (!blank(st.getDirection())) mine.setDirection(st.getDirection());
                if (!blank(st.getDamaged())) mine.setDamaged(st.getDamaged());
            });
        }
        if (!blank(top.getSceneState())) out.setSceneState(top.getSceneState());
        if (!blank(top.getLighting())) out.setLighting(top.getLighting());
        return out;
    }

    /** 一镜 continuity 的 {startState, endState} → 可回写的普通 Map（节点 data 用）。 */
    public Map<String, Object> toMap(ObjectNode continuity) {
        return objectMapper.convertValue(continuity, Map.class);
    }

    /** 本镜空着的字段用上一镜的结束状态补（已有值不覆盖）。 */
    private void mergeMissing(ContinuityState target, ContinuityState prev) {
        if (blank(target.getCharPos())) target.setCharPos(prev.getCharPos());
        if (blank(target.getPose())) target.setPose(prev.getPose());
        if (blank(target.getFacing())) target.setFacing(prev.getFacing());
        if (blank(target.getGaze())) target.setGaze(prev.getGaze());
        ContinuityState.Hands th = target.getHands();
        ContinuityState.Hands ph = prev.getHands();
        if (ph != null) {
            if (blank(th.getLeft())) th.setLeft(ph.getLeft());
            if (blank(th.getRight())) th.setRight(ph.getRight());
        }
        if (prev.getPropPos() != null) {
            prev.getPropPos().forEach((name, st) -> {
                ContinuityState.PropState mine = target.getPropPos().get(name);
                if (mine == null || mine.isEmpty()) {
                    target.getPropPos().put(name, st == null ? new ContinuityState.PropState() : st.copy());
                } else {
                    if (blank(mine.getHolder())) mine.setHolder(st.getHolder());
                    if (blank(mine.getPosition())) mine.setPosition(st.getPosition());
                    if (blank(mine.getDirection())) mine.setDirection(st.getDirection());
                    if (blank(mine.getDamaged())) mine.setDamaged(st.getDamaged());
                }
            });
        }
        if (blank(target.getSceneState())) target.setSceneState(prev.getSceneState());
        if (blank(target.getLighting())) target.setLighting(prev.getLighting());
    }

    /**
     * 冲突检测（逐项可核对）：
     *   a) 本镜手填的 startState 与上一镜 endState 同项不一致；
     *   b) 上一镜结束「手持道具」而本镜提示词写「双手空/空手」；
     *   c) 上一镜某手持有 X，本镜提示词却在另一只手里写 X（换手）；
     *   d) 上一镜道具持有人是某只手，本镜提示词写到另一只手拿它。
     */
    public List<String> detectConflicts(ContinuityState prevEnd, ContinuityState ownStart, String prompt) {
        List<String> out = new ArrayList<>();
        if (prevEnd == null || prevEnd.isEmpty()) return out;
        String p = prompt == null ? "" : prompt;

        // a) 逐项：本镜 startState 与上一镜 endState 冲突
        if (ownStart != null && !ownStart.isEmpty()) {
            Map<String, String> prevFlat = prevEnd.flat();
            ownStart.flat().forEach((key, value) -> {
                String prev = prevFlat.get(key);
                if (prev != null && !prev.isBlank() && !similar(prev, value)) {
                    out.add("起始状态冲突：" + label(key) + " 上一镜结束「" + prev + "」→ 本镜起始「" + value + "」");
                }
            });
        }

        // b) 空手矛盾
        ContinuityState.Hands h = prevEnd.getHands();
        boolean holdsSomething = h != null && (!blank(h.getLeft()) || !blank(h.getRight()));
        if (holdsSomething && EMPTY_HANDS.matcher(p).find()) {
            out.add("手部冲突：上一镜结束「" + handsText(h) + "」，本镜提示词写「双手空」");
        }

        // c) 换手：上一镜右手持 X，本镜提示词写「左手…X」
        if (h != null) {
            checkHandSwap(out, p, "右", h.getRight(), "左");
            checkHandSwap(out, p, "左", h.getLeft(), "右");
        }

        // d) 道具持有人冲突
        if (prevEnd.getPropPos() != null) {
            prevEnd.getPropPos().forEach((name, st) -> {
                if (st == null || blank(st.getHolder())) return;
                String other = st.getHolder().contains("左") ? "右" : st.getHolder().contains("右") ? "左" : "";
                if (other.isEmpty()) return;
                if (near(p, other + "手", name, 8)) {
                    out.add("道具冲突：上一镜「" + name + "」在" + st.getHolder()
                            + "，本镜提示词写「" + other + "手」拿它");
                }
            });
        }
        return out;
    }

    private void checkHandSwap(List<String> out, String prompt, String prevSide, String prevHand, String otherSide) {
        String item = itemOf(prevHand);
        if (item.isBlank()) return;
        if (near(prompt, otherSide + "手", item, 8)) {
            out.add("手部冲突：上一镜" + prevSide + "手持「" + item + "」，本镜提示词写「" + otherSide + "手」拿它");
        }
    }

    /** 从「右手持伞」里取道具名「伞」 */
    private String itemOf(String hand) {
        if (blank(hand)) return "";
        String s = hand.trim();
        Matcher m = HOLD_VERBS.matcher(s);
        while (m.find()) s = s.replace(m.group(), "");
        s = s.replaceAll("[，,。；;\\s]", "");
        // 去掉方位词，留纯道具名
        s = s.replaceAll("^(向|朝|往)?(上|下|前|后|左|右|内|外)", "");
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    /** keyword 后 window 个字内出现 target */
    private static boolean near(String text, String keyword, String target, int window) {
        if (text == null || target == null || target.isBlank()) return false;
        int from = 0;
        while (true) {
            int i = text.indexOf(keyword, from);
            if (i < 0) return false;
            int end = Math.min(text.length(), i + keyword.length() + window);
            if (text.substring(i + keyword.length(), end).contains(target)) return true;
            from = i + keyword.length();
        }
    }

    /** 同一项的两个描述是否实质相同（包含关系即视为一致，避免「半蹲」vs「半蹲，肩前倾」误报） */
    private static boolean similar(String a, String b) {
        String x = a.replaceAll("\\s", ""), y = b.replaceAll("\\s", "");
        return x.equals(y) || x.contains(y) || y.contains(x);
    }

    private String handsText(ContinuityState.Hands h) {
        List<String> parts = new ArrayList<>();
        if (!blank(h.getLeft())) parts.add("左手" + h.getLeft());
        if (!blank(h.getRight())) parts.add("右手" + h.getRight());
        return parts.isEmpty() ? "双手空" : String.join("，", parts);
    }

    private static String label(String key) {
        if (key.startsWith("propPos.")) return "道具「" + key.substring("propPos.".length()) + "」";
        return switch (key) {
            case "charPos" -> "站位";
            case "pose" -> "姿态";
            case "facing" -> "朝向";
            case "gaze" -> "视线";
            case "hands.left" -> "左手";
            case "hands.right" -> "右手";
            case "sceneState" -> "场景状态";
            case "lighting" -> "光线";
            default -> key;
        };
    }

    // ==================== 提示词块 ====================

    /** 起始状态 → 提示词片段（八项逐条列出，空的项不写）。 */
    public String renderBlock(ContinuityState start, String prevShotId) {
        if (start == null || start.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        b.append("\n").append(BLOCK_HEAD).append("（承接上一镜")
                .append(blank(prevShotId) ? "" : " " + prevShotId)
                .append(" 的结束状态，本镜必须从这一刻开始，不得重置人物姿态/持物/场景状态）\n");
        line(b, "站位", start.getCharPos());
        line(b, "姿态", start.getPose());
        line(b, "朝向", start.getFacing());
        line(b, "视线", start.getGaze());
        ContinuityState.Hands h = start.getHands();
        if (h != null && (!blank(h.getLeft()) || !blank(h.getRight()))) {
            List<String> parts = new ArrayList<>();
            parts.add("左手" + (blank(h.getLeft()) ? "空" : h.getLeft()));
            parts.add("右手" + (blank(h.getRight()) ? "空" : h.getRight()));
            line(b, "双手", String.join("，", parts));
        }
        if (start.getPropPos() != null && !start.getPropPos().isEmpty()) {
            List<String> parts = new ArrayList<>();
            start.getPropPos().forEach((name, st) -> {
                if (st == null || st.isEmpty()) return;
                List<String> sub = new ArrayList<>();
                if (!blank(st.getHolder())) sub.add("持有人 " + st.getHolder());
                if (!blank(st.getPosition())) sub.add("位置 " + st.getPosition());
                if (!blank(st.getDirection())) sub.add("朝向 " + st.getDirection());
                if (!blank(st.getDamaged())) sub.add("状态 " + st.getDamaged());
                parts.add(name + "（" + String.join("；", sub) + "）");
            });
            if (!parts.isEmpty()) line(b, "道具", String.join("；", parts));
        }
        line(b, "场景状态", start.getSceneState());
        line(b, "光线", start.getLighting());
        return b.toString();
    }

    private static void line(StringBuilder b, String label, String value) {
        if (blank(value)) return;
        b.append("- ").append(label).append("：").append(value.trim()).append("\n");
    }

    /** 追加继承块：先剥掉旧的【起始状态继承】段，避免重跑叠加。 */
    public String appendBlock(String prompt, String block) {
        String base = stripBlock(prompt);
        if (block == null || block.isBlank()) return base;
        return (base + block).trim();
    }

    /** 去掉提示词里已有的【起始状态继承】段（到下一个【xxx】或文末为止）。 */
    public String stripBlock(String prompt) {
        if (prompt == null) return "";
        int i = prompt.indexOf(BLOCK_HEAD);
        if (i < 0) return prompt.trim();
        int j = prompt.indexOf('【', i + BLOCK_HEAD.length());
        String head = prompt.substring(0, i);
        String tail = j < 0 ? "" : prompt.substring(j);
        return (head + tail).trim();
    }

    public boolean hasBlock(String prompt) {
        return prompt != null && prompt.contains(BLOCK_HEAD);
    }

    // ==================== 道具台账联动 ====================

    /**
     * endState 的 propPos → cast 台账 props[].state 的更新项。
     * 只回写非空字段（持有人/位置/朝向/损坏），没写的保持台账原值。
     */
    public List<Map<String, Object>> propStateUpdates(ContinuityState end) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (end == null || end.getPropPos() == null) return out;
        end.getPropPos().forEach((name, st) -> {
            if (st == null || st.isEmpty()) return;
            Map<String, Object> state = new LinkedHashMap<>();
            if (!blank(st.getHolder())) state.put("holder", st.getHolder());
            if (!blank(st.getPosition())) state.put("position", st.getPosition());
            if (!blank(st.getDirection())) state.put("direction", st.getDirection());
            if (!blank(st.getDamaged())) state.put("damaged", st.getDamaged());
            if (state.isEmpty()) return;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("state", state);
            out.add(item);
        });
        return out;
    }

    // ==================== 小工具 ====================

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) return "";
        if (v.isValueNode()) return v.asText("");
        return v.toString();
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String f : fields) {
            String v = text(node, f);
            if (!blank(v)) return v;
        }
        return "";
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
