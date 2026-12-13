package com.comicdrama.workflow.service;

import com.comicdrama.workflow.dto.SkillExecutorSpec;
import com.comicdrama.workflow.dto.SkillInput;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillOutput;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Skill 注册表：内置清单 + 扫描本机 agent skill 目录。
 *
 * 扫描口径：D:/AgentDirs/.agents/skills/&lt;id&gt;/SKILL.md，解析 frontmatter 的 name/description。
 * 坏文件只记日志并跳过，绝不让一处 SKILL.md 格式问题把 /api/skills 打成 500。
 */
@Service
public class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);
    private static final String DEFAULT_AGENTS_DIR = "D:/AgentDirs/.agents/skills";

    @Value("${skills.agents-dir:}")
    private String agentsDirRaw;

    private final Map<String, SkillManifest> skills = new LinkedHashMap<>();
    private final LocalTemplateRenderer renderer;

    public SkillRegistry(LocalTemplateRenderer renderer) {
        this.renderer = renderer;
    }

    @PostConstruct
    public void init() {
        registerBuiltins();
        int builtin = skills.size();
        scanAgentSkills();
        log.info("[skill-registry] 已注册 {} 个 skill（内置 {}，外部 {}），agent 目录 = {}",
                skills.size(), builtin, skills.size() - builtin, agentsDir());
    }

    public List<SkillManifest> list() {
        return new ArrayList<>(skills.values());
    }

    public SkillManifest get(String id) {
        return id == null ? null : skills.get(id);
    }

    public int size() {
        return skills.size();
    }

    private Path agentsDir() {
        String raw = agentsDirRaw == null || agentsDirRaw.isBlank() ? DEFAULT_AGENTS_DIR : agentsDirRaw.trim();
        return Path.of(raw);
    }

    // ==================== 内置清单 ====================

    private void registerBuiltins() {
        add(builtinPromptPolish());
        add(builtinImageGen());
        add(builtinTemplateRender());
        add(builtinVideoGen());
        add(builtinTts());
        add(builtinFrameQa());
    }

    private void add(SkillManifest m) {
        if (skills.containsKey(m.getId())) {
            log.warn("[skill-registry] 重复 skill id，保留先注册的: {}", m.getId());
            return;
        }
        skills.put(m.getId(), m);
    }

    private SkillManifest builtinPromptPolish() {
        SkillManifest m = base("prompt-polish", "提示词润化", "text", "✨",
                "把一句粗糙提示词补成可直接生图/生视频的完整提示词（主体/动作/场景/光线/运镜/风格）。", "text");
        m.getTags().addAll(List.of("文本", "提示词", "可画布"));
        m.getInputs().add(in("prompt", "原始提示词", "textarea", true, null,
                "雨夜，女孩撑伞回头"));
        m.getInputs().add(in("style", "目标风格", "select", false, "写实电影感",
                "写实电影感", "国漫", "日漫", "水墨", "赛博朋克"));
        m.getInputs().add(in("maxLength", "长度上限（字）", "number", false, 300));
        m.getOutputs().add(out("polished", "润化结果", "text"));
        m.getExecutor().setModel("text");
        m.getExecutor().setPrompt("""
                你是资深漫剧/短视频提示词工程师。请把下面的提示词润化成可直接用于生图/生视频的高质量提示词。
                要求：
                1. 保持原意，只补强：主体、动作、场景、光线、镜头/景别、运镜、风格。
                2. 不要解释，不要标题，不要 Markdown 代码块，只输出润化后的提示词正文。
                3. 语言：简体中文（专有名词可保留英文）。
                4. 目标风格：{{style}}。
                5. 长度控制在 {{maxLength}} 字以内。

                【原始提示词】
                {{prompt}}
                """);
        return m;
    }

    private SkillManifest builtinImageGen() {
        SkillManifest m = base("image-gen", "文生图", "image", "🖼",
                "提示词 → 图片（magpie 网关 Xing-Image2.0），产物落 media/xing-image/ 可直接回看。", "image");
        m.getTags().addAll(List.of("图像", "生图", "可画布"));
        m.getInputs().add(in("prompt", "画面提示词", "textarea", true, null,
                "雨夜霓虹街道，女孩撑透明伞回头，电影感，浅景深"));
        m.getInputs().add(in("size", "尺寸", "select", false, "1024x576",
                "1024x576", "1024x1024", "576x1024"));
        m.getOutputs().add(out("image", "图片地址", "image"));
        m.getOutputs().add(out("prompt", "实际提示词", "text"));
        m.getExecutor().setModel("image");
        return m;
    }

    private SkillManifest builtinTemplateRender() {
        SkillManifest m = base("template-render", "模板出片", "template", "🎞",
                "本地 OpenMotion 模板出片（headless Chrome + ffmpeg）：可以一句话描述包装让模型选模板填参数，也可以手填模板与文案；支持 3 秒预览。", "template");
        m.getTags().addAll(List.of("动效", "模板", "视频", "对话式", "可画布"));
        m.getInputs().add(in("prompt", "一句话描述包装", "textarea", false, null,
                "例：做一个 5 秒片头，标题《雨夜修表匠》，副标题「陈默 · 倒着走的怀表」，冷色霓虹"));
        List<String> ids = templateIds();
        SkillInput tpl = in("templateId", "模板（手动）", ids.isEmpty() ? "text" : "select", false, null);
        if (!ids.isEmpty()) {
            tpl.setOptions(ids);
        }
        m.getInputs().add(tpl);
        SkillInput texts = in("texts", "文案参数（JSON）", "textarea", false, null);
        texts.setPlaceholder("{\"title\":\"标题\",\"subtitle\":\"副标题\"}（缺省字段用模板默认值）");
        m.getInputs().add(texts);
        m.getInputs().add(in("preview", "3 秒预览", "switch", false, false));
        m.getOutputs().add(out("video", "成片地址", "video"));
        m.getOutputs().add(out("reply", "助手回复", "text"));
        m.getOutputs().add(out("templateId", "模板 ID", "text"));
        m.getOutputs().add(out("texts", "文案参数", "json"));
        m.getOutputs().add(out("missing", "还缺字段", "json"));
        m.getExecutor().setModel("template");
        return m;
    }

    private SkillManifest builtinVideoGen() {
        SkillManifest m = base("video-gen", "视频生成", "video", "🎬",
                "提示词 → 短视频（豆包 Seedance / 星辰 Xing-Video2.1 两条链路），产物含视频地址、实测时长与画面规格。", "video");
        m.getTags().addAll(List.of("视频", "豆包", "星辰", "可画布"));
        m.getInputs().add(in("prompt", "视频提示词", "textarea", true, null, "镜头缓慢推进，雨滴落在伞面"));
        m.getInputs().add(in("duration", "时长（秒）", "number", false, 4));
        m.getInputs().add(in("model", "视频引擎", "select", false, "doubao", "doubao", "magpie:xing"));
        SkillInput refs = in("refImages", "参考图（每行一个）", "list", false, null);
        refs.setPlaceholder("/media/xing-image/xxx.jpg\nhttps://example.com/ref.png");
        m.getInputs().add(refs);
        m.getOutputs().add(out("video", "视频地址", "video"));
        m.getOutputs().add(out("duration", "实际时长（秒）", "text"));
        m.getOutputs().add(out("specs", "画面规格", "text"));
        m.getOutputs().add(out("model", "视频引擎", "text"));
        m.getExecutor().setModel("video");
        return m;
    }

    private SkillManifest builtinTts() {
        SkillManifest m = base("tts-narration", "语音配音", "audio", "🔊",
                "文本 → 配音音频（magpie /v1/audio/speech，MiniMax Speech），产物可直接回放。", "audio");
        m.getTags().addAll(List.of("音频", "配音", "TTS", "可画布"));
        m.getInputs().add(in("text", "配音文本", "textarea", true, null, "那天的雨，比记忆里更冷。"));
        m.getInputs().add(in("voice", "音色", "text", false, "female-shaonv"));
        m.getOutputs().add(out("audio", "音频地址", "audio"));
        m.getOutputs().add(out("duration", "时长（秒）", "text"));
        m.getOutputs().add(out("voice", "音色", "text"));
        m.getExecutor().setModel("audio");
        return m;
    }

    private SkillManifest builtinFrameQa() {
        SkillManifest m = base("frame-qa", "成片质检", "qa", "🔍",
                "成片审片：ffprobe 技术检测 + 抽帧 + 视觉链评分，输出 verdict / scores / issues / summary。", "qa");
        m.getTags().addAll(List.of("质检", "审片", "评分", "可画布"));
        m.getInputs().add(in("videoUrl", "成片地址", "text", true, null, "/media/merged/xxx.mp4"));
        m.getInputs().add(in("criteria", "质检关注点", "text", false, "人物一致性、构图、文字乱码"));
        m.getInputs().add(in("expectedDuration", "预期时长（秒，可选）", "number", false, null));
        m.getInputs().add(in("clipCount", "计划镜头数（可选）", "number", false, null));
        m.getOutputs().add(out("verdict", "结论", "text"));
        m.getOutputs().add(out("scores", "维度评分", "json"));
        m.getOutputs().add(out("issues", "问题清单", "json"));
        m.getOutputs().add(out("summary", "总评", "text"));
        m.getOutputs().add(out("reportUrl", "报告 JSON", "text"));
        m.getExecutor().setModel("qa");
        return m;
    }

    /** 本地模板 catalog 的 id 列表（读不到就返回空，字段退化为文本输入）。 */
    private List<String> templateIds() {
        try {
            Map<String, Object> catalog = renderer.getCatalog();
            Object tpls = catalog == null ? null : catalog.get("templates");
            List<String> ids = new ArrayList<>();
            if (tpls instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> t && t.get("id") != null) {
                        ids.add(String.valueOf(t.get("id")));
                    }
                }
            }
            return ids;
        } catch (Exception e) {
            log.warn("[skill-registry] 读取模板 catalog 失败，template-render 的模板字段退化为文本输入: {}", e.getMessage());
            return List.of();
        }
    }

    private static SkillManifest base(String id, String name, String category, String icon, String desc, String execType) {
        SkillManifest m = new SkillManifest();
        m.setId(id);
        m.setName(name);
        m.setCategory(category);
        m.setIcon(icon);
        m.setDescription(desc);
        m.setSource("builtin");
        m.setExecutor(new SkillExecutorSpec(execType));
        return m;
    }

    /**
     * 参数定义快捷方法。额外字符串的含义按类型区分：
     * select 的多个字符串是选项；text/textarea 的第一个字符串是 placeholder 示例。
     */
    private static SkillInput in(String name, String label, String type, boolean required, Object def, String... hints) {
        SkillInput i = new SkillInput(name, label, type, required);
        i.setDefaultValue(def);
        if (hints != null && hints.length > 0) {
            if ("select".equals(type)) {
                i.setOptions(Arrays.asList(hints));
            } else {
                i.setPlaceholder(hints[0]);
            }
        }
        return i;
    }

    private static SkillOutput out(String name, String label, String kind) {
        return new SkillOutput(name, label, kind);
    }

    // ==================== 外部 agent skills ====================

    private void scanAgentSkills() {
        Path root = agentsDir();
        if (!Files.isDirectory(root)) {
            log.warn("[skill-registry] agent skill 目录不存在，跳过: {}", root);
            return;
        }
        List<Path> dirs;
        try (Stream<Path> s = Files.list(root)) {
            dirs = s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.warn("[skill-registry] 列目录失败 {}: {}", root, e.getMessage());
            return;
        }
        int ok = 0, skipped = 0;
        for (Path dir : dirs) {
            Path md = dir.resolve("SKILL.md");
            if (!Files.isRegularFile(md)) continue;
            try {
                SkillManifest m = fromSkillMd(dir.getFileName().toString(), md);
                if (skills.containsKey(m.getId())) {
                    log.warn("[skill-registry] agent skill 与已有 id 重名，跳过: {}", m.getId());
                    skipped++;
                    continue;
                }
                skills.put(m.getId(), m);
                ok++;
            } catch (Exception e) {
                skipped++;
                log.warn("[skill-registry] 跳过坏 SKILL.md {}: {}", md, e.getMessage());
            }
        }
        log.info("[skill-registry] agent 目录扫描完成：{} 个可用，{} 个跳过", ok, skipped);
    }

    /** SKILL.md → manifest：id 用目录名，name/description 取 frontmatter，正文作为文本执行器的指南。 */
    private SkillManifest fromSkillMd(String dirName, Path md) throws IOException {
        String raw = Files.readString(md);
        Frontmatter fm = parseFrontmatter(raw);
        String id = sanitizeId(dirName);
        String name = fm.name == null || fm.name.isBlank() ? dirName : fm.name.trim();
        String description = fm.description == null ? "" : fm.description.trim();
        String body = fm.body == null ? raw : fm.body.trim();
        if (body.length() > 2500) body = body.substring(0, 2500) + "\n…（SKILL.md 已截断）";
        String safeName = name.replace("{{", "").replace("}}", "");

        SkillManifest m = new SkillManifest();
        m.setId(id);
        m.setName(name);
        m.setDescription(description.isBlank() ? "Agent skill（SKILL.md）" : description);
        m.setCategory("agent");
        m.setIcon("🧩");
        m.setSource("agents");
        m.setPath(md.toAbsolutePath().toString());
        m.getTags().addAll(List.of("agent", "SKILL.md"));

        SkillInput instruction = in("instruction", "任务说明", "textarea", true, null);
        instruction.setPlaceholder("告诉这个 skill 要做什么，例如：把这段文案改成 15 秒短视频脚本");
        m.getInputs().add(instruction);
        m.getOutputs().add(out("text", "执行结果", "text"));

        m.getExecutor().setType("text");
        m.getExecutor().setModel("text");
        m.getExecutor().setPrompt("你是「" + safeName + "」skill 执行助手。下面是该 skill 的指南（来自 SKILL.md）：\n"
                + "【Skill 指南】\n" + body + "\n\n"
                + "【用户任务】\n{{instruction}}\n\n"
                + "【要求】按指南完成任务，直接输出结果正文（简体中文），不要空谈、不要重复指南。");
        return m;
    }

    private static String sanitizeId(String raw) {
        String id = raw == null ? "" : raw.trim().toLowerCase().replaceAll("[^a-z0-9_-]+", "-");
        return id.isBlank() ? "agent-skill" : id;
    }

    /** 极简 frontmatter：只认 name / description（含 | 与 > 块标量），其余键忽略。 */
    static Frontmatter parseFrontmatter(String raw) {
        Frontmatter fm = new Frontmatter();
        if (raw == null) return fm;
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        fm.body = text;
        if (!text.startsWith("---\n")) return fm;
        int end = text.indexOf("\n---", 4);
        if (end < 0) return fm;
        String header = text.substring(4, end);
        fm.body = text.substring(end + 4);

        String currentKey = null;
        StringBuilder block = new StringBuilder();
        for (String line : header.split("\n")) {
            if (line.trim().isEmpty()) continue;
            boolean indented = line.startsWith(" ") || line.startsWith("\t");
            int idx = line.indexOf(':');
            if (!indented && idx > 0) {
                flush(fm, currentKey, block);
                currentKey = line.substring(0, idx).trim();
                block = new StringBuilder();
                String val = line.substring(idx + 1).trim();
                if (!val.equals("|") && !val.equals(">") && !val.isEmpty()) block.append(val).append(' ');
            } else if (indented && currentKey != null) {
                block.append(line.trim()).append('\n');
            }
        }
        flush(fm, currentKey, block);
        return fm;
    }

    private static void flush(Frontmatter fm, String key, StringBuilder block) {
        if (key == null) return;
        String value = block.toString().trim();
        if ("name".equals(key)) fm.name = value;
        else if ("description".equals(key)) fm.description = value;
    }

    static class Frontmatter {
        String name;
        String description;
        String body;
    }
}
