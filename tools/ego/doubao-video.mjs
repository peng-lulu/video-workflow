#!/usr/bin/env node
/**
 * doubao-video.mjs — 用 ego-browser 驱动豆包网页版「视频生成」(Seedance 2.0 Mini，图生视频/全能参考)。
 * 吃豆包每日免费额度。上传参考帧图 + 运镜提示词 → 两段确认 → 等待出片 → 提取下载。
 *
 * 调用：ego-browser nodejs < tools/ego/doubao-video.mjs
 * 输入（本目录）：
 *   _vid_prompt.txt   运镜/叙事提示词（必填）
 *   _vid_refs.txt     参考图绝对路径，每行一个（可空→文生视频）
 *   _vid_outdir.txt   输出目录（必填）
 * 输出：
 *   _vid_result.txt   下载成功的视频本地绝对路径
 * 依赖：ego lite 运行 + ego 浏览器内豆包已登录（对话空间，有"视频生成"按钮）
 */
import { readFileSync, writeFileSync, existsSync, mkdirSync } from "node:fs";
import { join } from "node:path";

const HERE = "D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow/tools/ego";

// scratch 清理：ego/Chromium 每次调用会遗留临时 profile（不自动删），
// 清掉 30 分钟以上的旧目录（scoped_dir/HeadlessChrome/tmp/tomcat/ltr_test/openmotion/cdp 等），
// 防止 scratch 无限膨胀（不碰本次运行的新 profile）。启动与结束各跑一次。
async function cleanupScratch() {
  try {
    const _fs = await import("node:fs");
    const _dir = "C:/Users/16422/.config/alma/scratch";
    const _now = Date.now();
    const _pat = /^(scoped_dir|HeadlessChrome|tmp\.|tomcat-docbase|tomcat\.|ltr_test|openmotion-media-test|om-cdp|cp_|cdp-chrome|chrome_chrome|chromecrx|chrome_url_fetcher)/;
    for (const _name of _fs.readdirSync(_dir)) {
      if (!_pat.test(_name)) continue;
      const _p = _dir + "/" + _name;
      try { if (_now - _fs.statSync(_p).mtimeMs > 30 * 60e3) _fs.rmSync(_p, { recursive: true, force: true }); } catch (e) {}
    }
  } catch (e) {}
}
await cleanupScratch();
const PROMPT_FILE = join(HERE, "_vid_prompt.txt");
const REFS_FILE = join(HERE, "_vid_refs.txt");
const OUTDIR_FILE = join(HERE, "_vid_outdir.txt");
const DURATION_FILE = join(HERE, "_vid_duration.txt");
const RESULT_FILE = join(HERE, "_vid_result.txt");

const CHAT_URL = "https://www.doubao.com/chat/";
const EDITOR = '.tiptap.ProseMirror[contenteditable="true"]';
const MAX_WAIT_MS = 420000;   // 视频约 5 分钟，给到 7 分钟
const SAMPLE_MS = 10000;

function fail(msg) { console.error("[ego-doubao-vid] " + msg); process.exit(2); }

if (!existsSync(PROMPT_FILE)) fail("缺少 _vid_prompt.txt");
const prompt = readFileSync(PROMPT_FILE, "utf8").trim();
if (!prompt) fail("提示词为空");
const refs = existsSync(REFS_FILE)
  ? readFileSync(REFS_FILE, "utf8").split("\n").map(s => s.trim()).filter(Boolean)
  : [];
if (!existsSync(OUTDIR_FILE)) fail("缺少 _vid_outdir.txt");
const outDir = readFileSync(OUTDIR_FILE, "utf8").trim();
if (!outDir) fail("输出目录为空");
if (!existsSync(outDir)) mkdirSync(outDir, { recursive: true });

// 目标时长（秒）：豆包网页版时长滑杆 4~15s，由后端按分镜时长写入
let wantDur = 5;
if (existsSync(DURATION_FILE)) {
  const n = parseInt(readFileSync(DURATION_FILE, "utf8").trim(), 10);
  if (!isNaN(n)) wantDur = Math.max(4, Math.min(15, n));
}
console.error("[ego-doubao-vid] 目标时长 " + wantDur + "s");

const task = await taskSpace("doubao-agent");
const page = task.page("p1") || await task.newPage();

