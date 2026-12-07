package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * OpenMotion 客户端（云端 MCP，官方端点 https://apps.open-design.ai/mcp）。
 *
 * ⚠️ 撞名澄清：该端点同时服务 OpenDesign / OpenMotion 两条品牌产品线，端点地址没错，
 *    不要去换别的地址。
 *
 * 协议：streamable-http MCP（JSON-RPC 2.0）。鉴权 = Bearer PAT（环境变量 OPENMOTION_PAT，
 * 由 owner 配置；代码只从配置读取，绝不硬编码）。
 * 调用顺序：initialize（捕获 Mcp-Session-Id）→ notifications/initialized → tools/call。
 * 不引入 MCP SDK，直接用 WebClient POST JSON-RPC。
 *
 * 响应兼容两种形态：application/json（直接 JSON-RPC 对象）与
 * text/event-stream（SSE，取 data: 行里 id 匹配的 JSON-RPC 响应）。
 *
 * 工具名可经配置覆盖（openmotion.tools.*），默认值来自总控能力探测实证：
 *   openmotion_list_templates / openmotion_create_project /
 *   openmotion_edit_project / openmotion_export_project
 */
@Component
public class OpenMotionClient {

    private static final Logger log = LoggerFactory.getLogger(OpenMotionClient.class);

    /** MCP 协议版本（initialize 握手用） */
    private static final String PROTOCOL_VERSION = "2024-11-05";

    private final WebClient webClient;
    private final ObjectMapper objectMapper;

    @Value("${openmotion.base-url:https://apps.open-design.ai/mcp}")
    private String baseUrl;

    /** PAT：从环境变量 OPENMOTION_PAT 读取；未配置时为空串 → 结构化 503 */
    @Value("${openmotion.pat:}")
    private String pat;

    @Value("${openmotion.tools.list:openmotion_list_templates}")
    private String toolList;

    @Value("${openmotion.tools.create:openmotion_create_project}")
    private String toolCreate;

    @Value("${openmotion.tools.edit:openmotion_edit_project}")
    private String toolEdit;

    @Value("${openmotion.tools.export:openmotion_export_project}")
    private String toolExport;

    /** 单次 MCP 调用超时（秒） */
    @Value("${openmotion.call-timeout-seconds:120}")
    private int callTimeoutSeconds;

    /** 导出 job 轮询间隔（毫秒）——12-05 实测渲染约 30s/个 */
    @Value("${openmotion.poll-interval-ms:3000}")
    private long pollIntervalMs;

    /** 导出 job 轮询最大次数 */
    @Value("${openmotion.poll-max-attempts:40}")
    private int pollMaxAttempts;

    private final AtomicInteger rpcIdSeq = new AtomicInteger(1);
    private final Object initLock = new Object();
    private volatile boolean initialized;
    private volatile String sessionId;

    public OpenMotionClient(WebClient webClient, ObjectMapper objectMapper) {
        this.webClient = webClient;
        this.objectMapper = objectMapper;
    }

    /** PAT 是否已配置（端点在派发任务前同步检查，缺 PAT 直接结构化 503） */
    public boolean isPatConfigured() {
        return pat != null && !pat.isBlank();
    }

    // ============ 高层能力 ============

    /** 模板库列表（349 个模板，验收时取前 5 个 templateId） */
    public Mono<JsonNode> listTemplates() {
        return toolCallMono(toolList, Map.of());
    }

    /**
     * 以模板创建项目：MCP openmotion_create_project{projectType:'template', templateId}
     * @return projectId
     */
    public Mono<String> createProject(String templateId) {
        Map<String, Object> args = new HashMap<>();
        args.put("projectType", "template");
        args.put("templateId", templateId);
        return toolCallMono(toolCreate, args)
                .map(data -> {
                    String projectId = extractString(data, "projectId", "project_id", "id");
                    if (projectId == null || projectId.isBlank()) {
                        throw new OpenMotionException(
                                "create_project 响应中未找到 projectId: " + data);
                    }
                    return projectId;
                });
    }

    /**
     * 编辑项目文案：MCP openmotion_edit_project。
     * edits = 角色 → 文案（模板里可改的只有文案/卡片色/品牌词/字体/背景）。
     * 注：arguments 由 ObjectMapper 序列化为 JSON，双引号内的反引号按字面量处理，
     *     不存在模板字符串替换的转义坑（绝不手工拼 JSON 字符串）。
     */
    public Mono<JsonNode> editProject(String projectId, Map<String, String> edits) {
        Map<String, Object> args = new HashMap<>();
        args.put("projectId", projectId);
        args.put("edits", edits);
        return toolCallMono(toolEdit, args);
    }

