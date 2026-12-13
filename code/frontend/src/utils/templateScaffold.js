/**
 * 一站式模板脚手架生成器。
 *
 * 表单只收集「模板名 / 类型 / 风格 / 文案占位 / 图片占位 / 参数 schema / 默认文案」，
 * 这里把它们拼成可直接渲染的 index.html + motion.js：
 *
 *   - 图片占位 __IMG_1__ … 由后端 render 接口替换成用户真图
 *   - motion.js 暴露 window.__timelines.main.render(t)（渲染器逐帧协议）
 *   - 动效全部是真实变换：遮罩擦除、缩放推近、位移、交叉转场、文字叠加
 *   - 零外部依赖（不引 GSAP/CDN），离线 headless Chrome 可稳定逐帧渲染
 */

export const KIND_OPTIONS = [
  { value: 'motion', label: '动效', category: '空间与运镜', hint: '满屏真图 + 大字运动排版' },
  { value: 'wrap', label: '包装', category: '图片与转场', hint: '真图卡片 + 字幕条包装' },
]

export const DEFAULT_TEXT_SLOTS = [
  { name: 'kicker', label: '眉标', type: 'text', required: false, default: 'OPENMOTION · TEMPLATE' },
  { name: 'title', label: '主标题', type: 'text', required: true, default: '一站式模板' },
  { name: 'sub', label: '副标题', type: 'text', required: false, default: '真图 + 动效 + 文字叠加' },
]

export const DEFAULT_IMAGE_SLOTS = [{ name: 'IMG_1', src: '', prompt: '' }]

const SAFE_NAME = /^[A-Za-z_][A-Za-z0-9_]*$/

export function kindMeta(kind) {
  return KIND_OPTIONS.find((k) => k.value === kind) || KIND_OPTIONS[0]
}

export function escapeHtml(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

function hexToRgba(hex, alpha) {
  const m = /^#?([0-9a-f]{6})$/i.exec(String(hex || '').trim())
  if (!m) return `rgba(124, 92, 255, ${alpha})`
  const n = parseInt(m[1], 16)
  return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${alpha})`
}

/** 从文案占位生成 catalog fields（非法名丢弃，与后端清洗规则一致） */
export function buildFields(textSlots) {
  return (textSlots || [])
    .filter((s) => SAFE_NAME.test(String(s.name || '').trim()))
    .map((s) => ({
      name: String(s.name).trim(),
      label: String(s.label || s.name).trim(),
      type: s.type || 'text',
      required: s.required !== false,
      default: s.default == null ? '' : String(s.default),
    }))
}

/** 默认文案 {field: value}，预览/出片用 */
export function buildTexts(textSlots) {
  const out = {}
  ;(textSlots || []).forEach((s) => {
    if (!SAFE_NAME.test(String(s.name || '').trim())) return
    out[String(s.name).trim()] = s.default == null ? '' : String(s.default)
  })
  return out
}

function textBlock(slots) {
  return slots
    .filter((s) => SAFE_NAME.test(String(s.name || '').trim()))
    .map((s) => {
      const name = String(s.name).trim()
      const cls = ['kicker', 'title', 'sub'].includes(name) ? name : `t-${name}`
      const tag = name === 'title' ? 'h1' : name === 'sub' ? 'p' : 'div'
      return `      <${tag} class="txt ${cls}">{{${name}}}</${tag}>`
    })
    .join('\n')
}

function imageBlocks(count) {
  return Array.from({ length: count }, (_, i) => `      <div class="frame">
        <img class="shot" src="__IMG_${i + 1}__" alt="">
        <div class="shade"></div>
      </div>`).join('\n')
}

function baseCss(accent) {
  return `:root{
  --accent:${accent};
  --accent-soft:${hexToRgba(accent, 0.28)};
  --ink:#f6f7fb;
  --muted:#9aa2b8;
}
*{box-sizing:border-box}
html,body{margin:0;height:100%;overflow:hidden;background:#07080c;color:var(--ink);
  font-family:"Inter","Noto Sans SC","PingFang SC","Microsoft YaHei",system-ui,sans-serif;
  -webkit-font-smoothing:antialiased}
#stage{position:relative;width:100vw;height:100vh;overflow:hidden}
#bg{position:absolute;inset:-6%;will-change:transform;
  background:
    radial-gradient(46% 46% at 16% 10%, var(--accent-soft), transparent 70%),
    radial-gradient(42% 42% at 88% 90%, rgba(0,190,255,.20), transparent 70%),
    #07080c}
#glow{position:absolute;left:-10%;top:52%;width:60%;height:46%;filter:blur(80px);
  background:radial-gradient(closest-side, var(--accent-soft), transparent);pointer-events:none}
