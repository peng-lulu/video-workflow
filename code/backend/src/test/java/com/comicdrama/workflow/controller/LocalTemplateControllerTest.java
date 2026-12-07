package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.config.MediaConfig;
import com.comicdrama.workflow.service.LocalTemplateRenderer;
import com.comicdrama.workflow.service.TaskProgressService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * LocalTemplateController 端点测试（W1-phase3 验收）。
 *
 * @WebMvcTest 真实 MVC 分发，验证结构化错误（非 500 裸堆栈）：
 * 1. templateId 缺失 → 400
 * 2. texts 缺失 → 400
 * 3. 必填字段缺失 → 400
 * 4. GET /api/templates/openmotion → 200 返回 catalog
 *
 * 注：控制器返回 Mono<ResponseEntity>，MockMvc 需 async 两段式
 * （asyncStarted → asyncDispatch）才能拿到最终状态码与响应体。
 */
@WebMvcTest(LocalTemplateController.class)
@Import(MediaConfig.class)
@TestPropertySource(properties = {
        "localtemplate.chrome-executable=C:/Program Files/Google/Chrome/Application/chrome.exe",
        "localtemplate.ffmpeg-executable=D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg"
})
class LocalTemplateControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private LocalTemplateRenderer renderer;

    @MockBean
    private TaskProgressService taskService;

    @Test
    void render_missingTemplateId_returns400() throws Exception {
        MvcResult startResult = mockMvc.perform(post("/api/video/localtemplate/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"texts\":{\"x\":\"y\"}}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("templateId 不能为空"));
    }

    @Test
    void render_missingTexts_returns400() throws Exception {
        MvcResult startResult = mockMvc.perform(post("/api/video/localtemplate/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"templateId\":\"brand-stripe\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("texts 不能为空"));
    }

    @Test
    void render_missingRequiredFields_returns400() throws Exception {
        // 模拟 renderer 返回必填字段列表
        when(renderer.getRequiredFields("brand-stripe")).thenReturn(List.of("launchText"));

        MvcResult startResult = mockMvc.perform(post("/api/video/localtemplate/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"templateId\":\"brand-stripe\",\"texts\":{\"other\":\"value\"}}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("缺少必填字段")));
    }

    @Test
    void render_templateNotInCatalog_returns400() throws Exception {
        when(renderer.getRequiredFields(anyString()))
                .thenThrow(new java.io.IOException("模板不存在于 catalog: unknown"));

        MvcResult startResult = mockMvc.perform(post("/api/video/localtemplate/render")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"templateId\":\"unknown\",\"texts\":{\"x\":\"y\"}}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("模板不存在")));
    }

    @Test
    void listTemplates_returnsCatalog() throws Exception {
        Map<String, Object> catalog = Map.of(
                "schemaVersion", "1.0",
                "templates", List.of(
                        Map.of("id", "brand-stripe", "name", "品牌动效卡"),
                        Map.of("id", "card-twitter", "name", "Twitter 金句卡")));
        when(renderer.getCatalog()).thenReturn(catalog);

        MvcResult startResult = mockMvc.perform(get("/api/templates/openmotion"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(startResult))
                .andDo(print())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value("1.0"))
                .andExpect(jsonPath("$.templates[0].id").value("brand-stripe"));
    }
}
