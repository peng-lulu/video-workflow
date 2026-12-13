package com.comicdrama.workflow.dto;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跨镜连续性状态（连续性台账 P0）：一镜的「起始状态」或「结束状态」。
 *
 * 八项字段与 AI 视频连续性控制 Skill V2.5 的人物账/场景账对齐，逐项可核对：
 *   charPos（人物站位）、pose（姿态）、facing（朝向）、gaze（视线）、
 *   hands{left,right}（双手）、propPos（道具位置）、sceneState（场景状态）、lighting（光线）。
 *
 * 前后镜衔接规则：上一镜 endState 是本镜 startState 的默认值（见 ContinuityService）。
 * 序列化宽容：字段可缺、可为 null、可为 JSON 字符串（画布前端与旧数据都可能给字符串）。
 */
public class ContinuityState {

    /** 人物站位：如「画面左侧，距门两步」 */
    private String charPos = "";
    /** 姿态：如「半蹲，肩前倾」 */
    private String pose = "";
    /** 朝向：如「面朝镜头右前方」 */
    private String facing = "";
    /** 视线：如「盯着墙上倒走的钟」 */
    private String gaze = "";
    /** 双手：左手 / 右手各持什么 */
    private Hands hands = new Hands();
    /** 道具位置：道具名 → {holder, position, direction, damaged} */
    private Map<String, PropState> propPos = new LinkedHashMap<>();
    /** 场景状态：如「柜台木屑散落，门半掩」 */
    private String sceneState = "";
    /** 光线：如「暖黄侧光从右后方打入」 */
    private String lighting = "";

    public ContinuityState() {
    }

    /** 八项全空 = 没有台账内容（用于判断「本镜是否自带起始状态」） */
    public boolean isEmpty() {
        return blank(charPos) && blank(pose) && blank(facing) && blank(gaze)
                && (hands == null || hands.isEmpty())
                && (propPos == null || propPos.isEmpty())
                && blank(sceneState) && blank(lighting);
    }

    /** 深拷贝：上一镜 endState → 本镜 startState 时不能共享引用 */
    public ContinuityState copy() {
        ContinuityState c = new ContinuityState();
        c.charPos = charPos == null ? "" : charPos;
        c.pose = pose == null ? "" : pose;
        c.facing = facing == null ? "" : facing;
        c.gaze = gaze == null ? "" : gaze;
        c.hands = hands == null ? new Hands() : hands.copy();
        c.propPos = new LinkedHashMap<>();
        if (propPos != null) {
            propPos.forEach((k, v) -> c.propPos.put(k, v == null ? new PropState() : v.copy()));
        }
        c.sceneState = sceneState == null ? "" : sceneState;
        c.lighting = lighting == null ? "" : lighting;
        return c;
    }

    /** 只保留非空字段的扁平视图（逐项核对 / 冲突检测用） */
    public Map<String, String> flat() {
        Map<String, String> m = new LinkedHashMap<>();
        putIf(m, "charPos", "站位", charPos);
        putIf(m, "pose", "姿态", pose);
        putIf(m, "facing", "朝向", facing);
        putIf(m, "gaze", "视线", gaze);
        if (hands != null) {
            putIf(m, "hands.left", "左手", hands.getLeft());
            putIf(m, "hands.right", "右手", hands.getRight());
        }
        if (propPos != null) {
            propPos.forEach((name, st) -> {
                if (st == null || st.isEmpty()) return;
                m.put("propPos." + name, st.brief());
            });
        }
        putIf(m, "sceneState", "场景状态", sceneState);
        putIf(m, "lighting", "光线", lighting);
        return m;
    }

    private static void putIf(Map<String, String> m, String key, String label, String v) {
        if (!blank(v)) m.put(key, v.trim());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    // ---- getters / setters ----

    public String getCharPos() { return charPos; }
    public void setCharPos(String charPos) { this.charPos = nz(charPos); }

    public String getPose() { return pose; }
    public void setPose(String pose) { this.pose = nz(pose); }

    public String getFacing() { return facing; }
    public void setFacing(String facing) { this.facing = nz(facing); }

    public String getGaze() { return gaze; }
    public void setGaze(String gaze) { this.gaze = nz(gaze); }

    public Hands getHands() { return hands == null ? hands = new Hands() : hands; }
    public void setHands(Hands hands) { this.hands = hands == null ? new Hands() : hands; }

    public Map<String, PropState> getPropPos() { return propPos == null ? propPos = new LinkedHashMap<>() : propPos; }
    public void setPropPos(Map<String, PropState> propPos) { this.propPos = propPos == null ? new LinkedHashMap<>() : propPos; }

    public String getSceneState() { return sceneState; }
    public void setSceneState(String sceneState) { this.sceneState = nz(sceneState); }

    public String getLighting() { return lighting; }
    public void setLighting(String lighting) { this.lighting = nz(lighting); }

    private static String nz(String s) { return s == null ? "" : s; }

    /** 双手：左手 / 右手各持什么（空串 = 空手） */
    public static class Hands {
        private String left = "";
        private String right = "";

        public Hands() {
        }

        public Hands(String left, String right) {
            this.left = nz(left);
            this.right = nz(right);
        }

        public boolean isEmpty() {
            return blank(left) && blank(right);
        }

        public Hands copy() { return new Hands(left, right); }

        public String getLeft() { return left; }
        public void setLeft(String left) { this.left = nz(left); }

        public String getRight() { return right; }
        public void setRight(String right) { this.right = nz(right); }
    }

    /**
     * 道具状态：谁拿着（holder）、在哪（position）、朝哪（direction）、有没有损坏（damaged）。
     * cast 台账 props[].state 与本 DTO 的 propPos 共用这一套结构。
     */
    public static class PropState {
        private String holder = "";
        private String position = "";
        private String direction = "";
        private String damaged = "";

        public PropState() {
        }

        public PropState(String holder, String position, String direction, String damaged) {
            this.holder = nz(holder);
            this.position = nz(position);
            this.direction = nz(direction);
            this.damaged = nz(damaged);
        }

        public boolean isEmpty() {
            return blank(holder) && blank(position) && blank(direction) && blank(damaged);
        }

        public PropState copy() {
            return new PropState(holder, position, direction, damaged);
        }

        /** 一行摘要：右手 / 身前 / 朝下 / 完好 */
        public String brief() {
            StringBuilder b = new StringBuilder();
            if (!blank(holder)) b.append(holder);
            if (!blank(position)) b.append(b.length() > 0 ? "·" : "").append(position);
            if (!blank(direction)) b.append(b.length() > 0 ? "·" : "").append(direction);
            if (!blank(damaged)) b.append(b.length() > 0 ? "·" : "").append(damaged);
            return b.toString();
        }

        public String getHolder() { return holder; }
        public void setHolder(String holder) { this.holder = nz(holder); }

        public String getPosition() { return position; }
        public void setPosition(String position) { this.position = nz(position); }

        public String getDirection() { return direction; }
        public void setDirection(String direction) { this.direction = nz(direction); }

        public String getDamaged() { return damaged; }
        public void setDamaged(String damaged) { this.damaged = nz(damaged); }
    }
}
