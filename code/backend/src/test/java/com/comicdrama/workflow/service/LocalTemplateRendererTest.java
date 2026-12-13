package com.comicdrama.workflow.service;

import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * LocalTemplateRenderer 集成测试（W1-phase3 验收）。
 *
 * 真实调用 headless Chrome + ffmpeg，验证：
 * 1. catalog 返回 ≥5 个模板
 * 2. 必填字段校验
 * 3. motion 模板完整渲染流程（帧渲染 → ffmpeg 合成 mp4 → ffprobe 验证）
 * 4. 模板不存在时结构化异常
 */
class LocalTemplateRendererTest {

    private static final String PROJECT_ROOT =
            "D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow";
    private static final String TEMPLATE_DIR = PROJECT_ROOT + "/assets/templates/openmotion";
    private static final String CHROME = "C:/Program Files/Google/Chrome/Application/chrome.exe";
    private static final String FFMPEG = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffmpeg";
    private static final String FFPROBE = "D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin/ffprobe";

    private LocalTemplateRenderer renderer;
    private Path tempBase;

    @BeforeEach
    void setUp() throws Exception {
        tempBase = Files.createTempDirectory("ltr_test_");
        renderer = new LocalTemplateRenderer();
        ReflectionTestUtils.setField(renderer, "templateDirRaw", TEMPLATE_DIR);
        ReflectionTestUtils.setField(renderer, "chromeExecutable", CHROME);
        ReflectionTestUtils.setField(renderer, "ffmpegExecutable", FFMPEG);
        ReflectionTestUtils.setField(renderer, "frameRate", 5); // 测试用低帧率加速
        ReflectionTestUtils.setField(renderer, "virtualTimeBudgetMs", 10000);
        ReflectionTestUtils.setField(renderer, "staticVideoSeconds", 3);
        // 非 Spring 环境 @Value 默认值不生效，必须显式给 Chrome 超时，否则 waitFor(0ms) 立即超时
        ReflectionTestUtils.setField(renderer, "chromeTimeoutSeconds", 120);

        MediaDirs mediaDirs = new MediaDirs(
                tempBase,
                tempBase.resolve("uploads"),
                tempBase.resolve("merged"),
                tempBase.resolve("downloads"));
        ReflectionTestUtils.setField(renderer, "mediaDirs", mediaDirs);
        ReflectionTestUtils.setField(renderer, "objectMapper", new ObjectMapper());

        renderer.init();
    }

    @Test
    void getCatalog_returnsAtLeast5Templates() throws Exception {
        Map<String, Object> catalog = renderer.getCatalog();
        assertThat(catalog).containsKey("templates");
        List<?> templates = (List<?>) catalog.get("templates");
        assertThat(templates.size()).isGreaterThanOrEqualTo(5);
        System.out.println("[catalog] 模板数: " + templates.size());
        for (Object t : templates) {
            Map<?, ?> tm = (Map<?, ?>) t;
            System.out.println("[catalog] - " + tm.get("id") + " (" + tm.get("name") + ")");
        }
    }

    @Test
    void getRequiredFields_brandStripe_returnsLaunchText() throws Exception {
        List<String> required = renderer.getRequiredFields("brand-stripe");
        assertThat(required).contains("launchText");
        System.out.println("[required] brand-stripe 必填: " + required);
    }

    @Test
    void getRequiredFields_cardTwitter_returnsBrandAndQuote() throws Exception {
        List<String> required = renderer.getRequiredFields("card-twitter");
        assertThat(required).contains("brand", "quote1", "author");
        System.out.println("[required] card-twitter 必填: " + required);
    }

    @Test
    void render_nonExistentTemplate_throwsStructuredError() {
        assertThatThrownBy(() -> renderer.render("non-existent-template", Map.of("x", "y")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("模板不存在");
    }

    @Test
    void render_motionTemplate_brandStripe_producesValidMp4() throws Exception {
        // brand-stripe 唯一必填字段是 launchText，其余用 catalog 默认值
        Map<String, String> texts = Map.of("launchText", "▧ Test Launch");
        Map<String, Object> result = renderer.render("brand-stripe", texts);

        System.out.println("[render] result: " + result);
        assertThat(result.get("url")).isNotNull();
        assertThat(result.get("fileName")).isNotNull();
        assertThat(((Number) result.get("size")).longValue()).isGreaterThan(0);
        assertThat(result.get("type")).isEqualTo("motion");
        assertThat(((Number) result.get("frames")).intValue()).isGreaterThan(0);

        // 验证 mp4 文件存在
        String fileName = (String) result.get("fileName");
        Path mp4 = tempBase.resolve("openmotion").resolve(fileName);
        assertThat(Files.exists(mp4)).isTrue();
        assertThat(Files.size(mp4)).isGreaterThan(0);
        System.out.println("[render] mp4 大小: " + Files.size(mp4) + " bytes");

        // ffprobe 验证 mp4 有效性
        ProcessBuilder pb = new ProcessBuilder(
                FFPROBE, "-v", "error",
                "-show_entries", "format=duration,size",
                "-of", "default=nw=1",
                mp4.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();
        System.out.println("[ffprobe] exit=" + exit + " output:\n" + output);
        assertThat(exit).isEqualTo(0);
        assertThat(output).contains("duration");
    }

    @Test
    void render_staticTemplate_cardTwitter_producesValidMp4() throws Exception {
        Map<String, String> texts = Map.of(
                "brand", "TestBrand",
                "quote1", "测试",
                "author", "Tester");
        Map<String, Object> result = renderer.render("card-twitter", texts);

        System.out.println("[render-static] result: " + result);
        assertThat(result.get("type")).isEqualTo("static");
        assertThat(((Number) result.get("size")).longValue()).isGreaterThan(0);

        String fileName = (String) result.get("fileName");
        Path mp4 = tempBase.resolve("openmotion").resolve(fileName);
        assertThat(Files.exists(mp4)).isTrue();
        System.out.println("[render-static] mp4 大小: " + Files.size(mp4) + " bytes");

        // ffprobe 验证
        ProcessBuilder pb = new ProcessBuilder(
                FFPROBE, "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=nw=1:nk=1",
                mp4.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();
        System.out.println("[ffprobe-static] exit=" + exit + " duration=" + output.trim());
        assertThat(exit).isEqualTo(0);
    }
}
