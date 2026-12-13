
package com.comicdrama.workflow.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Arrays;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Autowired
    private MediaDirs mediaDirs;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 映射 /media/uploads/** 到项目内媒体目录（由 MediaConfig 相对 jar 位置解析，可移植、不依赖工作目录）
        String uploadsPath = mediaDirs.getUploads().toAbsolutePath().toString();
        registry.addResourceHandler("/media/uploads/**")
                .addResourceLocations("file:" + uploadsPath + "/");

        // 映射 /media/merged/**
        String mergedPath = mediaDirs.getMerged().toAbsolutePath().toString();
        registry.addResourceHandler("/media/merged/**")
                .addResourceLocations("file:" + mergedPath + "/");

        // 映射 /media/downloads/**（视频路外链首帧下载缓存）
        String downloadsPath = mediaDirs.getBase().resolve("downloads").toAbsolutePath().toString();
        registry.addResourceHandler("/media/downloads/**")
                .addResourceLocations("file:" + downloadsPath + "/");

        // 映射 /media/replicate/**（爆款复刻拆解产物：首帧图/切段）
        String replicatePath = mediaDirs.getBase().resolve("replicate").toAbsolutePath().toString();
        registry.addResourceHandler("/media/replicate/**")
                .addResourceLocations("file:" + replicatePath + "/");

        // 映射 /media/doubao/**（豆包生图本地兜底路径，PicGo 上传失败时用）
        String doubaoPath = mediaDirs.getBase().resolve("doubao").toAbsolutePath().toString();
        registry.addResourceHandler("/media/doubao/**")
                .addResourceLocations("file:" + doubaoPath + "/");

        // 映射 /media/doubao-video/**（豆包 Seedance 生成的视频）
        String doubaoVideoPath = mediaDirs.getBase().resolve("doubao-video").toAbsolutePath().toString();
        registry.addResourceHandler("/media/doubao-video/**")
                .addResourceLocations("file:" + doubaoVideoPath + "/");

        // 映射 /media/qwen-video/**（千问 HappyHorse 生成的视频）
        String qwenVideoPath = mediaDirs.getBase().resolve("qwen-video").toAbsolutePath().toString();
        registry.addResourceHandler("/media/qwen-video/**")
                .addResourceLocations("file:" + qwenVideoPath + "/");

        // 映射 /media/xing-video/**（星辰 Xing-Video2.1 生成的视频，经 magpie 网关）
        String xingVideoPath = mediaDirs.getBase().resolve("xing-video").toAbsolutePath().toString();
        registry.addResourceHandler("/media/xing-video/**")
                .addResourceLocations("file:" + xingVideoPath + "/");

        // 映射 /media/xing-image/**（星辰 Xing-Image2.0 生成的图片，经 magpie 网关）
        String xingImagePath = mediaDirs.getBase().resolve("xing-image").toAbsolutePath().toString();
        registry.addResourceHandler("/media/xing-image/**")
                .addResourceLocations("file:" + xingImagePath + "/");

        // 映射 /media/skills/**（Skill 中心产物：文本结果 / 运行记录归档）
        String skillsPath = mediaDirs.getBase().resolve("skills").toAbsolutePath().toString();
        registry.addResourceHandler("/media/skills/**")
                .addResourceLocations("file:" + skillsPath + "/");

        // 映射 /media/openmotion/**（OpenMotion 模板出片成片）
        String openmotionPath = mediaDirs.getBase().resolve("openmotion").toAbsolutePath().toString();
        registry.addResourceHandler("/media/openmotion/**")
                .addResourceLocations("file:" + openmotionPath + "/");

        // 映射 /templates/openmotion/**（本地模板库预览，W1-phase3）
        // 从 media base 向上逐级查找项目根下的 assets/templates/openmotion（不写死层级）
        java.nio.file.Path tpl = null;
        java.nio.file.Path cur = mediaDirs.getBase();
        for (int i = 0; i < 5 && cur != null; i++) {
            java.nio.file.Path candidate = cur.resolve("assets/templates/openmotion");
            if (java.nio.file.Files.isDirectory(candidate)) {
                tpl = candidate;
                break;
            }
            cur = cur.getParent();
        }
        if (tpl == null) {
            tpl = mediaDirs.getBase().getParent().getParent().resolve("assets/templates/openmotion");
        }
        registry.addResourceHandler("/templates/openmotion/**")
                .addResourceLocations("file:" + tpl.toAbsolutePath() + "/");
    }

    @Bean
    public CorsFilter corsFilter() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowCredentials(true);
        config.setAllowedOriginPatterns(Arrays.asList("http://localhost:5173", "http://localhost:5175", "http://localhost:3000", "http://localhost:*", "http://127.0.0.1:*"));
        config.setAllowedHeaders(Arrays.asList("*"));
        config.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setExposedHeaders(Arrays.asList("*"));
        
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return new CorsFilter(source);
    }
}
