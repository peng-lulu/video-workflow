# 产品发布提案 Deck

- **模板 ID**: `product-launch`
- **来源**: `library/design/templates/html-ppt-product-launch`（nexu-io/openmotion 开源仓库）
- **渲染类型**: static
- **说明**: 产品发布提案 8 页 Deck：封面 → 痛点 → 特性 → 计划 → 定价 → 证言 CTA。

## 可参数化字段

- `{{brand}}`
- `{{kicker1}}`
- `{{title1}}`
- `{{lede1}}`
- `{{footer1}}`
- `{{painTitle}}`
- `{{painLede}}`
- `{{feature1Title}}`
- `{{feature2Title}}`
- `{{feature3Title}}`
- `{{planTitle}}`
- `{{pricingTitle}}`
- `{{testimonial}}`
- `{{ctaText}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
