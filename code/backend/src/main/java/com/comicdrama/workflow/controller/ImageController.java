package com.comicdrama.workflow.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

/**
 * 图片代理：把远程图片 URL 转 base64 data URI，避开浏览器 CORS 限制，
 * 让前端能把资产图作为 refImages 传给 Agnes i2i（关键帧参考图）
 *
 * 图片上传：PicGo 不可用时，上传到本地 media/uploads/ 作为兜底
 */
@RestController
@RequestMapping("/api/image")
public class ImageController {

    private static final Logger log = LoggerFactory.getLogger(ImageController.class);

    private final WebClient webClient = WebClient.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(20 * 1024 * 1024))  // 20 MB
            .build();

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MediaDirs mediaDirs;

    /** uploads 目录（相对 jar 位置动态解析，项目内、可移植、不被 mvn clean 清掉） */
    private Path uploadsDir() {
        return mediaDirs.getUploads();
    }

    @GetMapping("/proxy")
    public Mono<ResponseEntity<Map<String, Object>>> proxy(@RequestParam String url) {
        if (url == null || url.isBlank()) {
            return Mono.just(ResponseEntity.badRequest().body(err("url 不能为空")));
        }
        return webClient.get()
                .uri(URI.create(url))
                .exchangeToMono(resp -> {
                    var status = resp.statusCode();
                    if (status.isError()) {
                        return Mono.just(ResponseEntity.status(status).body(err("下载失败 HTTP " + status.value())));
                    }
                    return resp.bodyToMono(byte[].class).map((byte[] bytes) -> {
                        String b64 = Base64.getEncoder().encodeToString(bytes);
                        String mime = resp.headers().contentType()
                                .map(MediaType::toString)
                                .orElse("image/png");
                        String dataUri = "data:" + mime + ";base64," + b64;
                        log.info("Image proxy: {} -> {}KB (mime={})", url, bytes.length / 1024, mime);
                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("dataUri", dataUri);
                        body.put("size", bytes.length);
                        body.put("mime", mime);
                        return ResponseEntity.ok(body);
                    });
                })
                .cast(ResponseEntity.class)
                .map(r -> (ResponseEntity<Map<String, Object>>) r)
                .onErrorResume(e -> {
                    log.error("Image proxy failed for url={}: {}", url, e.getMessage());
                    return Mono.just(ResponseEntity.internalServerError().body(err("代理失败: " + e.getMessage())));
                });
    }

    /**
     * 图片上传：保存到 media/uploads/ 目录，返回可访问的 URL
     * 作为 PicGo 图床不可用时的兜底方案
     */
    @PostMapping("/upload")
    public ResponseEntity<Map<String, Object>> upload(@RequestParam("file") MultipartFile file) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (file == null || file.isEmpty()) {
            result.put("error", "文件为空");
            return ResponseEntity.badRequest().body(result);
        }
        try {
            // 用工作目录的绝对路径，避免 Tomcat 相对路径问题
            Path uploadPath = uploadsDir();
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }

            // 生成唯一文件名
            String originalName = file.getOriginalFilename();
            String ext = "";
            if (originalName != null && originalName.contains(".")) {
                ext = originalName.substring(originalName.lastIndexOf("."));
            }
            String fileName = UUID.randomUUID().toString().replace("-", "") + ext;
            Path filePath = uploadPath.resolve(fileName);

            // 保存文件（用 InputStream 写入，避免 Tomcat transferTo 的相对路径问题）
            try (var is = file.getInputStream()) {
                Files.copy(is, filePath);
            }
            log.info("Image uploaded: {} -> {} ({}KB)", originalName, filePath, file.getSize() / 1024);

            // 返回 URL（通过 /media/uploads/ 静态资源映射访问）
            String url = "/media/uploads/" + fileName;
            result.put("url", url);
            result.put("fileName", fileName);
            result.put("size", file.getSize());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Image upload failed: {}", e.getMessage(), e);
            result.put("error", "上传失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result);
        }
    }

    /**
     * 上传到 PicGo 图床（经本机 PicGo Server 中转）。
     *
     * 关键背景：PicGo Server 的 /upload 接口只认「文件路径」、不认 base64 data URI
     * （默认 [path] 转换器会把 base64 当路径读而失败，返回 500）。
     * 而浏览器拿不到本地绝对路径，只能给 File / base64，因此由后端把文件落盘为临时文件，
     * 再用「文件路径」方式调本机 PicGo（http://127.0.0.1:36677/upload），
     * 拿到图床公网 URL 后返回前端。PicGo 不可用时兜底到本地 media/uploads/。
     */
    @PostMapping("/upload-to-picgo")
    public ResponseEntity<Map<String, Object>> uploadToPicGo(@RequestParam("file") MultipartFile file) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (file == null || file.isEmpty()) {
            result.put("error", "文件为空");
            return ResponseEntity.badRequest().body(result);
        }
        Path tmpPath = null;
        try {
            String originalName = file.getOriginalFilename();
            String ext = "";
            if (originalName != null && originalName.contains(".")) {
                ext = originalName.substring(originalName.lastIndexOf("."));
            }
            String suffix = ext.isEmpty() ? ".png" : ext;
            tmpPath = Files.createTempFile("picgo_", suffix);
            try (var is = file.getInputStream()) {
                Files.copy(is, tmpPath, StandardCopyOption.REPLACE_EXISTING);
            }
            String absPath = tmpPath.toAbsolutePath().toString();

            String picgoResp = webClient.post()
                    .uri("http://127.0.0.1:36677/upload")
                    .header("Content-Type", "application/json")
                    .bodyValue(Map.of("list", java.util.List.of(absPath)))
                    .retrieve()
                    .onStatus(s -> s.isError(), r -> r.bodyToMono(String.class)
                            .flatMap(b -> Mono.error(new RuntimeException("PicGo 错误: " + b))))
                    .bodyToMono(String.class)
                    .block(java.time.Duration.ofSeconds(60));

            JsonNode root = objectMapper.readTree(picgoResp);
            boolean success = root.has("success") && root.get("success").asBoolean();
            if (success && root.has("result") && root.get("result").isArray() && root.get("result").size() > 0) {
                String url = root.get("result").get(0).asText();
                log.info("Uploaded to PicGo: {} -> {}", originalName, url);
                result.put("url", url);
                result.put("source", "picgo");
                return ResponseEntity.ok(result);
            }
            log.warn("PicGo 返回非成功结构，兜底本地存储: {}", picgoResp);
        } catch (Exception e) {
            log.warn("PicGo 上传失败，兜底本地存储: {}", e.getMessage());
        } finally {
            if (tmpPath != null) {
                try { Files.deleteIfExists(tmpPath); } catch (Exception ignore) { /* noop */ }
            }
        }
        // 兜底：保存到本地 media/uploads/
        try {
            Path uploadPath = uploadsDir();
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }
            String originalName = file.getOriginalFilename();
            String ext = "";
            if (originalName != null && originalName.contains(".")) {
                ext = originalName.substring(originalName.lastIndexOf("."));
            }
            String fileName = UUID.randomUUID().toString().replace("-", "") + ext;
            Path filePath = uploadPath.resolve(fileName);
            try (var is = file.getInputStream()) {
                Files.copy(is, filePath);
            }
            String url = "/media/uploads/" + fileName;
            result.put("url", url);
            result.put("source", "local");
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Local fallback upload failed: {}", e.getMessage(), e);
            result.put("error", "上传失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result);
        }
    }

    private static Map<String, Object> err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return m;
    }
}
