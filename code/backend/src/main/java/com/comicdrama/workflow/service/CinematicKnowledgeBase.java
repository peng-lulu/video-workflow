package com.comicdrama.workflow.service;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 影视知识库（RAG 检索源）——借鉴 Pavo RAG 设计 + 巨日禄AI短创作手记实战精髓
 *
 * 知识库分 9 个域：
 *   1. shotTypeLens：景别-焦段-景深搭配表
 *   2. colorPsychology：色彩心理学与情绪映射
 *   3. seedanceFlf2v：seedance-20 FLF2V 帧数规则
 *   4. gateRules：12 Gate 铁律精简版
 *   5. characterAssetSpecs：角色图规范（巨日禄——减少融图脸崩）
 *   6. scenePromptDimensions：场景提示词维度（巨日禄——时间/天气/光源/空间）
 *   7. imageFusionTechniques：融合生图技法（巨日禄——参考图帧图生成核心）
 *   8. flf2vAdvanced：首尾帧高阶技法（巨日禄——强控制/运镜/连续收尾帧）
 *   9. shotPromptDictionary：运镜/视角/构图/动态控制词典（巨日禄）
 *
 * 检索方式：关键词匹配（complexity / coreIntent / shotType / hasRefImages / charCount）
 * 比向量检索更轻量，避免引入 sqlite-vec / pgvector 依赖，符合 PostgreSQL 零扩展硬约束。
 */
@Component
public class CinematicKnowledgeBase {

    /** 景别 → 推荐焦段/景深/机位 */
    private static final Map<String, String> SHOT_TYPE_LENS = new HashMap<>();
    static {
        SHOT_TYPE_LENS.put("特写", "85-100mm 微距，极浅景深，焦点凝于瞳孔/指尖/道具细节，背景虚化");
        SHOT_TYPE_LENS.put("近景", "50-85mm，浅景深，焦点在面部表情与手部动作，胸像构图");
        SHOT_TYPE_LENS.put("中近景", "50mm，中浅景深，焦点在人物上半身与手持道具");
        SHOT_TYPE_LENS.put("中景", "35-50mm，中景深，焦点锁定人物全身姿态与近处道具");
        SHOT_TYPE_LENS.put("全景", "24-35mm 广角，深景深，焦点在人物与环境的空间关系");
        SHOT_TYPE_LENS.put("远景", "16-24mm 超广角，极深景深，焦点在环境建立与人物渺小感");
        SHOT_TYPE_LENS.put("俯拍", "高于主体 30-60°，24-35mm，展现空间布局与人物位置关系");
        SHOT_TYPE_LENS.put("仰拍", "低于主体 15-30°，35-50mm，强化人物压迫感与英雄感");
        SHOT_TYPE_LENS.put("过肩", "35mm，浅景深，焦点落于前景人物后景人物的对话距离");
    }

    /** coreIntent 情绪 → 推荐色温/光比/色调 */
    private static final Map<String, String> COLOR_PSYCHOLOGY = new HashMap<>();
    static {
        COLOR_PSYCHOLOGY.put("肃杀", "冷色调 6500K-7000K，高光比 1:4，蓝青主光+冷白轮廓光，阴影压死，营造压迫感");
        COLOR_PSYCHOLOGY.put("惊觉", "环境光骤降，仅保留 1 个高反差点光源 5500K，半边脸入暗，强化瞳孔骤缩");
        COLOR_PSYCHOLOGY.put("对峙", "双光源对打，暖光 3200K vs 冷光 6500K，明暗分界线垂直贯穿鼻梁，1:3 光比");
        COLOR_PSYCHOLOGY.put("爆发", "高频闪光+主光源过曝半档，色温跳跃 3200K↔6500K，粒子特效绚丽");
        COLOR_PSYCHOLOGY.put("决绝", "单一逆光 5500K，人物剪影化，背景冷蓝，强化孤注一掷感");
        COLOR_PSYCHOLOGY.put("突围", "运动光源（光剑/激光）为主光，青白 7000K，背景暗，高对比");
        COLOR_PSYCHOLOGY.put("惊惧", "冷蓝 7000K 顶光，眼窝深陷阴影，1:5 高光比，强化恐惧");
        COLOR_PSYCHOLOGY.put("温情", "暖光 2700-3200K，柔光箱效果，1:2 低光比，黄金时刻侧光");
        COLOR_PSYCHOLOGY.put("哀伤", "冷灰 5500K，漫射光，低饱和，1:2 光比，雨雾氛围");
        COLOR_PSYCHOLOGY.put("愤怒", "硬光 4000K，强方向性，深重阴影，1:4 光比，红色点缀");
        COLOR_PSYCHOLOGY.put("神秘", "低调照明，单一冷光 7000K 从侧后方，大面积阴影，烟雾散射");
        COLOR_PSYCHOLOGY.put("高潮", "多光源叠加，暖冷交替 3200K+6500K，过曝半档，强化戏剧性");
        COLOR_PSYCHOLOGY.put("留白", "环境光回归均匀，5500K 中性色温，1:2 光比，尘埃沉降感");
    }