    /**
     * 导出成片：提交 export job + 轮询完成，返回成片下载 URL。
     * 12-05 实测渲染约 30s/个；轮询复用 export 工具（带 jobId 回查状态）。
     */
    public Mono<String> exportProject(String projectId) {
        return Mono.fromCallable(() -> doExport(projectId))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String doExport(String projectId) {
        Map<String, Object> args = new HashMap<>();
        args.put("projectId", projectId);
        JsonNode res = callTool(toolExport, args);

        String url = extractDownloadUrl(res);
        String status = extractString(res, "status", "state");
        String jobId = extractString(res, "jobId", "job_id", "exportId", "export_id", "taskId", "task_id");
        if (url != null && (status == null || isDoneStatus(status))) {
            return url;
        }
        if (isFailedStatus(status)) {
            throw new OpenMotionException("OpenMotion 导出失败: " + res);
        }

        for (int attempt = 1; attempt <= pollMaxAttempts; attempt++) {
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new OpenMotionException("OpenMotion 导出轮询被中断 (projectId=" + projectId + ")");
            }
            Map<String, Object> pargs = new HashMap<>();
            pargs.put("projectId", projectId);
            if (jobId != null) pargs.put("jobId", jobId);
            JsonNode pr = callTool(toolExport, pargs);
            url = extractDownloadUrl(pr);
            status = extractString(pr, "status", "state");
            log.info("OpenMotion 导出轮询 {}/{}: status={}, hasUrl={}",
                    attempt, pollMaxAttempts, status, url != null);
            if (url != null && (status == null || isDoneStatus(status))) {
                return url;
            }
            if (isFailedStatus(status)) {
                throw new OpenMotionException("OpenMotion 导出失败: " + pr);
            }
        }
        throw new OpenMotionException(
                "OpenMotion 导出超时（已轮询 " + pollMaxAttempts + " 次，projectId=" + projectId + "）");
    }

