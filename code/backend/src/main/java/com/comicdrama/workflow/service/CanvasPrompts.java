package com.comicdrama.workflow.service;

import com.comicdrama.workflow.controller.CanvasProjectController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 画布 v2 节点画布的提示词与结构化输出（C2/C3 复用，节点执行器与旧卡片流入口共用）。
 *
 * 为什么单独一个类：老李 director 的提示词模板 + 「模型散文 → shots 结构」的兜底修复
 * 既服务于 POST /{id}/generate-story（卡片流），也服务于节点画布里的
 * storyboard 节点执行（CanvasGraphService.runDirector）。写两份必然漂移，所以抽出来。
 */
final class CanvasPrompts {

    private CanvasPrompts() {}

    /** 老李 director 方法论：skill 原文前 6000 字；缺失时用内置兜底 */
    static String loadDirectorMethodology() {
        return CanvasProjectController.readDirectorSkill();
    }

    /**
     * 导演提示词。chIds/scIds 非空时把「已锁台账编号」塞进去，模型只能引用既有 id；
     * brief 是右侧对话面板写回的补充要求（例如「镜2 改成长镜头」）。
     */
    static String buildDirectorPrompt(String story, String director, int targetDuration, int maxShots,
                                      int minShots, String aspectLock, String styleLock, boolean withAudio,
                                      List<String> chIds, List<String> scIds, String brief) {
        StringBuilder locked = new StringBuilder();
        if (chIds != null && !chIds.isEmpty()) {
            locked.append("\n- 角色台账已锁定，只能用这些 id：").append(String.join("、", chIds))
                    .append("（不得新增角色、不得改编号）\n");
        }
        if (scIds != null && !scIds.isEmpty()) {
            locked.append("- 场景台账已锁定，只能用这些 id：").append(String.join("、", scIds))
                    .append("（不得新增场景、不得改编号）\n");
        }

        return "你是漫剧导演（遵循以下导演方法论），先立 cast 台账再出分镜。\n\n【语言锁】"
                + "思考与输出全部使用简体中文，禁止其他语言。\n\n"
                + "【导演方法论】\n"
                + (isBlank(director)
                        ? "一镜一个完整动作；景别要有节奏；慢、小、自然的动作最出效果；禁相邻同姿态复读；先锁角色与场景资产编号再写分镜。"
                        : director)
                + "\n\n【锁台账（已锁定，生成内容不得偏离）】\n"
                + "- 总时长：" + targetDuration + "s（各镜 duration 之和必须落在 ±15% 内）\n"
                + "- 画幅：" + aspectLock + "\n"
                + "- 镜数：" + minShots + "-" + maxShots + " 镜（不得少于 " + minShots + " 镜）\n"
                + "- 风格：" + styleLock + "\n"
                + "- 音轨：" + (withAudio ? "有（需要声音设计）" : "无")
                + locked
                + (isBlank(brief) ? "" : "\n- 本轮补充要求（优先级最高，必须体现）：" + brief.trim() + "\n")
                + "\n【硬规则·一致性（违反即不合格）】\n"
                + "- 先在 characters 里立角色台账：每人 id 用 CH01/CH02…，identity 写死发型/发色/服装/瞳色等可视特征（20-40字）。\n"
                + "- 再在 scenes 里立场景锚点：id 用 SC01/SC02…，anchor 写固定物+光源+站位，lighting 写光线方向色温。\n"
                + "- 每镜必须填 characterIds（出场角色的 id 数组，非空）与 sceneId（该镜场景 id），只能引用台账里已存在的 id。\n"
                + "- 同一角色跨镜 identity 描述必须一致，不得凭空换装改发型。\n"
                + "- 每镜必须填 continuity.endState（结束状态），八项逐项写：charPos 站位 / pose 姿态 / facing 朝向 / "
                + "gaze 视线 / hands{left,right} 双手持物 / propPos 道具位置 / sceneState 场景状态 / lighting 光线；"
                + "下一镜的 startState 必须承接上一镜 endState，不得无故重置（换手、放下道具都要在提示词里写清楚）。\n"
                + "\n【硬规则·动态与景别（违反即不合格）】\n"
                + "- 每镜必须有一个 action 动词短语（抬头/攥紧/转身/后退/伸手/推门…），禁止只写静态画面或纯表情。\n"
                + "- 每镜必须写 cameraMove（推近/拉远/摇镜/横移/跟拍/升/降，单一方向+幅度），禁止只写「固定」。\n"
                + "- 景别必须多样：相邻两镜不得同景别；每 3 镜至少 1 个中景或更宽（中景/中远景/全景），不得连续特写。\n"
                + "- 动作要「慢、小、自然」，一镜只含一个完整主动作，禁复合物理动作。\n"
                + "\n【输出】只输出一个 JSON 对象（不要代码块、不要任何解释文字），结构严格为："
                + "{\"characters\":[{\"id\":\"CH01\",\"name\":\"\",\"identity\":\"\",\"cardUrl\":\"\"}],"
                + "\"scenes\":[{\"id\":\"SC01\",\"name\":\"\",\"anchor\":\"\",\"lighting\":\"\",\"anchorUrl\":\"\"}],"
                + "\"shots\":[{\"shotType\":\"特写|近景|中景|中远景|全景\",\"duration\":整数4-15,"
                + "\"coreIntent\":\"核心意图4-8字\",\"prompt\":\"画面描述60-120字，含主体/动作/场景/光线/运镜\","
                + "\"action\":\"动作动词短语\",\"cameraMove\":\"运镜方向+幅度\","
                + "\"characterIds\":[\"CH01\"],\"sceneId\":\"SC01\",\"sound\":\"声音设计\","
                + "\"dialogue\":\"台词（无则空串）\",\"lens\":\"如35mm\","
                + "\"continuity\":{\"startState\":{\"charPos\":\"\",\"pose\":\"\",\"facing\":\"\",\"gaze\":\"\","
                + "\"hands\":{\"left\":\"\",\"right\":\"\"},\"propPos\":{\"道具名\":{\"holder\":\"\",\"position\":\"\","
                + "\"direction\":\"\",\"damaged\":\"\"}},\"sceneState\":\"\",\"lighting\":\"\"},"
                + "\"endState\":{同上八项}}}]}\n"
                + "\n【一句话剧情】\n" + story;
    }

