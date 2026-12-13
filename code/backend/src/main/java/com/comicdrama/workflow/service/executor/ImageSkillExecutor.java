package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.SkillValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 图像执行器：magpie 文生图（Xing-Image2.0），产物落 media/xing-image/。
 *
 * 模型用运行时配置的图像模型（magpieClient.getImageModel()），返回 /media/xing-image/xxx.jpg。
 */
@Component
public class ImageSkillExecutor implements SkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(ImageSkillExecutor.class);

    private final MagpieClient magpieClient;
    private final MediaDirs mediaDirs;

    public ImageSkillExecutor(MagpieClient magpieClient, MediaDirs mediaDirs) {
        this.magpieClient = magpieClient;
        this.mediaDirs = mediaDirs;
    }

    @Override
    public String type() {
        return "image";
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) {
        String prompt = str(params.get("prompt"));
        if (prompt.isBlank()) {
            throw new SkillValidationException("生图缺少 prompt");
        }
        String size = str(params.get("size"));
        if (size.isBlank()) size = "1024x576";
        String model = magpieClient.getImageModel();
        String outputDir = mediaDirs.getBase().resolve("xing-image").toString();
        log.info("[skill:image] {} model={} size={} promptLen={}", manifest.getId(), model, size, prompt.length());
        String url = magpieClient.generateImage(prompt, size, model, outputDir).block();
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("生图返回空地址");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("image", url);
        out.put("url", url);
        out.put("prompt", prompt);
        out.put("size", size);
        out.put("model", model);
        return out;
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}
