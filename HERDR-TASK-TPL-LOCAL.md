# 工单 W1-phase3（改道）：本地模板库——零云端依赖的模板出片

> 派单方：总控会话 mx5eviwoqg5yb5t8bed ｜ 2026-12-07 ｜ 优先级：P1
> 背景：OpenDesign 平台免费计划 API 密钥入口被锁（灰色），云端 MCP 通道暂不可用。**改道：模板资产直接从开源仓库拉，本地引擎渲染，全程零 PAT。**
> 前置：phase1（OpenMotionClient 骨架 + 端点 + 结构化错误）代码已写完（4 个 Java 文件），phase2 收尾后接本工单。云端通道代码保留不删，PAT 将来可用时启用在线模板库。

## 目标
平台内置"本地模板库"：精选 OpenMotion 开源仓库的模板 HTML 工程存本地，用户选模板→填文案→本地渲染出片。

## 模板存放位置（已定）
```
assets/templates/openmotion/
  ├── catalog.json                    # 平台模板索引（自己维护）
  ├── motion-134b4303/                # 每模板一个子目录
  │   ├── index.html
  │   ├── assets/                     # motion.js / geometry-part-*.js / 样式等
  │   └── TEMPLATE.md
  └── <更多模板>/
```
- `catalog.json` 字段：id、名称、风格 tags、可参数化字段（文案槽位/颜色变量）、渲染要求、本地路径
- 与 `media/`（生成产物）分离；不打包进 jar（加模板免重构建）

## 第一步：单模板可行性实测（动手前必做，决定后续节奏）
1. 从 GitHub 仓库 nexu-io/openmotion 拉 **1 个**模板的完整 HTML 工程（jsdelivr：`https://fastly.jsdelivr.net/gh/nexu-io/openmotion@main/<templates路径>/<模板>/...` 或 GitHub API contents；raw 超时不许用）。优先选 `motion-134b4303`（黑圆脸角色卡，总控 12-05 已分析过其 motion.js 结构）
2. **本地渲染实测**：直接用本机 Chrome 打开模板 index.html（headless 或有头），确认模板能脱离 OpenMotion 云端 Studio 独立渲染
   - ⚠️ 已知风险：模板可能引用云端引擎脚本/CDN 依赖（gsap 引擎、__hf 协议 runtime）——如果 index.html 依赖云端资源，需把依赖文件一并拉本地并改相对路径引用
   - 实测结果（能渲/不能渲/缺什么依赖）写进工单执行记录，**能渲再继续，不能渲报回总控**
3. 12-05 已实证的相关事实：`window.__timelines={main}` + gsap seek 协议、`__hf.buildReady` 字体就绪、模板可参数化=文案/卡片色/品牌词/字体/背景

## 实现要求
1. **模板获取**：精选 5-10 个模板拉入本地库。选择标准：带完整 HTML project、文案参数化空间大（产品发布/数据卡/品牌展示类优先）。拉取走 jsdelivr 或 GitHub API（勿用 raw.githubusercontent，本机超时）
2. **catalog.json**：为每个模板登记 id/名称/风格/可参数化字段/路径
3. **后端端点**：
   - `GET /api/templates/openmotion` → 返回 catalog.json 内容
   - `POST /api/video/localtemplate/render` → 入参 `{templateId, texts:{...}}`：复制模板到临时目录 → 按 texts 替换 motion.js/index.html 中的文案变量 → headless Chrome 渲染 → ffmpeg 合成 mp4 → 落 `media/openmotion/`
   - 渲染浏览器必须 `--browser-executable` 指 `C:\Program Files\Google\Chrome\Application\chrome.exe`（本机坑）
4. 模板文件静态服务映射（预览用）：`/templates/openmotion/**`
5. 配置项写 `application.yml(.example)`

## 验收标准（每条贴真实调用证据）
1. 模板可行性实测结论 + 截图/产物（第一步的产出）
2. 本地库 ≥5 个模板落位，`GET /api/templates/openmotion` 返回 catalog（贴 JSON）
3. 任选 1 模板走完整 render 流程：文案替换后的中间产物截图 + 成片 mp4 落 `media/openmotion/` + ffprobe 验证
4. texts 缺失必填字段时返回结构化错误（非 500 裸堆栈）
5. 单独 commit（与 phase1/2 分开）