    /** complexity → FLF2V 帧数规则 */
    private static final Map<String, String> FLF2V_RULES = new HashMap<>();
    static {
        FLF2V_RULES.put("simple", "simple（1帧 I2V）：只出首帧 start，单一凝固瞬间，无转折");
        FLF2V_RULES.put("normal", "normal（2帧 FLF2V）：出首尾帧 start+end，首帧=起点态，尾帧=终点态，两帧之间必须有至少 1 条锚点 delta");
        FLF2V_RULES.put("complex", "complex（3帧 首转尾）：出 start+turn+end，中间 turn 帧锚定必须命中的转折点，3 帧之间每帧至少 1 条锚点变化");
    }

    /** 12 Gate 铁律精简版（按相关性动态注入） */
    private static final List<String> GATE_RULES = Arrays.asList(
        "G1 主体保护：负面约束不出现本帧已出现的实体/视觉",
        "G2 物理对账：道具在'角色表演'和'道具状态'里位置一致",
        "G3 标签=文字：状态标签变化时，表演文字至少一项有可见变化",
        "G5 镜头容量：多主体+VFX 禁特写，至少中景/全景",
        "G6 产物口径：帧图=凝固静止瞬间（不是动态过程）",
        "G7 delta 必须：多帧间每帧至少一条锚点变化",
        "G9 场景逐帧定制：每帧只写本帧真实存在的视觉元素",
        "G10 锚点写内容差：排除字段只写前后帧内容差异",
        "G12 第四面墙：禁'直视镜头'除非剧本明确要求"
    );

    // ============ 巨日禄AI短创作手记 精髓 ============

    /** 角色图规范（巨日禄——减少融图脸崩，影响资产提取质量） */
    private static final String CHARACTER_ASSET_SPECS =
        "【角色图规范——减少融图脸崩】\n" +
        "1. 图片背景为白色或透明，或底色统一干净\n" +
        "2. 角色仅为人物，不拿物品道具（道具单独提取）\n" +
        "3. 多视图最佳（正面特写+多视图 > 纯多视图 > 三视图 > 正面单视图）\n" +
        "4. 为减少融图脸崩，人设特写必须搞\n" +
        "5. 体型/发型/发色/脸型/眼睛瞳孔/肤色/服装/饰品/性格/绘画风格 均需明确";

    /** 场景提示词维度（巨日禄——时间/天气/光源/空间/背景前景氛围） */
    private static final Map<String, String> SCENE_PROMPT_DIMENSIONS = new HashMap<>();
    static {
        SCENE_PROMPT_DIMENSIONS.put("早晨", "黎明薄雾，东方鱼肚白，金色斜射光，花草露珠，冷色调转暖，低角度阳光");
        SCENE_PROMPT_DIMENSIONS.put("上午", "晴朗蓝天，直射阳光，分明影子，暖白色调，绿树浓荫");
        SCENE_PROMPT_DIMENSIONS.put("中午", "正午强光，明黄阳光，树影光斑，地面反光，建筑冷灰阴影");
        SCENE_PROMPT_DIMENSIONS.put("下午", "阳光斜射，琥珀色光线，拉长影子，暖橙色调，淡粉晚霞初现，云朵金边");
        SCENE_PROMPT_DIMENSIONS.put("夜晚", "暮色深蓝，墨蓝夜空，霓虹招牌，夜市喧嚣，冷色调建筑，车灯光轨，人群剪影");
        SCENE_PROMPT_DIMENSIONS.put("星夜", "幽蓝夜空，璀璨星空，银河清晰，银白星光，冷冽月光，稀疏街灯，静谧");
        SCENE_PROMPT_DIMENSIONS.put("晴朗", "明亮阳光，无云蓝天，高对比度，影子清晰，波光粼粼，暖色调，通透感");
        SCENE_PROMPT_DIMENSIONS.put("阴天", "灰白云层，低饱和度，柔和漫反射光，压抑感，潮湿路面，冷色调");
        SCENE_PROMPT_DIMENSIONS.put("雷电", "乌云翻涌，闪电强光，暴雨倾盆，暗色调，狂风大作，戏剧性对比");
        SCENE_PROMPT_DIMENSIONS.put("下雨", "细密雨丝，积水倒影，雨伞雨衣，街灯晕染，潮湿雾气，冷色调蓝灰");
        SCENE_PROMPT_DIMENSIONS.put("下雪", "鹅毛大雪，积雪覆盖，柔和漫反射光，冷白色调，脚印车辙");
        SCENE_PROMPT_DIMENSIONS.put("有雾", "浓雾弥漫，低可见度，柔光散射，冷色调蓝绿，轮廓模糊，神秘氛围");
    }