#vignette{position:absolute;inset:0;pointer-events:none;
  background:radial-gradient(120% 90% at 50% 45%, transparent 45%, rgba(0,0,0,.62) 100%)}
.frame{position:absolute;overflow:hidden;will-change:clip-path,opacity}
.shot{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;will-change:transform,filter}
.shade{position:absolute;inset:0;pointer-events:none}
.txt{will-change:transform,opacity,filter}
.kicker{text-transform:uppercase;letter-spacing:.26em;font-weight:600}
.title{margin:0;font-weight:800;letter-spacing:-.03em;line-height:1.04}
.sub{margin:0}
.tag{position:absolute;right:5%;top:5.5%;font-size:13px;letter-spacing:.18em;
  padding:8px 14px;border:1px solid rgba(255,255,255,.16);border-radius:999px;color:var(--muted);
  text-transform:uppercase}
.bar{position:absolute;left:5%;right:5%;bottom:4.2%;height:2px;background:rgba(255,255,255,.12)}
.bar i{display:block;height:100%;background:var(--accent);transform-origin:0 50%;transform:scaleX(0)}
.wipe{position:absolute;inset:0;pointer-events:none;opacity:0;will-change:transform;
  background:linear-gradient(90deg,transparent,#07080c 34%,#07080c 66%,transparent)}`
}

function wrapCss() {
  return `.frame{left:5%;top:8%;width:90%;height:74%;border-radius:22px;
  box-shadow:0 40px 120px rgba(0,0,0,.65), 0 0 0 1px rgba(255,255,255,.08)}
.shade{background:linear-gradient(180deg,rgba(7,8,12,0) 38%,rgba(7,8,12,.82) 100%)}
.caption{position:absolute;left:5%;bottom:9%;width:72%}
.kicker{font-size:15px;color:var(--accent);margin-bottom:14px}
.title{font-size:62px}
.sub{font-size:20px;color:var(--muted);margin-top:16px}
.tag{top:5%}`
}

function motionCss() {
  return `.frame{left:0;top:0;width:100%;height:100%}
.shade{background:linear-gradient(105deg,rgba(7,8,12,.94) 8%,rgba(7,8,12,.55) 48%,rgba(7,8,12,.18) 100%)}
.caption{position:absolute;left:7%;bottom:14%;width:64%}
.kicker{font-size:16px;color:var(--accent);margin-bottom:18px}
.title{font-size:92px}
.sub{font-size:22px;color:var(--muted);margin-top:20px}
.rule{position:absolute;left:7%;bottom:11%;width:120px;height:4px;background:var(--accent);transform-origin:0 50%}
.tag{top:6%}`
}

/** 生成 motion.js：原生时间轴，render(t) 由渲染器逐帧调用 */
export function buildMotionJs({ duration = 5 } = {}) {
  return `/* 一站式模板 · 原生时间轴（零外部依赖）
 * 协议：window.__timelines.main.render(t)
 * 动效：遮罩擦除转场 + 缩放推近 + 位移 + 文字叠加 + 进度条 + 收尾扫光
 */
(function () {
  'use strict';
  var DURATION = ${Number(duration) || 5};

  var bg = document.getElementById('bg');
  var glow = document.getElementById('glow');
  var frames = [].slice.call(document.querySelectorAll('.frame'));
  var shots = [].slice.call(document.querySelectorAll('.shot'));
  var texts = [].slice.call(document.querySelectorAll('.txt'));
  var progress = document.getElementById('progress');
  var wipe = document.getElementById('wipe');
  var rule = document.getElementById('rule');

  function clamp01(v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
  function lerp(a, b, k) { return a + (b - a) * k; }
  function easeOutCubic(x) { return 1 - Math.pow(1 - x, 3); }
  function easeInOutCubic(x) { return x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2; }
  function seg(t, a, b) { return clamp01((t - a) / (b - a)); }

  function render(t) {
    var p = clamp01(t / DURATION);

    if (bg) bg.style.transform = 'scale(' + (1.04 + 0.06 * p).toFixed(4) + ')';
    if (glow) {
      glow.style.opacity = (0.35 + 0.35 * Math.sin(p * Math.PI)).toFixed(3);
      glow.style.transform = 'translateY(' + lerp(30, -30, p).toFixed(2) + 'px)';
    }

    // ---- 图片：遮罩擦除入场 → 缩放推近 + 位移 → 交叉转场 ----
    var n = frames.length;
    var span = n > 1 ? (DURATION * 0.62) / n : DURATION * 0.62;
    for (var i = 0; i < n; i++) {
      var start = 0.12 + i * span;
      var reveal = easeOutCubic(seg(t, start, start + 0.85));
      var exit = (n > 1 && i < n - 1) ? easeInOutCubic(seg(t, start + span * 0.84, start + span * 1.12)) : 0;
      var frame = frames[i];
      frame.style.clipPath = 'inset(0 ' + ((1 - reveal) * 100).toFixed(3) + '% 0 ' +
        (exit * 100).toFixed(3) + '%)';
      frame.style.opacity = reveal <= 0 ? '0' : '1';

      var local = seg(t, start, start + span * 1.3);
      var shot = shots[i];
      if (shot) {
        var scale = lerp(1.18, 1.02, easeOutCubic(local));
        var dx = lerp(-28, 20, easeInOutCubic(local));
        var dy = lerp(16, -14, easeInOutCubic(local));
        shot.style.transform = 'translate(' + dx.toFixed(2) + 'px,' + dy.toFixed(2) +
          'px) scale(' + scale.toFixed(4) + ')';
        shot.style.filter = 'saturate(' + lerp(0.72, 1.12, reveal).toFixed(3) + ') contrast(1.04)';
      }
    }

    // ---- 文字：上浮 + 去模糊，逐条错峰 ----
    for (var j = 0; j < texts.length; j++) {
      var tStart = 0.32 + j * 0.16;
      var k = easeOutCubic(seg(t, tStart, tStart + 0.7));
      texts[j].style.opacity = k.toFixed(3);
      texts[j].style.transform = 'translateY(' + ((1 - k) * 36).toFixed(2) + 'px)';
      texts[j].style.filter = 'blur(' + ((1 - k) * 6).toFixed(2) + 'px)';
    }

    if (rule) rule.style.transform = 'scaleX(' + easeOutCubic(seg(t, 0.5, 1.4)).toFixed(3) + ')';
    if (progress) progress.style.transform = 'scaleX(' + p.toFixed(4) + ')';

    // ---- 收尾扫光转场 ----
    if (wipe) {
      var w = seg(t, DURATION - 0.7, DURATION - 0.04);
      wipe.style.opacity = w > 0 ? '1' : '0';
      wipe.style.transform = 'translateX(' + lerp(112, -112, easeInOutCubic(w)).toFixed(2) + '%)';
    }
  }

  window.__timelines = window.__timelines || {};
  window.__timelines.main = { duration: DURATION, render: render };
  render(0);
})();
`
}

/**
 * 生成一套模板源码。
 * @returns {{html:string, motionJs:string, fields:Array, texts:Object}}
 */
export function buildScaffold({
  kind = 'motion',
  name = '未命名模板',
  textSlots = DEFAULT_TEXT_SLOTS,
  imageSlots = DEFAULT_IMAGE_SLOTS,
  accent = '#7c5cff',
  width = 1280,
  height = 720,
  duration = 5,
  fps = 10,
}) {
  const meta = kindMeta(kind)
  const slots = (textSlots || []).filter((s) => SAFE_NAME.test(String(s.name || '').trim()))
  const imgCount = Math.max(1, (imageSlots || []).length)
  const isWrap = kind === 'wrap'

  const html = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>${escapeHtml(name)}</title>
<style>
${baseCss(accent)}
${isWrap ? wrapCss() : motionCss()}
</style>
</head>
<body>
  <div id="stage">
    <div id="bg"></div>
    <div id="glow"></div>
${imageBlocks(imgCount)}
    <div id="vignette"></div>
    <div class="caption">
${textBlock(slots)}
    </div>
    ${isWrap ? '' : '<div class="rule" id="rule"></div>'}
    <div class="tag">${meta.label} · ${width}×${height}</div>
    <div class="bar"><i id="progress"></i></div>
    <div class="wipe" id="wipe"></div>
  </div>
  <script src="motion.js"></script>
</body>
</html>
`

  return {
    html,
    motionJs: buildMotionJs({ duration }),
    fields: buildFields(slots),
    texts: buildTexts(slots),
  }
}
