package com.comicdrama.workflow.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 多视角场景图：镜别 → 机位映射 + 台账规范化（四路机位补齐、已有 url 不丢）。 */
class SceneViewsTest {

    @Test
    void shotTypeMapsToExpectedAngle() {
        assertEquals(SceneViews.OVER45, SceneViews.keyForShotType("全景"));
        assertEquals(SceneViews.OVER45, SceneViews.keyForShotType("中远景"));
        assertEquals(SceneViews.OVER45, SceneViews.keyForShotType("远景"));
        assertEquals(SceneViews.TOP, SceneViews.keyForShotType("俯拍"));
        assertEquals(SceneViews.TOP, SceneViews.keyForShotType("正顶俯视"));
        assertEquals(SceneViews.EYE, SceneViews.keyForShotType("近景"));
        assertEquals(SceneViews.EYE, SceneViews.keyForShotType("平视"));
        assertEquals(SceneViews.EYE, SceneViews.keyForShotType("特写"));
        assertEquals(SceneViews.REVERSE, SceneViews.keyForShotType("正反打"));
        assertEquals(SceneViews.REVERSE, SceneViews.keyForShotType("过肩反打"));
        // 没写镜别时默认平视
        assertEquals(SceneViews.EYE, SceneViews.keyForShotType(""));
        assertEquals(SceneViews.EYE, SceneViews.keyForShotType(null));
    }

    @Test
    void normalizeKeepsExistingUrlsAndFillsFourAngles() {
        List<Map<String, Object>> views = SceneViews.normalize(List.of(
                Map.of("id", "over45", "url", "/media/doubao/a.png"),
                Map.of("id", "custom", "label", "水下仰视", "url", "/media/doubao/b.png")));
        assertEquals(4 + 1, views.size());
        assertEquals("/media/doubao/a.png", SceneViews.viewUrl(Map.of("views", views), "over45"));
        assertEquals("", SceneViews.viewUrl(Map.of("views", views), "top"));
        // 用户自建机位保留
        assertEquals("/media/doubao/b.png", SceneViews.viewUrl(Map.of("views", views), "custom"));
        assertEquals("平视", SceneViews.labelOf("eye"));
    }
}