    /** 融合生图技法（巨日禄——参考图帧图生成核心，对应我们的参考图帧图） */
    private static final String IMAGE_FUSION_TECHNIQUES =
        "【融合生图技法——参考图帧图生成核心】\n" +
        "大原则：描述清楚融合思路，涵盖对每个元素及其关系的描写\n" +
        "可补充维度：姿态/景别/视角/构图/时间/氛围/人物表情\n\n" +
        "■ 人物+场景：人物在某场景中所处相对位置，做什么，什么表情/情绪，可对场景增加提示词改变场景状态（如光线、夜晚）\n" +
        "■ 人物+姿态+场景：复杂姿态/打斗场景，上传白底/灰底动作图参考（灰模/线稿/火柴人）\n" +
        "■ 人物+场景+物品+特效：人物在场景中拿着具体物品做什么动作，或描述物品/效果出现的位置\n" +
        "■ 多角色位置关系：用通俗语言描写所有涉及人物（带上体貌特征方便AI识别）的相对位置，如'穿西装的中年男子坐在办公椅上，黑衣女子背对镜头站在桌对面'\n" +
        "■ 循环迭代生图：单次融图吃不下的素材分多次融入，使画面更丰富\n" +
        "■ 改善小面部不清：二次融图，对特写面部单独强化";

    /** 首尾帧高阶技法（巨日禄——强控制/运镜/连续收尾帧，对应 FLF2V） */
    private static final String FLF2V_ADVANCED =
        "【首尾帧高阶技法——FLF2V 强控制】\n" +
        "1. 收尾帧是一种强控制：尾帧锚定终态，模型必须从首帧过渡到尾帧\n" +
        "2. 用首尾帧创作导演级运镜效果：首帧广角→尾帧特写=推镜头；首帧特写→尾帧广角=拉镜头\n" +
        "3. 用连续多个收尾帧创作过渡效果、长镜头效果：前一镜尾帧=后一镜首帧\n" +
        "4. 只有一张图怎么办：用融合生图先创作首尾帧两种状态（起点态+终点态），再用首尾帧图生视频\n" +
        "5. 首帧=想要的第一个动作，尾帧=结束动作，两帧之间必须有可见的锚点 delta（表情/姿态/位置/道具状态变化）";

    /** 长分镜头首中尾帧描述法（巨日禄——对应 start/turn/end） */
    private static final String LONG_SHOT_FRAMES =
        "【长分镜头首中尾帧描述法——对应 start/turn/end】\n" +
        "首帧(start)：想要的第一个动作\n" +
        "中间帧(turn)：过程（仅 complex 模式）\n" +
        "尾帧(end)：结束动作\n" +
        "注意：每个子镜头描述的动作/内容不要太复杂，要考虑到 4 秒能够容纳\n" +
        "示例：\n" +
        "  首帧：美女特工从门外踢碎门进入\n" +
        "  中间帧：美女特工拿着手枪朝着镜头方向\n" +
        "  尾帧：美女特工朝着镜头开枪，枪口有火光";

    /** 运镜/视角/构图/动态控制词典（巨日禄） */
    private static final String SHOT_PROMPT_DICTIONARY =
        "【镜头词典——运镜/视角/构图/动态控制】\n" +
        "■ 运镜：镜头向上/下/左/右/左上/左下/右上/右下移动，镜头推进，摇镜头，镜头拉远，镜头固定，围绕主体顺时针/逆时针环绕，旋转镜头。运镜可叠加：镜头推进+顺时针旋转\n" +
        "■ 视角：低角度，高角度，平视，鸟瞰\n" +
        "■ 特殊拍摄：延时摄影，微距镜头，第一人称视角，航拍镜头\n" +
        "■ 构图：对角线构图，三分构图，对称构图，越肩镜头，荷兰角镜头\n" +
        "■ 动态控制：大动态/大动效/快速运动，中动态/中等动效，小动态/小幅动态\n" +
        "■ 风格统一：2D动漫，3D渲染，像素风格";