    /** 下载成片到本地（调用方负责目标目录，禁止硬拼 user.dir，走 MediaDirs 解析） */
    public Mono<Path> download(String url, Path target) {
        return Mono.fromCallable(() -> {
            Files.createDirectories(target.getParent());
            byte[] bytes = webClient.get().uri(URI.create(url))
                    .retrieve()
                    .onStatus(st -> st.isError(), r -> Mono.error(new OpenMotionException(
                            "成片下载失败 HTTP " + r.statusCode().value())))
                    .bodyToMono(byte[].class)
                    .block(Duration.ofSeconds(300));
            Files.write(target, bytes);
            log.info("OpenMotion 成片下载完成: {} -> {} ({} bytes)", url, target, bytes.length);
            return target;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ============ MCP 传输层 ============

    /** 带重试封装的 tools/call：返回工具结果的解析数据（JSON 文本优先，纯文本兜底） */
    private Mono<JsonNode> toolCallMono(String toolName, Map<String, Object> arguments) {
        return Mono.fromCallable(() -> callTool(toolName, arguments))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private JsonNode callTool(String toolName, Map<String, Object> arguments) {
        requirePat();
        ensureInitialized();

        Map<String, Object> params = new HashMap<>();
        params.put("name", toolName);
        params.put("arguments", arguments);

        Map<String, Object> req = new HashMap<>();
        req.put("jsonrpc", "2.0");
        int id = rpcIdSeq.getAndIncrement();
        req.put("id", id);
        req.put("method", "tools/call");
        req.put("params", params);

        log.info("OpenMotion tools/call: tool={}, args={}", toolName, arguments);
        ResponseEntity<String> resp = postRaw(req);
        JsonNode result = parseMcpResponse(resp.getBody(), id);
        if (result.path("isError").asBoolean(false)) {
            throw new OpenMotionException(
                    "OpenMotion 工具 " + toolName + " 执行失败: " + extractTextContent(result));
        }
        return extractToolResultData(result);
    }

    /** PAT 缺失 → 结构化异常（端点映射为 503，这本身是验收标准之一） */
    private void requirePat() {
        if (!isPatConfigured()) {
            throw new OpenMotionNotConfiguredException();
        }
    }

    /**
     * MCP 会话初始化（懒加载、每实例一次）：
     * initialize 握手 → 捕获 Mcp-Session-Id → notifications/initialized。
     */
    private void ensureInitialized() {
        if (initialized) return;
        synchronized (initLock) {
            if (initialized) return;

            Map<String, Object> params = new HashMap<>();
            params.put("protocolVersion", PROTOCOL_VERSION);
            params.put("capabilities", Map.of());
            params.put("clientInfo", Map.of("name", "video-workflow", "version", "1.0"));

            Map<String, Object> req = new HashMap<>();
            req.put("jsonrpc", "2.0");
            req.put("id", rpcIdSeq.getAndIncrement());
            req.put("method", "initialize");
            req.put("params", params);

            log.info("OpenMotion MCP initialize -> {}", baseUrl);
            ResponseEntity<String> resp = postRaw(req);
            String sid = resp.getHeaders().getFirst("Mcp-Session-Id");
            if (sid != null && !sid.isBlank()) {
                sessionId = sid;
            }

            // notifications/initialized：best-effort，部分服务端不要求，失败不阻断
            Map<String, Object> note = new HashMap<>();
            note.put("jsonrpc", "2.0");
            note.put("method", "notifications/initialized");
            try {
                postRaw(note);
            } catch (Exception e) {
                log.debug("OpenMotion notifications/initialized 被忽略: {}", e.getMessage());
            }
            initialized = true;
        }
    }

    /** POST JSON-RPC 到 MCP 端点，返回原始响应（含头，用于捕获会话 ID） */
    private ResponseEntity<String> postRaw(Map<String, Object> req) {
        String body;
        try {
            body = objectMapper.writeValueAsString(req);
        } catch (Exception e) {
            throw new OpenMotionException("序列化 JSON-RPC 请求失败: " + e.getMessage(), e);
        }
        ResponseEntity<String> resp = webClient.post()
                .uri(baseUrl)
                .header("Authorization", "Bearer " + pat)
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .headers(h -> {
                    if (sessionId != null && !sessionId.isBlank()) {
                        h.set("Mcp-Session-Id", sessionId);
                    }
                })
                .bodyValue(body)
                .retrieve()
                .onStatus(st -> st.isError(), r ->
                        r.bodyToMono(String.class).defaultIfEmpty("")
                                .flatMap(b -> Mono.error(new OpenMotionException(
                                        "OpenMotion 端点 HTTP " + r.statusCode().value() + ": "
                                                + truncate(b, 500)))))
                .toEntity(String.class)
                .block(Duration.ofSeconds(callTimeoutSeconds + 30L));
        return resp;
    }

    /**
     * 解析 MCP 响应：兼容 application/json 与 text/event-stream（SSE）。
     * SSE 取 data: 行中 id 匹配的 JSON-RPC 响应；含 error 键 → 结构化异常。
     */
    private JsonNode parseMcpResponse(String body, int expectedId) {
        if (body == null || body.isBlank()) {
            throw new OpenMotionException("OpenMotion 返回空响应（JSON-RPC id=" + expectedId + "）");
        }
        String trimmed = body.trim();
        JsonNode node = null;
        if (trimmed.startsWith("data:") || trimmed.contains("\ndata:")) {
            // SSE：逐行取 data: 后的 JSON
            for (String line : trimmed.split("\n")) {
                String l = line.trim();
                if (!l.startsWith("data:")) continue;
                String data = l.substring("data:".length()).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                try {
                    JsonNode candidate = objectMapper.readTree(data);
                    if (candidate.has("id") && candidate.get("id").asInt() == expectedId) {
                        node = candidate;
                        break;
                    }
                    if (node == null) node = candidate;
                } catch (Exception ignore) {
                    // 非 JSON 的 data 行跳过
                }
            }
            if (node == null) {
                throw new OpenMotionException(
                        "OpenMotion SSE 响应中未找到 JSON-RPC 结果（id=" + expectedId + "）");
            }
        } else {
            try {
                node = objectMapper.readTree(trimmed);
            } catch (Exception e) {
                throw new OpenMotionException(
                        "OpenMotion 响应不是合法 JSON: " + truncate(trimmed, 300), e);
            }
        }
        if (node.has("error")) {
            JsonNode err = node.get("error");
            String msg = err.has("message") ? err.get("message").asText() : err.toString();
            throw new OpenMotionException("OpenMotion MCP 错误: " + msg);
        }
        if (!node.has("result")) {
            throw new OpenMotionException("OpenMotion 响应缺少 result: " + truncate(trimmed, 300));
        }
        return node.get("result");
    }

    /** 从 tools/call result 中提取工具输出：content[].text 拼接后优先按 JSON 解析 */
    private JsonNode extractToolResultData(JsonNode result) {
        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isNull()) {
            return structured;
        }
        String text = extractTextContent(result);
        if (!text.isEmpty()) {
            try {
                return objectMapper.readTree(text);
            } catch (Exception e) {
                return TextNode.valueOf(text);
            }
        }
        return result;
    }

    private String extractTextContent(JsonNode result) {
        JsonNode content = result.get("content");
        if (content == null || !content.isArray()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : content) {
            if ("text".equals(item.path("type").asText())) {
                sb.append(item.path("text").asText());
            }
        }
        return sb.toString().trim();
    }

    // ============ 通用提取 ============

    private String extractString(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && !v.isNull() && !v.asText().isBlank()) {
                return v.asText();
            }
        }
        return null;
    }

    private String extractDownloadUrl(JsonNode node) {
        return extractString(node, "url", "downloadUrl", "download_url", "videoUrl", "video_url");
    }

    private boolean isDoneStatus(String status) {
        if (status == null) return false;
        String s = status.toLowerCase();
        return s.equals("completed") || s.equals("succeeded") || s.equals("success")
                || s.equals("done") || s.equals("finished");
    }

    private boolean isFailedStatus(String status) {
        if (status == null) return false;
        String s = status.toLowerCase();
        return s.equals("failed") || s.equals("error") || s.equals("cancelled");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
