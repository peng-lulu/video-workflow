var DURATION = 15;
(function () {
  'use strict';
  var clamp = function (v) { return v < 0 ? 0 : v > 1 ? 1 : v; };
  var seg = function (t, a, b) { return clamp((t - a) / (b - a)); };
  var easeOutCubic = function (p) { return 1 - Math.pow(1 - p, 3); };
  var easeInOutCubic = function (p) { return p < 0.5 ? 4 * p * p * p : 1 - Math.pow(-2 * p + 2, 3) / 2; };

  var $ = function (id) { return document.getElementById(id); };
  var grid = $('grid'), orb = $('glowOrb'), beam = $('beam');
  var rings = document.querySelectorAll('#rings .ring');
  var markWrap = $('markWrap'), lineA = $('lineA'), lineB = $('lineB'), divider = $('divider');
  var brandName = $('brandName');
  var brandEn = $('brandEn'), tagline = $('tagline'), subline = $('subline');
  var chips = document.querySelectorAll('#chips .chip');

  var chars = [];
  var txt = brandName.textContent;
  brandName.textContent = '';
  for (var i = 0; i < txt.length; i++) {
    var s = document.createElement('span');
    s.className = 'ch';
    s.textContent = txt[i];
    brandName.appendChild(s);
    chars.push(s);
  }

  function render(t) {
    grid.style.opacity = (0.3 + 0.7 * easeOutCubic(seg(t, 0, 1.2))).toFixed(3);
    grid.style.transform = 'translateY(' + (-t * 6).toFixed(1) + 'px)';
    orb.style.opacity = (0.55 + 0.45 * Math.sin(t * 0.9)).toFixed(3);

    var pIn = easeInOutCubic(seg(t, 0, 1.6));
    var pOut = easeInOutCubic(seg(t, 13, 14.8));
    beam.style.opacity = (pIn * (1 - pOut)).toFixed(3);
    beam.style.transform = 'translateX(' + (-40 + 180 * pIn).toFixed(1) + 'vw) skewX(-12deg)';

    var m = easeOutCubic(seg(t, 1.6, 2.4));
    markWrap.style.opacity = m.toFixed(3);
    markWrap.style.transform = 'scale(' + (0.35 + 0.65 * m).toFixed(3) + ') rotate(' + (-25 + 25 * m).toFixed(1) + 'deg)';

    for (var r = 0; r < rings.length; r++) {
      var pr = seg(t, 1.8 + r * 0.45, 3.3 + r * 0.45);
      rings[r].style.opacity = ((1 - pr) * 0.9).toFixed(3);
      rings[r].style.transform = 'scale(' + (0.25 + 1.5 * easeOutCubic(pr)).toFixed(3) + ')';
    }

    var lA = easeOutCubic(seg(t, 1.6, 2.7));
    lineA.style.opacity = lineB.style.opacity = lA.toFixed(3);
    lineA.style.transform = 'translateX(' + (-30 + 30 * lA).toFixed(1) + '%)';
    lineB.style.transform = 'translateX(' + (30 - 30 * lA).toFixed(1) + '%)';

    var fadeInfo = 1 - easeOutCubic(seg(t, 13.2, 14.4));
    var glow = 20 + 12 * Math.max(0, Math.sin((t - 2.4) * 1.6));
    brandName.style.textShadow = '0 0 ' + glow.toFixed(1) + 'px rgba(255,45,69,.9), 0 2px 10px rgba(18,0,4,.85)';
    for (var c = 0; c < chars.length; c++) {
      var pc = easeOutCubic(seg(t, 2.4 + c * 0.1, 2.95 + c * 0.1));
      chars[c].style.opacity = (pc * fadeInfo).toFixed(3);
      chars[c].style.transform = 'translateY(' + (26 * (1 - pc)).toFixed(1) + 'px)';
    }

    var pe = easeOutCubic(seg(t, 4, 4.8));
    brandEn.style.opacity = (pe * fadeInfo).toFixed(3);
    brandEn.style.letterSpacing = (0.42 + 0.2 * (1 - pe)).toFixed(3) + 'em';

    var pd = easeOutCubic(seg(t, 4.5, 5.2));
    divider.style.opacity = (pd * fadeInfo).toFixed(3);
    divider.style.transform = 'scaleX(' + pd.toFixed(3) + ')';

    for (var k = 0; k < chips.length; k++) {
      var pk = easeOutCubic(seg(t, 5.2 + k * 0.22, 5.95 + k * 0.22));
      chips[k].style.opacity = (pk * fadeInfo).toFixed(3);
      chips[k].style.transform = 'translateY(' + (18 * (1 - pk)).toFixed(1) + 'px)';
    }

    var pt = easeOutCubic(seg(t, 9.6, 10.6));
    tagline.style.opacity = (pt * fadeInfo).toFixed(3);
    tagline.style.transform = 'translateY(' + (14 * (1 - pt)).toFixed(1) + 'px)';

    var ps = easeOutCubic(seg(t, 10.8, 11.7));
    subline.style.opacity = (ps * fadeInfo).toFixed(3);
    subline.style.transform = 'translateY(' + (12 * (1 - ps)).toFixed(1) + 'px)';
  }

  window.__timelines = { main: { render: render } };
  render(0);
})();