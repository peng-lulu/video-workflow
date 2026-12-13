# 真图包装 · 产品卡

- **模板 ID**: `real-photo-wrap`
- **分类**: 图片与转场
- **渲染类型**: motion
- **尺寸**: 1280×720 @ 10fps · 5s
- **来源**: 模板工作台一站式创建
- **适用场景**: 产品口播配图包装
- **说明**: 真图入场 + 字幕条包装 + 收尾扫光

## 文案占位

- `{{kicker}}` — 眉标（默认：PRODUCT · 2026）
- `{{title}}` — 主标题（默认：真图包装卡）
- `{{sub}}` — 副标题（默认：真图 + 动效叠加 + 文字）

## 图片占位

- `__IMG_1__` → 第 1 张真图（render 请求 images[0]）

支持 raster 图片：png / jpg / jpeg / webp / gif / bmp。

## 渲染要求

- 浏览器: headless Chrome
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（motion.js 暴露该对象）
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
