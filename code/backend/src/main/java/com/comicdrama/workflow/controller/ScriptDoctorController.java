package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.service.ScriptDoctorService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 剧本医生：无状态体检接口，剧本正文 → PASS/WARN/FAIL 清单 + 修改建议。
 *
 * <p>无状态是刻意的：故事创作页在保存前就能体检，画布入口也能复用同一套规则。</p>
 */
@RestController
@RequestMapping("/api/script-doctor")
public class ScriptDoctorController {

    private final ScriptDoctorService doctor;

    public ScriptDoctorController(ScriptDoctorService doctor) {
        this.doctor = doctor;
    }

    /**
     * body: {script, duration?, cast?}
     * cast 兼容两种形态：[{name, identity}] 或 {characters: [...]}。
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> diagnose(@RequestBody Map<String, Object> req) {
        String script = req.get("script") == null ? "" : String.valueOf(req.get("script"));
        if (script.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "script 不能为空"));
        }
        int duration = intOr(req.get("duration"), 0);
        List<Map<String, Object>> cast = castOf(req.get("cast"));
        Map<String, Object> report = doctor.diagnose(script, cast, duration);
        report.put("targetDuration", duration);
        return ResponseEntity.ok(report);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castOf(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object list = raw;
        if (raw instanceof Map<?, ?> m) {
            list = m.get("characters");
        }
        if (list instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static int intOr(Object v, int def) {
        if (v == null) return def;
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(v)));
        } catch (Exception e) {
            return def;
        }
    }

    /** 给前端/其他控制器复用的响应壳（保持字段稳定）。 */
    public static Map<String, Object> summarize(Map<String, Object> report) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verdict", report.get("verdict"));
        out.put("summary", report.get("summary"));
        out.put("issues", report.get("issues"));
        return out;
    }
}