    /**
     * 分镜两段式·第一段：只出「镜纲」（镜号/景别/时长/意图/角色/场景），
     * 不写长 prompt、不写 continuity —— 输出短、不会被网关截断。
     */
    static String buildShotOutlinePrompt(String story, int minShots, int maxShots, int targetDuration,
                                         String aspectLock, String styleLock, List<String> chIds, List<String> scIds) {
        StringBuilder locked = new StringBuilder();
        if (!chIds.isEmpty()) locked.append("- 角色 id（必须引用）：").append(String.join("、", chIds)).append("\n");
        if (!scIds.isEmpty()) locked.append("- 场景 id（必须引用）：").append(String.join("、", scIds)).append("\n");
        return "你是漫剧导演。先出镜纲（不要写画面描述，那是下一步的事）。\n\n"
                + "【锁台账】\n"
                + "- 总时长：" + targetDuration + "s（各镜 duration 之和落在 ±15% 内）\n"
                + "- 画幅：" + aspectLock + "\n"
                + "- 镜数：" + minShots + "-" + maxShots + " 镜（不得少于 " + minShots + " 镜）\n"
                + "- 风格：" + styleLock + "\n"
                + locked
                + "\n【输出】只输出一个 JSON 对象，不要代码块、不要解释文字：\n"
                + "{\"shots\":[{\"id\":\"S01_C01\",\"name\":\"镜名4-8字\",\"shotType\":\"特写|近景|中景|中远景|全景\","
                + "\"duration\":整数4-15,\"coreIntent\":\"核心意图4-8字\",\"action\":\"动作动词短语\","
                + "\"cameraMove\":\"运镜方向+幅度\",\"characterIds\":[\"CH01\"],\"sceneId\":\"SC01\","
                + "\"dialogue\":\"台词（无则空串）\",\"sound\":\"声音设计\",\"lens\":\"如35mm\"}]}\n"
                + "每个镜头的 prompt 字段留空（下一步统一补写）。\n"
                + "\n【一句话剧情】\n" + story;
    }

