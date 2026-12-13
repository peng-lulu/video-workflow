package com.comicdrama.workflow.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewPlannerTest {

    private static Map<String, Object> shot(String id, int duration) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", "镜" + id);
        m.put("duration", duration);
        return m;
    }

    @Test
    void allImagesReady_shouldBeReadyWithTotalDuration() {
        Map<String, String> images = Map.of("a", "/media/x/a.png", "b", "/media/x/b.png");
        Map<String, Object> plan = PreviewPlanner.plan(
                List.of(shot("a", 3), shot("b", 4)), images, 6);
        assertEquals(2, plan.get("shotCount"));
        assertEquals(2, plan.get("readyCount"));
        assertEquals(7, plan.get("totalDuration"));
        assertTrue((Boolean) plan.get("ready"));
        assertEquals(12, plan.get("fps"));
    }

    @Test
    void missingImage_shouldBeListedAndNotReady() {
        Map<String, String> images = Map.of("a", "/media/x/a.png");
        Map<String, Object> plan = PreviewPlanner.plan(
                List.of(shot("a", 3), shot("b", 4)), images, 6);
        assertEquals(1, plan.get("readyCount"));
        assertEquals(List.of("镜b"), plan.get("missing"));
        assertEquals(3, plan.get("totalDuration"));
        assertFalse((Boolean) plan.get("ready"));
    }

    @Test
    void maxShots_shouldTruncateAndClampDurations() {
        Map<String, String> images = Map.of("a", "/media/x/a.png", "b", "/media/x/b.png");
        Map<String, Object> plan = PreviewPlanner.plan(
                List.of(shot("a", 99), shot("b", 0), shot("c", 5)), images, 2);
        assertEquals(2, plan.get("shotCount"));
        List<?> rows = (List<?>) plan.get("shots");
        assertEquals(10, ((Map<?, ?>) rows.get(0)).get("duration"));
        assertEquals(1, ((Map<?, ?>) rows.get(1)).get("duration"));
    }

    @Test
    void emptyShots_shouldNotBeReady() {
        Map<String, Object> plan = PreviewPlanner.plan(List.of(), Map.of(), 6);
        assertEquals(0, plan.get("shotCount"));
        assertFalse((Boolean) plan.get("ready"));
    }
}
