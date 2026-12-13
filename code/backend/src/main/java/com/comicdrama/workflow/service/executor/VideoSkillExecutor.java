package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.client.DoubaoClient;
import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.SkillValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 视频执行器：与 AiController.routeVideo 同口径的两条视频链路。
 *
 *   doubao     → ego 驱动豆包 Seedance（DoubaoClient.generateVideo），产物 media/doubao-video/
 *   magpie:xing → magpie 网关星辰 Xing-Video2.1（MagpieClient.generateVideoMulti），产物 media/xing-video/
 *
 * 参数：prompt / duration（秒，豆包 4-15；星辰固定 5 秒档，与 routeVideo 一致）/ model / refImages（数组）。
 * 参考图支持 /media/... 、本地路径、公网 URL（下载到 media/downloads 后使用）。
 * 产物（视频 URL + ffprobe 实测时长/分辨率/帧率）写入 SkillRun.outputs。
 */
@Component
public class VideoSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(VideoSkillExecutor.class);

    private final MagpieClient magpieClient;
    private final DoubaoClient doubaoClient;
    private final MediaDirs mediaDirs;

    public VideoSkillExecutor(MagpieClient magpieClient, DoubaoClient doubaoClient, MediaDirs mediaDirs) {
        this.magpieClient = magpieClient;
        this.doubaoClient = doubaoClient;
        this.mediaDirs = mediaDirs;
    }

    @Override
    public String type() {
        return "video";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) {
        String prompt = MediaFiles.str(params.get("prompt"));
        if (prompt.isBlank()) {
            throw new SkillValidationException("视频生成缺少 prompt");
        }
        int duration = MediaFiles.clamp((int) Math.round(MediaFiles.num(params.get("duration"), 4)), 4, 15);
        String model = MediaFiles.str(params.get("model"));
        if (model.isBlank()) model = "doubao";

        List<String> refs = parseRefs(params.get("refImages"));
        List<String> localRefs = resolveRefs(refs);
        log.info("[skill:video] {} model={} duration={}s refs={}/{} promptLen={}",
                manifest.getId(), model, duration, localRefs.size(), refs.size(), prompt.length());

        String localPath;
        String urlPrefix;
        int engineSeconds = duration;
        if (model.startsWith("magpie:") || "xing".equalsIgnoreCase(model)) {
            // 星辰官方只有 5 秒档：与 AiController.routeVideo 保持一致（固定 5 秒、720P、16:9）
            engineSeconds = 5;
            String outputDir = mediaDirs.getBase().resolve("xing-video").toString();
            List<String> starRefs = localRefs.size() > 2 ? localRefs.subList(0, 2) : localRefs;
            localPath = magpieClient.generateVideoMulti(prompt, starRefs, engineSeconds, "720P", "16:9", outputDir).block();
            urlPrefix = "/media/xing-video/";
        } else if ("doubao".equalsIgnoreCase(model)) {
            String outputDir = mediaDirs.getBase().resolve("doubao-video").toString();
            localPath = doubaoClient.generateVideo(prompt, outputDir, localRefs, duration).block();
            urlPrefix = "/media/doubao-video/";
        } else {
            throw new SkillValidationException("不支持的视频模型：" + model + "（可选 doubao / magpie:xing）");
        }

        if (localPath == null || localPath.isBlank()) {
            throw new IllegalStateException("视频生成返回空路径");
        }
        Path local = Path.of(localPath);
        if (!Files.exists(local)) {
            throw new IllegalStateException("视频产物不存在：" + localPath);
        }
        String url = urlPrefix + local.getFileName();
        Map<String, Object> meta = MediaFiles.probe(local);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video", url);
        out.put("url", url);
        Object actual = meta.get("duration");
        out.put("duration", actual != null ? actual : engineSeconds);
        out.put("declaredDuration", duration);
        out.put("engineSeconds", engineSeconds);
        out.put("model", model);
        out.put("refCount", localRefs.size());
        putIfPresent(out, "width", meta.get("width"));
        putIfPresent(out, "height", meta.get("height"));
        putIfPresent(out, "fps", meta.get("fps"));
        putIfPresent(out, "fileSizeMB", meta.get("sizeMB"));
        out.put("hasAudio", Boolean.TRUE.equals(meta.get("hasAudio")));
        if (meta.get("width") != null && meta.get("height") != null) {
            out.put("specs", meta.get("width") + "x" + meta.get("height")
                    + (meta.get("fps") != null ? " · " + meta.get("fps") + "fps" : ""));
        }
        return out;
    }

    // ==================== 参考图 ====================

    /** refImages 既接受数组（JSON list），也接受一行一个/逗号分隔的字符串。 */
    private List<String> parseRefs(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                String s = MediaFiles.str(o);
                if (!s.isBlank()) out.add(s);
            }
        } else {
            for (String s : String.valueOf(raw).split("[\\n,;]+")) {
                if (!s.isBlank()) out.add(s.trim());
            }
        }
        return out;
    }

    /** 参考图 → 本地文件路径（豆包需要本地路径上传；星辰同样读本地文件转 data URL）。 */
    private List<String> resolveRefs(List<String> refs) {
        List<String> out = new ArrayList<>();
        for (String r : refs) {
            Path local = MediaFiles.resolveLocal(mediaDirs, r);
            if (local == null && (r.startsWith("http://") || r.startsWith("https://"))) {
                local = download(r);
            }
            if (local != null) {
                out.add(local.toString());
            } else {
                log.warn("[skill:video] 参考图无法解析为本地文件，已跳过: {}", r);
            }
        }
        return out;
    }

    /** 公网参考图下载到 media/downloads（按 URL 哈希缓存，失败不阻塞主流程）。 */
    private Path download(String url) {
        try {
            Path dir = mediaDirs.getBase().resolve("downloads");
            Files.createDirectories(dir);
            String ext = ".png";
            String p = URI.create(url).getPath();
            if (p != null && p.lastIndexOf('.') > 0) ext = p.substring(p.lastIndexOf('.'));
            String hash = Integer.toHexString(url.hashCode());
            Path dst = dir.resolve("skill_ref_" + hash + ext);
            if (Files.exists(dst) && Files.size(dst) > 1024) return dst;
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(20)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60)).GET().build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = resp.body();
            if (resp.statusCode() / 100 != 2 || body == null || body.length < 512) {
                log.warn("[skill:video] 参考图下载失败 {}: HTTP {} / {} bytes", url, resp.statusCode(),
                        body == null ? 0 : body.length);
                return null;
            }
            Files.write(dst, body);
            return dst;
        } catch (Exception e) {
            log.warn("[skill:video] 参考图下载异常 {}: {}", url, e.getMessage());
            return null;
        }
    }

    private static void putIfPresent(Map<String, Object> out, String key, Object value) {
        if (value != null) out.put(key, value);
    }
}
