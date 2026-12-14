package com.comicdrama.workflow.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 三清单提取器（老李 sd-asset-engine · references/three-list-extraction.md 的工程化启发式版）。
 *
 * 职责：从剧情 / 分镜文本里抽取人物、场景、道具三份清单，并为每一项推导「身份锚点」
 * （人物外观六要素、场景空间锚点 + 光线、道具材质与外观）。
 * 纯函数、无外部依赖：不调模型、不读文件，方便单测与在节点执行里反复调用。
 *
 * 纪律（对齐老李原文）：
 *   - 原文优先：只摘录原文里真实出现的修饰语，不凭空捏造；
 *   - 人·物·场分离：能搬走的物件归道具，搬不走的环境归场景；
 *   - 信息匮乏时明确标注「最小推导」，把设计空间留给用户。
 */
public final class AssetExtractor {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssetExtractor.class);

    private AssetExtractor() {}

    public static final String KIND_CHARACTER = "character";
    public static final String KIND_SCENE = "scene";
    public static final String KIND_PROP = "prop";
    /** 服化道：可跨角色复用的成套服装/配饰（即梦 Anycook 的「服化道」清单） */
    public static final String KIND_COSTUME = "costume";

    // ==================== 词表 ====================

    /** 虚词 / 代词：出现在候选名里即判为噪声 */
    private static final String FUNCTION_CHARS = "的了着是在和与把被让从向对又也就都很更最一个这那他她它们我你之其而为以于到说过吗呢吧啊呀";

    /** 人名候选里不该出现的字：动词 / 五官 / 肢体（防「低头」「抬眼」被当人名） */
    private static final String PERSON_REJECT =
            "低抬转伸握皱点摇停走站坐看望开起笑愣回盯扫叹咬攥退推拉抓捏垂偏侧眯睁闭说问答喊叫哭怒瞟瞥踏跌跪趴躺靠倚捧抱";

    /**
     * 人名候选不该以这些字结尾：身体部位 / 随身物 / 可搬动物件（防「铃声」「秒表」「慢钟」）。
     * 依据 sd-asset-engine 三清单提取法「人·物·场分离」：能搬走的独立物件归道具，不归人物。
     */
    private static final String PERSON_REJECT_SUFFIX = "头眼声手脚脸口嘴眉发衣裙门窗灯铃书伞刀剑表钟盒枪机杯瓶镜";

    /** 人名候选不该以这些字开头：量词 / 指示词（防「本古籍」） */
    private static final String PERSON_REJECT_LEAD = "一本这那个把张件条只枚块支位名";

    /**
     * 动作 / 位置短语黑名单：这些不是可锁定的人物名。
     * 来源：验收里「蹲身」「灯箱下」「雨中」被当角色（动作/位置被误抽）。
     */
    private static final Set<String> ACTION_POSITION_WORDS = Set.of(
            "蹲身", "蹲下", "起身", "站起", "坐下", "躺下", "跪倒", "俯身", "弯腰", "侧身", "转身",
            "回头", "抬头", "低头", "点头", "摇头", "转头", "皱眉", "叹气", "喘息", "愣住", "怔住",
            "握紧", "攥紧", "伸手", "抬手", "挥手", "推开", "拉开", "走进", "走出", "停下", "后退",
            "前进", "看向", "望向", "盯住", "扫视", "撑伞", "捡起", "拾起", "雨中", "灯箱下");

    /** 位置短语常见结尾字（灯箱下 / 雨中 / 窗边 / 身后 …） */
    private static final String POSITION_SUFFIX = "下中上里前后边外内旁处间侧";

    /** 动作字：候选里出现即判动作短语（词性过滤的粗粒度版） */
    private static final String ACTION_CHARS = "蹲跪躺靠捧抱踏跌站坐走跑跳抬低转伸握皱摇点停望开起笑愣回盯扫叹咬攥退推拉抓捏垂偏侧眯睁闭说问答喊叫哭怒瞟瞥";

    /** 动作修饰副词 / 状态词：常被「主体+副词+动词」正则整段吞成人名（「表缓缓停下」→「表缓缓」） */
    private static final Set<String> NON_PERSON_ADVERBS = Set.of(
            "缓缓", "慢慢", "轻轻", "微微", "静静", "默默", "悄悄", "渐渐", "重重", "忽然", "突然",
            "猛地", "悄然", "迅速", "迟疑", "犹豫", "颤抖", "低声", "轻声", "沉声", "冷声", "半晌", "片刻");

    /** 非人物候选判定：命中动作/位置特征返回原因，否则 null */
    private static String nonPersonReason(String n) {
        if (ACTION_POSITION_WORDS.contains(n)) return "动作/位置词黑名单";
        for (String w : ACTION_POSITION_WORDS) if (n.contains(w)) return "含动作/位置词「" + w + "」";
        for (String w : NON_PERSON_ADVERBS) if (n.contains(w)) return "含副词/状态词「" + w + "」";
        if (n.length() >= 2 && POSITION_SUFFIX.indexOf(n.charAt(n.length() - 1)) >= 0) {
            return "位置短语（以「" + n.charAt(n.length() - 1) + "」结尾）";
        }
        for (int i = 0; i < n.length(); i++) {
            if (ACTION_CHARS.indexOf(n.charAt(i)) >= 0) return "含动作字「" + n.charAt(i) + "」";
        }
        return null;
    }

    /** 泛称人物：不是可锁定的角色名 */
    private static final Set<String> STOP_PERSON = Set.of(
            "他们", "她们", "我们", "你们", "自己", "有人", "众人", "大家", "所有人", "没有人",
            "一个人", "两个人", "男人", "女人", "少年", "少女", "孩子", "老人", "老者", "青年",
            "女孩", "男孩", "身影", "对方", "那人", "这人", "声音", "心里", "门外", "屋里",
            "身后", "面前", "身旁", "天空", "雨夜", "夜色", "空气", "目光", "眼睛", "手指", "肩膀");

    /** 人物动作（前 2~3 字即人名候选） */
    private static final Pattern ACTION = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,3})(?=低头|抬头|转身|回身|伸手|推开|走进|走出|站在|坐在|看着|望向|握紧|皱眉|点头|摇头|叹了口气|停下|愣住|笑了|起身|开口)");

    /** 人物身体部位（「X的手」→ X 是人名候选） */
    private static final Pattern POSSESS = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,3})的(?:手|眼睛|眼|脸|声音|背影|目光|肩|头发|嘴角)");

    /** 说话人（「X说：」「X道，」） */
    private static final Pattern SPEAKER = Pattern.compile(
            "(?:^|[\\n，。！？；：\\s])([\\u4e00-\\u9fa5]{2,3})(?:说|道|问|答|喊|笑|哭|低声说|轻声说)(?:[：:，。])");

    /** 对白行（「红孩儿：台词」「村长：快点！」）——剧本最常见的台词写法 */
    private static final Pattern DIALOGUE = Pattern.compile(
            "(?:^|[\\n。！？；])([\\u4e00-\\u9fa5]{2,4})[：:]");

    /** 对白前缀里的章节词，不是角色名（风格：/角色：/旁白：/弹幕：…） */
    private static final Set<String> DIALOGUE_NOT_PERSON = Set.of(
            "风格", "角色", "场景", "道具", "人物", "旁白", "字幕", "弹幕", "片尾", "时间", "地点",
            "画风", "提示词", "声效", "音效", "镜头", "备注", "说明", "台词", "对白");

    /** 场景后缀（长的优先匹配） */
    private static final String[] SCENE_SUFFIXES = {
            "图书馆", "咖啡馆", "地铁站", "办公室", "会议室", "地下室", "镜子前", "镜前",
            "书店", "教室", "医院", "车站", "街道", "巷子", "巷口", "院子", "庭院", "阳台", "天台",
            "屋顶", "客厅", "卧室", "厨房", "大厅", "走廊", "楼梯", "酒吧", "餐厅", "公园", "码头",
            "桥上", "河边", "森林", "宫殿", "城楼", "书房", "画室", "仓库", "地下室", "电梯", "车内",
            "房间"
    };

    /** 场景前缀里遇到即截断的字（避免把动词/代词并进场景名） */
    private static final String SCENE_PREFIX_STOP = "在了着是这那个间家座条片一走进出入到回站坐从向往过和与把被让就都又也他她它们我你";

    /** 道具词典（多字优先；单字只保留歧义小的） */
    private static final String[] PROP_WORDS = {
            "古籍", "信封", "照片", "手机", "镜子", "戒指", "项链", "钥匙", "灯笼", "玉佩",
            "香囊", "帕子", "披风", "面具", "箱子", "盒子", "卷轴", "令牌", "风铃", "茶杯",
            "酒杯", "蜡烛", "马车", "扇子", "眼镜", "拐杖", "烟斗", "匕首", "剑", "刀", "伞",
            "信", "书", "笔", "琴", "笛", "药",
            // 钟表 / 灯具 / 容器等可搬动物件：按三清单原则归道具，不进人物
            "怀表", "秒表", "手表", "钟表", "座钟", "挂钟", "闹钟", "慢钟", "表盘",
            "台灯", "油灯", "灯箱", "铜铃", "长枪", "手枪", "木盒", "铁盒", "药瓶", "铜镜"
    };

    /**
     * 服化道词表（多字优先）。判据同三清单：**能穿在身上/戴在头上**的成套服装与配饰归服化道，
     * 手持可搬动物件仍归道具（老李：人·物·场分离不因服化道而破）。
     */
    private static final String[] COSTUME_WORDS = {
            "长衫", "旗袍", "马褂", "官服", "朝服", "铠甲", "战甲", "盔甲", "甲胄", "袈裟", "道袍", "僧袍",
            "夜行衣", "劲装", "短打", "蓑衣", "斗篷", "披风", "貂裘", "狐裘", "襦裙", "罗裙", "马面裙",
            "白大褂", "护士服", "校服", "西装", "风衣", "冲锋衣", "防化服", "工装", "制服", "围裙", "晨衣",
            "斗笠", "面纱", "披肩", "腰带", "玉冠", "发冠", "皂靴", "布鞋", "绣鞋", "靴子", "手套",
            "护腕", "臂甲", "胸甲", "护心镜", "头巾", "发簪", "耳坠", "项链"
    };

    /** 穿/换类动词之后的服装短语（「换上一身玄色劲装」→「一身玄色劲装」） */
    private static final Pattern WEAR_PHRASE = Pattern.compile(
            "(?:穿着?|身着|披着?|套着?|换上|戴上|系着?)([^，。；！？\\n]{2,8})");

    /** 音色词：原文里描述「怎么说」的音质/音色（不是情绪，情绪归 segments.lighting 之外） */
    private static final String[] VOICE_WORDS = {
            "沙哑", "嘶哑", "清冷", "低沉", "洪亮", "尖细", "苍老", "稚嫩", "磁性", "干涩", "瓷声",
            "粗粝", "阴柔", "慵懒", "冷硬", "柔和", "冰冷", "戏谑", "温和", "虚弱", "尖锐", "浑厚"
    };

    /** 引号里的短名词（《绣花帕子》「玉佩」） */
    private static final Pattern QUOTED = Pattern.compile("[《「“\"]([^》」”\"\\n]{2,10})[》」”\"]");

    /** 固定陈设（场景锚点用） */
    private static final String[] FIXTURES = {
            "书架", "柜台", "桌子", "椅子", "门", "窗", "镜子", "灯", "床", "沙发", "吧台",
            "讲台", "黑板", "货架", "屏风", "楼梯", "风铃", "炉", "火塘", "神像", "石碑", "柱子",
            "墙", "地板", "天花板", "地毯", "窗帘"
    };

    // ==================== 对外入口 ====================

    /** 人物清单：动作 / 说话 / 身体部位三类线索打分，过滤泛称与虚词 */
    public static List<String> characters(String text) {
        if (text == null || text.isBlank()) return List.of();
        Map<String, Integer> score = new LinkedHashMap<>();
        collect(ACTION.matcher(text), score, 2);
        collect(SPEAKER.matcher(text), score, 2);
        Matcher dm = DIALOGUE.matcher(text);
        while (dm.find()) {
            String n = dm.group(1);
            if (!DIALOGUE_NOT_PERSON.contains(n)) score.merge(n, 2, Integer::sum);
        }
        collect(POSSESS.matcher(text), score, 1);
        List<String> out = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        for (Map.Entry<String, Integer> e : score.entrySet()) {
            String n = e.getKey();
            String reason = personRejectReason(n);
            if (reason == null && e.getValue() < 2) reason = "线索分不足(" + e.getValue() + ")";
            if (reason != null) {
                dropped.add(n + "（" + reason + "）");
                continue;
            }
            out.add(n);
        }
        List<String> kept = limit(dropSubstrings(out), 8);
        log.info("[asset-extract] 人物候选 {} 个：保留 {}，过滤 {} → {}",
                score.size(), out.size(), dropped.size(), kept);
        if (!dropped.isEmpty()) log.info("[asset-extract] 已过滤非人物候选: {}", dropped);
        return kept;
    }

    /**
     * 人物候选判定（画布生成时的二次归类也复用）：返回 null 表示像人，否则返回拒绝原因。
     * 判据全部来自 sd-asset-engine 三清单提取法：角色 = 有名字/外貌/言行的人，
     * 可搬动物件归道具，地点归场景，动作短语两者都不是。
     */
    public static String personRejectReason(String name) {
        if (name == null) return "空名";
        String n = name.trim();
        if (n.length() < 2) return "长度不足";
        if (STOP_PERSON.contains(n)) return "泛称停用词";
        if (hasFunctionChar(n)) return "含虚词/代词";
        if (containsAnyChar(n, PERSON_REJECT)) return "含动作/五官/肢体字";
        if (PERSON_REJECT_LEAD.indexOf(n.charAt(0)) >= 0) return "量词/指示词开头";
        if (PERSON_REJECT_SUFFIX.indexOf(n.charAt(n.length() - 1)) >= 0) return "身体部位/随身物结尾";
        return nonPersonReason(n);
    }

    /** 场景清单：地点后缀 + 向前取 0~3 个汉字的前缀（遇动词/代词即停） */
    public static List<String> scenes(String text) {
        if (text == null || text.isBlank()) return List.of();
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (String kw : SCENE_SUFFIXES) {
            int i = 0;
            while ((i = text.indexOf(kw, i)) >= 0) {
                found.add(scenePrefix(text, i) + kw);
                i += kw.length();
            }
        }
        return limit(dropSubstrings(new ArrayList<>(found)), 6);
    }

    /** 道具清单：词典命中 + 引号名词；落在场景名里的词（书店↔书）让位给场景 */
    public static List<String> props(String text, List<String> sceneNames) {
        if (text == null || text.isBlank()) return List.of();
        Map<String, Integer> score = new LinkedHashMap<>();
        for (String w : PROP_WORDS) {
            int c = count(text, w);
            if (c > 0) score.merge(w, c, Integer::sum);
        }
        Matcher m = QUOTED.matcher(text);
        while (m.find()) {
            String q = m.group(1).trim();
            if (q.length() >= 2 && q.length() <= 8 && !hasFunctionChar(q)) score.merge(q, 1, Integer::sum);
        }
        List<String> names = new ArrayList<>(score.keySet());
        names.sort((a, b) -> {
            int c = Integer.compare(score.get(b), score.get(a));
            return c != 0 ? c : Integer.compare(b.length(), a.length());
        });
        List<String> kept = new ArrayList<>();
        for (String n : names) {
            if (belongsToScene(n, sceneNames)) continue;
            boolean covered = false;
            for (String k : kept) if (k.contains(n)) { covered = true; break; }
            if (!covered) kept.add(n);
        }
        return limit(kept, 8);
    }

    /** 人物身份锚点：原文里与名字同句的穿着 / 发型 / 瞳色修饰语；没有就标注最小推导 */
    public static String characterAnchor(String name, String text) {
        List<String> tokens = new ArrayList<>();
        for (String s : sentences(text)) {
            if (!s.contains(name)) continue;
            tokens.addAll(descriptors(s));
            if (tokens.size() >= 4) break;
        }
        LinkedHashSet<String> uniq = new LinkedHashSet<>(tokens);
        String joined = String.join("，", uniq);
        if (joined.length() > 48) joined = joined.substring(0, 48);
        return joined.isEmpty()
                ? "（原文外貌描写极少，按身份最小推导：年龄 / 发型 / 服装 / 瞳色待补）"
                : joined;
    }

    /** 场景空间锚点：正面全景微俯视 + 室内外判定 + 固定陈设 */
    public static String sceneAnchor(String name, String text) {
        String context = contextOf(name, text);
        boolean indoor = containsAny(context, "里", "内", "屋", "房", "店", "厅", "室", "楼", "馆", "吧", "院");
        List<String> fixtures = new ArrayList<>();
        for (String f : FIXTURES) if (context.contains(f) && !fixtures.contains(f)) fixtures.add(f);
        StringBuilder sb = new StringBuilder("正面全景微俯视（15-25°），空间类型：");
        sb.append(indoor ? "室内" : "室外/半室外");
        sb.append("；固定物：").append(fixtures.isEmpty() ? "待补（按场景名最小推导）" : String.join("、", fixtures));
        return sb.toString();
    }

    /** 场景光线：从时段 / 天气词推导（老李：场景清空镜要交代光源方向与色温） */
    public static String sceneLighting(String name, String text) {
        String context = contextOf(name, text);
        List<String> out = new ArrayList<>();
        if (containsAny(context, "深夜", "午夜", "夜", "黑")) out.add("夜景低照度，主光偏冷，局部暖色光源");
        if (context.contains("雨")) out.add("雨天散射光，低对比，地面湿润反光");
        if (containsAny(context, "黄昏", "夕阳", "傍晚")) out.add("黄昏暖橙侧逆光");
        if (containsAny(context, "清晨", "黎明", "早晨")) out.add("清晨冷调柔光");
        if (out.isEmpty() && containsAny(context, "白天", "日", "阳光", "正午")) out.add("日间自然光，主光来自窗外");
        return String.join("；", out);
    }

    /** 道具身份锚点：原文前置修饰语 + 按类型的材质最小推导 */
    public static String propAnchor(String name, String text) {
        String desc = descriptorBefore(text, name, 8);
        String material = switch (name) {
            case "剑", "刀", "匕首" -> "金属刃身，木质或皮革缠柄";
            case "书", "古籍", "信", "信封" -> "纸张与布面书脊，边缘自然磨损";
            case "伞" -> "伞骨与伞面布料";
            case "手机" -> "玻璃屏幕与金属边框";
            case "镜子" -> "玻璃镜面与木质/金属镜框";
            case "灯笼" -> "竹骨与绢面，内置暖光源";
            case "戒指", "项链", "玉佩", "令牌" -> "金属与玉石/宝石质感";
            case "琴", "笛" -> "木质/竹质本体，漆面温润";
            default -> "按原文材质描述，无则用同类器物最小推导";
        };
        String head = desc.isBlank() ? "" : desc + "，";
        return head + material + "；尺寸参考人物手掌，跨镜头保持一致";
    }

    /** 服化道清单：词表命中 + 穿/换类动词后的短语；被更长服装名包含的短词让位 */
    public static List<String> costumes(String text) {
        if (text == null || text.isBlank()) return List.of();
        Map<String, Integer> score = new LinkedHashMap<>();
        for (String w : COSTUME_WORDS) {
            int c = count(text, w);
            if (c > 0) score.merge(w, c, Integer::sum);
        }
        Matcher m = WEAR_PHRASE.matcher(text);
        while (m.find()) {
            String p = m.group(1).trim();
            if (p.length() >= 2 && p.length() <= 8 && !hasFunctionChar(p)) score.merge(p, 1, Integer::sum);
        }
        List<String> names = new ArrayList<>(score.keySet());
        names.sort((a, b) -> {
            int c = Integer.compare(score.get(b), score.get(a));
            return c != 0 ? c : Integer.compare(b.length(), a.length());
        });
        List<String> kept = new ArrayList<>();
        for (String n : names) {
            boolean covered = false;
            for (String k : kept) if (k.contains(n)) { covered = true; break; }
            if (!covered) kept.add(n);
        }
        return limit(kept, 6);
    }

    /**
     * 服化道资产锚点：版型 / 材质 / 配色 / 穿着状态。
     * 铁律：同一角色跨镜头必须同款同色；换装要显式标注场次（否则关键帧会串装）。
     */
    public static String costumeAnchor(String name, String text) {
        String desc = descriptorBefore(text, name, 8);
        String material = switch (name) {
            case "铠甲", "战甲", "盔甲", "甲胄", "胸甲", "臂甲", "护心镜" ->
                    "金属札片叠压，肩甲外扩，皮革束带收腰，磨损与划痕方向一致";
            case "长衫", "道袍", "僧袍", "袈裟", "夜行衣", "劲装", "短打" ->
                    "棉麻/丝绸垂坠，交领右衽，袖口与下摆自然垂褶，腰带收紧";
            case "旗袍", "襦裙", "罗裙", "马面裙" ->
                    "丝质贴身剪裁，盘扣与滚边清晰，裙摆有重量感，走动时开合自然";
            case "白大褂", "防化服", "制服", "工装", "校服", "护士服" ->
                    "挺括面料，明线车缝，身份标识位可替换，口袋位置固定";
            case "斗篷", "披风", "貂裘", "狐裘", "蓑衣" ->
                    "厚重外披，肩线自然下垂，毛边/草编纹理可辨，受风时单侧鼓起";
            case "斗笠", "面纱", "玉冠", "发冠", "头巾", "发簪" ->
                    "硬质配件佩于头部，边缘磨损一致，不遮挡眉眼可读区";
            case "皂靴", "布鞋", "绣鞋", "靴子" ->
                    "鞋型与鞋底厚度固定，鞋面纹样一致，落地有实感";
            case "手套", "护腕", "腰带", "披肩", "围巾", "耳坠", "项链" ->
                    "单一配饰，材质与主服装协调，佩戴位置固定不随镜头漂移";
            default -> "按原文材质描述，无则用同类服饰最小推导";
        };
        String head = desc.isBlank() ? "" : desc + "，";
        return head + material + "；同一角色跨镜头必须同款同色，换装需显式标注场次";
    }

    /** 音色清单：原文里描述音质的形容词，去重后按出现次数排序 */
    public static List<String> voices(String text) {
        if (text == null || text.isBlank()) return List.of();
        Map<String, Integer> score = new LinkedHashMap<>();
        for (String w : VOICE_WORDS) {
            int c = count(text, w);
            if (c > 0) score.merge(w, c, Integer::sum);
        }
        List<String> names = new ArrayList<>(score.keySet());
        names.sort((a, b) -> {
            int c = Integer.compare(score.get(b), score.get(a));
            return c != 0 ? c : Integer.compare(b.length(), a.length());
        });
        return limit(names, 4);
    }

    /**
     * 音色资产锚点（写进 characters[].voiceRef）：音高 / 音色 / 语速 / 一致性四条。
     * 原文没写就明确「最小推导」，不编造嗓音。
     */
    public static String voiceAnchor(String character, String text) {
        // 音色常写在下半句或紧邻的代词句里（「陈默低声说：我知道。他的嗓音清冷」），
        // 只看含名字的单句会漏，所以取「含名字的句子 + 紧随其后的他/她回指句」作上下文窗。
        StringBuilder ctx = new StringBuilder();
        List<String> ss = sentences(text);
        for (int i = 0; i < ss.size(); i++) {
            String s = ss.get(i);
            if (s.contains(character)) {
                ctx.append(s).append('。');
            } else if (i > 0 && ss.get(i - 1).contains(character)
                    && containsAny(s, "他", "她", "其", "嗓音", "声音", "声道")) {
                ctx.append(s).append('。');
            }
        }
        String context = ctx.length() > 0 ? ctx.toString() : contextOf(character, text);
        LinkedHashSet<String> uniq = new LinkedHashSet<>();
        for (String w : VOICE_WORDS) if (context.contains(w)) uniq.add(w);
        if (uniq.isEmpty()) {
            return "（原文未描述音色，按角色最小推导：音高 / 音色 / 语速待定）";
        }
        return "音色特征：" + String.join("、", limit(new ArrayList<>(uniq), 3))
                + "；同角色跨镜头音色必须一致，情绪落点跟随台词";
    }

    // ==================== 内部工具 ====================

    private static void collect(Matcher m, Map<String, Integer> score, int weight) {
        while (m.find()) score.merge(m.group(1), weight, Integer::sum);
    }

    private static String scenePrefix(String text, int idx) {
        StringBuilder sb = new StringBuilder();
        for (int k = idx - 1; k >= 0 && sb.length() < 3; k--) {
            char c = text.charAt(k);
            if (!isHan(c) || SCENE_PREFIX_STOP.indexOf(c) >= 0) break;
            sb.insert(0, c);
        }
        return sb.toString();
    }

    private static List<String> descriptors(String sentence) {
        List<String> out = new ArrayList<>();
        // 只取「穿戴」类修饰语；拿着/握着 属于道具，按人物·道具分离原则不写进人物锚点
        Matcher wear = Pattern.compile("(?:穿着?|身着|披着?|戴着?|留着?|梳着?|扎着?|系着?)([^，。；！？\\n]{2,10})").matcher(sentence);
        while (wear.find()) out.add(wear.group(1).trim());
        Matcher color = Pattern.compile("([白黑红蓝灰青金银米棕绿紫橙]色?的?[\\u4e00-\\u9fa5]{1,4}(?:衣|衫|裙|袍|披风|外套|西装|风衣|长发|短发|眼|瞳|头发))").matcher(sentence);
        while (color.find()) out.add(color.group(1).trim());
        Matcher hair = Pattern.compile("(短发|长发|马尾|寸头|卷发|直发|光头|胡须|眼镜|疤痕|纹身)").matcher(sentence);
        while (hair.find()) out.add(hair.group(1));
        return out;
    }

    /** 名字附近的一句上下文（优先含名字的句子） */
    private static String contextOf(String name, String text) {
        if (text == null) return "";
        for (String s : sentences(text)) if (s.contains(name)) return s;
        return name;
    }

    /** 动词 / 助词：修饰语回溯到它为止，只留它之后的部分 */
    private static final String DESC_BREAK = "了着是在把被让从向对又也就都整理拿握看读放写坐站走说顺";

    /** 量词 / 代词：修饰语开头的这些字一律剥掉 */
    private static final String[] DESC_LEAD = {"一", "这", "那", "个", "把", "本", "张", "件", "条", "只",
            "枚", "块", "支", "位", "名", "他", "她", "它", "我", "你", "们", "其", "此"};

    /** 名字前最多 max 个汉字的修饰语（「一本泛黄的古籍」→「泛黄」） */
    private static String descriptorBefore(String text, String name, int max) {
        if (text == null) return "";
        int i = text.indexOf(name);
        if (i <= 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int k = i - 1; k >= 0 && sb.length() < max; k--) {
            char c = text.charAt(k);
            if (!isHan(c)) break;
            sb.insert(0, c);
        }
        String s = sb.toString();
        int cut = -1;
        for (int k = 0; k < s.length(); k++) if (DESC_BREAK.indexOf(s.charAt(k)) >= 0) cut = k;
        if (cut >= 0) s = s.substring(cut + 1);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String stop : DESC_LEAD) {
                if (s.startsWith(stop)) { s = s.substring(stop.length()); changed = true; }
            }
        }
        while (s.endsWith("的")) s = s.substring(0, s.length() - 1);
        // 位置词不是外观修饰语（「门口的风铃」→ 空）
        boolean trimmed = true;
        while (trimmed) {
            trimmed = false;
            for (String loc : new String[]{"门口", "窗边", "桌上", "地上", "墙上", "床边", "手中",
                    "手里", "身旁", "门外", "屋里", "眼前"}) {
                if (s.endsWith(loc) && s.length() <= loc.length() + 1) { s = s.substring(0, s.length() - loc.length()); trimmed = true; }
            }
        }
        return s;
    }

    private static List<String> sentences(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String s : text.split("[。！？；\\n]")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static boolean belongsToScene(String prop, List<String> sceneNames) {
        for (String sc : sceneNames) {
            if (!sc.contains(prop)) continue;
            // 单字道具（书）只要落在场景名（旧书店…）里就让位；多字道具（镜子）只在场景是地点时才让位
            if (prop.length() == 1) return true;
            for (String suffix : SCENE_SUFFIXES) {
                if (sc.endsWith(suffix)) return true;
            }
        }
        return false;
    }

    private static List<String> dropSubstrings(List<String> names) {
        List<String> out = new ArrayList<>();
        for (String n : names) {
            boolean covered = false;
            for (String other : names) {
                if (!other.equals(n) && other.contains(n)) { covered = true; break; }
            }
            if (!covered) out.add(n);
        }
        return out;
    }

    private static List<String> limit(List<String> list, int max) {
        return list.size() <= max ? list : new ArrayList<>(list.subList(0, max));
    }

    private static int count(String text, String word) {
        int n = 0, i = 0;
        while ((i = text.indexOf(word, i)) >= 0) { n++; i += word.length(); }
        return n;
    }

    private static boolean hasFunctionChar(String s) {
        for (int i = 0; i < s.length(); i++) if (FUNCTION_CHARS.indexOf(s.charAt(i)) >= 0) return true;
        return false;
    }

    private static boolean containsAnyChar(String s, String chars) {
        for (int i = 0; i < s.length(); i++) if (chars.indexOf(s.charAt(i)) >= 0) return true;
        return false;
    }

    private static boolean containsAny(String text, String... words) {
        if (text == null) return false;
        for (String w : words) if (text.contains(w)) return true;
        return false;
    }

    private static boolean isHan(char c) {
        return c >= '\u4e00' && c <= '\u9fa5';
    }
}
