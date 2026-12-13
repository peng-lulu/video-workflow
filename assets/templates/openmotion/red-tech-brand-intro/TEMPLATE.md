# 科技红·品牌片头

- **模板 ID**: `red-tech-brand-intro`
- **分类**: 文字与标题
- **渲染类型**: motion
- **尺寸**: 720×1280 @ 10fps · 15s
- **来源**: 模板工作台一站式创建
- **适用场景**: 竖屏科技品牌 15 秒广告片头，Logo 落定 + 品牌名逐字揭示 + 三大卖点标签。
- **说明**: 深红科技底片上光带扫入、同心环脉冲，SVG 品牌标记旋转落定，品牌名逐字上浮，英文副标、分隔线、卖点标签与标语依次登场，收尾光带扫出。

## 文案占位

- `{{brandName}}` — 品牌名（默认：星核科技）
- `{{brandEn}}` — 英文副标（默认：NEXUS CORE）
- `{{tagline}}` — 品牌标语（默认：让算力触手可及）
- `{{subline}}` — 副标语（默认：以算力，连接世界）

## 图片占位

- （无）

## 渲染要求

- 浏览器: headless Chrome
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（motion.js 暴露该对象）
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
