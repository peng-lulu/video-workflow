package com.comicdrama.workflow.service;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillInput;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.executor.SkillExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Skill 运行服务：参数校验/默认值 → 按 executor.type 分发 → 产物 + 运行记录落盘。
 *
 * 运行记录：media/skills/runs/&lt;runId&gt;.json + index.jsonl（MVP 不引数据库迁移）。
 */
@Service
public class SkillRunService {

    private static final Logger log = LoggerFactory.getLogger(SkillRunService.class);
    private static final DateTimeFormatter RUN_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final Map<String, SkillExecutor> executors = new LinkedHashMap<>();
    private final MediaDirs mediaDirs;
    private final ObjectMapper objectMapper;
    private final AtomicInteger seq = new AtomicInteger();

    public SkillRunService(List<SkillExecutor> executorList, MediaDirs mediaDirs, ObjectMapper objectMapper) {
        for (SkillExecutor e : executorList) {
            executors.put(e.type(), e);
        }
        this.mediaDirs = mediaDirs;
        this.objectMapper = objectMapper;
        log.info("[skill-run] 已注册执行器: {}", executors.keySet());
    }

    /** 当前注册的执行器类型（501 响应里告诉前端哪些可用）。 */
    public Set<String> executorTypes() {
        return executors.keySet();
    }

    public SkillRun run(SkillManifest manifest, Map<String, Object> rawParams) {
        Map<String, Object> params = normalize(manifest, rawParams);
        SkillRun run = new SkillRun(newRunId(), manifest.getId(), params);
        String type = manifest.getExecutor() == null ? "" : manifest.getExecutor().getType();
        SkillExecutor executor = executors.get(type);
        if (executor == null) {
            String msg = "执行器未注册: " + type;
            run.fail(msg);
            persist(run);
            throw new SkillNotImplementedException(type, msg);
        }
        try {
            Map<String, Object> outputs = executor.execute(manifest, params, run);
            run.complete(outputs);
            persist(run);
            log.info("[skill-run] {} {} -> {} ({}ms)", run.getRunId(), manifest.getId(),
                    run.getStatus(), run.getElapsedMs());
            return run;
        } catch (RuntimeException e) {
            run.fail(e.getMessage());
            persist(run);
            throw e;
        } catch (Exception e) {
            run.fail(e.getMessage());
            persist(run);
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    // ==================== 参数校验 ====================

    private Map<String, Object> normalize(SkillManifest manifest, Map<String, Object> raw) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                Object v = e.getValue();
                if (v == null) continue;
                if (v instanceof String s && s.isBlank()) continue;
                params.put(e.getKey(), v);
            }
        }
        for (SkillInput in : manifest.getInputs()) {
            Object v = params.get(in.getName());
            if (v == null) {
                if (in.getDefaultValue() != null) {
                    params.put(in.getName(), in.getDefaultValue());
                } else if (in.isRequired()) {
                    throw new SkillValidationException("缺少必填参数：" + label(in));
                }
                continue;
            }
            Object coerced = coerce(in, v);
            List<String> options = in.getOptions();
            if (options != null && !options.isEmpty() && !options.contains(String.valueOf(coerced))) {
                throw new SkillValidationException("参数 " + label(in) + " 取值非法：" + coerced
                        + "（可选：" + String.join(" / ", options) + "）");
            }
            params.put(in.getName(), coerced);
        }
        return params;
    }

    private Object coerce(SkillInput in, Object v) {
        String type = in.getType() == null ? "text" : in.getType();
        return switch (type) {
            case "number" -> {
                if (v instanceof Number) yield v;
                String s = String.valueOf(v).trim();
                try {
                    yield s.contains(".") ? (Object) Double.parseDouble(s) : (Object) Long.parseLong(s);
                } catch (NumberFormatException e) {
                    throw new SkillValidationException("参数 " + label(in) + " 需要数字：" + s);
                }
            }
            case "switch" -> v instanceof Boolean ? v : Boolean.parseBoolean(String.valueOf(v));
            default -> String.valueOf(v);
        };
    }

    private String label(SkillInput in) {
        String l = in.getLabel() == null || in.getLabel().isBlank() ? in.getName() : in.getLabel();
        return l + "（" + in.getName() + "）";
    }

    // ==================== 运行记录 ====================

    private String newRunId() {
        return "run_" + RUN_TS.format(LocalDateTime.now()) + "_"
                + String.format("%04d", seq.incrementAndGet() % 10000);
    }

    private void persist(SkillRun run) {
        try {
            Path runsDir = mediaDirs.getBase().resolve("skills").resolve("runs");
            Files.createDirectories(runsDir);
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(runsDir.resolve(run.getRunId() + ".json").toFile(), run.toMap());

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("runId", run.getRunId());
            summary.put("skillId", run.getSkillId());
            summary.put("status", run.getStatus());
            summary.put("startedAt", run.getStartedAt());
            summary.put("finishedAt", run.getFinishedAt());
            summary.put("elapsedMs", run.getElapsedMs());
            summary.put("error", run.getError());
            Files.writeString(runsDir.resolve("index.jsonl"),
                    objectMapper.writeValueAsString(summary) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.warn("[skill-run] 运行记录落盘失败 {}: {}", run.getRunId(), e.getMessage());
        }
    }
}
