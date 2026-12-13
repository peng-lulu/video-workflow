package com.comicdrama.workflow.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-1 道具 / 服装 / 音色自动解析：纯函数，不依赖数据库与模型。
 *
 * 判据来自三清单提取法（人·物·场分离）：
 *   - 能穿在身上/戴在头上的成套服装与配饰 → 服化道清单（costume）
 *   - 音色只从原文描述音质的词推，原文没写必须明确「最小推导」，不编造嗓音
 *   - 手持可搬动物件仍归道具，不能因加服化道而混进服装
 */
class AssetCostumeVoiceTest {

    private static final String STORY = """
            雨腥味钻入鼻腔。陈默披着一件黑色斗篷，站在废弃教堂门口。
            他换上一身玄色劲装，腰间的铜铃轻响。
            林小满穿着白大褂走过来，声音沙哑地说：这里不安全。
            陈默低声说：我知道。他的嗓音清冷，像铁片刮过石面。
            """;

    // ==================== 服装 ====================

    @Test
    void costumes_shouldExtractWearableOutfits() {
        List<String> cs = AssetExtractor.costumes(STORY);
        assertFalse(cs.isEmpty(), "应能抽出服装");
        assertTrue(cs.stream().anyMatch(s -> s.contains("斗篷")), "应含斗篷，实际：" + cs);
        assertTrue(cs.stream().anyMatch(s -> s.contains("白大褂")), "应含白大褂，实际：" + cs);
        assertTrue(cs.size() <= 6, "服装清单应限长，实际：" + cs.size());
    }

    @Test
    void costumes_shouldNotLeakPropsAndScenes() {
        List<String> cs = AssetExtractor.costumes(STORY);
        for (String c : cs) {
            assertFalse(c.contains("教堂"), "场景不得进服装清单：" + c);
            assertFalse(c.contains("铜铃"), "手持道具不得进服装清单：" + c);
        }
    }

    @Test
    void costumes_emptyText_returnsEmpty() {
        assertTrue(AssetExtractor.costumes("").isEmpty());
        assertTrue(AssetExtractor.costumes(null).isEmpty());
    }

    @Test
    void costumeAnchor_shouldCarryMaterialAndConsistencyRule() {
        String a = AssetExtractor.costumeAnchor("斗篷", STORY);
        assertTrue(a.contains("厚重外披"), "斗篷应有材质推导，实际：" + a);
        assertTrue(a.contains("同款同色"), "必须带跨镜头一致性铁律，实际：" + a);

        String armor = AssetExtractor.costumeAnchor("铠甲", STORY);
        assertTrue(armor.contains("札片"), "铠甲应有金属札片推导，实际：" + armor);
    }

    // ==================== 音色 ====================

    @Test
    void voices_shouldExtractTimbreWords() {
        List<String> vs = AssetExtractor.voices(STORY);
        assertTrue(vs.contains("沙哑"), "应识别沙哑，实际：" + vs);
        assertTrue(vs.contains("清冷"), "应识别清冷，实际：" + vs);
    }

    @Test
    void voiceAnchor_shouldBindToCharacterContext() {
        String a = AssetExtractor.voiceAnchor("陈默", STORY);
        assertTrue(a.contains("清冷"), "陈默的上下文有「清冷」，实际：" + a);
        assertFalse(a.contains("沙哑"), "沙哑是林小满的，不得串到陈默，实际：" + a);
    }

    @Test
    void voiceAnchor_withoutDescription_mustSayMinimalInference() {
        String a = AssetExtractor.voiceAnchor("路人甲", "完全无关的一句话。");
        assertTrue(a.contains("最小推导"), "没描述音色必须明说最小推导，实际：" + a);
    }

    // ==================== 台账接线 ====================

