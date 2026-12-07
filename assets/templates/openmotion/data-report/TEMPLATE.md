# 数据周报（含图表）

- **模板 ID**: `data-report`
- **来源**: `library/design/templates/data-report`（nexu-io/openmotion 开源仓库）
- **渲染类型**: static
- **说明**: 数据周报：KPI 卡片 + chart.js 趋势图 + 明细表 + 洞察。

## 可参数化字段

- `{{title}}`
- `{{subtitle}}`
- `{{source}}`
- `{{date}}`
- `{{summary}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
