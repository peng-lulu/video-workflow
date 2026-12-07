#!/bin/bash
# W1-phase3 第一步：motion-studies 单模板本地渲染可行性实测
# 组装工程（补本地 gsap）→ headless Chrome 截图（t=0 与 seek(5) 两态对比）
set -u
ROOT="D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow"
SCRATCH="$ROOT/scripts/scratch"
PROJ="$SCRATCH/motion-studies"
CHROME="C:/Program Files/Google/Chrome/Application/chrome.exe"

mkdir -p "$PROJ/assets"
cp "$SCRATCH/index.html" "$PROJ/index.html"
cp "$SCRATCH/gsap.min.js" "$PROJ/assets/gsap.min.js"
cp "$SCRATCH/mark.svg" "$PROJ/assets/mark.svg"
cp "$SCRATCH/score.m4a" "$PROJ/assets/score.m4a"
echo "=== project assembled ==="
ls -la "$PROJ" "$PROJ/assets"

# render 变体：放在工程目录内（相对 assets 路径可解析），主脚本定义完 __timelines 后
# 同步注入 render(5) —— render() 经 GSAP ticker 异步触发 onUpdate→draw()，
# 配合 --virtual-time-budget 可在截图前完成 t=5 帧重绘（seek() 只移播放头不触发重绘）
sed 's#</body>#<script>if(window.__timelines){window.__timelines.main.render(5);console.log("RENDER_OK");}else{console.log("NO_TIMELINES");}</script></body>#' "$PROJ/index.html" > "$PROJ/index_render.html"

echo "=== shot t=0 ==="
"$CHROME" --headless=new --disable-gpu --no-sandbox --hide-scrollbars --enable-logging=stderr --v=0 \
  --screenshot="$SCRATCH/shot0.png" --window-size=1280,720 \
  --virtual-time-budget=4000 "file:///$PROJ/index.html" 2>&1 | grep -iE "SEEK_OK|NO_TIMELINES|gsap is|CONSOLE|written" | head -5

echo "=== shot render(5) ==="
"$CHROME" --headless=new --disable-gpu --no-sandbox --hide-scrollbars --enable-logging=stderr --v=0 \
  --screenshot="$SCRATCH/shot5.png" --window-size=1280,720 \
  --virtual-time-budget=10000 "file:///$PROJ/index_render.html" 2>&1 | grep -iE "RENDER_OK|NO_TIMELINES|gsap is|CONSOLE|written" | head -5

echo "=== results ==="
ls -la "$SCRATCH/shot0.png" "$SCRATCH/shot5.png" 2>&1
md5sum "$SCRATCH/shot0.png" "$SCRATCH/shot5.png" 2>&1
rm -f "$PROJ/index_render.html"