try {
  await page.goto(CHAT_URL, { timeout: 60000 });
  await page.waitForLoadState({ timeout: 30000 }).catch(() => {});
  await page.waitForTimeout(3500);

  const wall = await page.evaluate(() => /已达使用上限|登录以解锁|请登录以|需要登录/.test(document.body.innerText || ""));
  if (wall) fail("豆包游客额度已用尽或未登录，请在 ego 浏览器登录豆包后重试");

  // 视频卡片选择器（类名带哈希会变：video-wrapper / video-player-wrapper / block-video 都可能，用宽匹配）
  const VCARD = '[class*="block-video"],[class*="video-player"],[class*="video-wrapper"],[class*="videoWrapper"],[class*="video_wrapper"]';

  // 严格清空会话：必须 URL==/chat 且 视频卡片数==0（旧会话残留视频未点击时无 <video> src，
  // 若不清干净会导致误抓旧视频）。反复点「新对话」，必要时重载页面。
  let cleared = false;
  for (let i = 0; i < 8 && !cleared; i++) {
    if (i > 0 && i % 3 === 0) {
      // 每 3 次重载页面（规避 SPA 状态残留）
      await page.goto(CHAT_URL, { timeout: 60000 }).catch(() => {});
      await page.waitForTimeout(3000);
    }
    await page.evaluate(() => {
      const els = document.querySelectorAll("button,div,span,a");
      for (const el of els) { const t = (el.innerText||"").trim(); if (t === "新对话" || t === "新建对话") { el.click(); return; } }
    });
    await page.waitForTimeout(3000);
    cleared = await page.evaluate((sel) => {
      const u = location.href.replace(/\/+$/, "");
      const cards = document.querySelectorAll(sel).length;
      return u === "https://www.doubao.com/chat" && cards === 0;
    }, VCARD);
  }
  if (!cleared) fail("无法进入空白会话（URL 未变 /chat 或仍有视频卡片），请手动在 ego 豆包点「新对话」后重试");
  await page.waitForTimeout(1500);

  // 进入"视频生成"模式（验证：出现 Seedance/模型 或 时长 控件）
  let inVidMode = false;
  for (let i = 0; i < 6 && !inVidMode; i++) {
    await page.evaluate(() => {
      const els = document.querySelectorAll("button");
      for (const el of els) { if ((el.innerText||"").trim() === "视频生成") { el.click(); return; } }
    });
    await page.waitForTimeout(2500);
    inVidMode = await page.evaluate(() => /Seedance|视频模型|时长|自动.*s/.test(document.body.innerText || ""));
  }
  if (!inVidMode) fail("未能进入视频生成模式");
  await page.waitForTimeout(1000);

  // ===== 时长锁档（必须锁上；锁不上就失败退出，绝不静默用默认档）=====
  // 豆包时长弹层实测结构：chip button「自动 · 10s」→ [data-slot=dropdown-menu-content]
  //   → [data-slot=slider-track]（4s..15s 线性映射）+ [data-slot=slider-thumb] + 滑杆上方当前值标签。
  // 旧实现按 role=slider / class*=slider 找轨道，但真实滑块只有 data-slot 属性 → 永远找不到，
  // 静默沿用默认 10s（验收：声明 4s 实出 10.08s）。现在：等轨道出现、找不到重试、拖完回读必须等于目标。
  const DUR_MIN = 4, DUR_MAX = 15;
  const dparse = (t) => { const m = String(t || "").match(/(\d+)\s*s/); return m ? parseInt(m[1], 10) : NaN; };
  // 菜单关闭后才是真正的 chip 文本（菜单开着时最后一条 Ns 是 15s 刻度）
  const durChipText = () => page.evaluate(() => {
    const els = [...document.querySelectorAll("span,div")].filter(e => e.offsetParent && e.children.length === 0 && /^(自动\s*·\s*)?\d+s$/.test((e.innerText || "").trim()));
    return els.length ? (els[els.length - 1].innerText || "").trim() : "";
  });
  const durChipBox = () => page.evaluate(() => {
    const els = [...document.querySelectorAll("span,div")].filter(e => e.offsetParent && e.children.length === 0 && /^(自动\s*·\s*)?\d+s$/.test((e.innerText || "").trim()));
    const chip = els[els.length - 1];
    if (!chip) return null;
    let btn = chip;
    while (btn && btn.tagName !== "BUTTON") btn = btn.parentElement;
    const r = (btn || chip).getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  });
  // 轨道几何 + 当前值标签（标签在滑杆上方、x 落在轨道范围内）
  const durTrack = () => page.evaluate(() => {
    const t = document.querySelector('[data-slot="slider-track"]');
    if (!t || !t.offsetParent) return null;
    const r = t.getBoundingClientRect();
    const thumb = document.querySelector('[data-slot="slider-thumb"]');
    const tr = thumb ? thumb.getBoundingClientRect() : null;
    let label = "";
    for (const e of document.querySelectorAll("div,span")) {
      const s = (e.innerText || "").trim();
      if (!e.offsetParent || e.children.length || !/^\d+s$/.test(s)) continue;
      const r2 = e.getBoundingClientRect();
      if (r2.y < r.y && r2.y > r.y - 40 && r2.x > r.x - 30 && r2.x < r.x + r.width) { label = s; break; }
    }
    return { x: r.x, y: r.y + r.height / 2, w: r.width, thumbX: tr ? tr.x + tr.width / 2 : null, label };
  });

  // 打开时长弹层：轨道 5s 内没出现就关掉重开（最多 3 次），不静默放过
  let durTrackInfo = null;
  for (let attempt = 1; attempt <= 3 && !durTrackInfo; attempt++) {
    const b = await durChipBox();
    if (!b) fail("未找到时长选择器（chip「自动 · Ns」）");
    await page.mouse.click(b.x, b.y);
    for (let i = 0; i < 10 && !durTrackInfo; i++) {
      await page.waitForTimeout(500);
      durTrackInfo = await durTrack();
    }
    if (!durTrackInfo) {
      console.error("[ego-doubao-vid] 时长滑杆轨道未出现（第 " + attempt + " 次），重试…");
      await page.keyboard.press("Escape").catch(() => {});
      await page.waitForTimeout(600);
    }
  }
  if (!durTrackInfo) fail("时长滑杆轨道未出现（已重试 3 次），无法锁定 " + wantDur + "s，拒绝用默认档出片");

  // 拖拽锁档：先拖到 4s 再拖到目标（即使目标=当前值也会触发 change），最多 3 轮直到回读一致
  const durX = (t, sec) => t.x + ((Math.max(DUR_MIN, Math.min(DUR_MAX, sec)) - DUR_MIN) / (DUR_MAX - DUR_MIN)) * t.w;
  let lockedLabel = "";
  for (let attempt = 1; attempt <= 3; attempt++) {
    const t = attempt === 1 ? durTrackInfo : await durTrack();
    if (!t) fail("时长滑杆轨道在拖拽过程中消失");
    const from = t.thumbX != null ? t.thumbX : durX(t, dparse(t.label) || 10);
    await page.mouse.move(from, t.y);
    await page.mouse.down();
    await page.mouse.move(durX(t, DUR_MIN), t.y, { steps: 10 });
    await page.mouse.move(durX(t, wantDur), t.y, { steps: 14 });
    await page.mouse.up();
    await page.waitForTimeout(700);
    const now = await durTrack();
    lockedLabel = now ? now.label : "";
    console.error("[ego-doubao-vid] 时长拖拽第 " + attempt + " 次 -> " + (lockedLabel || "空") + "（目标 " + wantDur + "s）");
    if (dparse(lockedLabel) === wantDur) break;
    lockedLabel = "";
  }
  if (dparse(lockedLabel) !== wantDur) fail("时长锁定失败：目标 " + wantDur + "s，滑杆回读 " + (lockedLabel || "空"));

  // 关闭弹层后再回读 chip：最终生效值也必须等于目标
  await page.keyboard.press("Escape").catch(() => {});
  await page.waitForTimeout(800);
  const chipAfter = await durChipText();
  console.error("[ego-doubao-vid] 时长 chip 现为: " + (chipAfter || "空"));
  if (dparse(chipAfter) !== wantDur) fail("时长锁定未生效：目标 " + wantDur + "s，chip 显示 " + (chipAfter || "空"));

  // 上传参考图（图生视频 / 全能参考）
  if (refs.length > 0) {
    const hasFileInput = await page.evaluate(() => !!document.querySelector('input[type="file"]'));
    if (hasFileInput) {
      try { await page.setInputFiles('input[type="file"]', refs); }
      catch (e) { console.error("[ego-doubao-vid] 参考图上传失败(继续文生视频): " + e.message); }
      await page.waitForTimeout(4000);
    }
  }

  // 填提示词 + 发送
  await page.click(EDITOR, { label: "click vid input" });
  await page.waitForTimeout(300);
  await page.keyboard.insertText(prompt);
  await page.keyboard.press("Enter");
  console.error("[ego-doubao-vid] 已发送首条，等待安全确认弹窗...");
  await page.waitForTimeout(4000);

  // 第一段确认：安全确认弹窗（素材授权）→ 点「确认」
  await page.evaluate(() => {
    const els = [...document.querySelectorAll("button,div,span,a")];
    for (const el of els) {
      const t = (el.innerText || "").trim();
      if (t === "确认" && el.offsetParent !== null) {
        const dlg = el.closest('[class*=modal],[class*=dialog],[class*=Modal],[class*=Dialog],[role=dialog],[class*=confirm],[class*=Confirm]');
        if (dlg || (el.className||"").toString().includes("primary")) { el.click(); return; }
      }
    }
    const cands = els.filter(el => (el.innerText||"").trim()==="确认" && el.offsetParent!==null && el.children.length===0);
    if (cands.length) cands[cands.length-1].click();
  });
  await page.waitForTimeout(5000);

  // 第二段确认：豆包回参数摘要「确认后我再开始生成视频」→ 再发"确认"
  await page.click(EDITOR, { label: "click for 2nd confirm" });
  await page.waitForTimeout(300);
  await page.keyboard.insertText("确认");
  await page.keyboard.press("Enter");
  console.error("[ego-doubao-vid] 已发二次确认，开始生成（约5分钟）...");
  await page.waitForTimeout(5000);

  // 若二次确认后又弹安全确认，再点一次
  await page.evaluate(() => {
    const cands = [...document.querySelectorAll("button,div,span,a")].filter(el => (el.innerText||"").trim()==="确认" && el.offsetParent!==null && el.children.length===0);
    if (cands.length > 1) cands[cands.length-1].click();
  });

  // 记录基线：发送/确认后页面上已有卡片数（豆包会把历史视频/旧会话恢复出来，故只按"卡片数增加"判新片）
  const baseline = await page.evaluate((sel) => document.querySelectorAll(sel).length, VCARD);
  console.error("[ego-doubao-vid] 基线 cards=" + baseline);

  // 轮询：只等"卡片数增加"（新视频卡片出现）。不用 doneText 退出——历史会话的"已生成完成"文案会误触发早退抓旧片
  let ready = false;
  let waited = 0;
  while (waited < MAX_WAIT_MS) {
    await page.waitForTimeout(SAMPLE_MS);
    waited += SAMPLE_MS;
    const st = await page.evaluate((sel) => {
      const b = document.body.innerText || "";
      return {
        cards: document.querySelectorAll(sel).length,
        quota: /额度.*(用完|不足|上限)|今日.*次数已达|明天再来/.test(b),
        err: /生成失败|出了点问题|无法生成|内容违规|审核未通过/.test(b)
      };
    }, VCARD);
    if (st.cards > baseline) { ready = true; break; }
    if (st.quota) fail("豆包每日免费额度已用完");
    if (st.err) fail("豆包视频生成失败（可能内容审核/额度）");
    await page.dismissDialog().catch(() => {});
  }
  if (!ready) fail("等待视频生成超时（" + (MAX_WAIT_MS/1000) + "s），未见新视频卡片（可能额度用尽或未真正生成）");
  console.error("[ego-doubao-vid] 检测到新视频卡片，点击加载 src...");
  await page.waitForTimeout(2000);

  // 逐个点击所有卡片触发 src，然后取 dy_q 时间戳最大的（=最新生成的视频）
  let url = "";
  for (let attempt = 0; attempt < 10 && !url; attempt++) {
    await page.evaluate((sel) => {
      const cards = [...document.querySelectorAll(sel)];
      for (const c of cards) { try { c.scrollIntoView({ block: "center" }); c.click(); } catch (e) {} }
      const play = [...document.querySelectorAll('[class*="play"],[aria-label*="播放"],[class*="Play"]')].filter(e => e.offsetParent);
      if (play.length) play[play.length - 1].click();
    }, VCARD);
    await page.waitForTimeout(3000);
    url = await page.evaluate(() => {
      const vids = [...document.querySelectorAll("video")].map(v => v.currentSrc || v.src || "")
        .filter(s => s.includes("http") && (s.includes("vdl") || s.includes("video_mp4")));
      if (!vids.length) return "";
      // 按 URL 里的 dy_q（生成时间戳）取最大，即最新视频
      const ts = (u) => { const m = u.match(/dy_q=(\d+)/); return m ? parseInt(m[1], 10) : 0; };
      vids.sort((a, b) => ts(b) - ts(a));
      return vids[0];
    });
  }
  if (!url) fail("视频已生成但未能提取到视频 URL（点击播放未触发 src）");

  // 下载
  const ts = Date.now();
  const file = join(outDir, `doubao_vid_${ts}.mp4`);
  const resp = await fetch(url);
  if (!resp.ok) fail("视频下载失败 HTTP " + resp.status);
  const buf = Buffer.from(await resp.arrayBuffer());
  writeFileSync(file, buf);
  writeFileSync(RESULT_FILE, file, "utf8");
  console.log(file);
  console.error("[ego-doubao-vid] 成功，视频 " + buf.length + " 字节 -> " + file);
  await cleanupScratch();
  process.exit(0);
} catch (e) {
  await cleanupScratch();
  fail(e && e.message ? e.message : String(e));
}
