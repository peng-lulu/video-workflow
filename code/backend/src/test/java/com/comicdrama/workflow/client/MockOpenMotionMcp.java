package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mock OpenMotion MCP 服务器（本地 HttpServer，无外部依赖）。
 * 模拟 streamable-http JSON-RPC：initialize → notifications/initialized → tools/call，
 * 支持 application/json 与 text/event-stream(SSE) 两种响应形态。
 * 另提供 GET /video.mp4 假成片下载端点，用于验证 download 落盘。
 */
public class MockOpenMotionMcp implements AutoCloseable {

    public static final byte[] FAKE_MP4 = fakeMp4();

    private final HttpServer server;
    public final int port;
    private final ObjectMapper om = new ObjectMapper();

    /** export 工具被调用次数（用于"先渲染中、后完成"的轮询模拟） */
    public final AtomicInteger exportCalls = new AtomicInteger();
    /** 最近一次 tools/call 的请求体（用于断言入参） */
    public final AtomicReference<String> lastToolsCallBody = new AtomicReference<>();

    /** true 时 tools/call 返回 SSE 形态 */
    public volatile boolean sseMode;
    /** true 时 tools/call 返回 isError:true（模拟模板不存在等服务端错误） */
    public volatile boolean templateErrorMode;
    /** export 第 N 次调用后返回 completed（默认 1：首次渲染中，第二次完成） */
    public volatile int exportDoneAfter = 1;

    public MockOpenMotionMcp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/mcp", this::handleMcp);
        server.createContext("/video.mp4", this::handleVideo);
        server.start();
        port = server.getAddress().getPort();
    }

    public String mcpUrl() {
        return "http://127.0.0.1:" + port + "/mcp";
    }

    public String videoUrl() {
        return "http://127.0.0.1:" + port + "/video.mp4";
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** 构建指向本 mock 的 OpenMotionClient（不依赖 Spring，字段用反射注入） */
    public static OpenMotionClient newClient(MockOpenMotionMcp mcp) {
        return newClient(mcp, "test-pat");
    }

    public static OpenMotionClient newClient(MockOpenMotionMcp mcp, String pat) {
        OpenMotionClient client = new OpenMotionClient(WebClient.create(), new ObjectMapper());
        ReflectionTestUtils.setField(client, "baseUrl", mcp.mcpUrl());
        ReflectionTestUtils.setField(client, "pat", pat);
        ReflectionTestUtils.setField(client, "toolList", "openmotion_list_templates");
        ReflectionTestUtils.setField(client, "toolCreate", "openmotion_create_project");
        ReflectionTestUtils.setField(client, "toolEdit", "openmotion_edit_project");
        ReflectionTestUtils.setField(client, "toolExport", "openmotion_export_project");
        ReflectionTestUtils.setField(client, "callTimeoutSeconds", 30);
        ReflectionTestUtils.setField(client, "pollIntervalMs", 10L);
        ReflectionTestUtils.setField(client, "pollMaxAttempts", 20);
        return client;
    }

    // ============ 请求处理 ============

    private void handleMcp(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode req;
        try {
            req = om.readTree(body);
        } catch (Exception e) {
            sendEmpty(ex, 400);
            return;
        }
        String method = req.path("method").asText();

        if ("initialize".equals(method)) {
            Map<String, Object> result = Map.of(
                    "protocolVersion", "2024-11-05",
                    "capabilities", Map.of(),
                    "serverInfo", Map.of("name", "mock-openmotion", "version", "1.0"));
            sendJson(ex, 200, Map.of("jsonrpc", "2.0", "id", req.path("id").asInt(), "result", result),
                    "sess-mock-1");
            return;
        }
        if ("notifications/initialized".equals(method)) {
            sendEmpty(ex, 202);
            return;
        }
        if ("tools/call".equals(method)) {
            lastToolsCallBody.set(body);
            int id = req.path("id").asInt();
            String tool = req.at("/params/name").asText();

            if (templateErrorMode) {
                Map<String, Object> result = Map.of(
                        "content", List.of(Map.of("type", "text", "text", "template not found: bad-id")),
                        "isError", true);
                respondTools(ex, id, result);
                return;
            }
            String text;
            switch (tool) {
                case "openmotion_list_templates":
                    text = "[{\"templateId\":\"motion-134b4303\",\"name\":\"黑圆脸\"},"
                            + "{\"templateId\":\"motion-aaaa0001\",\"name\":\"蜜雪版\"}]";
                    break;
                case "openmotion_create_project":
                    text = "{\"projectId\":\"proj-mock-1\"}";
                    break;
                case "openmotion_edit_project":
                    text = "{\"ok\":true}";
                    break;
                case "openmotion_export_project":
                    int n = exportCalls.incrementAndGet();
                    if (n >= exportDoneAfter) {
                        text = "{\"status\":\"completed\",\"url\":\"" + videoUrl() + "\"}";
                    } else {
                        text = "{\"jobId\":\"job-mock\",\"status\":\"rendering\"}";
                    }
                    break;
                default:
                    text = "{}";
            }
            Map<String, Object> result = Map.of(
                    "content", List.of(Map.of("type", "text", "text", text)));
            respondTools(ex, id, result);
        }
    }

    private void respondTools(HttpExchange ex, int id, Map<String, Object> result) throws IOException {
        Map<String, Object> resp = Map.of("jsonrpc", "2.0", "id", id, "result", result);
        if (sseMode) {
            String sse = "event: message\ndata: " + om.writeValueAsString(resp) + "\n\n";
            sendRaw(ex, 200, "text/event-stream", sse);
        } else {
            sendJson(ex, 200, resp, null);
        }
    }

    private void handleVideo(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "video/mp4");
        ex.sendResponseHeaders(200, FAKE_MP4.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(FAKE_MP4);
        }
        ex.close();
    }

    // ============ 响应辅助 ============

    private void sendJson(HttpExchange ex, int status, Map<String, Object> body, String sessionId)
            throws IOException {
        if (sessionId != null) {
            ex.getResponseHeaders().add("Mcp-Session-Id", sessionId);
        }
        sendRaw(ex, status, "application/json", om.writeValueAsString(body));
    }

    private void sendRaw(HttpExchange ex, int status, String contentType, String body)
            throws IOException {
        ex.getResponseHeaders().add("Content-Type", contentType);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        ex.close();
    }

    private void sendEmpty(HttpExchange ex, int status) throws IOException {
        ex.sendResponseHeaders(status, -1);
        ex.close();
    }

    private static byte[] fakeMp4() {
        byte[] b = new byte[2048];
        b[0] = 0x00; b[1] = 0x00; b[2] = 0x00; b[3] = 0x18;
        b[4] = 'f'; b[5] = 't'; b[6] = 'y'; b[7] = 'c';
        Arrays.fill(b, 8, b.length, (byte) 0x5A);
        return b;
    }
}
