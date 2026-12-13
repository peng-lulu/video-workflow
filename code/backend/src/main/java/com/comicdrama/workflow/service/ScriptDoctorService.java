package com.comicdrama.workflow.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 剧本医生：剧本生成后、分镜生成前的自动体检。
 *
 * <p>体检五类风险：逻辑漏洞 / 人设漂移 / 台词重复 / 节奏塌陷 / 时长不可行。
 * 输出 PASS / WARN / FAIL 清单 + 修改建议。纯确定性规则，不依赖模型，便于单测与离线运行。</p>
 */
@Service
public class ScriptDoctorService {

    public static final String PASS = "PASS";
    public static final String WARN = "WARN";
    public static final String FAIL = "FAIL";

    private static final Pattern EPISODE_HEAD = Pattern.compile(
            "^第\\s*[一二三四五六七八九十百零两0-9]+\\s*集.*$");
    private static final Pattern SCENE_HEAD = Pattern.compile(
            "^(第\\s*[一二三四五六七八九十百零两0-9]+\\s*[场幕]"
                    + "|场景\\s*[一二三四五六七八九十百零两0-9]+"
                    + "|\\d+\\s*[、.．]\\s*(内景|外景|INT|EXT)"
                    + "|(内景|外景|INT|EXT)(\\s|$|[·:：.、])).*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DIALOGUE = Pattern.compile(
            "^([\\p{IsHan}A-Za-z0-9·]{1,10})(?:（[^）]{0,24}）|\\([^)]{0,24}\\))?\\s*[：:]\\s*(.+)$");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(TODO|XXX|【\\s*待[定补]\\s*】|待补充|此处省略|待定稿)", Pattern.CASE_INSENSITIVE);

    /** 形如「场景：」「时间：」的字段行，不能当角色台词。 */
    private static final Set<String> NON_SPEAKERS = Set.of(
            "场景", "时间", "地点", "人物", "角色", "内景", "外景", "字幕", "镜头", "画面",
            "备注", "道具", "服装", "音效", "音乐", "转场", "标题", "集数", "片名", "旁白提示",
            "INT", "EXT", "SFX", "BGM");

    private static final Pattern CONFLICT_WORDS = Pattern.compile(
            "打|踢|推|拽|摔|砸|冲|跑|追|逃|喊|吼|哭|笑|抱|吻|扇|刀|枪|血|跪|撞|撕|泼|爆|耳光|抢|夺");

    /** 一次体检的输入。 */
    public record Input(String script, List<Map<String, Object>> cast, int targetDurationSec) {
        public Input {
            script = script == null ? "" : script;
            cast = cast == null ? List.of() : cast;
        }
    }

    public Map<String, Object> diagnose(String script, List<Map<String, Object>> cast, int targetDurationSec) {
        return diagnose(new Input(script, cast, targetDurationSec));
    }

