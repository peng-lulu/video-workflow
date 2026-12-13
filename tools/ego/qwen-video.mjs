#!/usr/bin/env node
/**
 * qwen-video.mjs — 用 ego-browser 驱动千问创作(create.qianwen.com)的 HappyHorse 视频模型生视频。
 * HappyHorse 1.1（快乐小马/快乐马）是阿里千问的视频模型，灰测期按积分（约10积分/5s），比 Wan 3.0 便宜/免费度高。
 *
 * 调用：ego-browser nodejs < tools/ego/qwen-video.mjs
 * 输入（本目录）：
 *   _qv_prompt.txt   视频提示词（必填）
 *   _qv_refs.txt     参考图绝对路径，每行一个（可空→文生视频；非空→图生视频/参考）
 *   _qv_outdir.txt   输出目录（必填）
 * 输出：
 *   _qv_result.txt   下载成功的视频本地绝对路径
 * 依赖：ego lite 运行 + 千问(create.qianwen.com)已登录 + 有积分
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
const PROMPT_FILE = join(HERE, "_qv_prompt.txt");
const REFS_FILE = join(HERE, "_qv_refs.txt");
const OUTDIR_FILE = join(HERE, "_qv_outdir.txt");
const RESULT_FILE = join(HERE, "_qv_result.txt");

const STUDIO_URL = "https://create.qianwen.com/r/ai-studio-pc/main/gen?c_et_from=qwen_pc_capsule&fp_from=qwen_pc_capsule&tab=video";
const MODEL = "HappyHorse 1.1";
const MAX_WAIT_MS = 600000;   // 视频约 2-5 分钟，给到 10 分钟
const SAMPLE_MS = 8000;

function fail(msg) { console.error("[ego-qwen-vid] " + msg); process.exit(2); }

if (!existsSync(PROMPT_FILE)) fail("缺少 _qv_prompt.txt");
const prompt = readFileSync(PROMPT_FILE, "utf8").trim();
if (!prompt) fail("提示词为空");
const refs = existsSync(REFS_FILE)
  ? readFileSync(REFS_FILE, "utf8").split("\n").map(s => s.trim()).filter(Boolean) : [];
if (!existsSync(OUTDIR_FILE)) fail("缺少 _qv_outdir.txt");
const outDir = readFileSync(OUTDIR_FILE, "utf8").trim();
if (!outDir) fail("输出目录为空");
if (!existsSync(outDir)) mkdirSync(outDir, { recursive: true });

const task = await taskSpace("doubao-agent");

// 用 create.qianwen.com 的页；没有就新建
let page = null;
for (const t of await task.tabs()) { if ((t.url || "").includes("create.qianwen")) { page = task.page(t.label); break; } }
if (!page) page = await task.newPage();

try {
  await page.goto(STUDIO_URL, { timeout: 60000 });
  await page.waitForTimeout(6000);
  // 授剪贴板权限（编辑器聚焦会请求）
  await page.cdp("Browser.grantPermissions", {
    origin: "https://create.qianwen.com",
    permissions: ["clipboardReadWrite", "clipboardSanitizedWrite"]
  }).catch(() => {});

  // 登录/购买页检测
  const gated = await page.evaluate(() => {
    const b = document.body.innerText || "";
    return { login: /扫码登录|请登录|登录后继续/.test(b), buy: /立即购买.*元\/年|会员权益不能叠加/.test(b) };
  });
  if (gated.login) fail("千问未登录：请在 ego 浏览器打开 create.qianwen.com 扫码登录");

  // 选 HappyHorse 模型
  await page.evaluate(() => {
    // 打开模型下拉（点顶部模型选择器）
    const sels = [...document.querySelectorAll("*")].filter(e => {
      const t = (e.innerText || "");
      const r = e.getBoundingClientRect();
      return /Wan 3\.0|HappyHorse|Seedance/.test(t) && t.length < 50 && r.top > 80 && r.top < 200 && r.height < 60;
    });
    if (sels.length) { sels.sort((a, b) => a.getBoundingClientRect().top - b.getBoundingClientRect().top); sels[0].click(); }
  });
  await page.waitForTimeout(2000);
  // 点 HappyHorse 选项
  const picked = await page.evaluate((model) => {
    const opts = [...document.querySelectorAll("*")].filter(e => {
      const t = (e.innerText || "").trim();
      return t.startsWith(model) && t.length < 40 && e.getBoundingClientRect().height < 70;
    });
    if (!opts.length) return false;
    opts[opts.length - 1].click();
    return true;
  }, MODEL);
  if (!picked) console.error("[ego-qwen-vid] 未找到 " + MODEL + " 选项，尝试继续（可能已是该模型）");
  await page.waitForTimeout(2000);
  console.error("[ego-qwen-vid] 已选模型 " + MODEL);

  // 上传参考图（图生视频）
  if (refs.length > 0) {
    const hasFile = await page.evaluate(() => !!document.querySelector('input[type="file"]'));
    if (hasFile) {
      try { await page.setInputFiles('input[type="file"]', refs); await page.waitForTimeout(4000); }
      catch (e) { console.error("[ego-qwen-vid] 参考图上传失败(继续文生视频): " + e.message); }
    }
  }

  // 填提示词：JS focus 编辑器 + keyboard.type（编辑器被覆盖层挡，page.click 点不中）
  const hasEd = await page.evaluate(() => !!document.querySelector('.tiptap.ProseMirror'));
  if (!hasEd) fail("未找到提示词输入框");
  await page.evaluate(() => { const ed = document.querySelector('.tiptap.ProseMirror'); if (ed) ed.focus(); });
  await page.waitForTimeout(400);
  await page.keyboard.type(prompt);
  await page.waitForTimeout(1200);
  console.error("[ego-qwen-vid] 已填提示词，点击生成...");

  // 点立即生成
  const gen = await page.evaluate(() => {
    const c = [...document.querySelectorAll("div,button,span")].filter(e => {
      const t = (e.innerText || "").trim();
      return t === "立即生成" && e.offsetParent !== null && e.getBoundingClientRect().height < 70 && e.getBoundingClientRect().width < 300;
    });
    if (!c.length) return null;
    const e = c[c.length - 1]; const rc = e.getBoundingClientRect();
    return { x: Math.round(rc.x + rc.width / 2), y: Math.round(rc.y + rc.height / 2) };
  });
  if (!gen) fail("未找到「立即生成」按钮");
  // 记录基线：生成前页面上已有的视频 URL（防止抓到上一轮旧片）
  const baseline = await page.evaluate(() =>
    [...document.querySelectorAll("video")].map(v => v.currentSrc || v.src || "")
      .filter(s => s.includes("http")));
  console.error("[ego-qwen-vid] 基线旧视频数=" + baseline.length);
  for (const tp of ["mousePressed", "mouseReleased"]) {
    await page.cdp("Input.dispatchMouseEvent", { type: tp, x: gen.x, y: gen.y, button: "left", clickCount: 1 });
  }
  console.error("[ego-qwen-vid] 已点生成，等待出片（约2-5分钟）...");

  // 点生成后可能弹购买页（额度不足）
  await page.waitForTimeout(4000);
  const afterGen = await page.evaluate(() => /立即购买.*元\/年|会员权益不能叠加/.test(document.body.innerText || ""));
  if (afterGen) fail("千问积分不足/需开通会员，无法生成");

  // 轮询等待视频
  let url = "";
  let waited = 0;
  while (waited < MAX_WAIT_MS) {
    await page.waitForTimeout(SAMPLE_MS);
    waited += SAMPLE_MS;
    const st = await page.evaluate((base) => {
      const b = document.body.innerText || "";
      const vids = [...document.querySelectorAll("video")]
        .map(v => v.currentSrc || v.src || "")
        .filter(s => s.includes("http") && (s.includes("quark-aistudio-cdn") || s.includes(".mp4")) && !base.includes(s));
      return {
        url: vids[0] || "",
        done: /全部结果已生成|生成成功|生成完成/.test(b),
        err: /生成失败|内容违规|审核未通过/.test(b),
        quota: /积分不足|请购买|开通会员/.test(b)
      };
    }, baseline);
    if (st.url) { url = st.url; break; }
    if (st.err) fail("千问视频生成失败（内容审核等）");
    if (st.quota) fail("千问积分不足");
    // 完成后若视频 src 未直接加载，尝试滚到结果+点播放
    if (st.done) {
      await page.evaluate(() => {
        const v = document.querySelector("video");
        if (v) { v.scrollIntoView({ block: "center" }); try { v.play(); } catch (e) {} }
      });
      await page.waitForTimeout(3000);
      const u = await page.evaluate(() => {
        const v = document.querySelector("video");
        return v ? (v.currentSrc || v.src || "") : "";
      });
      if (u && u.includes("http")) { url = u; break; }
    }
    await page.dismissDialog().catch(() => {});
  }
  if (!url) fail("等待千问视频出片超时（" + (MAX_WAIT_MS / 1000) + "s）");

  // 下载
  const ts = Date.now();
  const file = join(outDir, `qwen_happyhorse_${ts}.mp4`);
  const resp = await fetch(url);
  if (!resp.ok) fail("视频下载失败 HTTP " + resp.status);
  const buf = Buffer.from(await resp.arrayBuffer());
  writeFileSync(file, buf);
  writeFileSync(RESULT_FILE, file, "utf8");
  console.log(file);
  console.error("[ego-qwen-vid] 成功，视频 " + buf.length + " 字节 -> " + file);
  await cleanupScratch();
  process.exit(0);
} catch (e) {
  await cleanupScratch();
  fail(e && e.message ? e.message : String(e));
}
