# Twitter 金句分享卡

- **模板 ID**: `card-twitter`
- **来源**: `library/design/templates/card-twitter`（nexu-io/openmotion 开源仓库）
- **渲染类型**: static
- **说明**: Twitter 风格金句分享卡：深色背景 + 暖色光晕 + 引言排版。

## 可参数化字段

- `{{tag}}`
- `{{brand}}`
- `{{quote1}}`
- `{{quoteEm1}}`
- `{{quote2}}`
- `{{quote3}}`
- `{{quoteEm2}}`
- `{{quote4}}`
- `{{author}}`
- `{{authorBio}}`
- `{{date}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