    public Map<String, Object> diagnose(Input in) {
        List<ParsedLine> lines = parseLines(in.script());
        List<Scene> scenes = buildScenes(lines);
        List<Map<String, Object>> issues = new ArrayList<>();

        int dialogueChars = lines.stream().filter(l -> l.kind == Kind.DIALOGUE)
                .mapToInt(l -> l.text.replaceAll("\\s", "").length()).sum();
        int dialogueLines = (int) lines.stream().filter(l -> l.kind == Kind.DIALOGUE).count();
        int actionLines = (int) lines.stream().filter(l -> l.kind == Kind.ACTION).count();
        int episodeCount = (int) lines.stream().filter(l -> l.kind == Kind.EPISODE).count();
        int estimated = Math.max(1, (int) Math.round(
                dialogueChars / 4.5 + actionLines * 2.0 + scenes.size() * 1.5));

        checkDuration(issues, in.targetDurationSec(), estimated, dialogueChars, scenes.size());
        checkLogic(issues, lines, scenes);
        checkCharacters(issues, in.cast(), lines, dialogueLines);
        checkDialogueRepeat(issues, lines);
        checkPacing(issues, lines, scenes, dialogueChars, actionLines, estimated, in.targetDurationSec());

        issues.sort(Comparator
                .comparingInt((Map<String, Object> i) -> levelRank(String.valueOf(i.get("level"))))
                .thenComparing(i -> String.valueOf(i.get("category"))));

        String verdict = issues.stream().anyMatch(i -> FAIL.equals(i.get("level"))) ? FAIL
                : issues.stream().anyMatch(i -> WARN.equals(i.get("level"))) ? WARN : PASS;

        Set<String> suggestions = new LinkedHashSet<>();
        for (Map<String, Object> i : issues) {
            String s = String.valueOf(i.getOrDefault("suggestion", "")).trim();
            if (!s.isEmpty()) suggestions.add(s);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("scenes", scenes.size());
        stats.put("episodes", episodeCount);
        stats.put("dialogueLines", dialogueLines);
        stats.put("actionLines", actionLines);
        stats.put("dialogueChars", dialogueChars);
        stats.put("characters", lines.stream().filter(l -> l.kind == Kind.DIALOGUE)
                .map(l -> l.speaker).distinct().count());
        stats.put("estimatedSeconds", estimated);
        stats.put("targetSeconds", in.targetDurationSec());

        long fails = issues.stream().filter(i -> FAIL.equals(i.get("level"))).count();
        long warns = issues.stream().filter(i -> WARN.equals(i.get("level"))).count();
        String summary = switch (verdict) {
            case PASS -> "通过：未发现明显风险（预计 " + estimated + " 秒）";
            case WARN -> "有风险：0 项致命 · " + warns + " 项警告（预计 " + estimated + " 秒）";
            default -> "需返修：" + fails + " 项致命 · " + warns + " 项警告（预计 " + estimated + " 秒）";
        };

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("verdict", verdict);
        report.put("summary", summary);
        report.put("issues", issues);
        report.put("suggestions", new ArrayList<>(suggestions));
        report.put("stats", stats);
        return report;
    }

    // ==================== 解析 ====================

    private enum Kind { SCENE, EPISODE, DIALOGUE, ACTION }

    private static final class ParsedLine {
        final int no;
        final String raw;
        final Kind kind;
        final String speaker;
        final String text;
        final int sceneIndex;

        ParsedLine(int no, String raw, Kind kind, String speaker, String text, int sceneIndex) {
            this.no = no;
            this.raw = raw;
            this.kind = kind;
            this.speaker = speaker;
            this.text = text;
            this.sceneIndex = sceneIndex;
        }
    }

    private static final class Scene {
        final String heading;
        final int lineNo;
        final List<ParsedLine> dialogue = new ArrayList<>();
        final List<ParsedLine> actions = new ArrayList<>();

        Scene(String heading, int lineNo) {
            this.heading = heading;
            this.lineNo = lineNo;
        }
    }

    private static List<ParsedLine> parseLines(String script) {
        List<ParsedLine> out = new ArrayList<>();
        String normalized = script.replace("\r\n", "\n").replace('\r', '\n');
        String[] rawLines = normalized.split("\n", -1);
        int sceneIndex = -1;
        for (int i = 0; i < rawLines.length; i++) {
            String t = rawLines[i].trim();
            if (t.isEmpty()) continue;
            int no = i + 1;
            if (EPISODE_HEAD.matcher(t).matches()) {
                out.add(new ParsedLine(no, t, Kind.EPISODE, "", t, sceneIndex));
                continue;
            }
            if (SCENE_HEAD.matcher(t).matches()) {
                sceneIndex++;
                out.add(new ParsedLine(no, t, Kind.SCENE, "", t, sceneIndex));
                continue;
            }
            Matcher dm = DIALOGUE.matcher(t);
            if (dm.matches()) {
                String speaker = dm.group(1).trim();
                String text = dm.group(2).trim();
                if (!NON_SPEAKERS.contains(speaker.toUpperCase(Locale.ROOT))
                        && !NON_SPEAKERS.contains(speaker) && !text.isEmpty()) {
                    out.add(new ParsedLine(no, t, Kind.DIALOGUE, speaker, text, sceneIndex));
                    continue;
                }
            }
            out.add(new ParsedLine(no, t, Kind.ACTION, "", t, sceneIndex));
        }
        return out;
    }

    private static List<Scene> buildScenes(List<ParsedLine> lines) {
        List<Scene> scenes = new ArrayList<>();
        Scene current = null;
        for (ParsedLine l : lines) {
            if (l.kind == Kind.SCENE) {
                current = new Scene(l.raw, l.no);
                scenes.add(current);
            } else if (l.kind == Kind.DIALOGUE) {
                if (current == null) {
                    current = new Scene("（未标注场次）", l.no);
                    scenes.add(current);
                }
                current.dialogue.add(l);
            } else if (l.kind == Kind.ACTION) {
                if (current == null) {
                    current = new Scene("（未标注场次）", l.no);
                    scenes.add(current);
                }
                current.actions.add(l);
            }
        }
        return scenes;
    }

    // ==================== 五类检查 ====================

    private static void checkDuration(List<Map<String, Object>> issues, int target,
                                      int estimated, int dialogueChars, int scenes) {
        if (target <= 0) {
            issue(issues, "INFO", "duration", "时长未设定目标",
                    "预计成片 " + estimated + " 秒（对白 " + dialogueChars + " 字 / " + scenes + " 场）",
                    "如需时长体检，请填写目标时长后再跑一次。", 0);
            return;
        }
        double ratio = estimated * 1.0 / target;
        if (ratio > 1.3) {
            issue(issues, FAIL, "duration", "时长不可行：严重超长",
                    String.format(Locale.ROOT, "预计 %.0f%% 目标时长（%d 秒 / 目标 %d 秒）", ratio * 100, estimated, target),
                    "删减支线场次或压缩对白；也可拆成多集，每集控制在 " + target + " 秒内。", 0);
        } else if (ratio > 1.1) {
            issue(issues, WARN, "duration", "时长偏长",
                    String.format(Locale.ROOT, "预计 %.0f%% 目标时长（%d 秒 / 目标 %d 秒）", ratio * 100, estimated, target),
                    "砍掉重复信息或合并相邻场次，留出 10% 余量给运镜与停顿。", 0);
        } else if (ratio < 0.5) {
            issue(issues, WARN, "duration", "时长偏短：内容撑不满",
                    String.format(Locale.ROOT, "预计仅 %.0f%% 目标时长（%d 秒 / 目标 %d 秒）", ratio * 100, estimated, target),
                    "补一个反转/冲突场次，或增加动作与情绪停顿。", 0);
        }
    }

    private static void checkLogic(List<Map<String, Object>> issues, List<ParsedLine> lines, List<Scene> scenes) {
        Map<String, Integer> headingCount = new LinkedHashMap<>();
        String prevHeading = null;
        int emptyScenes = 0;
        for (Scene s : scenes) {
            String key = s.heading.replaceAll("\\s+", "");
            headingCount.merge(key, 1, Integer::sum);
            if (prevHeading != null && prevHeading.equals(key)) {
                issue(issues, WARN, "logic", "相邻场次重复",
                        "第 " + s.lineNo + " 行与上一场的场景标题完全相同：" + s.heading,
                        "删掉重复的场次标题，或确认是否是误粘贴。", s.lineNo);
            }
            prevHeading = key;
            if (s.dialogue.isEmpty() && s.actions.isEmpty()) {
                emptyScenes++;
                issue(issues, WARN, "logic", "空场次",
                        "第 " + s.lineNo + " 行「" + s.heading + "」之后没有任何对白或动作。",
                        "补内容或删除该场次，避免分镜时空跑。", s.lineNo);
            }
        }
        headingCount.forEach((h, c) -> {
            if (c > 3) {
                issue(issues, "INFO", "logic", "同一场景反复出现",
                        "「" + h + "」出现 " + c + " 次。",
                        "确认每次都有新信息；否则合并场次。", 0);
            }
        });
        if (scenes.isEmpty()) {
            issue(issues, WARN, "logic", "没有可识别的场次",
                    "全文没有场次标题，也没有对白/动作行。",
                    "按「第1场 内景 客厅 夜」的格式补场次标题。", 0);
        }
        if (!lines.isEmpty() && lines.get(0).kind != Kind.SCENE) {
            issue(issues, "INFO", "logic", "开场前没有场次标题",
                    "第一行不是场次标题，分镜时容易丢上下文。",
                    "在开头补「第1场 内景/外景 地点 时间」。", lines.get(0).no);
        }
        for (ParsedLine l : lines) {
            Matcher m = PLACEHOLDER.matcher(l.raw);
            if (m.find()) {
                issue(issues, WARN, "logic", "残留占位符",
                        "第 " + l.no + " 行含「" + m.group() + "」：" + tail(l.raw, 40),
                        "把占位内容补完再进分镜，否则模型会自由发挥。", l.no);
            }
        }
        if (!lines.isEmpty()) {
            ParsedLine last = lines.get(lines.size() - 1);
            String t = last.raw.trim();
            if (t.endsWith("？") || t.endsWith("?") || t.endsWith("……") || t.endsWith("...")) {
                issue(issues, WARN, "logic", "结尾悬而未决",
                        "最后一句停在问句/省略号：" + tail(t, 40),
                        "补一个落点（结果、反转或钩子），否则观众不知道这集结束了没有。", last.no);
            }
        }
    }

    private static void checkCharacters(List<Map<String, Object>> issues, List<Map<String, Object>> cast,
                                        List<ParsedLine> lines, int dialogueLines) {
        List<String> speakers = lines.stream().filter(l -> l.kind == Kind.DIALOGUE)
                .map(l -> l.speaker).distinct().toList();
        List<String> castNames = new ArrayList<>();
        for (Map<String, Object> c : cast) {
            String name = str(c.get("name"));
            if (name.isBlank()) name = str(c.get("id"));
            if (!name.isBlank()) castNames.add(name.trim());
        }
        if (castNames.isEmpty()) {
            if (speakers.isEmpty() && dialogueLines == 0) {
                issue(issues, WARN, "character", "全篇没有对白",
                        "没有识别到「角色：台词」格式的对白。",
                        "确认台词格式；纯动作剧本可忽略。", 0);
            }
            return;
        }
        int unknown = 0;
        for (String s : speakers) {
            if (matchesAny(s, castNames)) continue;
            if (++unknown > 6) break;
            issue(issues, WARN, "character", "人设漂移：台词角色不在台账",
                    "「" + s + "」有台词，但资产台账里没有这个角色。",
                    "在资产台账补该角色，或把台词改挂到已有角色名下。", 0);
        }
        int unused = 0;
        String fullText = String.join("\n", lines.stream().map(l -> l.raw).toList());
        for (String name : castNames) {
            if (fullText.contains(name)) continue;
            if (++unused > 6) break;
            issue(issues, WARN, "character", "角色未登场",
                    "台账角色「" + name + "」在剧本里一次都没出现。",
                    "删掉该角色，或补一场他的戏；否则资产白白占位。", 0);
        }
        for (int i = 0; i < speakers.size(); i++) {
            for (int j = i + 1; j < speakers.size(); j++) {
                String a = speakers.get(i);
                String b = speakers.get(j);
                if (a.equals(b)) continue;
                if ((a.contains(b) || b.contains(a)) && Math.min(a.length(), b.length()) >= 2) {
                    issue(issues, "INFO", "character", "疑似同一角色的多种称呼",
                            "「" + a + "」与「" + b + "」互为包含关系。",
                            "统一称呼或在台账里配置别名，避免生成两张脸。", 0);
                }
            }
        }
    }

    private static void checkDialogueRepeat(List<Map<String, Object>> issues, List<ParsedLine> lines) {
        List<ParsedLine> dlg = lines.stream().filter(l -> l.kind == Kind.DIALOGUE).toList();
        Map<String, List<ParsedLine>> exact = new LinkedHashMap<>();
        for (ParsedLine l : dlg) {
            String key = normalize(l.text);
            if (key.length() >= 6) exact.computeIfAbsent(key, k -> new ArrayList<>()).add(l);
        }
        int reported = 0;
        for (Map.Entry<String, List<ParsedLine>> e : exact.entrySet()) {
            if (e.getValue().size() < 2 || reported++ >= 5) continue;
            ParsedLine first = e.getValue().get(0);
            ParsedLine second = e.getValue().get(1);
            issue(issues, WARN, "dialogue", "台词重复",
                    "第 " + first.no + " 行与第 " + second.no + " 行几乎一模一样：" + tail(first.text, 30),
                    "保留信息量最大的一句，另一句改成新信息或动作。", second.no);
        }
        int near = 0;
        for (int i = 0; i < dlg.size() && near < 5; i++) {
            String a = normalize(dlg.get(i).text);
            if (a.length() < 10) continue;
            for (int j = i + 1; j < dlg.size() && near < 5; j++) {
                String b = normalize(dlg.get(j).text);
                if (b.length() < 10 || a.equals(b)) continue;
                if (bigramJaccard(a, b) >= 0.85) {
                    near++;
                    issue(issues, WARN, "dialogue", "台词高度雷同",
                            "第 " + dlg.get(i).no + " 行与第 " + dlg.get(j).no + " 行相似度很高：" + tail(dlg.get(i).text, 24),
                            "换措辞或删掉一句，别让观众听出复读。", dlg.get(j).no);
                }
            }
        }
    }

    private static void checkPacing(List<Map<String, Object>> issues, List<ParsedLine> lines,
                                    List<Scene> scenes, int dialogueChars, int actionLines,
                                    int estimated, int target) {
        int run = 0;
        int maxRun = 0;
        int maxRunLine = 0;
        for (ParsedLine l : lines) {
            if (l.kind == Kind.DIALOGUE) {
                run++;
                if (run > maxRun) {
                    maxRun = run;
                    maxRunLine = l.no;
                }
            } else {
                run = 0;
            }
        }
        if (maxRun >= 10) {
            issue(issues, WARN, "pacing", "节奏塌陷：连续纯对白",
                    "第 " + maxRunLine + " 行附近连续 " + maxRun + " 句对白，没有动作或画面提示。",
                    "每 4-6 句插一个动作/反应镜头，或把一段对白拆成两个场次。", maxRunLine);
        }
        for (Scene s : scenes) {
            int chars = s.dialogue.stream().mapToInt(d -> d.text.length()).sum();
            if (chars >= 300 && s.actions.isEmpty()) {
                issue(issues, WARN, "pacing", "单场信息过载",
                        "「" + tail(s.heading, 24) + "」一场就有 " + chars + " 字对白、零动作。",
                        "拆场或加反应镜头；观众需要呼吸。", s.lineNo);
            }
        }
        if (actionLines == 0) {
            issue(issues, WARN, "pacing", "全篇没有动作行",
                    "所有内容都是对白，分镜只能拍两张脸。",
                    "补动作、走位、道具特写等画面提示。", 0);
        } else {
            boolean conflict = scenes.stream().flatMap(s -> s.actions.stream())
                    .anyMatch(a -> CONFLICT_WORDS.matcher(a.raw).find());
            if (!conflict) {
                issue(issues, WARN, "pacing", "缺少冲突/动作节拍",
                        "动作行里没有打、跑、摔、喊等冲突词。",
                        "至少给一场戏加一个可视化的冲突动作。", 0);
            }
        }
        if (target > 0 && scenes.size() > Math.max(3, target / 8)) {
            issue(issues, WARN, "pacing", "场次过碎",
                    scenes.size() + " 场塞进 " + target + " 秒，平均每场不足 " + Math.max(1, target / scenes.size()) + " 秒。",
                    "合并功能性重复的场次。", 0);
        }
        if (!scenes.isEmpty() && estimated / scenes.size() > 45) {
            issue(issues, WARN, "pacing", "单场平均过长",
                    "平均每场约 " + (estimated / scenes.size()) + " 秒。",
                    "长场拆成起承转合更清楚的小场。", 0);
        }
    }

    // ==================== 工具 ====================

    private static void issue(List<Map<String, Object>> issues, String level, String category,
                              String title, String detail, String suggestion, int line) {
        Map<String, Object> i = new LinkedHashMap<>();
        i.put("level", level);
        i.put("category", category);
        i.put("title", title);
        i.put("detail", detail);
        i.put("suggestion", suggestion);
        if (line > 0) i.put("line", line);
        issues.add(i);
    }

    private static int levelRank(String level) {
        return switch (level) {
            case FAIL -> 0;
            case WARN -> 1;
            default -> 2;
        };
    }

    private static boolean matchesAny(String speaker, List<String> names) {
        for (String n : names) {
            if (n.equals(speaker) || n.contains(speaker) || speaker.contains(n)) return true;
        }
        return false;
    }

    private static String normalize(String s) {
        return s.replaceAll("[\\s，。！？、；：“”‘’…—,.!?;:\"'()（）]", "");
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    private static double bigramJaccard(String a, String b) {
        Set<String> sa = bigrams(a);
        Set<String> sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return 0;
        Set<String> inter = new LinkedHashSet<>(sa);
        inter.retainAll(sb);
        Set<String> union = new LinkedHashSet<>(sa);
        union.addAll(sb);
        return inter.size() * 1.0 / union.size();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String tail(String s, int n) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
