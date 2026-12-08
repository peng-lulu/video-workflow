# HERDR-TASK-W2-FRONTEND：模板市场页（前端）

## 背景
W1-phase3 已验收（commit dc0c61c）：本地模板库 7 模板 + 后端端点就绪，零 PAT。
- `GET /api/templates/openmotion` → catalog：`{ templates: [{ id, name, styleTags[], render: { type: "motion"|"static", width, height, fps, duration }, fields: [{ name, label, required, default }], path }] }`
- `POST /api/video/localtemplate/render` body `{ templateId, texts: { <fieldName>: <value> } }` → 异步任务，返回 taskId
- `GET /api/tasks/{taskId}` → 任务进度（status / progress / error / result）
- 产物 URL：`/media/openmotion/<file>.mp4`

## 目标
前端新增「模板市场」页：浏览模板 → 选模板 → 填文案 → 一键出片 → 在线播放。

## 具体需求
1. `src/components/Navigation.jsx` 的 navItems 增加 `{ id: 'template-market', label: '模板市场' }`（放在「视频生成」之后）
2. `src/App.jsx` 的 switch 增加 `case 'template-market': return <TemplateMarket onNavigate={handleNavigate} />`
3. 新页面 `src/pages/TemplateMarket.jsx`：
   - 挂载时 fetch `GET /api/templates/openmotion`
   - 模板卡片网格（响应式）：名称、风格标签 chips、motion/static 徽标、尺寸/时长
   - 点击卡片 → 详情面板：按 `fields` 渲染表单（label、必填红星、default 预填）
   - 「生成视频」按钮 → `POST /api/video/localtemplate/render`
   - 轮询 `GET /api/tasks/{taskId}`（2s 间隔，最长 5 分钟），显示进度/状态
   - 完成：`<video controls src={resultUrl} />`；失败：红色错误条显示 error 文案
   - 400/503 结构化错误（`{ error: "..." }`）显示在表单下方
4. 风格：跟随现有设计系统（tailwind token：`bg-bg-card`、`border-border-default`、`text-text-primary` 等，参考 `Home.jsx` / `VideoGeneration.jsx` 写法）；图标用 lucide-react；**不引入新 UI 库**

## 验收标准（交付物 = 代码 + 截图）
1. 截图：模板市场页列出全部 7 个模板卡片
2. 截图 + 文件：选 brand-stripe 填必填字段 → 生成成功 → 页面视频可播放；`media/openmotion/` 下存在对应 mp4（ffprobe exit=0）
3. 截图：不填必填字段直接提交 → 页面显示后端 400 错误文案
4. `npm run build` 通过（贴输出末尾）
5. git commit（单独提交，信息含 W2 前缀，**不 push**）
6. 截图：375px 手机宽度下页面不炸

## 约束
- 只改前端（`code/frontend/`），**不改后端**
- 联调前先确认后端已启动（`code/start-all.bat` 或后端 `mvn spring-boot:run`）
- 不要动 `assets/templates/openmotion/` 里的模板文件
- 渲染是异步长任务，前端必须轮询，别在请求里同步等
