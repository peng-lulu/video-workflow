package com.comicdrama.workflow.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * 豆包 CLI 调用客户端
 *
 * 架构：同步等待 + 读回复
 * 1. 写 prompt 到 tools/ego/_prompt.txt（ego 脚本从该文件读）
 * 2. 执行 ego-browser nodejs < doubao-ask.mjs（stdin 喂脚本）
 * 3. 脚本驱动 ego 浏览器打开豆包网页版、输入、等待回复稳定
 * 4. 回复写 tools/ego/_reply.txt，Java 读取并清理临时文件
 *
 * 依赖：ego lite 运行中（ego.exe）+ ego 浏览器内豆包已登录
 */
@Component
public class DoubaoClient {

    private static final Logger log = LoggerFactory.getLogger(DoubaoClient.class);

    /** Git Bash 路径（Windows 上需要 bash 跑 CLI 的 unix 风格脚本） */
    private static final String BASH = "D:\\Program Files\\Git\\usr\\bin\\bash.exe";

    /**
     * CLI 可执行文件所在目录。
     * 优先级：
     *   1. 环境变量 DOUBAO_CLI_DIR（部署时覆盖）
     *   2. 项目内 tools/bin（exe 已收进仓库，可移植）
     *   3. 旧路径 D:/cli/bin（兜底，向后兼容）
     */
    private static String resolveCliDir() {
        String env = System.getenv("DOUBAO_CLI_DIR");
        if (env != null && !env.isBlank() && Files.isDirectory(Path.of(env))) {
            return env.replace('\\', '/');
        }
        // 从当前工作目录逐级向上找 tools/bin（最多 6 级）
        // 兼容三种启动位置：仓库根 / code/backend / code/backend/target
        Path cur = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            Path local = cur.resolve("tools/bin");
            if (Files.isDirectory(local)) {
                return local.toString().replace('\\', '/');
            }
            cur = cur.getParent();
        }
        // 兜底：旧路径（向后兼容）
        Path legacy = Path.of("D:/cli/bin");
        if (Files.isDirectory(legacy)) {
            return "D:/cli/bin";
        }
        throw new IllegalStateException(
            "找不到豆包 CLI：请把 exe 放到项目 tools/bin/，或设置环境变量 DOUBAO_CLI_DIR");
    }
    private static String cliPath(String exeName) {
        Path p = Path.of(resolveCliDir()).resolve(exeName);
        if (!Files.exists(p)) {
            throw new IllegalStateException("豆包 CLI 不存在: " + p
                + "（请放到 tools/bin/ 或设置 DOUBAO_CLI_DIR）");
        }
        return p.toString();
    }

    /**
     * ego 驱动脚本所在目录（tools/ego）。
     * 与 resolveCliDir 同款上溯逻辑，找到 tools 目录下的 ego 子目录。
     * 注意：doubao-ask.mjs 内 prompt/reply 文件路径是写死的绝对路径（ego stdin
     * 模式下 import.meta.url/cwd/argv 均指向 ego 安装目录，无法自定位），
     * 此处必须与之保持一致。
     */
    private static String resolveEgoDir() {
        String env = System.getenv("DOUBAO_EGO_DIR");
        if (env != null && !env.isBlank() && Files.isDirectory(Path.of(env))) {
            return env.replace('\\', '/');
        }
        Path cur = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            Path ego = cur.resolve("tools/ego");
            if (Files.isDirectory(ego)) {
                return ego.toString().replace('\\', '/');
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("找不到 ego 驱动目录：请把 doubao-ask.mjs 放到项目 tools/ego/");
    }

    public Mono<String> askExpert(String prompt, int timeoutSeconds) {
        return Mono.fromCallable(() -> {
            log.info("[DoubaoExpert] 调用豆包专家模式(ego-browser), prompt长度={}, timeout={}s", prompt.length(), timeoutSeconds);

            String egoDir = resolveEgoDir();
            String egoScript = egoDir + "/doubao-ask.mjs";
            Path promptFile = Path.of(egoDir + "/_prompt.txt");
            Path replyFile = Path.of(egoDir + "/_reply.txt");
            Path doneFile = Path.of(egoDir + "/_done.txt");
            Path debugFile = Path.of(egoDir + "/_debug.log");

            // 1. 写 prompt 到输入文件（ego 脚本从该文件读）
            Files.writeString(promptFile, prompt, StandardCharsets.UTF_8);
            // 清掉上一次的产物，避免读到旧回复
            Files.deleteIfExists(replyFile);
            Files.deleteIfExists(doneFile);

            // 2. 执行 ego-browser nodejs < doubao-ask.mjs（stdin 喂脚本）
            //    ego-browser nodejs 只接受一个 source，不能传文件路径参数，
            //    必须用 stdin 重定向——Windows 上 bash 的 < 可用
            String script =
                    "#!/bin/bash\n" +
                    "ego-browser nodejs < '" + egoScript + "'\n";
            Path scriptFile = Path.of(egoDir + "/_ask.sh");
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

            // 3. 执行脚本：CLI 同步运行完才返回
            ProcessBuilder pb = new ProcessBuilder(BASH, scriptFile.toString());
            pb.directory(new java.io.File(egoDir));
            pb.redirectErrorStream(false);
            pb.redirectError(new java.io.File(debugFile.toString()));
            Process process = pb.start();

            // 读取 stdout（兜底：脚本同时写了 _reply.txt，两边都留着）
            String output;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }

            // 等待 CLI 进程结束
            long totalMs = TimeUnit.SECONDS.toMillis(timeoutSeconds) + 120_000;
            boolean finished = process.waitFor(totalMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new RuntimeException("豆包专家模式超时（" + timeoutSeconds + "s）");
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                log.warn("[DoubaoExpert] ego exitCode={}", exitCode);
            }

            // 4. 提取回复：优先读 _reply.txt（脚本写的干净版），stdout 兜底
            String result;
            if (Files.exists(replyFile)) {
                result = Files.readString(replyFile, StandardCharsets.UTF_8).trim();
            } else {
                result = parseExpertResult(output);
            }
            log.info("[DoubaoExpert] 成功, 回复长度={}", result.length());

            // 5. 清理临时文件
            try {
                Files.deleteIfExists(promptFile);
                Files.deleteIfExists(replyFile);
                Files.deleteIfExists(doneFile);
                Files.deleteIfExists(scriptFile);
            } catch (java.io.IOException e) {
                log.warn("[DoubaoExpert] 清理临时文件失败: {}", e.getMessage());
            }
            return result;

        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 过滤 CLI 输出的进度信息，提取实际回复。
     * CLI 在 --raw 模式下，进度行（🧠 开头、[n/m] 开头、状态短句）和实际回复都在 stdout。
     */
    private String parseExpertResult(String raw) {
        if (raw == null || raw.isEmpty()) return "";

        String[] lines = raw.split("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            // 跳过 CLI 头部
            if (t.startsWith("🧠")) continue;
            // 跳过进度行
            if (t.matches("\\[\\d+/\\d+\\].*")) continue;
            // 跳过常见状态句
            if (t.matches("正在.*") || t.matches("等待.*") || t.matches("完成.*") ||
                t.matches(".*内容:.*") || t.matches(".*提示:.*") ||
                t.matches(".*打开.*") || t.matches(".*输入.*") ||
                t.matches(".*发送.*") || t.matches(".*复制.*") ||
                t.matches(".*关闭.*") || t.matches(".*保留.*") ||
                t.matches(".*坐标:.*") || t.matches(".*校验.*") ||
                t.matches(".*提交.*") || t.matches(".*新对话:.*") ||
                t.matches(".*切换.*") || t.matches(".*模式.*") ||
                t.matches("✅.*") || t.matches(".*耗时.*")) continue;
            sb.append(t).append("\n");
        }

        String result = sb.toString().trim();
        return result.isEmpty() ? raw.trim() : cleanRawOutput(result);
    }

    private String cleanRawOutput(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.startsWith("```")) {
            int n = s.indexOf('\n');
            if (n > 0) s = s.substring(n + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        return s;
    }

    // ============ 千问文本生成（ego 驱动 qianwen.com，吃免费额度）============

    public Mono<String> askQwen(String prompt) {
        return Mono.fromCallable(() -> {
            log.info("[Qwen] 调用千问(ego-browser), prompt长度={}", prompt.length());
            String egoDir = resolveEgoDir();
            String egoScript = egoDir + "/qwen-ask.mjs";
            Path promptFile = Path.of(egoDir + "/_q_prompt.txt");
            Path replyFile = Path.of(egoDir + "/_q_reply.txt");
            Path doneFile = Path.of(egoDir + "/_q_done.txt");
            Path debugFile = Path.of(egoDir + "/_q_debug.log");
            Path scriptFile = Path.of(egoDir + "/_qask.sh");

            Files.writeString(promptFile, prompt, StandardCharsets.UTF_8);
            Files.deleteIfExists(replyFile);
            Files.deleteIfExists(doneFile);

            String script =
                    "#!/bin/bash\n" +
                    "ego-browser nodejs < '" + egoScript + "'\n";
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

            ProcessBuilder pb = new ProcessBuilder(BASH, scriptFile.toString());
            pb.directory(new java.io.File(egoDir));
            pb.redirectErrorStream(false);
            pb.redirectError(new java.io.File(debugFile.toString()));
            Process process = pb.start();

            String output;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }

            boolean finished = process.waitFor(360, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new RuntimeException("千问生成超时（360s）");
            }
            if (process.exitValue() != 0) {
                String dbg = "";
                try { dbg = Files.readString(debugFile, StandardCharsets.UTF_8); } catch (Exception ignore) {}
                throw new RuntimeException("千问生成失败: " + dbg);
            }

            String result = Files.exists(replyFile)
                    ? Files.readString(replyFile, StandardCharsets.UTF_8).trim()
                    : output.trim();
            log.info("[Qwen] 成功, 回复长度={}", result.length());

            try {
                Files.deleteIfExists(promptFile);
                Files.deleteIfExists(replyFile);
                Files.deleteIfExists(doneFile);
                Files.deleteIfExists(scriptFile);
            } catch (java.io.IOException e) {
                log.warn("[Qwen] 清理临时文件失败: {}", e.getMessage());
            }
            return result;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ============ 图片生成（同步等待）============

    /**
     * 豆包生图全局串行锁：doGenerate 的六个临时文件（_img_prompt.txt 等）写在 egoDir 固定路径，
     * 并发调用会互相覆盖 prompt/refs/outdir 导致串数据（批量 flatMap 已限 concurrency=1，
     * 但手工单发调用仍可能重叠——本锁兜底，任何入口都安全）。
     */
    private static final java.util.concurrent.locks.ReentrantLock DOUBAO_IMAGE_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    public Mono<String> generateImage(String prompt, String outputDir, java.util.List<String> refImages) {
        return Mono.fromCallable(() -> {
            DOUBAO_IMAGE_LOCK.lock();
            try {
                return doGenerateImageLocked(prompt, outputDir, refImages);
            } finally {
                DOUBAO_IMAGE_LOCK.unlock();
            }
            });
    }

    private String doGenerateImageLocked(String prompt, String outputDir, java.util.List<String> refImages) throws Exception {
        log.info("[DoubaoImage] 调用豆包生图, prompt长度={}, outputDir={}, refCount={}",
                prompt.length(), outputDir, refImages != null ? refImages.size() : 0);
            Path outPath = Path.of(outputDir);
            Files.createDirectories(outPath);

            Exception lastErr = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    return doGenerate(prompt, outputDir, refImages, attempt);
                } catch (Exception e) {
                    lastErr = e;
                    log.warn("[DoubaoImage] 第{}次尝试失败: {}", attempt, e.getMessage());
                    if (attempt < 2) Thread.sleep(1_000);
                }
            }
            throw new RuntimeException("豆包生图失败（已重试）: " + lastErr.getMessage(), lastErr);
    }

    private String doGenerate(String prompt, String outputDir, java.util.List<String> refImages, int attempt) throws Exception {
        // 走 ego-browser 驱动豆包网页版生图（替代 doubao-cli + Edge/kimi，绕开 Edge 工作空间无图片按钮问题）
        String egoDir = resolveEgoDir();
        String egoScript = egoDir + "/doubao-image.mjs";
        Path promptFile = Path.of(egoDir + "/_img_prompt.txt");
        Path refsFile = Path.of(egoDir + "/_img_refs.txt");
        Path outdirFile = Path.of(egoDir + "/_img_outdir.txt");
        Path resultFile = Path.of(egoDir + "/_img_result.txt");
        Path scriptFile = Path.of(egoDir + "/_ask.sh");
        Path debugFile = Path.of(egoDir + "/_debug.log");

        // 1. 写输入文件（prompt / refs / outdir），清旧结果
        Files.writeString(promptFile, prompt, StandardCharsets.UTF_8);
        String refsText = (refImages == null) ? "" :
                refImages.stream().filter(s -> s != null && !s.isBlank())
                        .map(s -> s.replace('\\', '/')).collect(java.util.stream.Collectors.joining("\n"));
        Files.writeString(refsFile, refsText, StandardCharsets.UTF_8);
        Files.writeString(outdirFile, outputDir.replace('\\', '/'), StandardCharsets.UTF_8);
        Files.deleteIfExists(resultFile);

        // 2. bash 脚本：ego-browser nodejs < doubao-image.mjs（stdin 重定向，不能传文件路径参数）
        String script =
                "#!/bin/bash\n" +
                "ego-browser nodejs < '" + egoScript.replace('\\', '/') + "'\n";
        Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

        ProcessBuilder pb = new ProcessBuilder(BASH, scriptFile.toString());
        pb.directory(new java.io.File(egoDir));
        pb.redirectErrorStream(false);
        pb.redirectError(new java.io.File(debugFile.toString()));
        Process process = pb.start();

        String output;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
        }

        boolean finished = process.waitFor(240, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new RuntimeException("豆包生图超时（240s）");
        }
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            String dbg = "";
            try { dbg = Files.readString(debugFile, StandardCharsets.UTF_8); } catch (Exception ignore) {}
            throw new RuntimeException("豆包生图失败(exit=" + exitCode + "): " + dbg);
        }

        // 3. 读结果文件（下载成功的图片路径，多行取第一张）
        String imagePath = null;
        if (Files.exists(resultFile)) {
            String content = Files.readString(resultFile, StandardCharsets.UTF_8).trim();
            if (!content.isEmpty()) imagePath = content.split("\n")[0].trim();
        }
        if (imagePath == null || imagePath.isEmpty()) {
            // 兜底：stdout 第一行 或 outputDir 里最新图片
            imagePath = output.trim().split("\n")[0].trim();
        }
        if (imagePath == null || imagePath.isEmpty() || !Files.exists(Path.of(imagePath))) {
            imagePath = extractImagePath(output, outputDir);
        }
        log.info("[DoubaoImage] 成功(attempt=ego), 图片路径={}", imagePath);
        return imagePath;
    }

    private String extractImagePath(String output, String outputDir) {
        for (String line : output.split("\n")) {
            String t = line.trim();
            if (t.contains("保存") || t.contains("saved") || t.contains("downloaded")) {
                String path = t.replaceAll(".*?[：:]\\s*", "").trim();
                if (path.matches(".*\\.(png|jpg|jpeg|webp)$")) return path;
            }
            if (t.matches(".*\\.(png|jpg|jpeg|webp)$")) return t;
        }
        try {
            return Files.list(Path.of(outputDir))
                    .filter(p -> p.toString().matches(".*\\.(png|jpg|jpeg|webp)$"))
                    .sorted((a, b) -> {
                        try { return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a)); }
                        catch (Exception e) { return 0; }
                    })
                    .findFirst()
                    .map(Path::toString)
                    .orElse(output);
        } catch (Exception e) {
            return output;
        }
    }

    // ============ 视频生成（ego 驱动豆包 Seedance 2.0 Mini，图生视频/全能参考）============

    public Mono<String> generateVideo(String prompt, String outputDir, java.util.List<String> refImages, int durationSec) {
        return Mono.fromCallable(() -> doGenerateVideo(prompt, outputDir, refImages, durationSec))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String doGenerateVideo(String prompt, String outputDir, java.util.List<String> refImages, int durationSec) throws Exception {
        String egoDir = resolveEgoDir();
        String egoScript = egoDir + "/doubao-video.mjs";
        Path promptFile = Path.of(egoDir + "/_vid_prompt.txt");
        Path refsFile = Path.of(egoDir + "/_vid_refs.txt");
        Path outdirFile = Path.of(egoDir + "/_vid_outdir.txt");
        Path durationFile = Path.of(egoDir + "/_vid_duration.txt");
        Path resultFile = Path.of(egoDir + "/_vid_result.txt");
        Path scriptFile = Path.of(egoDir + "/_vidask.sh");
        Path debugFile = Path.of(egoDir + "/_vid_debug.log");

        Files.writeString(promptFile, prompt, StandardCharsets.UTF_8);
        String refsText = (refImages == null) ? "" :
                refImages.stream().filter(s -> s != null && !s.isBlank())
                        .map(s -> s.replace('\\', '/')).collect(java.util.stream.Collectors.joining("\n"));
        Files.writeString(refsFile, refsText, StandardCharsets.UTF_8);
        Files.writeString(outdirFile, outputDir.replace('\\', '/'), StandardCharsets.UTF_8);
        Files.writeString(durationFile, String.valueOf(Math.max(4, Math.min(15, durationSec))), StandardCharsets.UTF_8);
        Files.deleteIfExists(resultFile);

        String script = "#!/bin/bash\nego-browser nodejs < '" + egoScript.replace('\\', '/') + "'\n";
        Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

        ProcessBuilder pb = new ProcessBuilder(BASH, scriptFile.toString());
        pb.directory(new java.io.File(egoDir));
        pb.redirectErrorStream(false);
        pb.redirectError(new java.io.File(debugFile.toString()));
        Process process = pb.start();

        String output;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
        }

        boolean finished = process.waitFor(480, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new RuntimeException("豆包视频生成超时（480s）");
        }
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            String dbg = "";
            try { dbg = Files.readString(debugFile, StandardCharsets.UTF_8); } catch (Exception ignore) {}
            throw new RuntimeException("豆包视频生成失败(exit=" + exitCode + "): " + dbg);
        }

        String videoPath = null;
        if (Files.exists(resultFile)) {
            String content = Files.readString(resultFile, StandardCharsets.UTF_8).trim();
            if (!content.isEmpty()) videoPath = content.split("\n")[0].trim();
        }
        if (videoPath == null || videoPath.isEmpty()) videoPath = output.trim().split("\n")[0].trim();
        log.info("[DoubaoVideo] 成功(ego), 视频路径={}", videoPath);
        return videoPath;
    }

    // ============ 千问视频生成（ego 驱动 create.qianwen.com 的 HappyHorse 模型）============

    public Mono<String> generateQwenVideo(String prompt, String outputDir, java.util.List<String> refImages) {
        return Mono.fromCallable(() -> doGenerateQwenVideo(prompt, outputDir, refImages))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String doGenerateQwenVideo(String prompt, String outputDir, java.util.List<String> refImages) throws Exception {
        String egoDir = resolveEgoDir();
        String egoScript = egoDir + "/qwen-video.mjs";
        Path promptFile = Path.of(egoDir + "/_qv_prompt.txt");
        Path refsFile = Path.of(egoDir + "/_qv_refs.txt");
        Path outdirFile = Path.of(egoDir + "/_qv_outdir.txt");
        Path resultFile = Path.of(egoDir + "/_qv_result.txt");
        Path scriptFile = Path.of(egoDir + "/_qvask.sh");
        Path debugFile = Path.of(egoDir + "/_qv_debug.log");

        Files.writeString(promptFile, prompt, StandardCharsets.UTF_8);
        String refsText = (refImages == null) ? "" :
                refImages.stream().filter(s -> s != null && !s.isBlank())
                        .map(s -> s.replace('\\', '/')).collect(java.util.stream.Collectors.joining("\n"));
        Files.writeString(refsFile, refsText, StandardCharsets.UTF_8);
        Files.writeString(outdirFile, outputDir.replace('\\', '/'), StandardCharsets.UTF_8);
        Files.deleteIfExists(resultFile);

        String script = "#!/bin/bash\nego-browser nodejs < '" + egoScript.replace('\\', '/') + "'\n";
        Files.writeString(scriptFile, script, StandardCharsets.UTF_8);

        ProcessBuilder pb = new ProcessBuilder(BASH, scriptFile.toString());
        pb.directory(new java.io.File(egoDir));
        pb.redirectErrorStream(false);
        pb.redirectError(new java.io.File(debugFile.toString()));
        Process process = pb.start();

        String output;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
        }

        boolean finished = process.waitFor(600, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new RuntimeException("千问视频生成超时（600s）");
        }
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            String dbg = "";
            try { dbg = Files.readString(debugFile, StandardCharsets.UTF_8); } catch (Exception ignore) {}
            throw new RuntimeException("千问视频生成失败(exit=" + exitCode + "): " + dbg);
        }

        String videoPath = null;
        if (Files.exists(resultFile)) {
            String content = Files.readString(resultFile, StandardCharsets.UTF_8).trim();
            if (!content.isEmpty()) videoPath = content.split("\n")[0].trim();
        }
        if (videoPath == null || videoPath.isEmpty()) videoPath = output.trim().split("\n")[0].trim();
        log.info("[QwenVideo] 成功(ego/HappyHorse), 视频路径={}", videoPath);
        return videoPath;
    }
}
