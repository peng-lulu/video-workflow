package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Skill 执行器共用的媒体小工具：URL→本地路径、ffprobe 元数据。
 *
 * 与 AiController.resolveMediaToLocal / FilmReviewService.probe 同一口径，
 * 但执行器不依赖 Controller，所以在这里独立实现（只读，不写业务数据）。
 */
final class MediaFiles {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe.exe";

    private MediaFiles() {
    }

    /** /media/&lt;子目录&gt;/&lt;文件&gt;、file: URL、绝对路径、merged 下的文件名 → 本地路径；找不到返回 null。 */
    static Path resolveLocal(MediaDirs dirs, String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.trim().replace('\\', '/');
        if (u.startsWith("file:")) {
            try {
                Path p = Path.of(java.net.URI.create(u));
                if (Files.exists(p)) return p;
            } catch (Exception ignored) {
            }
        }
        int mi = u.indexOf("/media/");
        if (mi >= 0) {
            String rest = u.substring(mi + "/media/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                String sub = rest.substring(0, slash);
                String name = rest.substring(slash + 1);
                if (!sub.contains("..") && !name.contains("..")) {
                    Path p = dirs.getBase().resolve(sub).resolve(name);
                    if (Files.exists(p)) return p;
                }
            }
        }
        try {
            Path p = Path.of(u);
            if (Files.exists(p)) return p;
        } catch (Exception ignored) {
        }
        Path merged = dirs.getMerged().resolve(u);
        return Files.exists(merged) ? merged : null;
    }

    /** ffprobe 元数据：duration/width/height/fps/hasAudio/codec/sizeMB；探测失败返回空 map（不阻塞主流程）。 */
    static Map<String, Object> probe(Path file) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (file == null || !Files.exists(file)) return out;
        try {
            ProcessBuilder pb = new ProcessBuilder(ffprobe(), "-v", "error", "-print_format", "json",
                    "-show_format", "-show_streams", file.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String json = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return out;
            }
            JsonNode root = MAPPER.readTree(json);
            JsonNode fmt = root.path("format");
            double duration = fmt.path("duration").asDouble(0);
            long size = fmt.path("size").asLong(Files.size(file));
            int width = 0, height = 0;
            double fps = 0;
            boolean hasAudio = false;
            String videoCodec = "", audioCodec = "";
            for (JsonNode s : root.path("streams")) {
                String type = s.path("codec_type").asText();
                if ("video".equals(type) && width == 0) {
                    width = s.path("width").asInt(0);
                    height = s.path("height").asInt(0);
                    videoCodec = s.path("codec_name").asText("");
                    fps = parseRate(s.path("avg_frame_rate").asText(s.path("r_frame_rate").asText("")));
                    if (duration <= 0) duration = s.path("duration").asDouble(0);
                } else if ("audio".equals(type)) {
                    hasAudio = true;
                    audioCodec = s.path("codec_name").asText("");
                    if (duration <= 0) duration = s.path("duration").asDouble(0);
                }
            }
            if (duration > 0) out.put("duration", Math.round(duration * 100) / 100.0);
            if (width > 0) {
                out.put("width", width);
                out.put("height", height);
                out.put("fps", Math.round(fps * 100) / 100.0);
                out.put("videoCodec", videoCodec);
            }
            out.put("hasAudio", hasAudio);
            if (hasAudio) out.put("audioCodec", audioCodec);
            out.put("sizeMB", Math.round(size / 1024.0 / 1024.0 * 100) / 100.0);
        } catch (Exception e) {
            out.put("probeError", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return out;
    }

    private static String ffprobe() {
        String env = System.getenv("APP_FFPROBE");
        if (env != null && !env.isBlank() && Files.exists(Path.of(env))) return env;
        return Files.exists(Path.of(DEFAULT_FFPROBE)) ? DEFAULT_FFPROBE : "ffprobe";
    }

    private static double parseRate(String rate) {
        try {
            int slash = rate.indexOf('/');
            if (slash > 0) {
                double den = Double.parseDouble(rate.substring(slash + 1));
                return den == 0 ? 0 : Double.parseDouble(rate.substring(0, slash)) / den;
            }
            return Double.parseDouble(rate);
        } catch (Exception e) {
            return 0;
        }
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    static double num(Object v, double dflt) {
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (Exception e) {
            return dflt;
        }
    }

    static String fmt(double v) {
        return String.format(Locale.US, "%.2f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
    }
}
