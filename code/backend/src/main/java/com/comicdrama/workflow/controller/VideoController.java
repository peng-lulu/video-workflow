package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 视频合并（自动成片）+ 文件服务
 * 端点：
 *   POST /api/video/merge
 *     入参：{ videoUrls: [string], bgmUrl?: string, transitionMs?: number }
 *     出参：{ url: "/api/video/file/{filename}", fileName, size }
 *   GET  /api/video/file/{filename}
 *     读取合并后的 mp4 文件
 *
 * 设计：
 *   - 用 ffmpeg concat demuxer 拼接（无重编码，秒级完成）
 *   - 可选 BGM 叠加（视频音轨替换为 BGM）
 *   - 输出到 media/merged/ 目录
 */
@RestController
@RequestMapping("/api/video")
public class VideoController {

    private static final Logger log = LoggerFactory.getLogger(VideoController.class);

    @Autowired
    private MediaDirs mediaDirs;

    private Path mergedDir;
    private Path downloadDir;

    private final WebClient webClient;

    public VideoController() {
        HttpClient httpClient = HttpClient.create()
                .responseTimeout(Duration.ofMinutes(2))
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 60000);
        this.webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .build();
    }

    @PostConstruct
    public void init() throws IOException {
        mergedDir = mediaDirs.getMerged();
        downloadDir = mediaDirs.getDownloads();
        Files.createDirectories(mergedDir);
        Files.createDirectories(downloadDir);
        log.info("VideoController media dir: {}", mergedDir);
    }

    @PostMapping("/merge")
    public ResponseEntity<Map<String, Object>> mergeVideos(@RequestBody Map<String, Object> request) {
        @SuppressWarnings("unchecked")
        List<String> videoUrls = (List<String>) request.get("videoUrls");
        String bgmUrl = (String) request.get("bgmUrl");
        log.info("Merging videos: count={}, hasBgm={}", videoUrls != null ? videoUrls.size() : 0, bgmUrl != null);
        if (videoUrls == null || videoUrls.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "videoUrls 不能为空"));
        }
        try {
            // 1. 下载所有视频片段到 downloadDir
            List<Path> localFiles = new ArrayList<>();
            for (int i = 0; i < videoUrls.size(); i++) {
                Path local = downloadDir.resolve(System.currentTimeMillis() + "_" + i + ".mp4");
                downloadFile(videoUrls.get(i), local);
                localFiles.add(local);
            }
            // 2. 写 ffmpeg concat list
            Path listFile = downloadDir.resolve(System.currentTimeMillis() + "_list.txt");
            StringBuilder listContent = new StringBuilder();
            for (Path p : localFiles) {
                listContent.append("file '").append(p.toString().replace("'", "'\\''")).append("'\n");
            }
            Files.writeString(listFile, listContent.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            // 3. 输出文件
            String uuid = UUID.randomUUID().toString().substring(0, 8);
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String outName = "merged_" + timestamp + "_" + uuid + ".mp4";
            Path outFile = mergedDir.resolve(outName);

            // 4. 拼接（ffmpeg concat demuxer，-c copy 不重编码）
            runFfmpeg(List.of(
                    "ffmpeg", "-y", "-f", "concat", "-safe", "0",
                    "-i", listFile.toString(),
                    "-c", "copy",
                    outFile.toString()
            ), "ffmpeg concat", 180);

            Path finalFile = outFile;
            // 5. 叠加 BGM（可选）
            if (bgmUrl != null && !bgmUrl.isBlank()) {
                Path bgmLocal = downloadDir.resolve(System.currentTimeMillis() + "_bgm.mp3");
                downloadFile(bgmUrl, bgmLocal);
                Path outFile2 = mergedDir.resolve("bgm_" + outName);
                try {
                    runFfmpeg(List.of(
                            "ffmpeg", "-y",
                            "-i", outFile.toString(),
                            "-i", bgmLocal.toString(),
                            "-c:v", "copy",
                            "-c:a", "aac",
                            "-map", "0:v:0",
                            "-map", "1:a:0",
                            "-shortest",
                            outFile2.toString()
                    ), "ffmpeg bgm overlay", 120);
                    finalFile = outFile2;
                    try { Files.deleteIfExists(outFile); } catch (Exception ignored) {}
                } catch (Exception e) {
                    log.warn("BGM overlay failed, fallback to no-bgm: {}", e.getMessage());
                }
            }

            // 6. 清理下载临时文件
            try {
                for (Path p : localFiles) Files.deleteIfExists(p);
                Files.deleteIfExists(listFile);
            } catch (Exception ignored) {}

            Map<String, Object> response = new HashMap<>();
            response.put("url", "/api/video/file/" + finalFile.getFileName());
            response.put("fileName", finalFile.getFileName().toString());
            response.put("size", Files.size(finalFile));
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("mergeVideos error: {}", e.getMessage(), e);
            return ResponseEntity.status(500).body(Map.of(
                    "error", "成片失败: " + e.getClass().getSimpleName(),
                    "detail", e.getMessage()
            ));
        }
    }

    private void runFfmpeg(List<String> cmd, String tag, int timeoutSec) throws IOException, InterruptedException {
        log.info("Running {}: {}", tag, String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (var is = p.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) out.append(new String(buf, 0, n));
        }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS) || p.exitValue() != 0) {
            p.destroyForcibly();
            log.error("{} failed: {}", tag, out);
            throw new IOException(tag + " 失败: " + out.toString().substring(0, Math.min(2000, out.length())));
        }
    }

    private void downloadFile(String urlStr, Path target) throws IOException {
        webClient.get().uri(URI.create(urlStr))
                .retrieve()
                .bodyToMono(byte[].class)
                .timeout(Duration.ofSeconds(120))
                .doOnSuccess(bytes -> {
                    try {
                        Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                        log.info("下载完成: {} -> {} ({} bytes)", urlStr, target, bytes.length);
                    } catch (IOException e) {
                        throw new RuntimeException("写入失败: " + e.getMessage(), e);
                    }
                })
                .doOnError(e -> log.error("下载失败: {} -> {}", urlStr, e.getMessage()))
                .block();
    }

    @GetMapping("/file/{filename:.+}")
    public ResponseEntity<Resource> serveMergedFile(@PathVariable String filename) {
        Path file = mergedDir.resolve(filename).normalize();
        if (!file.startsWith(mergedDir) || !Files.exists(file)) {
            return ResponseEntity.notFound().build();
        }
        Resource resource = new FileSystemResource(file);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
                .contentType(MediaType.valueOf("video/mp4"))
                .body(resource);
    }
}