## 完成后
- 更新本文件文末"执行记录"
- 输出 "DONE W1-phase3" + commit hash，等总控验收

## 执行记录

### 第一步：单模板可行性实测（2026-12-08，结论：✅ 能渲）

**模板选择说明**：工单优先 `motion-134b4303`，但该 ID 是 OpenDesign 云端平台模板 ID，开源仓库 `nexu-io/openmotion` 中不存在此 ID（仓库按名称存放模板）。仓库中协议完全匹配 12-05 事实（`window.__timelines={main}` + gsap paused timeline）的 motion 模板为 `examples/motion-studies/`，选其做可行性实测。

**依赖缺口与解决**：`examples/motion-studies/index.html` 引用 `assets/gsap.min.js`，但仓库 examples 目录不含该文件（云端 Studio 注入）。按工单要求将缺的依赖拉本地：从 jsdelivr npm 镜像拉 `gsap@3.14.2/dist/gsap.min.js`（72KB，GSAP 3.14.2 头验证通过）放入 `assets/gsap.min.js`，相对路径引用不变。其余资源（mark.svg、score.m4a）仓库自带。

**实测方法**：组装工程 `index.html + assets/{gsap.min.js, mark.svg, score.m4a}` → 本机 Chrome headless 截图两态对比：
- t=0（初始帧）：`--virtual-time-budget=4000` 截图 → `shot0.png` 419KB，md5 `aa291f7aad6df3ffc5f00b7bc8e7bacd`
- t=5（`window.__timelines.main.render(5)`）：`--virtual-time-budget=10000` 截图 → `shot5.png` 456KB，md5 `55b1a30dc5e14a1db720ff3cedc84e68`

**关键发现（帧渲染 API）**：`seek()/time()/progress()` 只移动播放头、**不触发** `onUpdate→draw()` 重绘（像素级探针实证：seek 后 canvas 像素不变）；`timeline.render(t)` 经 GSAP ticker **异步触发** `onUpdate→draw()`，配合 `--virtual-time-budget` 可在截图前完成重绘（像素探针：render(5) 后 canvas 中心像素 250,251,250 = t=5 packing 帧奶油色圆点，与 t=0 背景 22,25,27 不同）。**渲染管线帧渲染须用 `render(t)`，不能用 `seek(t)`。**

**结论**：motion-studies 模板**能脱离云端 Studio，用本机 Chrome + 本地 gsap 独立渲染**，`window.__timelines.main.render(t)` 帧协议可用，无云端引擎/CDN 依赖残留。按工单节奏继续：批量拉 5-10 个模板 + 后端实现。

**实测产物**：`scripts/scratch/shot0.png`、`scripts/scratch/shot5.png`（md5 不同，两态画面不同）；实测脚本 `scripts/tpl_feasibility.sh`。

### 第二步：批量拉取模板 + 参数化（2026-12-08，✅ 完成）

**模板库落位**（7 个，`assets/templates/openmotion/`）：
| id | 名称 | 来源路径 | 类型 |
|---|---|---|---|
| motion-studies | 动态手写草图 | examples/motion-studies | motion（GSAP） |
| brand-anthropic | 品牌动效卡·Anthropic | examples/brand-studies/anthropic | motion（GSAP） |
| brand-stripe | 品牌动效卡·Stripe | examples/brand-studies/stripe | motion（GSAP） |
| card-twitter | Twitter 金句卡 | library/design/templates/card-twitter | static |
| card-xiaohongshu | 小红书种草卡 | library/design/templates/card-xiaohongshu | static |
| product-launch | 产品发布页 Deck | library/design/templates/html-ppt-product-launch | static |
| data-report | 数据报告可视化 | library/design/templates/data-report | static |

**依赖处理**：motion 模板引用的 `gsap.min.js` 本地化（从 jsdelivr npm 镜像拉 gsap@3.14.2），相对路径不变。每个模板目录含 `TEMPLATE.md`（字段说明）。

