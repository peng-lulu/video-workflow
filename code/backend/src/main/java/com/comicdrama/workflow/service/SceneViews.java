package com.comicdrama.workflow.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景多视角图（借鉴「从大纲到成片」工作流）。
 *
 * 一个场景资产不只一张全景：台账 scenes[].views[] 里存四路机位，
 * 帧图/视频节点按本镜镜别自动挑对应视角作参考图，避免「全景镜用平视图」的空间错位。
 *
 * 镜别 → 视角：
 *   全景 / 远景 / 中远景 → 45°斜俯视（over45）
 *   俯拍 / 顶拍          → 正顶俯视（top）
 *   中景 / 近景 / 特写 / 平视 → 平视（eye）
 *   正反打 / 反打 / 对切 → 正反打（reverse）
 * 其余默认平视。
 */
public final class SceneViews {

    public static final String OVER45 = "over45";
    public static final String TOP = "top";
    public static final String EYE = "eye";
    public static final String REVERSE = "reverse";

    /** 四路机位：id / 名称 / 生图用的机位描述。 */
    public static final List<Map<String, String>> ANGLES = List.of(
            angle(OVER45, "45°斜俯视", "超广角 45 度斜俯视（半鸟瞰），同时看到地面布置与正立面墙体"),
            angle(TOP, "正顶俯视", "正上方垂直俯视（平面图视角），只看地面布置、家具位置与人物走位"),
            angle(EYE, "平视", "人眼高度的正面平视，水平线穿过画面中部，与人物视线齐平"),
            angle(REVERSE, "正反打", "与主机位相反方向的反打平视，看到原来背面的墙、门窗与光位")
    );

    private SceneViews() {
    }

    private static Map<String, String> angle(String id, String label, String prompt) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        m.put("prompt", prompt);
        return m;
    }

    /** 镜别 → 视角 id。 */
    public static String keyForShotType(String shotType) {
        String t = shotType == null ? "" : shotType;
        if (t.contains("正反打") || t.contains("反打") || t.contains("对切") || t.contains("过肩")) return REVERSE;
        if (t.contains("俯") || t.contains("顶")) return TOP;
        if (t.contains("大全") || t.contains("全景") || t.contains("远景") || t.contains("中远景") || t.contains("远景")) {
            return OVER45;
        }
        return EYE;
    }

    public static String labelOf(String key) {
        for (Map<String, String> a : ANGLES) if (a.get("id").equals(key)) return a.get("label");
        return "平视";
    }

    public static String promptOf(String key) {
        for (Map<String, String> a : ANGLES) if (a.get("id").equals(key)) return a.get("prompt");
        return "";
    }

    /** 场景条目的 views[] 里取该视角的图（没有返回空串）。 */
    public static String viewUrl(Map<String, Object> scene, String key) {
        if (scene == null || key == null) return "";
        Object views = scene.get("views");
        if (!(views instanceof List<?> list)) return "";
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            if (!key.equals(String.valueOf(m.get("id")))) continue;
            Object url = m.get("url");
            return url == null ? "" : String.valueOf(url).trim();
        }
        return "";
    }

    /** 台账规范化：补齐四路机位（已有 url 保留，用户改动不被覆盖）。 */
    public static List<Map<String, Object>> normalize(Object raw) {
        List<Map<String, Object>> existing = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    existing.add(copy);
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, String> a : ANGLES) {
            Map<String, Object> found = null;
            for (Map<String, Object> e : existing) {
                if (a.get("id").equals(String.valueOf(e.get("id")))) { found = e; break; }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", a.get("id"));
            item.put("label", a.get("label"));
            item.put("prompt", a.get("prompt"));
            item.put("url", found == null ? "" : String.valueOf(found.getOrDefault("url", "")));
            out.add(item);
        }
        // 用户自建的额外视角保留在后面
        for (Map<String, Object> e : existing) {
            boolean known = ANGLES.stream().anyMatch(a -> a.get("id").equals(String.valueOf(e.get("id"))));
            if (!known) out.add(e);
        }
        return out;
    }
}
