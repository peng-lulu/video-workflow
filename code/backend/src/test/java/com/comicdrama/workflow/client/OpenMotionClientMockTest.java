package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OpenMotionClient 单元级验证：用本地 Mock MCP 服务器跑通
 * initialize → tools/call 协议与 create/edit/export/download 全链路。
 * 不依赖真实 OPENMOTION_PAT（真实调用验收在 PAT 就位后补）。
 */
class OpenMotionClientMockTest {

    private MockOpenMotionMcp mcp;
    private OpenMotionClient client;

    @BeforeEach
    void setUp() throws Exception {
        mcp = new MockOpenMotionMcp();
        client = MockOpenMotionMcp.newClient(mcp);
    }

    @AfterEach
    void tearDown() {
        mcp.close();
    }

    @Test
    void patMissing_callTool_throwsNotConfigured() {
        OpenMotionClient noPat = MockOpenMotionMcp.newClient(mcp, "");
        assertFalse(noPat.isPatConfigured());
        OpenMotionNotConfiguredException ex = assertThrows(
                OpenMotionNotConfiguredException.class,
                () -> noPat.createProject("motion-134b4303").block());
        assertEquals("OPENMOTION_PAT not configured", ex.getMessage());
    }

    @Test
    void listTemplates_returnsTemplateList() {
        JsonNode templates = client.listTemplates().block();
        assertNotNull(templates);
        assertTrue(templates.isArray());
        assertEquals(2, templates.size());
        assertEquals("motion-134b4303", templates.get(0).get("templateId").asText());
    }

    @Test
    void createProject_sendsTemplateArgs_andReturnsProjectId() {
        String projectId = client.createProject("motion-134b4303").block();
        assertEquals("proj-mock-1", projectId);

        String req = mcp.lastToolsCallBody.get();
        assertNotNull(req);
        assertTrue(req.contains("\"projectType\":\"template\""), "应带 projectType=template");
        assertTrue(req.contains("\"templateId\":\"motion-134b4303\""));
    }

    @Test
    void editProject_backticksAreLiteral_notTemplateSubstitution() {
        // 工单警示坑：双引号内反引号=字面量。ObjectMapper 序列化保证原样透传
        Map<String, String> edits = Map.of("title", "带`反引号`的文案", "brand", "品牌`词`");
        JsonNode res = client.editProject("proj-mock-1", edits).block();
        assertNotNull(res);

        String req = mcp.lastToolsCallBody.get();
        assertTrue(req.contains("带`反引号`的文案"), "反引号应作为字面量原样出现在 JSON 中");
        assertTrue(req.contains("品牌`词`"));
        assertTrue(req.contains("\"projectId\":\"proj-mock-1\""));
    }

    @Test
    void exportProject_pollsUntilCompleted_thenReturnsUrl() {
        mcp.exportDoneAfter = 2; // 首次 rendering，第二次 completed（真正走轮询）
        String url = client.exportProject("proj-mock-1").block();
        assertEquals(mcp.videoUrl(), url);
        assertTrue(mcp.exportCalls.get() >= 2, "应至少轮询两次（渲染中→完成）");
    }

    @Test
    void exportProject_immediateCompleted_noPoll() {
        mcp.exportDoneAfter = 0; // 第一次调用即完成
        String url = client.exportProject("proj-mock-1").block();
        assertEquals(mcp.videoUrl(), url);
        assertEquals(1, mcp.exportCalls.get());
    }

    @Test
    void sseResponses_fullHandshake_parsed() {
        mcp.sseMode = true;
        assertEquals("proj-mock-1", client.createProject("motion-134b4303").block());
        assertEquals(mcp.videoUrl(), client.exportProject("proj-mock-1").block());
    }

    @Test
    void templateError_isErrorContent_throwsStructuredMessage() {
        mcp.templateErrorMode = true;
        OpenMotionException ex = assertThrows(
                OpenMotionException.class,
                () -> client.createProject("bad-id").block());
        assertTrue(ex.getMessage().contains("template not found"),
                "应透出结构化错误消息而非裸堆栈: " + ex.getMessage());
    }

    @Test
    void download_writesFileToDisk() throws Exception {
        Path dir = Files.createTempDirectory("openmotion-dl");
        Path target = dir.resolve("out.mp4");
        Path written = client.download(mcp.videoUrl(), target).block();
        assertNotNull(written);
        assertTrue(Files.exists(target));
        assertEquals(MockOpenMotionMcp.FAKE_MP4.length, Files.size(target));
        assertArrayEquals(MockOpenMotionMcp.FAKE_MP4, Files.readAllBytes(target));
    }
}
