package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.service.LocalTemplateRenderer;
import com.comicdrama.workflow.service.TemplateStudioService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 模板工作台 HTTP 层：路由、状态码、错误结构（不启动 Spring 上下文/数据库）。 */
class TemplateStudioControllerTest {

    @TempDir
    Path temp;

    private MockMvc mvc;
    private ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        Path tplDir = temp.resolve("templates");
        Files.createDirectories(tplDir.resolve("_user"));
        Files.createDirectories(tplDir.resolve("builtin-card"));
        Files.writeString(tplDir.resolve("builtin-card/index.html"), "<html><body>builtin</body></html>");
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("templates", List.of(Map.of(
                "id", "builtin-card", "name", "内置卡", "styleTags", List.of("card"),
                "render", Map.of("type", "static", "width", 800, "height", 600, "duration", 3),
                "fields", List.of(Map.of("name", "title", "label", "标题")))));
        om.writeValue(tplDir.resolve("catalog.json").toFile(), catalog);

        LocalTemplateRenderer renderer = new LocalTemplateRenderer();
        ReflectionTestUtils.setField(renderer, "templateDirRaw", tplDir.toString());
        ReflectionTestUtils.setField(renderer, "chromeExecutable", "chrome");
        ReflectionTestUtils.setField(renderer, "ffmpegExecutable", "ffmpeg");
        ReflectionTestUtils.setField(renderer, "frameRate", 10);
        ReflectionTestUtils.setField(renderer, "virtualTimeBudgetMs", 1000);
        ReflectionTestUtils.setField(renderer, "chromeTimeoutSeconds", 5);
        ReflectionTestUtils.setField(renderer, "staticVideoSeconds", 3);
        ReflectionTestUtils.setField(renderer, "objectMapper", om);
        Path media = temp.resolve("media");
        ReflectionTestUtils.setField(renderer, "mediaDirs",
                new MediaDirs(media, media.resolve("uploads"), media.resolve("merged"), media.resolve("downloads")));
        renderer.init();

        TemplateStudioService studio = new TemplateStudioService(renderer, mock(MagpieClient.class), om);
        mvc = MockMvcBuilders.standaloneSetup(new TemplateStudioController(renderer, studio)).build();
    }

    @Test
    void crudRoutes() throws Exception {
        mvc.perform(get("/api/templates/openmotion/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.categories", hasSize(5)));

        String json = """
                {"name":"接口测试卡","category":"数字与图表","styleTags":["mint"],
                 "render":{"type":"static","width":800,"height":600,"duration":3},
                 "fields":[{"name":"title","label":"标题","required":true}],
                 "html":"<html><body>{{title}}</body></html>"}
                """;
        String resp = mvc.perform(post("/api/templates/openmotion")
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ok", is(true)))
                .andExpect(jsonPath("$.editable", is(true)))
                .andReturn().getResponse().getContentAsString();
        String id = om.readTree(resp).path("id").asText();

        mvc.perform(get("/api/templates/openmotion/" + id + "/source"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.html", containsString("{{title}}")))
                .andExpect(jsonPath("$.editable", is(true)));

        mvc.perform(delete("/api/templates/openmotion/builtin-card"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.ok", is(false)));

        mvc.perform(delete("/api/templates/openmotion/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted", is(true)));

        mvc.perform(get("/api/templates/openmotion/" + id + "/source"))
                .andExpect(status().isNotFound());
    }
}
