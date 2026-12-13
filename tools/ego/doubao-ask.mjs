#!/usr/bin/env node
/**
 * doubao-ask.mjs — 用 ego-browser 驱动豆包网页版提问，stdout 输出纯回复文本。
 * 替代 doubao-expert-cli（原依赖 kimi-webbridge + Edge 扩展）。
 *
 * 调用约定（ego-browser nodejs 只接受一个 source，prompt 走输入文件）：
 *   1. 把 prompt 写入 _prompt.txt（本文件同目录）
 *   2. 运行： ego-browser nodejs < doubao-ask.mjs （stdin 重定向）
 *   3. 成功：stdout = 回复文本，exit 0；失败：stderr 错误，exit 2
 *
 * 前置：ego lite 运行中（ego.exe）、ego 浏览器内豆包已登录。
 */
import { readFileSync, writeFileSync, existsSync } from "node:fs";

// ⚠️ ego stdin 模式下 import.meta.url 指向 ego 安装目录，必须写死绝对路径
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
const INPUT_FILE = HERE + "/_prompt.txt";
const OUTPUT_FILE = HERE + "/_reply.txt";
const MARK_FILE = HERE + "/_done.txt";

const CHAT_URL = "https://www.doubao.com/chat/";
const EDITOR = '.tiptap.ProseMirror[contenteditable="true"]';
const MAX_WAIT_MS = 600000;
const SAMPLE_MS = 2000;
const STABLE_N = 3;

function fail(msg) {
  console.error("[ego-doubao] " + msg);
  process.exit(2);
}

// 判断回复是否"看起来完整"：结尾不像被截断的 JSON，且花括号/方括号平衡。
// 豆包长 JSON 生成会中途停顿 >6s，纯靠"文本稳定"会误判完成，故加此守卫。
function looksComplete(s) {
  const t = (s || "").trim();
  if (!t) return false;
  // 结尾是 : [ { , 说明 JSON/列表还没写完
  if (/[:\[{,]\s*$/.test(t)) return false;
  // 花括号/方括号不平衡
  const ob = (t.match(/{/g) || []).length, cb = (t.match(/}/g) || []).length;
  const osb = (t.match(/\[/g) || []).length, csb = (t.match(/\]/g) || []).length;
  if (ob !== cb || osb !== csb) return false;
  return true;
}

if (!existsSync(INPUT_FILE)) fail("输入文件不存在: " + INPUT_FILE);
const prompt = readFileSync(INPUT_FILE, "utf8").trim();
if (!prompt) fail("输入文件为空");

const task = await taskSpace("doubao-agent");
const page = task.page("p1") || await task.newPage();

let last = "", stable = 0, waited = 0;
try {
  await page.goto(CHAT_URL, { timeout: 60000 });
  await page.waitForLoadState({ timeout: 30000 }).catch(() => {});
  await page.waitForTimeout(2500);

  // 输入框检测带重试（页面加载偶发慢，单次检测会误判"未加载"）
  let hasEditor = false;
  for (let i = 0; i < 6; i++) {
    hasEditor = await page.evaluate((s) => !!document.querySelector(s), EDITOR);
    if (hasEditor) break;
    await page.waitForTimeout(2500);
  }
  if (!hasEditor) fail("豆包输入框未找到（未加载完成或未登录）");

  // 检查登录墙：游客额度用尽时豆包弹"登录以解锁"，此时必须登录
  const wall = await page.evaluate(() => {
    const body = document.body.innerText || "";
    if (/已达使用上限|登录以解锁|请登录以|需要登录/.test(body)) {
      return true;
    }
    return false;
  });
  if (wall) fail("豆包游客额度已用尽（已达使用上限），请在 ego 浏览器中登录豆包后重试（docs: 打开豆包网页版右上角登录，扫码即可）");

  await page.click(EDITOR, { label: "click doubao editor" });
  await page.waitForTimeout(400);
  await page.keyboard.insertText(prompt);
  await page.waitForTimeout(300);
  await page.keyboard.press("Enter");
  console.error("[ego-doubao] sent, waiting reply...");

  while (waited < MAX_WAIT_MS) {
    await page.waitForTimeout(SAMPLE_MS);
    waited += SAMPLE_MS;
    const txt = await page.evaluate(() => {
      // 豆包官方单条回复的 testid 是 receive_message；用它的内容块，最稳
      function firstInner(el) {
        // 取第一个有内容的子块文本
        for (let i = 0; i < el.children.length; i++) {
          const t = el.children[i].innerText || "";
          if (t.trim()) return t;
        }
        return el.innerText || "";
      }
      const msgs = document.querySelectorAll('[data-testid="receive_message"]');
      if (msgs.length) {
        const m = msgs[msgs.length - 1];
        return (m.innerText || "");
      }
      // 兜底：旧的宽选择器
      const groups = document.querySelectorAll(
        '[class*="message-group"], [class*="receive"]');
      const g = groups.length ? groups[groups.length - 1] : null;
      if (!g) return "";
      return firstInner(g) || "";
    });
    if (txt && txt === last) {
      stable++;
      // 完整且稳定 → 结束；或长时间无变化（模型确实停了，可能输出截断）→ 也结束，避免卡死
      if (stable >= STABLE_N && looksComplete(txt)) break;
      if (stable >= STABLE_N * 4) break;
    }
    else { stable = 0; last = txt; }
  }
  if (!last || stable < STABLE_N) fail("等待回复超时，last=" + (last || "").slice(0, 120));

  // 清理：
  // 1) 截掉页脚（下载/分享等引导语）
  // 2) 去掉"推荐追问"行：短行（<40字）且以 ？/? 结尾，或以 推荐/分享 开头
  // 3) 去掉"相关视频"整块（登录后豆包常在回复尾部插入视频推荐卡片）
  // 4) 去掉首尾空行，规整换行
  let lines = last.split("\n").map(l => l.trim());
  const footerIdx = lines.findIndex(l => /下载豆包电脑版|分享/.test(l) && l.length < 30);
  if (footerIdx > 0) lines = lines.slice(0, footerIdx);
  const videoIdx = lines.findIndex(l => /^相关视频$/.test(l));
  if (videoIdx > 0) lines = lines.slice(0, videoIdx);
  lines = lines.filter(l => !(l.length < 40 && (/[?？]\s*$/.test(l) || /^(推荐|分享|试一下|试试)/.test(l))));
  while (lines.length && lines[lines.length - 1] === "") lines.pop();
  while (lines.length && lines[0] === "") lines.shift();
  const clean = lines.join("\n").trim();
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