    /**
     * 按 shot 的 complexity / coreIntent / shotType / hasRefImages / charCount 检索相关知识
     * 返回可直接拼入帧图 prompt 的知识块字符串
     *
     * @param complexity simple/normal/complex
     * @param coreIntent 1-4字情绪方向
     * @param shotType 景别
     * @param hasRefImages 是否有参考图
     * @param charCount 本镜头角色数
     */
    public String retrieveForShot(String complexity, String coreIntent, String shotType,
                                   boolean hasRefImages, int charCount) {
        StringBuilder sb = new StringBuilder();

        // 1. FLF2V 帧数规则（按 complexity）
        if (complexity != null && FLF2V_RULES.containsKey(complexity)) {
            sb.append("【RAG·FLF2V 帧数规则】\n");
            sb.append(FLF2V_RULES.get(complexity)).append("\n\n");
        }

        // 2. 景别-焦段搭配（按 shotType 关键词匹配）
        if (shotType != null) {
            for (Map.Entry<String, String> e : SHOT_TYPE_LENS.entrySet()) {
                if (shotType.contains(e.getKey())) {
                    sb.append("【RAG·景别镜头搭配】\n");
                    sb.append(e.getKey()).append("：").append(e.getValue()).append("\n\n");
                    break;
                }
            }
        }

        // 3. 色彩心理学（按 coreIntent 精确匹配）
        if (coreIntent != null && COLOR_PSYCHOLOGY.containsKey(coreIntent)) {
            sb.append("【RAG·色彩心理学】\n");
            sb.append(coreIntent).append("：").append(COLOR_PSYCHOLOGY.get(coreIntent)).append("\n\n");
        }

        // 4. 融合生图技法（有参考图时注入——对应我们的参考图帧图生成）
        if (hasRefImages) {
            sb.append("【RAG·融合生图技法】\n");
            sb.append(IMAGE_FUSION_TECHNIQUES).append("\n\n");
        }

        // 5. 多角色位置关系（多角色时注入——解决"少角色"问题）
        if (charCount >= 2) {
            sb.append("【RAG·多角色位置关系（关键——避免次要角色丢失）】\n");
            sb.append("用通俗语言描写所有涉及人物（带上体貌特征方便AI识别）的相对位置。\n");
            sb.append("每个角色都必须有明确的：相对位置（画面左/右/中/前景/后景）+ 姿态 + 表情/动作。\n");
            sb.append("示例：'穿西装的中年男子坐在画面右侧办公椅上，黑衣女子背对镜头站在画面左侧桌对面，橘衣男性站在黑衣女子身后'\n\n");
        }

        // 6. 首尾帧高阶技法（normal/complex 模式注入）
        if ("normal".equals(complexity) || "complex".equals(complexity)) {
            sb.append("【RAG·首尾帧高阶技法】\n");
            sb.append(FLF2V_ADVANCED).append("\n\n");
        }

        // 7. 长分镜头首中尾帧（complex 模式注入）
        if ("complex".equals(complexity)) {
            sb.append("【RAG·长分镜头首中尾帧】\n");
            sb.append(LONG_SHOT_FRAMES).append("\n\n");
        }

        // 8. 12 Gate 铁律（精选）
        sb.append("【RAG·12 Gate 铁律（精选）】\n");
        List<String> relevantGates = new ArrayList<>();
        if ("complex".equals(complexity) || (shotType != null && shotType.contains("特写") && "complex".equals(complexity))) {
            relevantGates.add(GATE_RULES.get(3)); // G5
        }
        relevantGates.add(GATE_RULES.get(4)); // G6 凝固瞬间
        relevantGates.add(GATE_RULES.get(5)); // G7 delta
        relevantGates.add(GATE_RULES.get(6)); // G9 逐帧定制
        for (int i = 0; i < relevantGates.size(); i++) {
            sb.append(relevantGates.get(i));
            if (i < relevantGates.size() - 1) sb.append("\n");
        }
        sb.append("\n");

        return sb.toString();
    }

    /**
     * 按场景关键词检索场景氛围描述（时间/天气/光源）
     * 用于场景生成和帧图场景描述增强
     */
    public String retrieveSceneAtmosphere(String sceneDescription) {
        if (sceneDescription == null || sceneDescription.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : SCENE_PROMPT_DIMENSIONS.entrySet()) {
            if (sceneDescription.contains(e.getKey())) {
                sb.append("【RAG·场景氛围·").append(e.getKey()).append("】\n");
                sb.append(e.getValue()).append("\n\n");
            }
        }
        return sb.toString();
    }

    /**
     * 获取角色图规范（资产提取时注入）
     */
    public String getCharacterAssetSpecs() {
        return CHARACTER_ASSET_SPECS;
    }

    /**
     * 获取运镜/视角/构图词典（分镜骨架生成时注入）
     */
    public String getShotPromptDictionary() {
        return SHOT_PROMPT_DICTIONARY;
    }
}
