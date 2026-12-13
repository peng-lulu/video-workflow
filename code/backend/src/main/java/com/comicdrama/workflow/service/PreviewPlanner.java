package com.comicdrama.workflow.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能预演的纯规划器：分镜 + 已出的低清帧图 → 预演片段计划。
 *
 * <p>只做确定性的算术与状态判定（不碰 IO），方便单测；真正的生图和拼接在
 * {@link CanvasGraphService#runPreview} 里完成。</p>
 */
public final class PreviewPlanner {

    public static final int DEFAULT_MAX_SHOTS = 6;
    public static final int PREVIEW_WIDTH = 854;
    public static final int PREVIEW_HEIGHT = 480;
    public static final int PREVIEW_FPS = 12;

    private PreviewPlanner() {}

    /**
     * @param shots       分镜列表（每项至少 id/name/duration/prompt）
     * @param imageByShot 镜 id → 低清帧图 URL（生成失败的镜可缺席）
     * @param maxShots    最多预演几镜（按分镜顺序截断）
     */
    public static Map<String, Object> plan(List<Map<String, Object>> shots,
                                           Map<String, String> imageByShot,
                                           int maxShots) {
        int limit = Math.max(1, Math.min(12, maxShots <= 0 ? DEFAULT_MAX_SHOTS : maxShots));
        List<Map<String, Object>> planned = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        int total = 0;
        int index = 0;
        for (Map<String, Object> shot : shots) {
            if (index >= limit) break;
            index++;
            String clipId = str(shot.get("id"));
            String name = strOr(shot.get("name"), clipId.isBlank() ? "镜" + index : clipId);
            int duration = clampDuration(num(shot.get("duration"), 5));
            String image = imageByShot == null ? "" : strOr(imageByShot.get(clipId), "");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", index);
            row.put("clipId", clipId);
            row.put("name", name);
            row.put("duration", duration);
            row.put("imageUrl", image);
            row.put("status", image.isBlank() ? "missing" : "ready");
            if (image.isBlank()) missing.add(name);
            else total += duration;
            planned.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shots", planned);
        out.put("shotCount", planned.size());
        out.put("readyCount", planned.size() - missing.size());
        out.put("missing", missing);
        out.put("totalDuration", total);
        out.put("fps", PREVIEW_FPS);
        out.put("width", PREVIEW_WIDTH);
        out.put("height", PREVIEW_HEIGHT);
        out.put("ready", !planned.isEmpty() && missing.isEmpty());
        return out;
    }

    static int clampDuration(int d) {
        return Math.max(1, Math.min(10, d));
    }

    static int num(Object v, int def) {
        if (v == null) return def;
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(v)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    static String strOr(Object v, String def) {
        String s = str(v);
        return s.isBlank() ? def : s;
    }
}
