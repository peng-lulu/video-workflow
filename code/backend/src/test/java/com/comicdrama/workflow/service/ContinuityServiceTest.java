package com.comicdrama.workflow.service;

import com.comicdrama.workflow.dto.ContinuityState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 连续性台账（P0 跨镜状态继承）单元测试：不依赖数据库与模型。
 * 覆盖：schema 宽容解析、上一镜 endState → 本镜 startState 继承、冲突检测、道具状态回写。
 */
class ContinuityServiceTest {

    private final ContinuityService svc = new ContinuityService(new ObjectMapper());

    private Map<String, Object> shot(String id, Map<String, Object> continuity, String prompt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        if (continuity != null) m.put("continuity", continuity);
        m.put("prompt", prompt == null ? "" : prompt);
        return m;
    }

    private Map<String, Object> state(String pose, String left, String right) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("pose", pose);
        s.put("hands", Map.of("left", left, "right", right));
        return s;
    }

    /** 对象 / JSON 字符串 / 只给一个状态，都统一成 {startState, endState}。 */
    @Test
    void parsesObjectJsonStringAndSingleState() {
        Map<String, Object> s1 = Map.of("continuity", Map.of("startState", Map.of(), "endState", state("半蹲", "空", "持伞")));
        assertFalse(svc.states(s1).get("endState").isEmpty());
        assertEquals("半蹲", svc.states(s1).get("endState").getPose());

        Map<String, Object> s2 = Map.of("continuity", "{\"endState\":{\"pose\":\"站立\"}}");
        assertEquals("站立", svc.states(s2).get("endState").getPose());

        // 只给一个状态对象 → 当作结束状态
        Map<String, Object> s3 = Map.of("continuity", state("前倾", "", "提灯"));
        assertEquals("前倾", svc.states(s3).get("endState").getPose());
        assertTrue(svc.states(s3).get("startState").isEmpty());
    }

    /** 镜 N 起始状态默认继承镜 N-1 结束状态，并注入提示词。 */
    @Test
    void inheritsPreviousEndStateIntoPrompt() {
        Map<String, Object> prev = shot("S01_C01", Map.of("endState", state("半蹲", "空", "持伞")), "");
        Map<String, Object> cur = shot("S01_C02", null, "他抬头看钟");
        ContinuityService.Inheritance inh = svc.inherit(cur, prev);

        assertTrue(inh.isInherited());
        assertEquals("S01_C01", inh.getPrevShotId());
        assertEquals("半蹲", svc.states(Map.of("continuity", inh.getContinuity())).get("startState").getPose());
        assertTrue(inh.getPrompt().contains(ContinuityService.BLOCK_HEAD));
        assertTrue(inh.getPrompt().contains("姿态：半蹲"));
        assertTrue(inh.getPrompt().contains("右手持伞"));
        assertTrue(inh.getPrompt().startsWith("他抬头看钟"));
        assertTrue(inh.getWarnings().isEmpty());
    }

    /** 首镜不继承；重复继承不叠加块。 */
    @Test
    void firstShotAndIdempotentBlock() {
        Map<String, Object> cur = shot("S01_C01", null, "开场");
        assertFalse(svc.inherit(cur, null).isInherited());

        Map<String, Object> prev = shot("S01_C01", Map.of("endState", state("半蹲", "", "持伞")), "");
        Map<String, Object> second = shot("S01_C02", null, "抬头");
        String once = svc.inherit(second, prev).getPrompt();
        second.put("prompt", once);
        String twice = svc.inherit(second, prev).getPrompt();
        assertEquals(once, twice);
        assertEquals(1, twice.split("【起始状态继承】", -1).length - 1);
    }

    /** 冲突：上一镜结束「右手持伞」，本镜提示词写「双手空」。 */
    @Test
    void warnsWhenPromptContradictsHands() {
        Map<String, Object> prev = shot("S01_C01", Map.of("endState", state("半蹲", "空", "持伞")), "");
        Map<String, Object> cur = shot("S01_C02", null, "他站起身，双手空，看向巷口");
        List<String> warnings = svc.inherit(cur, prev).getWarnings();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("手部冲突")), warnings.toString());
    }

    /** 冲突：本镜手填的起始状态与上一镜结束状态逐项不一致。 */
    @Test
    void warnsWhenOwnStartStateDiffers() {
        Map<String, Object> prev = shot("S01_C01", Map.of("endState", state("半蹲", "", "持伞")), "");
        Map<String, Object> cur = shot("S01_C02", Map.of("startState", Map.of("pose", "站立")), "抬头");
        List<String> warnings = svc.inherit(cur, prev).getWarnings();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("起始状态冲突") && w.contains("姿态")), warnings.toString());
    }

    /** 道具状态：endState.propPos → 台账 props[].state 的更新项。 */
    @Test
    void propStateUpdatesFromEndState() {
        Map<String, Object> cont = Map.of("endState", Map.of(
                "propPos", Map.of("油纸伞", Map.of("holder", "左手", "position", "肩后", "damaged", "伞骨断"))));
        ContinuityState end = svc.states(shot("S01_C02", cont, "")).get("endState");
        List<Map<String, Object>> updates = svc.propStateUpdates(end);
        assertEquals(1, updates.size());
        assertEquals("油纸伞", updates.get(0).get("name"));
        @SuppressWarnings("unchecked")
        Map<String, Object> st = (Map<String, Object>) updates.get(0).get("state");
        assertEquals("左手", st.get("holder"));
        assertEquals("肩后", st.get("position"));
        assertEquals("伞骨断", st.get("damaged"));
    }

    /** propPos 文本写法「伞:右手/身前」与对象写法互通。 */
    @Test
    void propPosTextAndObjectAreEquivalent() {
        ContinuityState fromText = svc.parse(new ObjectMapper().createObjectNode()
                .put("propPos", "伞:右手/身前; 怀表:腰间"));
        assertEquals("右手", fromText.getPropPos().get("伞").getHolder());
        assertEquals("身前", fromText.getPropPos().get("伞").getPosition());
        assertEquals("腰间", fromText.getPropPos().get("怀表").getHolder());
    }
}
