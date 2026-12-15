package com.comicdrama.workflow.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 资产台账服务（老李资产体系：三清单 → 资产提示词 → 台账）。
 *
 * 一条资产的完整形态（人物 / 场景 / 道具统一）：
 *   {id, name, identity(身份锚点), appearance(外观), prompt(资产提示词), cardUrl(参考图), locked}
 * 场景额外保留 anchor / lighting 两个字段（空间锚点 + 光线），identity = anchor + lighting。
 *
 * 资产提示词按老李模板三段式拼装：身份锚点 + 外观 + 风格 token，
 * 并把该资产类型的图面纪律（人物四格板单一面部锚点、场景五宫格无人空镜、道具单体静物无手）
 * 一并写进正文，提示词可直接投喂生图接口。
 */
@Service
public class AssetLedgerService {

    private static final Logger log = LoggerFactory.getLogger(AssetLedgerService.class);

    private final ObjectMapper objectMapper;
    private volatile JsonNode styleTokens;

    /** 12-14 标准化：资产提示词正文走模板（canvas_asset_card.txt），代码只提供类型差异参数 */
    private final com.comicdrama.workflow.canvas.capability.NodePromptBuilder promptBuilder;

    @Autowired
    public AssetLedgerService(ObjectMapper objectMapper,
                             com.comicdrama.workflow.canvas.capability.NodePromptBuilder promptBuilder) {
        this.objectMapper = objectMapper;
        this.promptBuilder = promptBuilder;
    }

    /** 兼容旧构造（单元测试用）：自建一个带模板服务的构建器 */
    public AssetLedgerService(ObjectMapper objectMapper) {
        this(objectMapper, new com.comicdrama.workflow.canvas.capability.NodePromptBuilder(
                new PromptTemplateService()));
    }

    // ==================== 台账规范化 ====================

    /**
     * 规范化台账：补 id / identity / appearance / prompt / cardUrl / locked，按名称去重合并。
     * 兼容旧字段：场景 anchorUrl、道具 imageUrl 会折叠进 cardUrl；已填的 prompt 不覆盖（用户编辑优先）。
     */
    /**
     * 规则提取的准入判定（2026-14 标准方案，不是黑名单）。
     *
     * <p>规则来源（RULE）的条目只有满足「词形像资产名」才允许自动落库：
     * 长度 2-6 字、不含动词残片、不是泛称/方位残片。低置信的应由调用方放进 candidates 等人工确认。
     * 人写条目（HUMAN）与 AI 高置信条目不受此限。
     */
    private static boolean isNoiseEntry(String name) {
        if (name == null || name.isBlank()) return true;
        if (name.length() > 6) return true;                     // 规则抓的长短语基本都是残句
        // 泛称（人称代词/群体词/职务词）不是具体资产
        if (GENERIC_TERMS.contains(name)) return true;
        // 动词残片结尾（「金角崩溃」「人闻味」「僧拄杖」）
        if (name.endsWith("崩溃") || name.endsWith("闻味") || name.endsWith("拄杖")
                || name.endsWith("清扫") || name.endsWith("街道") || name.endsWith("井台")
                || name.endsWith("村口") || name.endsWith("草垛") || name.endsWith("土墙")) {
            return true;
        }
        // 以方位/助词开头（「子村长」「版银角」）
        if (name.startsWith("子村") || name.startsWith("版银") || name.startsWith("帚")) return true;
        return false;
    }

    /** 泛称词表（语义类别，不是碎片黑名单） */
    private static final java.util.Set<String> GENERIC_TERMS = java.util.Set.of(
            "村民", "大家", "众人", "群众", "路人", "客人", "人们", "对方", "自己",
            "工作人员", "领导", "师傅", "专家", "工具", "物品", "设备", "材料", "东西",
            "优秀志愿者", "荣誉村民", "志愿服务", "志愿者", "书", "笔", "灯", "灯笼", "眼镜",
            "油灯", "手机", "屋顶", "帚", "扫街", "优秀");

