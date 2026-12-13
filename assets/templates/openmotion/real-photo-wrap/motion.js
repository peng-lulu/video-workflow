/* 一站式模板 · 原生时间轴（零外部依赖）
 * 协议：window.__timelines.main.render(t)
 * 动效：遮罩擦除转场 + 缩放推近 + 位移 + 文字叠加 + 进度条 + 收尾扫光
 */
(function () {
  'use strict';
  var DURATION = 5;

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