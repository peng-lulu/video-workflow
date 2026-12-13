#!/usr/bin/env node
/**
 * qwen-ask.mjs — 用 ego-browser 驱动千问网页版（qianwen.com）提问，stdout 输出纯回复文本。
 * 对标 doubao-ask.mjs，用于平台的分镜/剧本/故事板提示词等文本生成（吃千问免费额度）。
 *
 * 调用约定：
 *   1. 把 prompt 写入 _q_prompt.txt（本文件同目录）
 *   2. 运行： ego-browser nodejs < qwen-ask.mjs （stdin 重定向）
 *   3. 成功：stdout = 回复文本，exit 0；失败：stderr 错误，exit 2
 *
 * 前置：ego lite 运行中；ego 浏览器内千问（qianwen.com）已登录（扫码一次即可）。
 */
import { readFileSync, writeFileSync, existsSync } from "node:fs";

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
const INPUT_FILE = HERE + "/_q_prompt.txt";
const OUTPUT_FILE = HERE + "/_q_reply.txt";
const MARK_FILE = HERE + "/_q_done.txt";

const CHAT_URL = "https://www.qianwen.com/";
const ORIGIN = "https://www.qianwen.com";
const EDITOR = '[contenteditable="true"]';
const SEND_BTN = 'button[aria-label="发送消息"]';
const MAX_WAIT_MS = 300000;
const SAMPLE_MS = 2000;
const STABLE_N = 3;

function fail(msg) {
  console.error("[ego-qwen] " + msg);
  process.exit(2);
}

// 去掉代码块每行行首的行号（千问代码块渲染成 "1[ \n2 { ..."），得到干净内容
function stripLineNumbers(text) {
  return (text || "").split("\n")
    .map(l => l.replace(/^\s*\d+(?=\S|\s)/, "").replace(/^\d+/, ""))
    .join("\n");
}

// 若文本含 JSON 结构（以 [ 或 { 开头），提取平衡括号内的 JSON，剥掉尾部的追问建议等杂讯
function extractBalancedJson(text) {
  const t = (text || "").trim();
  const start = t.search(/[\[{]/);
  if (start < 0) return t;
  const open = t[start];
  const close = open === "[" ? "]" : "}";
  let depth = 0, inStr = false, esc = false;
  for (let i = start; i < t.length; i++) {
    const c = t[i];
    if (inStr) {
      if (esc) esc = false;
      else if (c === "\\") esc = true;
      else if (c === '"') inStr = false;
    } else {
      if (c === '"') inStr = true;
      else if (c === open) depth++;
      else if (c === close) { depth--; if (depth === 0) return t.slice(start, i + 1); }
    }
  }
  return t.slice(start);
}

if (!existsSync(INPUT_FILE)) fail("输入文件不存在: " + INPUT_FILE);
const prompt = readFileSync(INPUT_FILE, "utf8").trim();
if (!prompt) fail("输入文件为空");

const task = await taskSpace("doubao-agent");

// 选一个千问页（不抢豆包 p1）；没有就新建
let page = null;
for (const t of await task.tabs()) {
  if ((t.url || "").includes("qianwen")) { page = task.page(t.label); break; }
}
if (!page) page = await task.newPage();

let last = "", stable = 0, waited = 0;
try {
  await page.goto(CHAT_URL, { timeout: 60000 });
  await page.waitForLoadState({ timeout: 30000 }).catch(() => {});
  await page.waitForTimeout(4000);

  // 授予剪贴板权限：千问编辑器聚焦时会请求 clipboard，未授权会弹权限框卡住自动化
  try {
    await page.cdp("Browser.grantPermissions", {
      origin: ORIGIN,
      permissions: ["clipboardReadWrite", "clipboardSanitizedWrite"]
    });
  } catch (e) { /* 非致命 */ }

  // 登录墙检测
  const needLogin = await page.evaluate(() => /扫码登录|用千问\s*APP|手机号登录|登录后继续|请先登录/.test(document.body.innerText || ""));
  if (needLogin) fail("千问未登录：请在 ego 浏览器打开 qianwen.com 用千问 APP 扫码登录一次后重试");

  let hasEditor = false;
  for (let i = 0; i < 6; i++) {
    hasEditor = await page.evaluate((s) => !!document.querySelector(s), EDITOR);
    if (hasEditor) break;
    await page.waitForTimeout(2500);
  }
  if (!hasEditor) fail("千问输入框未找到（未加载完成或未登录）");

  // 新对话
  await page.evaluate(() => {
    const els = document.querySelectorAll("button,div,span,a");
    for (const el of els) { const t = (el.innerText || "").trim(); if (t === "新对话" || t === "新建对话") { el.click(); return; } }
  });
  await page.waitForTimeout(2500);

  // 填提示词：keyboard.type（逐字符，不依赖系统剪贴板）；千问 Enter 不发送，点发送按钮
  await page.click(EDITOR, { label: "click qwen editor" });
  await page.waitForTimeout(400);
  await page.keyboard.type(prompt);
  await page.waitForTimeout(400);
  const clicked = await page.evaluate((sel) => {
    const b = document.querySelector(sel);
    if (b && b.offsetParent !== null) { b.click(); return true; }
    return false;
  }, SEND_BTN);
  if (!clicked) await page.keyboard.press("Enter");
  console.error("[ego-qwen] sent, waiting reply...");

  while (waited < MAX_WAIT_MS) {
    await page.waitForTimeout(SAMPLE_MS);
    waited += SAMPLE_MS;
    const txt = await page.evaluate(() => {
      // 千问助手回复容器：chat-answers-card-wrap / answer-common-card（用户消息是 message-card-wrap question，排除）
      const ans = [...document.querySelectorAll('[class*="chat-answers-card-wrap"],[class*="answer-common-card"]')];
      if (ans.length) {
        const el = ans[ans.length - 1];
        const pre = el.querySelector("pre");
        const raw = pre ? (pre.textContent || "") : (el.innerText || "");
        const t = raw.trim();
        if (t.length > 0) return "ANS::" + t;
      }
      return "";
    });
    if (txt && txt === last) {
      stable++;
      if (stable >= STABLE_N) break;
    } else { stable = 0; last = txt; }
    await page.dismissDialog().catch(() => {});
  }
  if (!last || stable < STABLE_N) fail("等待回复超时，last=" + (last || "").slice(0, 120));

  let clean = last.startsWith("ANS::") ? last.slice(5) : last;
  clean = stripLineNumbers(clean).trim();
  // 清掉代码块围栏
  clean = clean.replace(/^```[a-zA-Z]*\n?/, "").replace(/\n?```$/, "").trim();
  // 若文本含 JSON 结构，提取平衡括号内内容（剥掉开头的寒暄语、尾部追问建议等杂讯）
  if (/[\[{]/.test(clean)) {
    const j = extractBalancedJson(clean).trim();
    if (/^[\[{]/.test(j)) clean = j;
  }
  if (!clean) fail("回复提取为空");

  writeFileSync(OUTPUT_FILE, clean, "utf8");
  writeFileSync(MARK_FILE, "done", "utf8");
  console.log(clean);
  await cleanupScratch();
  process.exit(0);
} catch (e) {
  await cleanupScratch();
  fail(e && e.message ? e.message : String(e));
}
