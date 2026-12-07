package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.OpenMotionClient;
import com.comicdrama.workflow.config.MediaConfig;
import com.comicdrama.workflow.config.WebClientConfig;
import com.comicdrama.workflow.service.TaskProgressService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端点级真实 MVC 分发验证（@WebMvcTest，无需数据库）：
 * POST /api/video/openmotion/render 走真实 Spring MVC 路由与序列化，
 * 验收标准 1：PAT 缺失 → 结构化 503（真实响应 JSON 打印在测试日志中）。
 *
 * 注：控制器返回 Mono<ResponseEntity>，MockMvc 需 async 两段式
 * （asyncStarted → asyncDispatch）才能拿到最终状态码与响应体。
 */
@WebMvcTest(OpenMotionController.class)
@Import({MediaConfig.class, WebClientConfig.class, TaskProgressService.class, OpenMotionClient.class})
class OpenMotionRenderEndpointTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OpenMotionClient openMotionClient;

    @BeforeEach
    void forcePatUnset() {
        // 确定性强制 PAT 缺失态（本机环境变量未配置 OPENMOTION_PAT）
        ReflectionTestUtils.setField(openMotionClient, "pat", "");
    }

    @Test
    void render_validTemplateId_patMissing_returnsStructured503() throws Exception {
        String body = "{\"templateId\":\"motion-134b4303\",\"texts\":{\"title\":\"测试模板出片\"}}";
        MvcResult startResult = mockMvc.perform(post("/api/video/openmotion/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("OPENMOTION_PAT not configured"));
    }

    @Test
    void render_missingTemplateId_returnsStructured400() throws Exception {
        MvcResult startResult = mockMvc.perform(post("/api/video/openmotion/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"texts\":{\"title\":\"测试\"}}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("templateId 不能为空"));
    }
}
