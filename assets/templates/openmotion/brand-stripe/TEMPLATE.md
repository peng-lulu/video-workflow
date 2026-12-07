# 品牌动效卡 · Stripe 风

- **模板 ID**: `brand-stripe`
- **来源**: `examples/brand-studies/stripe`（nexu-io/openmotion 开源仓库）
- **渲染类型**: motion
- **说明**: 品牌动效卡：表单展开 → 指针交互 → 卡片翻转 → 统计数字揭示。

## 可参数化字段

- `{{launchText}}`
- `{{toplineText}}`
- `{{cardLabel}}`
- `{{sceneLabel}}`
- `{{sceneValue}}`
- `{{format1}}`
- `{{format2}}`
- `{{footerBtn}}`
- `{{statNumber}}`
- `{{statTitle}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
