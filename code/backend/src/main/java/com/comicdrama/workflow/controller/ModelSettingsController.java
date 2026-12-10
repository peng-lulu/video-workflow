package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.MagpieClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型配置读写（运行时生效）：文本 / 视觉链 / 生图 / 视频四类。
 * 值存在 MagpieClient 的可变字段里，PUT 后立即对后续调用生效（进程重启恢复 application.yml 默认）。
 */
@RestController
@RequestMapping("/api/settings")
public class ModelSettingsController {

    private static final Logger log = LoggerFactory.getLogger(ModelSettingsController.class);
    private final MagpieClient magpieClient;

    public ModelSettingsController(MagpieClient magpieClient) {
        this.magpieClient = magpieClient;
    }

    @GetMapping("/models")
    public ResponseEntity<Map<String, Object>> getModels() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("textModel", magpieClient.getTextModel());
        m.put("visionChain", magpieClient.getVisionChain());
        m.put("imageModel", magpieClient.getImageModel());
        m.put("videoModel", magpieClient.getVideoModel());
        return ResponseEntity.ok(m);
    }

    @PutMapping("/models")
    public ResponseEntity<Map<String, Object>> updateModels(@RequestBody Map<String, Object> req) {
        if (req.get("textModel") != null) magpieClient.setTextModel(String.valueOf(req.get("textModel")));
        if (req.get("visionChain") != null) magpieClient.setVisionChain(String.valueOf(req.get("visionChain")));
        if (req.get("imageModel") != null) magpieClient.setImageModel(String.valueOf(req.get("imageModel")));
        if (req.get("videoModel") != null) magpieClient.setVideoModel(String.valueOf(req.get("videoModel")));
        log.info("[settings] 模型配置更新: text={}, visionChain={}, image={}, video={}",
                magpieClient.getTextModel(), magpieClient.getVisionChain(),
                magpieClient.getImageModel(), magpieClient.getVideoModel());
        return getModels();
    }
}