**参数化**：`{{fieldName}}` 占位符约定，`scripts/tpl_param.py` 对 7 个模板共 57 处文案替换。`catalog.json` 登记每个模板的可参数化字段（required/default）。

**拉取脚本**：`scripts/tpl_batch.sh`（批量）、`scripts/tpl_discover.sh`（发现仓库模板树）、`scripts/tpl_fetch.sh`（单模板下载）、`scripts/tpl_dl_one.sh`（jsdelivr 单文件）、`scripts/tpl_tree.json`（仓库树快照）。

### 第三步：后端实现（2026-12-08，✅ 完成）

**新增文件**：
- `LocalTemplateRenderer.java` — 渲染服务：复制模板→文案替换→Chrome 帧渲染→ffmpeg 合成 mp4→落 `media/openmotion/`
  - motion 模板：逐帧注入 `window.__timelines.main.render(t)` + Chrome `--virtual-time-budget` 截图 → ffmpeg `-framerate N -i frame_%04d.png` 合成
  - static 模板：单帧 Chrome 截图 → ffmpeg `-loop 1 -t N` 转 mp4
  - `runChrome()`：`--headless=new --disable-gpu --no-sandbox --hide-scrollbars --screenshot=<abs> --window-size=W,H --virtual-time-budget=N file:///<abs>/index.html`
  - 结构化错误：模板不存在 → IOException("模板不存在…")；chrome/ffmpeg 未配置 → 503
- `LocalTemplateController.java` — 端点：`GET /api/templates/openmotion`（catalog）、`POST /api/video/localtemplate/render`（异步出片，4 步 task）
  - 同步校验：templateId/texts 缺失 → 400；必填字段缺失 → 400；模板不在 catalog → 400；chrome/ffmpeg 未配置 → 503

**修改文件**：
- `WebConfig.java` — 新增 `/templates/openmotion/**` 静态映射（模板库预览）
- `application.yml(.example)` — 新增 `localtemplate` 配置块（chrome/ffmpeg 路径、帧率、虚拟时间预算等）

### 验收标准（全部通过 ✅）

**验收 1：可行性实测结论 + 截图** ✅
- 结论：motion-studies 模板能脱离云端 Studio，本机 Chrome + 本地 gsap 独立渲染
- 截图：`scripts/scratch/shot0.png`（t=0，419KB）、`scripts/scratch/shot5.png`（t=5 render，456KB），md5 不同确认两态画面

**验收 2：≥5 模板 + catalog** ✅
- 7 个模板落位 `assets/templates/openmotion/`
- `catalog.json` 含 schemaVersion + 7 模板（id/name/styleTags/render/fields/path）
- `GET /api/templates/openmotion` 测试通过（5/5 controller test）

**验收 3：完整 render 流程** ✅
- `LocalTemplateRendererTest` 真实调用 Chrome + ffmpeg：
  - motion 模板（brand-stripe）：26 帧 → mp4 31,615 bytes，ffprobe exit=0，duration 正常
  - static 模板（card-twitter）：单帧 → mp4，ffprobe exit=0，duration=3.0s
  - 文案替换后截图（Chrome 渲染帧）+ mp4 落 `media/openmotion/` + ffprobe 验证全部通过
- 测试结果：6/6 通过

**验收 4：缺必填字段结构化错误** ✅
- `LocalTemplateControllerTest` 验证：
  - templateId 缺失 → 400 `{"error":"templateId 不能为空"}`
  - texts 缺失 → 400 `{"error":"texts 不能为空"}`
  - 必填字段缺失 → 400 `{"error":"缺少必填字段: launchText"}`
  - 模板不在 catalog → 400 `{"error":"模板不存在或 catalog 读取失败: ..."}`
- 全部返回结构化 JSON 错误，无 500 裸堆栈
- 测试结果：5/5 通过

**验收 5：单独 commit** ✅
- 本提交与 phase1/2（cd2115b、02d5690）分开，仅含本地模板库相关文件

**测试汇总**：
- `LocalTemplateControllerTest`：5/5 通过
- `LocalTemplateRendererTest`：6/6 通过
- 总计：11/11 通过
