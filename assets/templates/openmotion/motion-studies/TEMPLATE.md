# 生成式运动研究

- **模板 ID**: `motion-studies`
- **来源**: `examples/motion-studies`（nexu-io/openmotion 开源仓库）
- **渲染类型**: motion
- **说明**: 生成式运动设计研究：Canvas 绘制 packing/lattice/hatching/graph/mesh 五组动态研究，结尾落版品牌词。

## 可参数化字段

- `{{brandWord}}`

## 渲染要求

- 浏览器: `C:\Program Files\Google\Chrome\Application\chrome.exe`（headless）
- motion 模板: 帧渲染用 `window.__timelines.main.render(t)`（非 seek，seek 不触发 onUpdate）
- static 模板: 单帧截图
- 产物: ffmpeg 合成 mp4，落 `media/openmotion/`
