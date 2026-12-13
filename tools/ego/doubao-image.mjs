#!/usr/bin/env node
/**
 * doubao-image.mjs — 用 ego-browser 驱动豆包网页版生图（替代 doubao-cli + Edge/kimi）。
 * 文生图 + 图生图（参考图上传）。生成后提取图片 URL 下载到本地，结果路径写文件供 Java 读。
 *
 * 调用：ego-browser nodejs < tools/ego/doubao-image.mjs
 * 输入（本目录）：
 *   _img_prompt.txt  提示词（必填）
 *   _img_refs.txt    参考图绝对路径，每行一个（可空 → 文生图）
 *   _img_outdir.txt  输出目录（必填）
 * 输出：
 *   _img_result.txt  下载成功的图片本地绝对路径（多张则每行一个）
 *   成功 exit 0；失败 stderr + exit 2
 *
 * 依赖：ego lite 运行中 + ego 浏览器内豆包已登录（对话空间，有"图片生成"按钮）。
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
const PROMPT_FILE = join(HERE, "_img_prompt.txt");
const REFS_FILE = join(HERE, "_img_refs.txt");
const OUTDIR_FILE = join(HERE, "_img_outdir.txt");
const RESULT_FILE = join(HERE, "_img_result.txt");

const CHAT_URL = "https://www.doubao.com/chat/";
const EDITOR = '.tiptap.ProseMirror[contenteditable="true"]';
const MAX_WAIT_MS = 180000;
const SAMPLE_MS = 4000;

function fail(msg) { console.error("[ego-doubao-img] " + msg); process.exit(2); }

if (!existsSync(PROMPT_FILE)) fail("缺少 _img_prompt.txt");
const prompt = readFileSync(PROMPT_FILE, "utf8").trim();
if (!prompt) fail("提示词为空");
let refs = existsSync(REFS_FILE)
  ? readFileSync(REFS_FILE, "utf8").split("\n").map(s => s.trim()).filter(Boolean)
  : [];
if (!existsSync(OUTDIR_FILE)) fail("缺少 _img_outdir.txt");
const outDir = readFileSync(OUTDIR_FILE, "utf8").trim();
if (!outDir) fail("输出目录为空");
if (!existsSync(outDir)) mkdirSync(outDir, { recursive: true });

const task = await taskSpace("doubao-img");
// 关闭任务空间内所有旧页面，避免 ego-browser 页面预算超限（p1..p15 堆积导致 pageBudgetError）
try {
  const pages = await task.pages();
  for (const p of pages) { try { await p.close(); } catch (e) {} }
} catch (e) { console.error("[ego-doubao-img] 清理旧页面失败: " + e.message); }
// 新建页面
const page = await task.newPage();

try {
  // waitUntil: "commit" 等主框架导航提交；doubao 页面导航有时不提交，重试
  let ready = false;
  for (let i = 0; i < 3 && !ready; i++) {
    try {
      await page.goto(CHAT_URL, { timeout: 90000, waitUntil: "commit" });
      await page.waitForTimeout(4000);
      const cur = await page.url();
      if (cur.includes("doubao.com")) ready = true;
    } catch (e) {
      console.error("[ego-doubao-img] goto 第" + (i + 1) + "次失败: " + (e && e.message ? e.message : e));
      await page.waitForTimeout(2000);
    }
  }
  if (!ready) fail("豆包页面导航多次失败，无法进入对话页");
  await page.waitForLoadState({ timeout: 30000 }).catch(() => {});
  await page.waitForTimeout(2000);

  // 登录墙检测
  const wall = await page.evaluate(() => /已达使用上限|登录以解锁|请登录以|需要登录/.test(document.body.innerText || ""));
  if (wall) fail("豆包游客额度已用尽或未登录，请在 ego 浏览器登录豆包后重试");

  // 关键：先开"新对话"重置上下文，否则沿用上一个会话的模式（如视频生成）导致跑错模式
  await page.evaluate(() => {
    const els = document.querySelectorAll("button,div,span,a");
    for (const el of els) { const t = (el.innerText||"").trim(); if (t === "新对话" || t === "新建对话") { el.click(); return true; } }
    return false;
  });
  await page.waitForTimeout(3000);

  // 进入"图片生成"模式（带重试）
  // 图片面板标志：出现"自动比例"按钮（视频/对话模式没有）；file input 两种模式都有，不能用来区分
  let inImgMode = false;
  for (let i = 0; i < 6 && !inImgMode; i++) {
    await page.evaluate(() => {
      // 优先 button，再退化到任意可点元素；只匹配精确文本，避免误点
      let els = [...document.querySelectorAll("button")].filter(el => { const t = (el.innerText||"").trim(); return t === "图片生成" || t === "图像生成"; });
      if (!els.length) els = [...document.querySelectorAll("div,span,a")].filter(el => { const t = (el.innerText||"").trim(); return (t === "图片生成" || t === "图像生成") && el.getBoundingClientRect().height < 60; });
      if (els.length) { els[els.length-1].click(); }
    });
    await page.waitForTimeout(2500);
    // 严格判定：只认「自动比例」按钮出现（/图片生成/字样在页面上常驻，不能作为模式判据）
    inImgMode = await page.evaluate(() => {
      return [...document.querySelectorAll("button,div,span")].some(x => (x.innerText||"").trim() === "自动比例" && x.getBoundingClientRect().height > 0);
    });
    if (!inImgMode) await page.waitForTimeout(1500);
  }
  if (!inImgMode) fail("未能进入图片生成模式（自动比例按钮未出现）");
  await page.waitForTimeout(1000);

  // 参考图上传（i2i）：setInputFiles 只收本地文件路径。
  // http(s) URL（如 Agnes 资产图外链）先下载到本地临时文件再用；本地路径直接用。
  if (refs.length > 0) {
    const tmpDir = join(HERE, "_img_ref_tmp");
    if (!existsSync(tmpDir)) mkdirSync(tmpDir, { recursive: true });
    const localRefs = [];
    for (let i = 0; i < refs.length; i++) {
      const r = refs[i];
      if (/^https?:\/\//.test(r)) {
        try {
          const resp = await fetch(r);
          if (!resp.ok) { console.error("[ego-doubao-img] 参考图下载失败 HTTP " + resp.status + ": " + r.slice(0, 60)); continue; }
          const buf = Buffer.from(await resp.arrayBuffer());
          const f = join(tmpDir, "ref_" + Date.now() + "_" + i + ".png");
          writeFileSync(f, buf);
          localRefs.push(f);
        } catch (e) { console.error("[ego-doubao-img] 参考图下载异常: " + e.message); }
      } else if (existsSync(r)) {
        localRefs.push(r);
      } else {
        console.error("[ego-doubao-img] 参考图本地文件不存在: " + r.slice(0, 60));
      }
    }
    refs = localRefs;
    if (refs.length > 0) {
      const hasFileInput = await page.evaluate(() => !!document.querySelector('input[type="file"]'));
      if (hasFileInput) {
        try { await page.setInputFiles('input[type="file"]', refs); console.error("[ego-doubao-img] 参考图已上传 " + refs.length + " 张"); }
        catch (e) { console.error("[ego-doubao-img] 参考图上传失败(继续纯文生图): " + e.message); }
        await page.waitForTimeout(2500);
      } else {
        console.error("[ego-doubao-img] 无文件输入框，忽略参考图，走文生图");
      }
    }
  }

  // 填提示词
  const hasEd = await page.evaluate((s) => !!document.querySelector(s), EDITOR);
  if (!hasEd) fail("图片模式输入框未找到");
  await page.click(EDITOR, { label: "click img input" });
  await page.waitForTimeout(300);
  await page.keyboard.insertText(prompt);
  await page.waitForTimeout(300);
  await page.keyboard.press("Enter");
  console.error("[ego-doubao-img] 已发送，等待生图...");

  // 轮询等待图片 URL 出现（豆包结果图在 receive_message 内，byteimg/rc_gen_image）
  let urls = [];
  let waited = 0;
  while (waited < MAX_WAIT_MS) {
    await page.waitForTimeout(SAMPLE_MS);
    waited += SAMPLE_MS;
    urls = await page.evaluate(() => {
      const msgs = document.querySelectorAll('[data-testid="receive_message"]');
      const last = msgs.length ? msgs[msgs.length - 1] : null;
      if (!last) return [];
      // 结果图有多个版本（缩略图 ~tplv cthumb + 全分辨率），按 naturalWidth 取最大的原图
      const imgs = [...last.querySelectorAll("img")]
        .map(im => ({ src: im.currentSrc || im.src || "", w: im.naturalWidth || 0 }))
        .filter(x => x.src.indexOf("http") === 0 &&
          (x.src.includes("rc_gen_image") || x.src.includes("flow-imagex") || x.src.includes("byteimg")) &&
          !x.src.includes("avatar") && !x.src.includes("icon"));
      // 按图片 ID（~tplv 前）去重，取每张图的最大分辨率版本
      const best = {};
      for (const x of imgs) {
        const key = x.src.split("~tplv")[0];
        if (!best[key] || x.w > best[key].w) best[key] = x;
      }
      // 只保留全分辨率（naturalWidth>=800），丢弃懒加载未展开的缩略图
      return Object.values(best).filter(x => x.w >= 800).sort((a, b) => b.w - a.w).map(x => x.src);
    });
    if (urls.length > 0) break;
  }
  if (urls.length === 0) fail("等待豆包生图超时（" + (MAX_WAIT_MS/1000) + "s），未提取到结果图 URL");

  // 下载图片（取全分辨率：去掉 ~tplv... 缩略后缀）
  const ts = Date.now();
  const saved = [];
  for (let i = 0; i < urls.length; i++) {
    let u = urls[i];
    // 尽量拿原图：把 ~tplv-xxx 段去掉指向源图（豆包签名 URL 去 tplv 仍可取）
    const file = join(outDir, `doubao_${ts}_${i+1}.png`);
    try {
      const resp = await fetch(u);
      if (!resp.ok) { console.error("[ego-doubao-img] 下载失败 " + i + ": HTTP " + resp.status); continue; }
      const buf = Buffer.from(await resp.arrayBuffer());
      writeFileSync(file, buf);
      saved.push(file);
    } catch (e) { console.error("[ego-doubao-img] 下载异常 " + i + ": " + e.message); }
  }
  if (saved.length === 0) fail("图片 URL 已取但下载全部失败");

  writeFileSync(RESULT_FILE, saved.join("\n"), "utf8");
  console.log(saved[0]); // stdout 兜底：主图路径
  console.error("[ego-doubao-img] 成功，共 " + saved.length + " 张");
  try { await page.close(); } catch (e) {}
  await cleanupScratch();
  process.exit(0);
} catch (e) {
  try { await page.close(); } catch (ep) {}
  fail(e && e.message ? e.message : String(e));
}
