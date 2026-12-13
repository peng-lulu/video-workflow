package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.FilmReviewService;
import com.comicdrama.workflow.service.SkillValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 质检执行器：复用画布审片 FilmReviewService（ffprobe 技术检测 + 抽帧 + 视觉链评分）。
 *
 * 输入 videoUrl（/media/...、绝对路径、file: URL 或 merged 下的文件名），
 * 产物取 {verdict, scores, issues, summary}（另带 total/grade/technical 便于前端评分卡），
 * 完整报告落盘 media/skills/runs/&lt;runId&gt;/qa.json。
 */
@Component
public class QaSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(QaSkillExecutor.class);

    private final FilmReviewService filmReviewService;
    private final MediaDirs mediaDirs;
    private final ObjectMapper objectMapper;

    public QaSkillExecutor(FilmReviewService filmReviewService, MediaDirs mediaDirs, ObjectMapper objectMapper) {
        this.filmReviewService = filmReviewService;
        this.mediaDirs = mediaDirs;
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "qa";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) throws Exception {
        String videoUrl = MediaFiles.str(params.get("videoUrl"));
        if (videoUrl.isBlank()) {
            throw new SkillValidationException("质检缺少 videoUrl");
        }
        Map<String, Object> ctx = new LinkedHashMap<>();
        String criteria = MediaFiles.str(params.get("criteria"));
        if (!criteria.isBlank()) ctx.put("upstreamDigest", "质检关注点：" + criteria);
        double expected = MediaFiles.num(params.get("expectedDuration"), 0);
        if (expected > 0) ctx.put("expectedDuration", expected);
        double clipCount = MediaFiles.num(params.get("clipCount"), 0);
        if (clipCount > 0) ctx.put("clipCount", (int) clipCount);
        log.info("[skill:qa] {} videoUrl={} ctxKeys={}", manifest.getId(), videoUrl, ctx.keySet());

        Map<String, Object> report = filmReviewService.review(videoUrl, ctx);

        Path dir = mediaDirs.getBase().resolve("skills").resolve("runs").resolve(run.getRunId());
        Files.createDirectories(dir);
        Path file = dir.resolve("qa.json");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), report);
        String reportUrl = "/media/skills/runs/" + run.getRunId() + "/qa.json";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verdict", report.get("verdict"));
        out.put("total", report.get("total"));
        out.put("grade", report.get("grade"));
        out.put("summary", report.get("summary"));
        out.put("scores", report.get("scores"));
        out.put("issues", report.get("issues"));
        out.put("reportUrl", reportUrl);
        out.put("technical", report.get("technical"));
        out.put("film", report.get("film"));
        return out;
    }
}
