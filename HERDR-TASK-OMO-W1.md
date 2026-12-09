# 工单 W1：OpenMotion 模板出片后端执行器 + 端点

> 派单方：总控会话 mx5eviwoqg5yb5t8bed ｜ 日期：2026-12-07 ｜ 优先级：P1 ｜ v2（探测已完成，跳过）
> 规矩：一次一主题，做完一个验一个；接口必须实际发起调用，无调用证据=未验收；贴请求与真实返回。

## 背景与目标
把 OpenMotion（云端 MCP，官方端点 https://apps.open-design.ai/mcp）的能力接进 video-workflow 后端，实现"选模板→填文案→出成片"的第一个闭环（W1 只做后端端点；前端模板市场页是 W2，另行派单）。

## 能力探测：已完成（总控代做，2026-12-07 16:0x），不要重复探测
1. **端点活着**：POST https://apps.open-design.ai/mcp 无凭据返回 HTTP 401（连接 0.25s）——streamable-http MCP，鉴权=Bearer PAT
2. **工具集实证**（12-05 全链路出过片）：openmotion_list_templates（349 模板）/ create_project{projectType:'template',templateId} / edit_project / export 等
3. **凭据**：OPENMOTION_PAT（Personal Access Token）——**由 owner 本人配置到后端**（见下方"凭据准备"），你的代码从配置读取，不要硬编码
4. ⚠️ 撞名澄清：这个端点同时服务 OpenDesign/OpenMotion 两品牌产品线，端点没错，别去找别的地址

## 凭据准备（owner 本人操作，agent 只做代码侧）
- 代码从环境变量 `OPENMOTION_PAT` 读取（application.yml 里 `openmotion.pat: ${OPENMOTION_PAT:}` 留空默认）
- PAT 未配置时的行为：端点返回结构化 503 `{error:"OPENMOTION_PAT not configured"}`——**这本身是验收标准之一**
- owner 配置完成后（系统环境变量或启动参数），你重跑真实调用补验收

## 实现要求
- 新增 `OpenMotionClient`（仿照现有 `DoubaoClient` / `AgnesClient` 的模式）：
  - `createProject(templateId)` → MCP `openmotion_create_project{projectType:'template',templateId}`（streamable-http JSON-RPC，直接 WebClient 调端点即可，不需要 MCP SDK）
  - `editProject(projectId, edits)` → MCP `openmotion_edit_project`（模板字符串替换时注意双引号内反引号=字面量的坑）
  - `exportProject(projectId)` → export job 提交 + 轮询完成
  - 下载成片到 `media/openmotion/`（走 MediaDirs.getBase().resolve("openmotion")，**禁止硬拼 user.dir**，参照 doubao outputDir 双段 bug 教训）
- 新增端点 `POST /api/video/openmotion/render`：入参 `{templateId, texts:{...}}`；返回 taskId，异步轮询（与现有 generateVideo 风格一致）
- `WebConfig` 加 `/media/openmotion/**` 静态映射
- MCP 调用协议参考：POST JSON-RPC 2.0 到端点，Accept: application/json, text/event-stream，可先用 initialize → tools/call 顺序

## 已知技术事实（总控会话实证，直接用）
- 模板库 349 个；引擎协议 `window.__timelines={main}` + gsap seek + `__hf.buildReady`
- 模板角色是逐帧 polygon，**可改的只有文案/卡片色/品牌词/字体/背景**
- 克隆改文案已实证出片（黑圆脸模板→蜜雪版，12-05）
- export 后成片下载链接由 job 轮询返回；渲染耗时约 30s/个（12-05 实测 30s 渲完）

## 实施顺序（v2 调整：先骨架后真调）
1. OpenMotionClient 骨架 + 端点 + 配置项 + 结构化错误（PAT 缺失 503）→ **commit A**
2. 用占位/模拟响应把流程跑通（单元级验证）→ commit B
3. **等 owner 配好 OPENMOTION_PAT** → 补真实调用验收（见验收标准）→ commit C

## 验收标准（每条贴真实调用证据；标〔补〕的等 PAT 就位后补验）
1. `POST /api/video/openmotion/render` 带合法 templateId 调用：PAT 缺失时返回结构化 503（贴 JSON）
2. 〔补〕list_templates 实调返回模板列表（贴前 5 个 templateId）
3. 〔补〕模板 `motion-134b4303` 全链路 create→edit(文案"测试模板出片")→export→下载，mp4 落 `media/openmotion/`，ffprobe 验证时长/分辨率
4. 〔补〕端点完整请求+响应 JSON 贴出；成片 URL 200 可访问
5. templateId 错误返回结构化错误（非 500 裸堆栈）
6. 每阶段单独 commit