    @Test
    void ledger_extract_shouldFillCostumesAndVoiceRef() {
        AssetLedgerService svc = new AssetLedgerService(new ObjectMapper());
        Map<String, Object> ledger = svc.extract(STORY, List.of(), new LinkedHashMap<>(), "电影感");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> costumes = (List<Map<String, Object>>) ledger.get("costumes");
        assertNotNull(costumes, "台账必须有 costumes 清单");
        assertFalse(costumes.isEmpty(), "服化道清单不应为空");
        for (Map<String, Object> c : costumes) {
            assertNotNull(c.get("id"), "服化道条目要有 id");
            assertTrue(String.valueOf(c.get("id")).startsWith("CS"), "服化道 id 前缀应为 CS，实际：" + c.get("id"));
            assertFalse(String.valueOf(c.get("prompt")).isBlank(), "服化道条目要生成资产提示词");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chars = (List<Map<String, Object>>) ledger.get("characters");
        Map<String, Object> chen = chars.stream()
                .filter(c -> "陈默".equals(c.get("name")))
                .findFirst().orElse(null);
        assertNotNull(chen, "应识别出陈默，实际：" + chars);
        assertFalse(String.valueOf(chen.get("voiceRef")).isBlank(), "陈默 voiceRef 应被填上");
        assertTrue(String.valueOf(chen.get("voiceRef")).contains("清冷"),
                "voiceRef 应含清冷，实际：" + chen.get("voiceRef"));
    }

    /** AI 返回的 costumes 是服装资产 schema，要能转成前端用的台账 schema */
    @Test
    void normalizeAiCostumes_shouldMapAssetSchemaToLedgerSchema() {
        AssetLedgerService svc = new AssetLedgerService(new ObjectMapper());
        List<Map<String, Object>> raw = List.of(
                Map.of("name", "玄色劲装", "type", "剧装", "silhouette", "交领右衽收腰长身版型",
                        "primaryColor", "玄色", "material", "黑缎暗纹", "pattern", "胸前金线云纹",
                        "accessorySet", "银色细腰带,铜铃挂饰", "wearer", "陈默"),
                Map.of("name", "白大褂", "type", "职业装", "silhouette", "直筒过膝版型",
                        "primaryColor", "本白", "material", "挺括棉布", "pattern", "无",
                        "accessorySet", "工牌挂绳", "wearer", "林小满"));

        List<Map<String, Object>> out = svc.normalizeAiCostumes(raw, "电影感");

        assertEquals(2, out.size());
        Map<String, Object> first = out.get(0);
        assertEquals("CS01", first.get("id"));
        assertEquals("玄色劲装", first.get("name"));
        assertTrue(String.valueOf(first.get("identity")).contains("黑缎暗纹"), "identity 应带材质，实际：" + first.get("identity"));
        assertTrue(String.valueOf(first.get("identity")).contains("穿着者：陈默"), "identity 应带穿着者，实际：" + first.get("identity"));
        assertEquals("陈默", first.get("wearer"));
        assertTrue(String.valueOf(first.get("prompt")).contains("服化道设定图"), "应生成服化道提示词");
        assertEquals("CS02", out.get(1).get("id"));
    }

    /** 控制器传进来的是 Jackson ArrayNode 而不是 java.util.List，这条路径必须也通 */
    @Test
    void normalizeAiCostumes_shouldAcceptJacksonArrayNode() throws Exception {
        ObjectMapper om = new ObjectMapper();
        AssetLedgerService svc = new AssetLedgerService(om);
        var node = om.readTree("[{\"name\":\"黑色斗篷\",\"type\":\"剧装\",\"silhouette\":\"厚重外披\","
                + "\"primaryColor\":\"黑\",\"material\":\"厚呢\",\"pattern\":\"无\","
                + "\"accessorySet\":\"无\",\"wearer\":\"陈默\"}]");

        List<Map<String, Object>> out = svc.normalizeAiCostumes(node, "电影感");

        assertEquals(1, out.size(), "ArrayNode 入参必须能解析，实际：" + out);
        assertEquals("CS01", out.get(0).get("id"));
        assertTrue(String.valueOf(out.get(0).get("prompt")).contains("服化道设定图"));
    }

    @Test
    void normalizeAiCostumes_shouldIgnoreEmptyAndNonListInput() {
        AssetLedgerService svc = new AssetLedgerService(new ObjectMapper());
        assertTrue(svc.normalizeAiCostumes(null, null).isEmpty());
        assertTrue(svc.normalizeAiCostumes("不是数组", null).isEmpty());
        assertTrue(svc.normalizeAiCostumes(List.of(Map.of("name", "")), null).isEmpty());
    }

    @Test
    void ledger_costumePrompt_shouldBeCostumeBoardNotPropShot() {
        AssetLedgerService svc = new AssetLedgerService(new ObjectMapper());
        Map<String, Object> ledger = svc.extract(STORY, List.of(), new LinkedHashMap<>(), "电影感");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> costumes = (List<Map<String, Object>>) ledger.get("costumes");
        for (Map<String, Object> c : costumes) {
            String p = String.valueOf(c.get("prompt"));
            assertTrue(p.contains("服化道设定图"), "应走服化道模板，实际：" + p);
            assertTrue(p.contains("四格"), "服化道板应为四格，实际：" + p);
        }
    }
}