    public Map<String, Object> normalize(Map<String, Object> cast, String style) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("characters", normalizeList(AssetExtractor.KIND_CHARACTER, asMaps(cast, "characters"), "CH", style));
        out.put("scenes", normalizeList(AssetExtractor.KIND_SCENE, asMaps(cast, "scenes"), "SC", style));
        out.put("props", normalizeList(AssetExtractor.KIND_PROP, asMaps(cast, "props"), "PR", style));
        // 服化道（P1-1）：成套服装/配饰单独成清单，可被多个角色引用，换装不复制条目
        out.put("costumes", normalizeList(AssetExtractor.KIND_COSTUME, asMaps(cast, "costumes"), "CS", style));
        return out;
    }

    private List<Map<String, Object>> normalizeList(String kind, List<Map<String, Object>> items,
                                                    String prefix, String style) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        Set<String> ids = new LinkedHashSet<>();
        int seq = 0;
        for (Map<String, Object> raw : items) {
            String name = str(raw.get("name")).trim();
            if (name.isEmpty()) continue;
            seq++;
            Map<String, Object> it = byName.get(name);
            if (it == null) {
                it = new LinkedHashMap<>(raw);
                // 先落 raw，再覆盖：id 要过冲突分配，name 用去重后的写法
                it.put("id", allocId(prefix, str(raw.get("id")).trim(), ids, seq));
                it.put("name", name);
                byName.put(name, it);
            } else {
                for (Map.Entry<String, Object> e : raw.entrySet()) {
                    String v = str(e.getValue()).trim();
                    if (v.isEmpty() || "null".equals(v)) continue;
                    String old = str(it.get(e.getKey())).trim();
                    if (old.isEmpty() || "null".equals(old)) it.put(e.getKey(), e.getValue());
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> it : byName.values()) {
            if (AssetExtractor.KIND_SCENE.equals(kind)) {
                // 多视角场景图：四路机位（45°斜俯视/正顶俯视/平视/正反打），帧图/视频按镜别取用
                it.put("views", SceneViews.normalize(it.get("views")));
                String anchor = str(it.get("anchor")).trim();
                String lighting = str(it.get("lighting")).trim();
                if (str(it.get("identity")).isBlank()) it.put("identity", joinNonBlank(anchor, lighting));
            }
            if (AssetExtractor.KIND_CHARACTER.equals(kind)) {
                // 年龄段变体（童年/少年/老年…）与音色绑定：缺省补空，已有内容原样保留
                it.put("ageVariants", it.get("ageVariants") instanceof List<?> l ? l : new ArrayList<>());
                it.putIfAbsent("voiceRef", "");
            }
            if (AssetExtractor.KIND_PROP.equals(kind)) {
                // 道具台账带状态：持有人 / 位置 / 朝向 / 损坏（由连续性 endState 回写更新）
                Map<String, Object> state = new LinkedHashMap<>();
                Object raw = it.get("state");
                if (raw instanceof Map<?, ?> m) {
                    for (Map.Entry<?, ?> e : m.entrySet()) state.put(String.valueOf(e.getKey()), e.getValue());
                }
                for (String k : new String[]{"holder", "position", "direction", "damaged"}) {
                    Object v = state.get(k);
                    state.put(k, v == null ? "" : String.valueOf(v));
                }
                it.put("state", state);
            }
            String identity = str(it.get("identity")).trim();
            String appearance = str(it.get("appearance")).trim();
            if (appearance.isEmpty()) appearance = defaultAppearance(kind, str(it.get("name")));
            it.put("identity", identity);
            it.put("appearance", appearance);
            String card = str(it.get("cardUrl")).trim();
            if (card.isEmpty()) card = str(it.get("anchorUrl")).trim();
            if (card.isEmpty()) card = str(it.get("imageUrl")).trim();
            it.put("cardUrl", card);
            it.putIfAbsent("locked", Boolean.TRUE);
            if (str(it.get("prompt")).trim().isEmpty()) it.put("prompt", buildAssetPrompt(kind, it, styleToken(style)));
            // 12-14 标准方案：准入判定只针对「规则来源」的条目
            // origin = HUMAN（用户加的）/ AI（模型提的高置信）→ 一律保留
            // origin = RULE 或缺失（规则抓来的）→ 过准入，不合格就丢弃
            String origin = str(it.get("origin")).trim().toUpperCase(Locale.ROOT);
            String nm = str(it.get("name")).trim();
            if (!"HUMAN".equals(origin) && !"AI".equals(origin) && isNoiseEntry(nm)) {
                log.info("[asset-ledger] 丢弃规则碎片条目：{}（{}）", nm, kind);
                continue;
            }
            if (origin.isBlank()) it.put("origin", "RULE");
            out.add(it);
        }
        return out;
    }

    private String allocId(String prefix, String wanted, Set<String> ids, int seq) {
        String id = wanted;
        if (id.isEmpty() || "null".equals(id) || ids.contains(id)) {
            // 12-14 铁律：id 分配后永不重排 —— 新条目取「当前最大号 +1」，而不是按 seq 顺序填
            // （按 seq 填会导致删除中间条目后，后面所有条目 id 集体前移，下游引用全漂）
            int n = seq;
            for (String used : ids) {
                if (used != null && used.startsWith(prefix)) {
                    try {
                        n = Math.max(n, Integer.parseInt(used.substring(prefix.length())) + 1);
                    } catch (NumberFormatException ignore) {
                        // 非标准编号（历史脏 id）不影响分配
                    }
                }
            }
            id = prefix + String.format("%02d", n);
            while (ids.contains(id)) id = prefix + String.format("%02d", ++n);
        }
        ids.add(id);
        return id;
    }

    // ==================== 三清单提取 ====================

    /**
     * 从剧情 / 分镜文本提取三清单并合并进既有台账：
     *   - 已有条目：只补空字段（identity / anchor / lighting），已编辑的 prompt 与 cardUrl 一律保留；
     *   - 新条目：生成身份锚点与资产提示词，cardUrl 留空、locked=true。
     */
    public Map<String, Object> extract(String story, List<Map<String, Object>> shots,
                                       Map<String, Object> existing, String style) {
        Map<String, Object> base = normalize(existing, style);
        String text = ((story == null ? "" : story) + "\n" + shotText(shots)).trim();
        if (text.isEmpty()) return base;

        List<Map<String, Object>> chars = new ArrayList<>(asMaps(base, "characters"));
        List<Map<String, Object>> scenes = new ArrayList<>(asMaps(base, "scenes"));
        List<Map<String, Object>> props = new ArrayList<>(asMaps(base, "props"));

        for (String name : AssetExtractor.characters(text)) {
            Map<String, Object> ex = findByName(chars, name);
            String anchor = AssetExtractor.characterAnchor(name, text);
            if (ex == null) {
                chars.add(newItem("CH", chars.size() + 1, name, anchor, "", ""));
            } else if (str(ex.get("identity")).isBlank()) {
                ex.put("identity", anchor);
                ex.put("prompt", "");
            }
        }

        List<String> sceneNames = new ArrayList<>();
        for (Map<String, Object> sc : scenes) sceneNames.add(str(sc.get("name")));
        for (String name : AssetExtractor.scenes(text)) {
            Map<String, Object> ex = findByName(scenes, name);
            // 「旧书店」让位给已有的「旧书店柜台区」：同名不同写的场景不重复建条目
            if (ex == null && overlapsAny(name, sceneNames)) continue;
            if (!sceneNames.contains(name)) sceneNames.add(name);
            String anchor = AssetExtractor.sceneAnchor(name, text);
            String lighting = AssetExtractor.sceneLighting(name, text);
            if (ex == null) {
                scenes.add(newItem("SC", scenes.size() + 1, name, joinNonBlank(anchor, lighting), anchor, lighting));
            } else {
                if (str(ex.get("anchor")).isBlank()) ex.put("anchor", anchor);
                if (str(ex.get("lighting")).isBlank()) ex.put("lighting", lighting);
                if (str(ex.get("identity")).isBlank()) {
                    ex.put("identity", joinNonBlank(str(ex.get("anchor")), str(ex.get("lighting"))));
                    ex.put("prompt", "");
                }
            }
        }

        for (String name : AssetExtractor.props(text, sceneNames)) {
            Map<String, Object> ex = findByName(props, name);
            String anchor = AssetExtractor.propAnchor(name, text);
            if (ex == null) {
                props.add(newItem("PR", props.size() + 1, name, anchor, "", ""));
            } else if (str(ex.get("identity")).isBlank()) {
                ex.put("identity", anchor);
                ex.put("prompt", "");
            }
        }

        // 服化道（P1-1）：成套服装/配饰单独成清单
        List<Map<String, Object>> costumes = new ArrayList<>(asMaps(base, "costumes"));
        for (String name : AssetExtractor.costumes(text)) {
            Map<String, Object> ex = findByName(costumes, name);
            String anchor = AssetExtractor.costumeAnchor(name, text);
            if (ex == null) {
                costumes.add(newItem("CS", costumes.size() + 1, name, anchor, "", ""));
            } else if (str(ex.get("identity")).isBlank()) {
                ex.put("identity", anchor);
                ex.put("prompt", "");
            }
        }

        // 音色（P1-1）：写进角色的 voiceRef；原文没写就明确「最小推导」，不编造嗓音
        for (Map<String, Object> ch : chars) {
            String nm = str(ch.get("name"));
            if (nm.isEmpty() || !text.contains(nm)) continue;
            if (str(ch.get("voiceRef")).isBlank()) {
                ch.put("voiceRef", AssetExtractor.voiceAnchor(nm, text));
            }
        }

        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("characters", chars);
        raw.put("scenes", scenes);
        raw.put("props", props);
        raw.put("costumes", costumes);
        return normalize(raw, style);
    }

    private Map<String, Object> newItem(String prefix, int seq, String name, String identity,
                                        String anchor, String lighting) {
        Map<String, Object> it = new LinkedHashMap<>();
        it.put("id", prefix + String.format("%02d", seq));
        it.put("name", name);
        it.put("identity", identity);
        it.put("prompt", "");
        it.put("cardUrl", "");
        it.put("locked", Boolean.TRUE);
        // 12-14：来源标记（AI / HUMAN / RULE）——准入判定与审计都靠它
        it.put("origin", "RULE");
        it.put("confidence", 0.5);
        if (!anchor.isEmpty()) it.put("anchor", anchor);
        if (!lighting.isEmpty()) it.put("lighting", lighting);
        return it;
    }

    private String shotText(List<Map<String, Object>> shots) {
        if (shots == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : shots) {
            sb.append(str(s.get("prompt"))).append("。");
            sb.append(str(s.get("action"))).append("。");
            sb.append(str(s.get("name"))).append("。");
        }
        return sb.toString();
    }

    // ==================== 资产提示词（老李模板） ====================

    /**
     * 各资产类型的「版式纪律 + 负向约束」（数据，不是提示词正文）。
     * 12-14 标准化：正文走模板 canvas_asset_card.txt，这里只提供类型差异参数。
     */
    private static final Map<String, String[]> ASSET_LAYOUT = Map.of(
            AssetExtractor.KIND_CHARACTER, new String[]{
                    "16:9 横版单张四格纯图板（面部特写 + 无脸正面 / 90°侧面 / 背面全身，全图共 4 格，不设独立大图、不得出现第 5 格），50mm 等效无畸变。"
                            + "单一面部锚点：全图只允许一张可辨识的脸且必须落在面部特写格；其余三格无脸（无面部细节）、头部完整入画；三格全身完整到鞋（头顶至鞋）。",
                    "fifth panel, different face, duplicate front view, extra character, text watermark, mosaic, headless"},
            AssetExtractor.KIND_SCENE, new String[]{
                    "16:9 五宫格场景拼接图（左 2/3 室内无剖面高角全景 + 右 1/3 纵向四格：正面 / 背面 / 左侧 / 右侧，全图共 5 格，不多不少），50mm 等效无畸变，统一摄影参数。"
                            + "纯场景无人空镜，禁止人物 / 人影 / 动物入画；固定物方位与数量跨图一致，不得增删移位。",
                    "person, human silhouette, animal, extra panel, warped perspective, text watermark"},
            AssetExtractor.KIND_COSTUME, new String[]{
                    "服化道设定图：16:9 横版四格服装板（正面平铺 + 背面平铺 + 45° 立体穿着态 + 材质细节特写），同一套服装的四格必须是同一件，配饰齐全不遗漏。"
                            + "无人物、无脸、无手（平铺态与穿着态均用无头人台或空中悬垂）；四格配色/纹样/配饰数量必须一致；不得出现第二套服装。",
                    "person, face, human hand, second outfit, inconsistent pattern, text watermark"},
            AssetExtractor.KIND_PROP, new String[]{
                    "16:9 横版纯净单体静物图，全画幅仅此一件，45° 轻俯或水平平拍居中。"
                            + "纯中性哑光单色背景；禁止人物、手、肢体、剪影、倒影中的手与手持展示；不拆分四宫格。",
                    "human hand, person, silhouette, duplicate view, fifth panel, text watermark"});

    private static String assetKindLabel(String kind) {
        if (AssetExtractor.KIND_CHARACTER.equals(kind)) return "角色";
        if (AssetExtractor.KIND_SCENE.equals(kind)) return "场景";
        if (AssetExtractor.KIND_COSTUME.equals(kind)) return "服化道";
        return "道具";
    }

    /**
     * 资产提示词 = 模板 + 参数（身份锚点 / 外观 / 风格 token / 该类型版式纪律）。
     * 正文不再在代码里拼；改版式只改 ASSET_LAYOUT 或模板文件。
     */
    public String buildAssetPrompt(String kind, Map<String, Object> item, String token) {
        String name = str(item.get("name"));
        String identity = str(item.get("identity")).trim();
        String appearance = str(item.get("appearance")).trim();
        if (identity.isEmpty()) identity = "待补（按剧情补：外观 / 材质 / 锚点）";
        String[] layout = ASSET_LAYOUT.getOrDefault(kind, ASSET_LAYOUT.get(AssetExtractor.KIND_PROP));
        return promptBuilder.build("canvas_asset_card",
                "为这个资产生成资产卡图像提示词（会作为下游帧图/视频的参考图锚点）。",
                name,
                "【" + assetKindLabel(kind) + "锚点】" + identity
                        + (appearance.isBlank() ? "" : "\n【外观】" + appearance),
                "",
                Map.of(
                        "asset_kind", assetKindLabel(kind),
                        "asset_name", name,
                        "asset_anchor", identity,
                        "asset_appearance", appearance,
                        "style", token,
                        "layout_rules", layout[0],
                        "negative", layout[1]));
    }

    /**
     * AI 提取返回的 costumes 原始条目（name/type/silhouette/primaryColor/material/pattern/accessorySet/wearer）
     * → 台账条目（id/identity/appearance/prompt/cardUrl/locked）。
     * 前端只管展示与出图，不需要知道两套 schema 的差别。
     */
    public List<Map<String, Object>> normalizeAiCostumes(Object raw, String style) {
        List<Map<String, Object>> out = new ArrayList<>();
        // 入参既可能是 Java List，也可能是 Jackson 的 ArrayNode（控制器直接传 JsonNode 时）——必须都吃
        Object listObj = raw;
        if (raw instanceof com.fasterxml.jackson.databind.JsonNode node && node.isArray()) {
            listObj = objectMapper.convertValue(node, List.class);
        }
        if (!(listObj instanceof List<?> list)) return out;
        String token = styleToken(style);
        int seq = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            String name = str(m.get("name")).trim();
            if (name.isEmpty() || "null".equals(name)) continue;
            seq++;
            List<String> parts = new ArrayList<>();
            String type = str(m.get("type")).trim();
            if (!type.isEmpty() && !"null".equals(type)) parts.add("「" + type + "」");
            String silhouette = str(m.get("silhouette")).trim();
            if (!silhouette.isEmpty() && !"null".equals(silhouette)) parts.add(silhouette);
            String primaryColor = str(m.get("primaryColor")).trim();
            if (!primaryColor.isEmpty() && !"null".equals(primaryColor)) parts.add("主色 " + primaryColor);
            String material = str(m.get("material")).trim();
            if (!material.isEmpty() && !"null".equals(material)) parts.add("材质：" + material);
            String pattern = str(m.get("pattern")).trim();
            if (!pattern.isEmpty() && !"null".equals(pattern) && !"无".equals(pattern)) parts.add("纹样：" + pattern);
            String accessorySet = str(m.get("accessorySet")).trim();
            if (!accessorySet.isEmpty() && !"null".equals(accessorySet) && !"无".equals(accessorySet))
                parts.add("配饰：" + accessorySet);
            String wearer = str(m.get("wearer")).trim();
            if (!wearer.isEmpty() && !"null".equals(wearer)) parts.add("穿着者：" + wearer);
            if (parts.isEmpty()) parts.add("（原文未描述服装细节，按名称最小推导）");

            Map<String, Object> it = newItem("CS", seq, name, String.join("；", parts), "", "");
            if (!wearer.isEmpty() && !"null".equals(wearer)) it.put("wearer", wearer);
            it.put("appearance", defaultAppearance(AssetExtractor.KIND_COSTUME, name));
            it.put("prompt", buildAssetPrompt(AssetExtractor.KIND_COSTUME, it, token));
            out.add(it);
        }
        return out;
    }

    private String defaultAppearance(String kind, String name) {
        return switch (kind) {
            case AssetExtractor.KIND_CHARACTER ->
                    "在身份锚点基础上补全年龄感、体态与肤色；锚点里的发型 / 服装 / 瞳色不得改动";
            case AssetExtractor.KIND_SCENE ->
                    "空间尺度与材质按空间锚点还原；固定物方位、数量与光线方向不得增删移位";
            case AssetExtractor.KIND_COSTUME ->
                    "版型与材质按服化道锚点还原；配色、纹样、配饰数量跨镜头不得改动";
            default -> "尺寸参考人物手掌，保证跨镜头一致；材质、配色与磨损见身份锚点";
        };
    }

    /** 风格 token：优先复用后端 style_tokens.json（与视频提示词润化同一套风格库） */
    public String styleToken(String style) {
        JsonNode styles = loadStyleTokens();
        String want = style == null ? "" : style.trim();
        if (!want.isEmpty()) {
            for (JsonNode s : styles) {
                String label = s.path("label").asText("");
                if (!label.isEmpty() && (want.contains(label) || label.contains(want))) {
                    return s.path("styleToken").asText("");
                }
            }
            String keyword = want.contains("水墨") ? "chinese-ink"
                    : (want.contains("3D") || want.contains("三维")) ? "3d-anime"
                    : (want.contains("2D") || want.contains("动漫") || want.contains("漫画")) ? "2d-anime"
                    : want.contains("赛博") ? "cyberpunk"
                    : want.contains("武侠") ? "wuxia-epic" : "";
            if (!keyword.isEmpty()) {
                for (JsonNode s : styles) {
                    if (keyword.equals(s.path("id").asText())) return s.path("styleToken").asText("");
                }
            }
        }
        for (JsonNode s : styles) {
            if ("cinematic-real".equals(s.path("id").asText())) return s.path("styleToken").asText("");
        }
        return "写实电影质感，真实材质纹理，物理光影，自然磨损，不出现 CG 感与塑料感";
    }

    /**
     * 画风库（style_tokens.json 的 8 种风格）：[{id,label,styleToken,scenes}]。
     * 画布新建/生成前的风格选择、以及参考图提取风格时的候选，都读这一份。
     */
    public List<Map<String, Object>> styleCatalog() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode s : loadStyleTokens()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.path("id").asText(""));
            m.put("label", s.path("label").asText(""));
            m.put("token", s.path("styleToken").asText(""));
            m.put("scenes", objectMapper.convertValue(s.path("scenes"), List.class));
            out.add(m);
        }
        return out;
    }

    /** 按 id 或 label 取风格条目（找不到返回 null）。 */
    public Map<String, Object> styleById(String idOrLabel) {
        String want = idOrLabel == null ? "" : idOrLabel.trim();
        if (want.isEmpty()) return null;
        for (Map<String, Object> s : styleCatalog()) {
            String id = str(s.get("id"));
            String label = str(s.get("label"));
            if (want.equals(id) || want.equals(label) || label.contains(want) || want.contains(label)) return s;
        }
        return null;
    }

    private JsonNode loadStyleTokens() {
        JsonNode cached = styleTokens;
        if (cached != null) return cached;
        try (InputStream is = getClass().getResourceAsStream("/style_tokens.json")) {
            if (is != null) {
                cached = objectMapper.readTree(is).path("styles");
                if (cached.isArray()) {
                    styleTokens = cached;
                    return cached;
                }
            }
        } catch (Exception e) {
            log.warn("[asset-ledger] style_tokens.json 读取失败: {}", e.getMessage());
        }
        return objectMapper.createArrayNode();
    }

    // ==================== 工具 ====================

    public List<Map<String, Object>> asMaps(Map<String, Object> cast, String key) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object o = cast == null ? null : cast.get(key);
        if (o instanceof List<?> l) {
            for (Object x : l) if (x instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) copy.put(String.valueOf(e.getKey()), e.getValue());
                out.add(copy);
            }
        }
        return out;
    }

    /** 场景名判重：包含关系，或最长公共子串 ≥3（「雨夜旧书店」≈「旧书店内阅读区」）。 */
    private static boolean overlapsAny(String name, List<String> names) {
        for (String n : names) {
            if (n.isBlank()) continue;
            if (n.contains(name) || name.contains(n)) return true;
            if (commonRun(name, n) >= 3) return true;
        }
        return false;
    }

    private static int commonRun(String a, String b) {
        int best = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = 0; j < b.length(); j++) {
                int k = 0;
                while (i + k < a.length() && j + k < b.length() && a.charAt(i + k) == b.charAt(j + k)) k++;
                best = Math.max(best, k);
            }
        }
        return best;
    }

    private Map<String, Object> findByName(List<Map<String, Object>> list, String name) {
        for (Map<String, Object> m : list) if (name.equals(str(m.get("name")))) return m;
        return null;
    }

    private static String joinNonBlank(String a, String b) {
        String x = a == null ? "" : a.trim();
        String y = b == null ? "" : b.trim();
        if (x.isEmpty()) return y;
        if (y.isEmpty()) return x;
        return x + "；" + y;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