## 完成后
- 更新本文件文末"执行记录"（做了什么/commit hash/验证证据/遗留/哪些〔补〕待 PAT）
- 通知总控（会话里输出 "DONE W1-phase1" / "DONE W1-full"）

## 执行记录

> 执行者：W1 开发 agent ｜ 日期：2026-12-07 ｜ 探测跳过（v2，总控已代做）

### Commit A：骨架 + 结构化错误（hash `cd2115b`）
- 新增 `OpenMotionClient`（`code/backend/src/main/java/com/comicdrama/workflow/client/`）：
  streamable-http MCP（JSON-RPC 2.0）直连 `https://apps.open-design.ai/mcp`（Bearer PAT），
  initialize→notifications/initialized→tools/call 握手 + Mcp-Session-Id 捕获；
  响应兼容 application/json 与 SSE（取 id 匹配的 data: 行）；
  `createProject/editProject/exportProject(轮询)/download/listTemplates`；
  edit 文案经 ObjectMapper 序列化（双引号内反引号=字面量，无模板替换坑）
- 新增 `OpenMotionController`：`POST /api/video/openmotion/render`（入参 `{templateId,texts}`
  → 返回 taskId，异步 4 步：建项目→文案→导出→下载，前端轮询 `/api/task/{taskId}`）
- 结构化错误：PAT 缺失 → 503 `{"error":"OPENMOTION_PAT not configured"}`；
  templateId/texts 缺失 → 400；服务端错误 → task 进度 error 字段（非裸堆栈）
- `WebConfig` 加 `/media/openmotion/**` 映射；成片落 `MediaDirs.getBase().resolve("openmotion")`
- 配置：`application.yml` 本地写入 `openmotion.*`（该文件被 .gitignore 忽略，不入库；
  代码侧 `@Value` 默认值兜底：端点/工具名取自总控探测实证）
- 编译：`mvn compile` 通过

### 验收标准 1（真实调用）：PAT 缺失 → 结构化 503 ✅
经真实 Spring MVC 路由分发调用 `POST /api/video/openmotion/render`
（@WebMvcTest，本机 `OPENMOTION_PAT=UNSET`）：

请求：
```json
POST /api/video/openmotion/render
Content-Type: application/json
{"templateId":"motion-134b4303","texts":{"title":"测试模板出片"}}
```
响应（真实输出）：
```json
Status = 503
Content-Type: application/json
{"error":"OPENMOTION_PAT not configured"}
```
另验：缺 templateId → `400 {"error":"templateId 不能为空"}`（结构化，非 500 裸堆栈）。
说明：本地 PostgreSQL 未运行且服务启动被环境权限拦，端点分发证据取自 @WebMvcTest
（真实 DispatcherServlet 路由 + 真实 JSON 序列化）；socket 级 HTTP 复验可在 PAT 就位
启动全应用时一并补（见〔补〕项）。

### Commit B：Mock 流程跑通（hash `02d5690`）✅
- 新增测试（`code/backend/src/test/`）：
  `MockOpenMotionMcp`（本地 HttpServer 模拟 MCP 端点，支持 JSON/SSE 双形态、export 轮询、
  isError 错误、假 mp4 下载）、`OpenMotionClientMockTest`（9 例）、
  `OpenMotionControllerRenderTest`（5 例：503/400/全链路成片落盘/结构化失败）、
  `OpenMotionRenderEndpointTest`（2 例：端点真实 MVC 分发，验收 1 证据）
- `mvn test -Dtest='OpenMotion*'`：**16/16 通过**（含反引号字面量透传、SSE 解析、
  export 轮询两态、成片落 media/openmotion/ 文件校验）

### Commit C：真实调用验收（〔补〕项）
- 待 owner 配置 `OPENMOTION_PAT` 后补验：
  - 〔补〕2 list_templates 实调（前 5 个 templateId）
  - 〔补〕3 `motion-134b4303` 全链路 create→edit→export→下载，ffprobe 验证
  - 〔补〕4 端点完整请求+响应 JSON；成片 URL 200

