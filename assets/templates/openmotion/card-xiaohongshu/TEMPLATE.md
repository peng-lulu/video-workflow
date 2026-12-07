# 小红书风格多卡干货

- **模板 ID**: `card-xiaohongshu`
- **来源**: `library/design/templates/card-xiaohongshu`（nexu-io/openmotion 开源仓库）
- **渲染类型**: static
- **说明**: 小红书风格多卡干货：7 张竖版卡片，封面 + 5 条干货 + 结尾。

## 可参数化字段

- `{{title}}`
- `{{subtitle}}`
- `{{heroTitle}}`
- `{{card2Title}}`
- `{{card2Body}}`
- `{{card3Title}}`
- `{{card3Body}}`
- `{{card4Title}}`
- `{{card4Body}}`
- `{{card5Title}}`
- `{{card5Body}}`
- `{{card6Title}}`
- `{{card6Body}}`
- `{{watermark}}`
- `{{watermarkClosing}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
