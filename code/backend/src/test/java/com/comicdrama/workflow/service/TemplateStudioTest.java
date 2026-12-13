package com.comicdrama.workflow.service;

import com.comicdrama.workflow.client.MagpieClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模板工作台核心链路测试（不依赖数据库）：
 * 目录合并/分类 → 新建我的模板 → 读源码 → 真实渲染 mp4 → 对话抽参 → 删除。
 */
class TemplateStudioTest {

    @TempDir
    Path temp;

    private LocalTemplateRenderer renderer;
    private TemplateStudioService studio;
    private MagpieClient magpie;

    private static final String CHROME = "C:/Program Files/Google/Chrome/Application/chrome.exe";
    private static final String FFMPEG = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg";

    @BeforeEach
    void setUp() throws Exception {
        Path tplDir = temp.resolve("templates");
        Files.createDirectories(tplDir.resolve("_user"));
        // 最小内置目录：复制一个 static 模板 + 精简 catalog
        Path src = Path.of("D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow/assets/templates/openmotion");
        String baseId = "card-html-ppt-weekly";
        copyDir(src.resolve(baseId), tplDir.resolve(baseId));
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("schemaVersion", "1.0");
        catalog.put("templates", List.of(Map.of(
                "id", baseId, "name", "内置周报卡", "styleTags", List.of("card", "deck"),
                "render", Map.of("type", "static", "width", 1920, "height", 1080, "duration", 5),
                "fields", List.of(Map.of("name", "title", "label", "标题", "default", "周报")))));
        om.writeValue(tplDir.resolve("catalog.json").toFile(), catalog);

        renderer = new LocalTemplateRenderer();
        ReflectionTestUtils.setField(renderer, "templateDirRaw", tplDir.toString());
        ReflectionTestUtils.setField(renderer, "chromeExecutable", CHROME);
        ReflectionTestUtils.setField(renderer, "ffmpegExecutable", FFMPEG);
        ReflectionTestUtils.setField(renderer, "frameRate", 10);
        ReflectionTestUtils.setField(renderer, "virtualTimeBudgetMs", 10000);
        ReflectionTestUtils.setField(renderer, "chromeTimeoutSeconds", 90);
        ReflectionTestUtils.setField(renderer, "staticVideoSeconds", 5);
        ReflectionTestUtils.setField(renderer, "objectMapper", om);
        Path media = temp.resolve("media");
        ReflectionTestUtils.setField(renderer, "mediaDirs",
                new MediaDirs(media, media.resolve("uploads"), media.resolve("merged"), media.resolve("downloads")));
        renderer.init();

        magpie = mock(MagpieClient.class);
        when(magpie.getTextModel()).thenReturn("test/model");
        studio = new TemplateStudioService(renderer, magpie, om);
    }

    @Test
    void catalogMergeAndCrud() throws Exception {
        Map<String, Object> catalog = renderer.getCatalog();
        List<?> templates = (List<?>) catalog.get("templates");
        assertEquals(1, templates.size());
        Map<?, ?> builtin = (Map<?, ?>) templates.get(0);
        assertEquals("语义结构", builtin.get("category"));
        assertEquals(false, builtin.get("editable"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "测试数字卡");
        body.put("category", "数字与图表");
        body.put("useCase", "口播讲数据");
        body.put("description", "大数字 + 说明");
        body.put("styleTags", List.of("motion-card", "mint"));
        body.put("render", Map.of("type", "static", "width", 1920, "height", 1080, "duration", 5));
        body.put("fields", List.of(
                Map.of("name", "title", "label", "标题", "required", true, "default", "本周新增"),
                Map.of("name", "value", "label", "数字", "required", true, "default", "1280")));
        body.put("html", "<!doctype html><html><body style=\"margin:0;width:1920px;height:1080px;background:#101216;color:#fff;font-family:Arial\">"
                + "<h1 style=\"padding:200px 120px 0;font-size:96px\">{{title}}</h1>"
                + "<p style=\"padding:0 120px;font-size:160px;color:#74df99\">{{value}}</p></body></html>");
        Map<String, Object> saved = renderer.saveUserTemplate(body);
        String id = String.valueOf(saved.get("id"));
        assertTrue(id.startsWith("user-"));

        catalog = renderer.getCatalog();
        assertEquals(2, ((List<?>) catalog.get("templates")).size());
        assertTrue(renderer.isUserTemplate(id));
        assertTrue(renderer.readTemplateSource(id).contains("{{title}}"));

        // 真实渲染一帧 → ffmpeg 出 mp4
        Map<String, Object> result = renderer.render(id, Map.of("title", "本周新增", "value", "1,280"));
        Path actual = temp.resolve("media/openmotion").resolve(String.valueOf(result.get("fileName")));
        assertTrue(Files.exists(actual), "mp4 应生成: " + actual);
        assertTrue(((Number) result.get("size")).longValue() > 0);

        renderer.deleteUserTemplate(id);
        assertEquals(1, ((List<?>) renderer.getCatalog().get("templates")).size());
        assertThrows(IllegalArgumentException.class, () -> renderer.deleteUserTemplate("card-html-ppt-weekly"));
    }

    @Test
    void chatExtractsOnlyDeclaredFields() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "对话测试卡");
        body.put("category", "文字与标题");
        body.put("fields", List.of(
                Map.of("name", "title", "label", "标题", "required", true),
                Map.of("name", "subtitle", "label", "副标题", "required", false)));
        body.put("html", "<html><body>{{title}}{{subtitle}}</body></html>");
        String id = String.valueOf(renderer.saveUserTemplate(body).get("id"));

        when(magpie.chat(anyString(), anyString())).thenReturn(Mono.just("""
                ```json
                {"reply":"已填好标题","texts":{"title":"新标题","subtitle":"补充","hacked":"不许进来"}}
                ```
                """));
        Map<String, Object> res = studio.chat(id, "标题改成新标题", List.of(), Map.of()).block();
        assertNotNull(res);
        Map<?, ?> texts = (Map<?, ?>) res.get("texts");
        assertEquals("新标题", texts.get("title"));
        assertEquals("补充", texts.get("subtitle"));
        assertFalse(texts.containsKey("hacked"));
        assertEquals(true, res.get("ready"));
        assertEquals(List.of(), res.get("missing"));
    }

    @Test
    void draftParsesTemplate() {
        when(magpie.chat(anyString(), anyString())).thenReturn(Mono.just("""
                {"name":"数字滚动卡","category":"数字与图表","useCase":"讲数据","description":"大数字滚动",
                 "styleTags":["motion-card"],"render":{"type":"static","width":1280,"height":720,"duration":3},
                 "fields":[{"name":"value","label":"数字","type":"text","required":true,"default":"100"}],
                 "html":"<html><body>{{value}}</body></html>"}
                """));
        Map<String, Object> d = studio.draft("做一个数字滚动卡").block();
        assertNotNull(d);
        assertEquals("数字滚动卡", d.get("name"));
        assertEquals("数字与图表", d.get("category"));
        assertEquals("<html><body>{{value}}</body></html>", d.get("html"));
        assertEquals(1, ((List<?>) d.get("fields")).size());
    }

    private void copyDir(Path from, Path to) throws Exception {
        try (var stream = Files.walk(from)) {
            for (Path p : stream.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target);
            }
        }
    }
}
