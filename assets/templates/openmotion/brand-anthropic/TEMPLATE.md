# 品牌色板研究 · Anthropic 风

- **模板 ID**: `brand-anthropic`
- **来源**: `examples/brand-studies/anthropic`（nexu-io/openmotion 开源仓库）
- **渲染类型**: motion
- **说明**: 品牌色板动效：色卡切换 → 指针移动 → 场景切换 → 主标题描边揭示。

## 可参数化字段

- `{{brand}}`
- `{{stamp}}`
- `{{panelHeader}}`
- `{{headline}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
