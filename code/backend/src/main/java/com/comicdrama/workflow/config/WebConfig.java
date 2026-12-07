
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

        // 映射 /media/openmotion/**（OpenMotion 模板出片成片）
        String openmotionPath = mediaDirs.getBase().resolve("openmotion").toAbsolutePath().toString();
        registry.addResourceHandler("/media/openmotion/**")
                .addResourceLocations("file:" + openmotionPath + "/");

        // 映射 /templates/openmotion/**（本地模板库预览，W1-phase3）
        // 模板目录从 jar 位置解析：media base 在 code/backend，模板在项目根 assets/templates/openmotion
        String tplPath = mediaDirs.getBase().getParent()
                .resolve("assets/templates/openmotion").toAbsolutePath().toString();
        registry.addResourceHandler("/templates/openmotion/**")
                .addResourceLocations("file:" + tplPath + "/");
    }

    @Bean
    public CorsFilter corsFilter() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowCredentials(true);
        config.setAllowedOriginPatterns(Arrays.asList("http://localhost:5173", "http://localhost:5175", "http://localhost:3000", "http://localhost:*"));
        config.setAllowedHeaders(Arrays.asList("*"));
        config.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setExposedHeaders(Arrays.asList("*"));
        
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return new CorsFilter(source);
    }
}
