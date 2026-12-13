package com.comicdrama.workflow.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScriptDoctorServiceTest {

    private final ScriptDoctorService doctor = new ScriptDoctorService();

    @Test
    void cleanScript_shouldPass() {
        String script = """
                第1场 内景 咖啡馆 日
                林晚推门进来，手里攥着离婚协议。
                林晚：周深，签字吧。
                周深：你确定？
                第2场 外景 街道 夜
                林晚把协议摔在周深脸上，转身跑开。
                周深：林晚！
                """;
        Map<String, Object> report = doctor.diagnose(script, cast("林晚", "周深"), 0);
        assertEquals("PASS", report.get("verdict"), String.valueOf(report.get("issues")));
        assertEquals(2, ((Map<?, ?>) report.get("stats")).get("scenes"));
    }

    @Test
    void duplicateDialogue_shouldWarn() {
        String script = """
                第1场 内景 客厅 夜
                林晚：你到底想怎么样？
                周深：我不想怎么样。
                林晚：你到底想怎么样？
                """;
        Map<String, Object> report = doctor.diagnose(script, cast("林晚", "周深"), 0);
        assertEquals("WARN", report.get("verdict"));
        assertTrue(hasIssue(report, "dialogue", "台词重复"), String.valueOf(report.get("issues")));
    }

    @Test
    void overlongScript_shouldFailDuration() {
        StringBuilder sb = new StringBuilder("第1场 内景 办公室 日\n");
        for (int i = 0; i < 12; i++) {
            sb.append("林晚：这是一段很长很长的对白，用来测试时长是否可行，不能超过目标。\n");
        }
        Map<String, Object> report = doctor.diagnose(sb.toString(), cast("林晚"), 20);
        assertEquals("FAIL", report.get("verdict"));
        assertTrue(hasIssue(report, "duration", "时长不可行"), String.valueOf(report.get("issues")));
    }

    @Test
    void unknownSpeaker_shouldWarnCharacterDrift() {
        String script = """
                第1场 内景 客厅 夜
                周深：你是谁？
                周深：说话。
                """;
        Map<String, Object> report = doctor.diagnose(script, cast("林晚"), 0);
        assertEquals("WARN", report.get("verdict"));
        assertTrue(hasIssue(report, "character", "人设漂移"), String.valueOf(report.get("issues")));
    }

    @Test
    void placeholderAndEmptyScene_shouldWarnLogic() {
        String script = """
                第1场 内景 客厅 夜
                林晚：【待定】
                第2场 外景 街道 夜
                """;
        Map<String, Object> report = doctor.diagnose(script, List.of(), 0);
        assertEquals("WARN", report.get("verdict"));
        assertTrue(hasIssue(report, "logic", "残留占位符"), String.valueOf(report.get("issues")));
        assertTrue(hasIssue(report, "logic", "空场次"), String.valueOf(report.get("issues")));
    }

    @Test
    void longDialogueRun_shouldWarnPacing() {
        StringBuilder sb = new StringBuilder("第1场 内景 病房 夜\n");
        for (int i = 0; i < 11; i++) {
            sb.append(i % 2 == 0 ? "林晚：" : "周深：").append("第").append(i).append("句对白，内容不同。\n");
        }
        Map<String, Object> report = doctor.diagnose(sb.toString(), cast("林晚", "周深"), 0);
        assertTrue(hasIssue(report, "pacing", "节奏塌陷"), String.valueOf(report.get("issues")));
    }

    private static List<Map<String, Object>> cast(String... names) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : names) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", n);
            c.put("identity", "测试角色");
            out.add(c);
        }
        return out;
    }

    private static boolean hasIssue(Map<String, Object> report, String category, String titlePrefix) {
        Object issues = report.get("issues");
        if (!(issues instanceof List<?> list)) return false;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m
                    && category.equals(String.valueOf(m.get("category")))
                    && String.valueOf(m.get("title")).startsWith(titlePrefix)) {
                return true;
            }
        }
        return false;
    }
}