    /** 从模型散文里抠出第一个 JSON 数组（续写分镜用；容忍 ```json 包裹与前后废话） */
    static JsonNode parseJsonArray(ObjectMapper objectMapper, String raw) throws Exception {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("模型返回空");
        String t = raw.trim()
                .replaceAll("(?s)^```[a-zA-Z]*\\s*", "")
                .replaceAll("(?s)\\s*```$", "")
                .trim();
        int a = t.indexOf('['), b = t.lastIndexOf(']');
        if (a < 0 || b <= a) throw new IllegalArgumentException("未找到 JSON 数组：" + tail(t, 120));
        return objectMapper.readTree(t.substring(a, b + 1));
    }

    /** 从模型散文里抠出第一个 JSON 对象（容忍 ```json 包裹与前后废话） */
    static JsonNode parseJsonObject(ObjectMapper objectMapper, String raw) throws Exception {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("模型返回空");
        String t = raw.trim()
                .replaceAll("(?s)^```[a-zA-Z]*\\s*", "")
                .replaceAll("(?s)\\s*```$", "")
                .trim();
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a < 0 || b <= a) throw new IllegalArgumentException("未找到 JSON 对象：" + tail(t, 120));
        return objectMapper.readTree(t.substring(a, b + 1));
    }

    /**
     * 导演模型输出 → shots 列表（节点画布 storyboard 节点的 outputs）。
     * 兜底修复：castRefs 非法时回落全台账、sceneId 非法时回落首个、镜数不足记录质检问题，
     * 保证下游 keyframe/video 节点连上后一定有参考图可注入（C3 禁止裸生成）。
     */
    static Map<String, Object> shotsFromModel(ObjectMapper objectMapper, JsonNode model,
                                              List<Map<String, Object>> characters,
                                              List<Map<String, Object>> scenes,
                                              int maxShots, int minShots, int targetDuration) {
        List<String> characterIds = new ArrayList<>();
        for (Map<String, Object> c : characters) {
            Object id = c.get("id");
            if (id != null && !String.valueOf(id).isBlank()) characterIds.add(String.valueOf(id));
        }
        List<String> sceneIds = new ArrayList<>();
        for (Map<String, Object> s : scenes) {
            Object id = s.get("id");
            if (id != null && !String.valueOf(id).isBlank()) sceneIds.add(String.valueOf(id));
        }

        List<Map<String, Object>> shots = new ArrayList<>();
        List<Map<String, Object>> issues = new ArrayList<>();
        int idx = 0;
        String prevShotType = "";
        for (JsonNode s : model.path("shots")) {
            if (idx >= maxShots) break;
            idx++;

            List<String> refs = new ArrayList<>();
            for (JsonNode cid : s.path("characterIds")) {
                String v = cid.asText("").trim();
                if (characterIds.contains(v) && !refs.contains(v)) refs.add(v);
            }
            if (refs.isEmpty()) {
                for (JsonNode cn : s.path("characters")) {
                    String nm = cn.asText("").trim();
                    for (Map<String, Object> ch : characters) {
                        if (nm.equals(String.valueOf(ch.get("name"))) && !refs.contains(String.valueOf(ch.get("id")))) {
                            refs.add(String.valueOf(ch.get("id")));
                        }
                    }
                }
            }
            // 12-14：模型有时在 characterIds 里塞台账外的编号（如 CH10-CH14）→ 逐个按名字反查
            if (refs.isEmpty()) {
                for (JsonNode cid : s.path("characterIds")) {
                    String v = cid.asText("").trim();
                    for (Map<String, Object> ch : characters) {
                        String nm = String.valueOf(ch.get("name"));
                        if ((nm.contains(v) || v.contains(nm)) && !refs.contains(String.valueOf(ch.get("id")))) {
                            refs.add(String.valueOf(ch.get("id")));
                        }
                    }
                }
            }
            if (refs.isEmpty() && !characterIds.isEmpty()) {
                // 12-14：全台账回落会把 13 张参考图塞进生图请求 → 豆包必超时；只取前 3 个
                for (String id : characterIds) {
                    if (refs.size() >= 3) break;
                    refs.add(id);
                }
                issues.add(issue(idx, "castRefs 缺失，已回落为前 3 个台账角色（参考图上限）"));
            }

            String sceneRef = s.path("sceneId").asText("").trim();
            if (!sceneIds.contains(sceneRef)) {
                if (!sceneIds.isEmpty()) {
                    issues.add(issue(idx, "sceneId 非法（" + sceneRef + "），已回落 " + sceneIds.get(0)));
                    sceneRef = sceneIds.get(0);
                } else {
                    sceneRef = "";
                }
            }

            String shotType = s.path("shotType").asText("").trim();
            if (shotType.equals(prevShotType) && !shotType.isEmpty()) {
                issues.add(issue(idx, "相邻同景别：" + shotType));
            }
            prevShotType = shotType;

            String act = s.path("action").asText("").trim();
            String cam = s.path("cameraMove").asText("").trim();
            String base = s.path("prompt").asText("").trim();
            String prompt = (base + (act.isBlank() ? "" : " 动作：" + act)
                    + (cam.isBlank() ? "" : " 运镜：" + cam)).trim();

            Map<String, Object> shot = new LinkedHashMap<>();
            shot.put("id", String.format("S01_C%02d", idx));
            shot.put("shotId", idx);
            shot.put("name", "镜" + idx + "-" + s.path("coreIntent").asText(""));
            shot.put("order", idx);
            shot.put("prompt", prompt);
            shot.put("duration", Math.max(4, Math.min(15, s.path("duration").asInt(5))));
            shot.put("castRefs", refs);
            shot.put("sceneRef", sceneRef);
            shot.put("shotType", shotType);
            shot.put("action", act);
            shot.put("cameraMove", cam);
            shot.put("sound", s.path("sound").asText("").trim());
            shot.put("dialogue", s.path("dialogue").asText("").trim());
            shot.put("lens", s.path("lens").asText("").trim());
            // 连续性台账：模型给了就原样带下去（八项 schema 由 ContinuityService 统一规范化）
            JsonNode cont = s.path("continuity");
            if (cont.isObject() || cont.isTextual()) {
                shot.put("continuity", cont.isTextual() ? cont.asText() : objectMapper.convertValue(cont, Map.class));
            }
            shots.add(shot);
        }
        if (shots.size() < minShots) {
            issues.add(issue(0, "镜数 " + shots.size() + " 少于期望 " + minShots));
        }

        int total = 0;
        for (Map<String, Object> sh : shots) {
            Object d = sh.get("duration");
            total += d instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(d));
        }
        double deltaPct = targetDuration > 0 ? (total - targetDuration) * 100.0 / targetDuration : 0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shots", shots);
        out.put("clipCount", shots.size());
        out.put("totalDuration", total);
        out.put("durationDeltaPct", Math.round(deltaPct * 10) / 10.0);
        out.put("issues", issues.stream().map(i -> String.valueOf(i.get("detail"))).toList());
        return out;
    }

    private static Map<String, Object> issue(int shot, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shot", shot);
        m.put("detail", detail);
        return m;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String tail(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
}
