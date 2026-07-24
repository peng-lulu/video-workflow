package com.comicdrama.workflow.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 媒体目录（uploads / merged / downloads）统一解析。
 *
 * 设计目标（路哥要求）：
 * 1. 必须放在【项目内】——开发时落在后端模块 code/backend/media，随源码走，不在项目之外。
 * 2. 部署可移植——不写死任何机器绝对路径；以运行 jar 的位置为基准解析：
 *      - 开发：jar 在 code/backend/target/ → 上溯到 code/backend → media
 *      - 部署：jar 在 /opt/app/backend.jar → media 在 /opt/app/media（随部署目录走）
 *    这样既不依赖启动工作目录，也不会被 mvn clean 清掉（在 target 之外）。
 * 3. 可用环境变量 APP_MEDIA_DIR 覆盖（如服务器挂载独立磁盘）。
 *
 * ⚠️ Spring Boot fat jar 的 CodeSource 返回格式为
 *    "jar:file:/path/to.jar!/BOOT-INF/classes!/"
 *    → 需剥离 jar: 前缀和 !/ 后缀才能得到 jar 实际路径。
 */
@Configuration
public class MediaConfig {

    private static final Logger log = LoggerFactory.getLogger(MediaConfig.class);

    @Value("${app.media-dir:}")
    private String mediaDirRaw;

    @Bean
    public MediaDirs mediaDirs() {
        Path base;
        if (mediaDirRaw != null && !mediaDirRaw.isBlank()) {
            base = Paths.get(mediaDirRaw).toAbsolutePath();
        } else {
            base = resolveFromJar();
        }
        Path uploads = base.resolve("uploads");
        Path merged = base.resolve("merged");
        Path downloads = base.resolve("downloads");
        for (Path p : new Path[]{uploads, merged, downloads}) {
            try {
                Files.createDirectories(p);
            } catch (IOException e) {
                log.warn("无法创建媒体目录 {}: {}", p, e.getMessage());
            }
        }
        log.info("媒体根目录 = {} （uploads={}, merged={}, downloads={}）",
                base, uploads, merged, downloads);
        return new MediaDirs(base, uploads, merged, downloads);
    }

    /**
     * 从 jar 文件位置解析媒体根目录。
     * 兼容 Spring Boot fat jar（CodeSource URL 格式为
     * "jar:file:/path/to.jar!/BOOT-INF/classes!/"）。
     */
    private Path resolveFromJar() {
        try {
            // 获取 CodeSource 外部形式，兼容 jar: 协议
            String urlStr = MediaConfig.class.getProtectionDomain()
                    .getCodeSource().getLocation().toExternalForm();
            // 移除 jar: 前缀
            if (urlStr.startsWith("jar:")) {
                urlStr = urlStr.substring(4);
            }
            // 移除 !/ 及之后的内容（Spring Boot fat jar 的 BOOT-INF 后缀）
            int idx = urlStr.indexOf("!/");
            if (idx > 0) {
                urlStr = urlStr.substring(0, idx);
            }
            // 现在 urlStr 应为 file:/path/to.jar
            URI uri = URI.create(urlStr);
            Path jar = Paths.get(uri);
            Path base = jar.getParent();
            // 开发时 jar 在 target/ 内，上溯一级到后端模块根目录
            if (base != null && base.getFileName() != null
                    && base.getFileName().toString().equals("target")) {
                base = base.getParent();
            }
            if (base == null) base = Paths.get(System.getProperty("user.dir"));
            return base.resolve("media").toAbsolutePath();
        } catch (Exception e) {
            log.warn("无法从 jar 位置解析媒体目录，回退到 user.dir + code/backend/media: {}", e.getMessage());
            // 最后兜底：启动目录下相对项目结构的位置
            return Paths.get(System.getProperty("user.dir"), "code", "backend", "media").toAbsolutePath();
        }
    }

    /** 媒体目录持有者，注入到各 Controller / WebConfig 使用 */
    public static class MediaDirs {
        private final Path base;
        private final Path uploads;
        private final Path merged;
        private final Path downloads;

        public MediaDirs(Path base, Path uploads, Path merged, Path downloads) {
            this.base = base;
            this.uploads = uploads;
            this.merged = merged;
            this.downloads = downloads;
        }

        public Path getBase() { return base; }
        public Path getUploads() { return uploads; }
        public Path getMerged() { return merged; }
        public Path getDownloads() { return downloads; }
    }
}
