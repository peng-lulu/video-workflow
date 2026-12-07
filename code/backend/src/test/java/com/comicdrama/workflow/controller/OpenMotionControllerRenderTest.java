package com.comicdrama.workflow.controller;

import com.comicdrama.workflow.client.MockOpenMotionMcp;
import com.comicdrama.workflow.client.OpenMotionClient;
import com.comicdrama.workflow.config.MediaConfig.MediaDirs;
import com.comicdrama.workflow.dto.TaskProgress;
import com.comicdrama.workflow.service.TaskProgressService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * POST /api/video/openmotion/render 端点级流程验证：
 * Mock MCP 服务器驱动 create→edit→export→下载全链路，验证 taskId 异步轮询、
 * 结构化错误（503/400）与成片落盘 media/openmotion/。
 * 不依赖真实 OPENMOTION_PAT。
 */
class OpenMotionControllerRenderTest {

    private MockOpenMotionMcp mcp;
    private Path mediaBase;
    private OpenMotionController controller;
    private TaskProgressService taskService;
    private OpenMotionClient client;

    @BeforeEach
    void setUp() throws Exception {
        mcp = new MockOpenMotionMcp();
        mediaBase = Files.createTempDirectory("openmotion-media-test");
        client = MockOpenMotionMcp.newClient(mcp);
        taskService = new TaskProgressService();
        MediaDirs dirs = new MediaDirs(
                mediaBase,
                mediaBase.resolve("uploads"),
                mediaBase.resolve("merged"),
                mediaBase.resolve("downloads"));
        controller = new OpenMotionController();
        ReflectionTestUtils.setField(controller, "openMotionClient", client);
        ReflectionTestUtils.setField(controller, "taskService", taskService);
        ReflectionTestUtils.setField(controller, "mediaDirs", dirs);
        controller.init();
    }

    @AfterEach
    void tearDown() {
        mcp.close();
    }

    @Test
    void render_patMissing_returnsStructured503() {
        ReflectionTestUtils.setField(controller, "openMotionClient",
                MockOpenMotionMcp.newClient(mcp, ""));
        Map<String, Object> request = Map.of(
                "templateId", "motion-134b4303",
                "texts", Map.of("title", "测试"));

        ResponseEntity<Map<String, Object>> resp = controller.render(request).block();
        assertNotNull(resp);
        assertEquals(503, resp.getStatusCode().value());
        assertEquals("OPENMOTION_PAT not configured", resp.getBody().get("error"));
    }

    @Test
    void render_missingTemplateId_returns400() {
        ResponseEntity<Map<String, Object>> resp = controller.render(
                Map.of("texts", Map.of("title", "测试"))).block();
        assertNotNull(resp);
        assertEquals(400, resp.getStatusCode().value());
        assertEquals("templateId 不能为空", resp.getBody().get("error"));
    }

    @Test
    void render_missingTexts_returns400() {
        ResponseEntity<Map<String, Object>> resp = controller.render(
                Map.of("templateId", "motion-134b4303")).block();
        assertNotNull(resp);
        assertEquals(400, resp.getStatusCode().value());
        assertEquals("texts 不能为空", resp.getBody().get("error"));
    }

    @Test
    void render_fullFlow_createsEditsExportsDownloads() throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("templateId", "motion-134b4303");
        request.put("texts", Map.of("title", "测试模板出片"));

        ResponseEntity<Map<String, Object>> resp = controller.render(request).block();
        assertNotNull(resp);
        assertEquals(200, resp.getStatusCode().value());

        String taskId = (String) resp.getBody().get("taskId");
        assertNotNull(taskId);
        assertEquals(4, resp.getBody().get("total"), "4 个子步骤（建项目/文案/导出/下载）");

        TaskProgress tp = awaitTerminal(taskId);
        assertEquals("completed", tp.getStatus(), "任务应完成，error=" + tp.getError());
        assertEquals(4, tp.getDone());

        // 结果里应有 /media/openmotion/ 下的成片 URL
        Map<?, ?> result = findResultWithUrl(tp);
        assertNotNull(result, "结果应包含成片 url");
        String url = (String) result.get("url");
        assertTrue(url.startsWith("/media/openmotion/openmotion_motion-134b4303_"),
                "成片 URL 应落在 /media/openmotion/ 下: " + url);
        assertTrue(url.endsWith(".mp4"));

        // 成片真实落盘 media/openmotion/
        Path file = mediaBase.resolve("openmotion")
                .resolve(url.substring("/media/openmotion/".length()));
        assertTrue(Files.exists(file), "成片文件应存在: " + file);
        assertEquals(MockOpenMotionMcp.FAKE_MP4.length,
                ((Number) result.get("size")).intValue());
        assertEquals(MockOpenMotionMcp.FAKE_MP4.length, (int) Files.size(file));
    }

    @Test
    void render_serverTemplateError_taskFailsWithStructuredMessage() {
        mcp.templateErrorMode = true;
        Map<String, Object> request = Map.of(
                "templateId", "bad-id",
                "texts", Map.of("title", "测试"));

        ResponseEntity<Map<String, Object>> resp = controller.render(request).block();
        assertEquals(200, resp.getStatusCode().value(), "参数合法即派发任务，错误落进 task 进度");

        TaskProgress tp = awaitTerminal((String) resp.getBody().get("taskId"));
        assertEquals("failed", tp.getStatus());
        assertNotNull(tp.getError());
        assertTrue(tp.getError().contains("template not found"),
                "应透出结构化错误消息而非裸堆栈: " + tp.getError());
    }

    // ============ 辅助 ============

    private TaskProgress awaitTerminal(String taskId) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            TaskProgress tp = taskService.get(taskId);
            if (tp != null && ("completed".equals(tp.getStatus()) || "failed".equals(tp.getStatus()))) {
                return tp;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("任务未在 30s 内到达终态: " + taskId);
    }

    private Map<?, ?> findResultWithUrl(TaskProgress tp) {
        for (Object o : tp.getResults()) {
            if (o instanceof Map<?, ?> m && m.get("url") != null) {
                return m;
            }
        }
        return null;
    }
}
