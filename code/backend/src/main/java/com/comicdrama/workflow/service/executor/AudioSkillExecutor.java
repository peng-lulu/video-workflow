package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.SkillValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 音频执行器：magpie 语音合成（/v1/audio/speech，OpenAI 兼容）。
 *
 * 网关的语音模型不在默认 /v1/models 里，要用 /v1/models?kind=speech 查
 * （本机当前为 minimax-code/MiniMax-Speech）。产物落 media/skills/runs/&lt;runId&gt;/audio.mp3，
 * 通过 /media/skills/** 静态映射直接回放。
 */
@Component
public class AudioSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(AudioSkillExecutor.class);
    private static final String DEFAULT_VOICE = "female-shaonv";

    private final MagpieClient magpieClient;
    private final MediaDirs mediaDirs;

    public AudioSkillExecutor(MagpieClient magpieClient, MediaDirs mediaDirs) {
        this.magpieClient = magpieClient;
        this.mediaDirs = mediaDirs;
    }

    @Override
    public String type() {
        return "audio";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) throws Exception {
        String text = MediaFiles.str(params.get("text"));
        if (text.isBlank()) {
            throw new SkillValidationException("语音合成缺少 text");
        }
        String voice = MediaFiles.str(params.get("voice"));
        if (voice.isBlank()) voice = DEFAULT_VOICE;

        // 先查网关的语音模型（kind=speech），没有就明确报错，而不是把 404 当成合成失败
        List<String> speechModels = magpieClient.speechModelIds();
        if (speechModels.isEmpty()) {
            throw new IllegalStateException("magpie 网关没有可用的语音模型（/v1/models?kind=speech 为空）");
        }
        String configured = magpieClient.getSpeechModel();
        String model = speechModels.contains(configured) ? configured : speechModels.get(0);
        log.info("[skill:audio] {} model={} voice={} textLen={}", manifest.getId(), model, voice, text.length());

        byte[] audio = magpieClient.speech(text, voice, model);
        Path dir = mediaDirs.getBase().resolve("skills").resolve("runs").resolve(run.getRunId());
        Files.createDirectories(dir);
        Path file = dir.resolve("audio.mp3");
        Files.write(file, audio);

        Map<String, Object> meta = MediaFiles.probe(file);
        String url = "/media/skills/runs/" + run.getRunId() + "/audio.mp3";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("audio", url);
        out.put("url", url);
        out.put("text", text);
        out.put("voice", voice);
        out.put("model", model);
        out.put("format", "mp3");
        out.put("fileSizeKB", Math.round(audio.length / 1024.0 * 10) / 10.0);
        if (meta.get("duration") != null) out.put("duration", meta.get("duration"));
        return out;
    }
}
