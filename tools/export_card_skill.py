#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""motion-card-skill 技能包导出脚本（W3-P1）。

从仓库 assets/templates/openmotion/（catalog.json schema 2.0，46 张模板卡）导出
独立技能包到 D:/AgentDirs/.agents/skills/motion-card-skill/（实体在 D 盘，禁落 C 盘程序区）：

  SKILL.md                     技能说明（选卡 / 套用 / 渲染协议 / sha 自检）
  library.json                 由 catalog.json 生成（同 schema 2.0 + generatedAt）
  cards/<模板id>/CARD.md       五件套 Markdown（name/category/useCase/styleTags/aiPrompt/fields）
  cards/<模板id>/code/         index.html + TEMPLATE.md? + motion.js? + assets? 原样复制
  cards/<模板id>/preview.*     源卡目录里有 preview.mp4 / preview.png 就带上
  references/render-protocol.md 渲染协议文档（从 LocalTemplateRenderer.java + 卡片实证提炼）

用法（需 PYTHONUTF8=1）：
  PYTHONUTF8=1 python tools/export_card_skill.py                 # 全量导出 + 验收自检
  PYTHONUTF8=1 python tools/export_card_skill.py --verify-only   # 只做验收自检

产物目录不进仓库；发布到本机技能库由部署步骤用 `cmd mklink /J` 挂三个 junction：
  C:/Users/16422/.agents/skills/motion-card-skill
  C:/Users/16422/.claude/skills/motion-card-skill
  C:/Users/16422/.codex/skills/motion-card-skill
"""

from __future__ import annotations

import argparse
import json
import shutil
import time
from pathlib import Path

DEFAULT_TARGET = Path("D:/AgentDirs/.agents/skills/motion-card-skill")

# ------------------------------------------------------------------ 文案 ---


RENDER_PROTOCOL_MD = """# 渲染协议（本地 headless Chrome）

> 提炼自 `code/backend/src/main/java/com/comicdrama/workflow/service/LocalTemplateRenderer.java`
> 与卡内协议注记（如 `card-twitter/TEMPLATE.md`）。sha 回归工具见仓库 `tools/sha_regression.py`。

## 1. 渲染链路总览

```
复制模板到临时目录 → {{field}} 占位符替换（.html/.js 等文本文件）
  → __IMG_n__ 真图落地 assets/user/（raster: png/jpg/jpeg/webp/gif/bmp）
  → headless Chrome 逐帧截图（motion）/ 单帧截图（static）
  → ffmpeg 合成 mp4（libx264 · yuv420p · 模板 fps）→ 落 media/openmotion/
```

## 2. headless Chrome 参数（与后端 LocalTemplateRenderer.runChrome 一致）

```
chrome.exe --headless=new --disable-gpu --no-sandbox --hide-scrollbars
  --screenshot=<PNG 绝对路径> --window-size=<宽>,<高>
  --virtual-time-budget=10000 <file:///.../index.html>
```

- `--virtual-time-budget`（默认 10000ms）：虚拟时钟跑满预算后才截图，既等字体/CDN，
  也驱动 setTimeout / requestAnimationFrame 里的 GSAP ticker；再配 90s 进程硬杀防无限动画。
- `--disable-gpu`：强制软件光栅——既是兼容性兜底，也是 PNG 像素确定性的前提。
- Chrome 可执行文件默认 `C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe`
  （不要用 chrome-headless-shell CDN 下载版）。
- ffmpeg 在 `D:/Program Files/ffmpeg-8.1.1-full_build-shared/bin`。

## 3. 逐帧驱动协议（motion 卡）

卡片在加载时暴露 `window.__timelines = { main: { render: fn } }`（motion.js 或 index.html 内联）。
后端每帧做的事：

1. `t = i / fps`（fps 默认 10，来自 catalog `render.fps`）；
2. 在 `</body>` 前注入渲染脚本（`%.4f` 四位小数格式化）：

   ```html
   <script>if(window.__timelines){window.__timelines.main.render(0.8000);console.log("RENDER_T");}</script>
   ```

3. 写成 `frame_NNNN.html` 变体文件，对该文件 URI 跑一次 Chrome 截图，得 `frame_NNNN.png`。

**关键铁律：必须调 `render(t)`，不能用 GSAP 的 `seek()/time()/progress()`。**
实测（12-08 可行性实证）：`seek()/time()/progress()` 只移播放头，**不触发 onUpdate → draw()**，
画面停在首帧；`render(t)` 经 GSAP ticker 异步触发 onUpdate → draw()，配合
`--virtual-time-budget` 才能正确渲染任意帧。卡片时间轴与 DOM 结构不许改，只换占位符
文案 / 数值 / 图片——改了时间轴，逐帧截图协议就失真。

## 4. 字体就绪与中文字体

- 协议约定字体就绪信号为 `__hf.buildReady`；当前 46 卡多数未挂该信号，实践中用
  `--virtual-time-budget ≥ 10000ms` 覆盖 webfont 加载即可（本地渲染 + 虚拟时钟）。
- 中文 fallback 链：卡内 CSS 常见 `'PingFang SC','Hiragino Sans GB','Microsoft YaHei','Noto Sans CJK SC'`。
  前两个是 macOS 字体，Windows 渲染时落到 **Microsoft YaHei（微软雅黑）**——写新卡时必须把
  `'Microsoft YaHei'`（或 `'Noto Sans CJK SC'`）放进 font-family 兜底，否则中文变宋体/方块。
- Google Fonts / Tailwind CDN 在离线环境拉不到时会静默 fallback 到系统字体，渲染仍成功但
  排版会变——对像素级一致性敏感的场景（sha 回归）优先选自包含卡（无外链资源）。

## 5. 常见坑

| 坑 | 说明 | 正确做法 |
|---|---|---|
| 小数点逗号 | `render(t)` 的 t 若按本机 locale 格式化成 `1,2000`，会被 JS 当成**两个参数** | 格式化用 Locale.ROOT（Java）/ locale 无关格式化（Python `%.4f` 天然安全） |
| CRLF 切分 | Windows 文件多为 CRLF；按行切分再 join 会把 `\\r` 混进占位符匹配或文案尾部 | 占位符替换走**整文件字符串 replace**（后端 replaceTexts 即如此），不要按行 split/join |
| seek 不触发重绘 | `tl.seek(t)` / `tl.time(t)` 只移播放头不触发 onUpdate→draw() | 一律 `window.__timelines.main.render(t)` |
| 无限动画卡死 | GSAP repeat 无限的卡会让 Chrome 永不退出 | `--virtual-time-budget` + 进程 90s 硬杀 |
| 中文字体 fallback | 仅声明 mac 字体（PingFang SC 等）时 Windows 渲染退化 | 字体链兜底 `'Microsoft YaHei'` |
| sha 不稳定来源 | 网络资源（CDN 字体/脚本）、GPU 光栅、`Math.random`/`Date.now` | 回归时冻结随机与时钟 + 每次全新 `--user-data-dir` + 优先选自包含卡（无外链资源） |

## 6. sha 回归自检方法

仓库内 `tools/sha_regression.py`：同一张卡、同一组文案（catalog 默认值）、同一帧 t，
渲染两遍，对截图 PNG 算 sha256，两遍必须一致。随机与时钟冻结（回归专用，不影响协议）：

```html
<script>
(function () {
  var s = 123456789;                                   // Math.random → 固定 LCG 序列
  Math.random = function () { s = (1103515245 * s + 12345) % 2147483648; return s / 2147483648; };
  var FROZEN = 1700000000000;
  Date.now = function () { return FROZEN; };           // 冻结时钟
})();
</script>
```

注入位置：**紧跟 `<head>` 之后**（先于卡内任何脚本执行）；渲染调用 `render(t)` 脚本
按后端协议注入 `</body>` 前。两遍各用全新 `--user-data-dir` 临时目录，命令行除输出路径外
完全一致。两遍 sha256 相同 = 回归通过。
"""


def _category_stats(templates: list[dict]) -> str:
    cats: dict[str, int] = {}
    for t in templates:
        c = t.get("category") or "未分类"
        cats[c] = cats.get(c, 0) + 1
    return "、".join(f"{k}（{v}）" for k, v in sorted(cats.items(), key=lambda kv: -kv[1]))


def render_skill_md(templates: list[dict]) -> str:
    motion_n = sum(1 for t in templates if t.get("render", {}).get("type") == "motion")
    static_n = len(templates) - motion_n
    cat_line = _category_stats(templates)
    return f"""---
name: motion-card-skill
description: 46 张可复用动效/静效模板卡（openmotion 本地库，schema 2.0 五要素齐全）。用于为品牌片头、社媒卡片、数据报告、落地页等快速产出画面：按分类/风格标签/场景选卡，复制 code/ 替换占位符，本地 headless Chrome 渲染出图。Triggers: 模板卡/动效卡/卡片渲染/金句卡/品牌片头/数据报告卡/本地模板渲染。
---

# motion-card-skill — 46 张本地动效模板卡

## 这是什么

video-workflow 本地模板库（`assets/templates/openmotion/`）的技能包导出：
**46 张可复用模板卡**（{motion_n} 张 motion 动效卡 + {static_n} 张 static 静效卡），
catalog schema 2.0，五要素（name/category/useCase/styleTags/aiPrompt）已人工回填。
渲染链路 = 本地 headless Chrome 逐帧截图 + ffmpeg 合成，零云端依赖。

分类分布：{cat_line}。

## 目录结构

```
motion-card-skill/
├── SKILL.md                    # 本文件
├── library.json                # 模板库清单（catalog 同构 + generatedAt）
├── cards/<模板id>/
│   ├── CARD.md                 # 五件套卡说明（含可替换字段与默认值）
│   ├── code/                   # index.html + TEMPLATE.md? + motion.js? + assets?（原样复制）
│   └── preview.mp4 / preview.png
└── references/render-protocol.md   # 渲染协议文档（Chrome 参数/逐帧协议/常见坑）
```

## 如何选卡

1. 读 `library.json`（schema 2.0）。每条含 `category / styleTags / useCase / fields / render`。
2. 按**分类**筛：五类 = 空间与运镜 / 图片与转场 / 数字与图表 / 语义结构 / 文字与标题
   （本次导出分布：{cat_line}）。
3. 按**场景**：`useCase` 是一句话场景描述（如"产品发布 15 秒品牌片头"），优先匹配。
4. 按**风格**：`styleTags`（如 brand/tech/red/social-card/quote/dark）。
5. 动效 vs 静效：`render.type` = motion（有 `__timelines.main` 时间轴，{motion_n} 张）/
   static（单帧，{static_n} 张）。static 卡没有 motion.js 属正常（单帧无时间轴）。

## 如何套用

1. 从 `cards/<id>/code/` 复制整套源码到工作目录（index.html 必须与 motion.js/assets 同层）。
2. 读该卡 `CARD.md` 的「可替换字段」表，**全局文本替换** `{{{{占位符}}}}`（.html/.js 内），
   图片占位 `__IMG_n__` 落成本地相对路径。可选字段用 CARD.md 里的默认值补齐。
3. 本地渲染（协议见 `references/render-protocol.md`）：
   - motion 卡：每帧注入 `if(window.__timelines)window.__timelines.main.render(t)` 后 headless Chrome 截图；
   - static 卡：直接单帧截图（`--virtual-time-budget` 等字体）。
4. **铁律：不得改 DOM 结构与 GSAP 时间轴**，只换占位符的文案 / 数值 / 图片；
   改了会破坏逐帧截图协议与既有预览的一致性。

## 渲染协议要点

- 逐帧驱动：`window.__timelines.main.render(t)`（t = 帧/fps，四位小数），
  **不能用 GSAP seek()/time()/progress()**（只移播放头不触发 onUpdate→draw()）。
- static 卡：对 index.html 单帧截图。
- 字体就绪：协议信号 `__hf.buildReady`；未挂信号时用 `--virtual-time-budget >= 10000ms` 兜底。
- Windows 中文字体 fallback 链必须含 `'Microsoft YaHei'`。
- 完整协议（Chrome 参数、常见坑、冻结随机与时钟的方法）：
  [references/render-protocol.md](references/render-protocol.md)。

## sha 回归自检

改卡或换环境后跑一遍（在 video-workflow 仓库）：

```
python tools/sha_regression.py --template red-tech-brand-intro --frame 8.0 --runs 2
```

同一输入渲染两遍 → 截图 PNG sha256 必须完全一致（脚本冻结 Math.random / Date.now、
固定 t、每次全新 user-data-dir）。若两遍 sha 不一致，按 render-protocol.md 第 5 节排查
（随机源 / 网络资源 / 字体抖动），在渲染调用处冻结后写回协议文档。
"""


def card_md(t: dict) -> str:
    render = t.get("render") or {}
    lines: list[str] = []
    lines.append(f"# {t.get('name', t['id'])}（`{t['id']}`）\n")
    lines.append("| 项 | 值 |")
    lines.append("|---|---|")
    lines.append(f"| 分类 | {t.get('category') or '（未回填）'} |")
    rtype = render.get("type", "?")
    size = f"{render.get('width', '?')}×{render.get('height', '?')}"
    extra = f" @ {render.get('fps')}fps · {render.get('duration')}s" if rtype == "motion" else ""
    lines.append(f"| 渲染类型 | {rtype}（{size}{extra}） |")
    lines.append(f"| 适用场景 | {t.get('useCase') or '（未回填）'} |")
    tags = t.get("styleTags") or []
    lines.append(f"| 风格标签 | {'、'.join(tags) if tags else '（无）'} |")
    lines.append(f"| 来源 | {t.get('source', '-')} / {t.get('author', '-')} |")
    if t.get("description"):
        lines.append(f"\n## 说明\n\n{t['description']}")
    lines.append(f"\n## AI 复刻提示词（aiPrompt）\n\n{t.get('aiPrompt') or '（未回填）'}")
    fields = t.get("fields") or []
    lines.append("\n## 可替换字段（fields）\n")
    if not fields:
        lines.append("（无占位字段）")
    for f in fields:
        req = "必填" if f.get("required") else "可选"
        default = f.get("default") or ""
        seg = f"，默认：{default}" if default else ""
        lines.append(f"- `{{{{{f['name']}}}}}` — {f.get('label', f['name'])}"
                     f"（{f.get('type', 'text')}，{req}{seg}）")
    layers = t.get("layers") or []
    if layers:
        lines.append("\n## 层级（layers）\n")
        for lay in layers:
            lines.append(f"- **{lay.get('id', '')} {lay.get('name', '')}**：{lay.get('description', '')}")
    lines.append("\n## 套用步骤\n")
    lines.append("1. 复制 `code/` 到工作目录（`index.html` 与 `motion.js`/`assets/` 必须保持同层）。")
    lines.append("2. 全局替换 `{{占位符}}`（.html/.js 整文件文本替换；可选字段用上面默认值补齐）。")
    lines.append("3. headless Chrome 渲染：协议见 [render-protocol](../../references/render-protocol.md)。")
    if rtype == "motion":
        fps = render.get("fps", 10)
        dur = render.get("duration", 0)
        lines.append(f"4. 逐帧调 `window.__timelines.main.render(t)`，t = i/{fps}，"
                     f"共 {int(round(dur * fps)) + 1} 帧，到 {dur}s。")
    return "\n".join(lines) + "\n"


# ----------------------------------------------------------------- 导出 ---


def export(repo: Path, target: Path, with_preview: bool = True) -> None:
    catalog_path = repo / "assets" / "templates" / "openmotion" / "catalog.json"
    openmotion = catalog_path.parent
    catalog = json.loads(catalog_path.read_text(encoding="utf-8"))
    templates = catalog["templates"]

    now_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    print(f"[export] catalog: {catalog_path} ({len(templates)} 张)")
    print(f"[export] target : {target}")
    print(f"[export] generatedAt: {now_iso}")

    target.mkdir(parents=True, exist_ok=True)
    cards_dir = target / "cards"
    cards_dir.mkdir(parents=True, exist_ok=True)

    stats: dict[str, int] = {}

    for t in templates:
        cid = t["id"]
        src = openmotion / (t.get("path") or cid)
        if not src.is_dir():
            print(f"[warn] 卡目录缺失，跳过: {src}")
            continue
        card_dir = cards_dir / cid
        code_dir = card_dir / "code"
        code_dir.mkdir(parents=True, exist_ok=True)

        # CARD.md（五件套）
        (card_dir / "CARD.md").write_text(card_md(t), encoding="utf-8", newline="\n")

        # code/：原样复制 index.html / TEMPLATE.md / motion.js（有才带）+ assets/（有才带）
        for name in ("index.html", "TEMPLATE.md", "motion.js"):
            if (src / name).is_file():
                shutil.copy2(src / name, code_dir / name)
                key = {"index.html": "index", "TEMPLATE.md": "template_md",
                       "motion.js": "motion_js"}[name]
                stats[key] = stats.get(key, 0) + 1
        if (src / "assets").is_dir():
            shutil.copytree(src / "assets", code_dir / "assets", dirs_exist_ok=True)
            stats["assets"] = stats.get("assets", 0) + 1

        # 预览（有就带上）
        for pv in ("preview.mp4", "preview.png"):
            if (src / pv).is_file():
                shutil.copy2(src / pv, card_dir / pv)
                stats["preview_" + pv.split(".")[1]] = stats.get("preview_" + pv.split(".")[1], 0) + 1

        stats["cards"] = stats.get("cards", 0) + 1

    # 清理已不在 catalog 里的陈旧卡目录（幂等重建）
    valid = {t["id"] for t in templates}
    for d in cards_dir.iterdir():
        if d.is_dir() and d.name not in valid:
            print(f"[export] 清理陈旧卡目录: {d.name}")
            shutil.rmtree(d)

    # library.json：catalog 同构 + generatedAt
    library = {k: catalog[k] for k in ("schemaVersion", "library", "description", "templates")
               if k in catalog}
    library["generatedAt"] = now_iso
    (target / "library.json").write_text(
        json.dumps(library, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")

    # SKILL.md / references/
    (target / "SKILL.md").write_text(render_skill_md(templates), encoding="utf-8", newline="\n")
    (target / "references").mkdir(exist_ok=True)
    (target / "references" / "render-protocol.md").write_text(
        RENDER_PROTOCOL_MD, encoding="utf-8", newline="\n")

    motion_n = sum(1 for t in templates if t.get("render", {}).get("type") == "motion")
    print(f"[export] 完成：{stats.get('cards', 0)} 卡目录（motion {motion_n} / static "
          f"{len(templates) - motion_n}）")
    print(f"[export] code/: index={stats.get('index', 0)} TEMPLATE.md={stats.get('template_md', 0)} "
          f"motion.js={stats.get('motion_js', 0)} assets/={stats.get('assets', 0)}")
    print(f"[export] preview: mp4={stats.get('preview_mp4', 0)} png={stats.get('preview_png', 0)}")


# ----------------------------------------------------------------- 验收 ---


def verify(target: Path, expect_cards: int, repo: Path) -> int:
    """验收：cards/ 目录数、library.json 条数、抽查卡五要素与 code/ 完整度。"""
    ok = True
    cards_dir = target / "cards"
    if not cards_dir.is_dir():
        print(f"[verify][FAIL] cards/ 不存在: {cards_dir}")
        return 1
    card_dirs = sorted(d.name for d in cards_dir.iterdir() if d.is_dir())
    print(f"[verify] cards/ 目录数 = {len(card_dirs)}")
    lib_path = target / "library.json"
    lib = json.loads(lib_path.read_text(encoding="utf-8"))
    lib_n = len(lib.get("templates", []))
    print(f"[verify] library.json 条数 = {lib_n}（schema {lib.get('schemaVersion')}，"
          f"generatedAt {lib.get('generatedAt')}）")
    if len(card_dirs) != expect_cards or lib_n != expect_cards:
        print(f"[verify][FAIL] 期望 {expect_cards}，cards={len(card_dirs)} library={lib_n}")
        ok = False
    for cid in card_dirs:
        if not (cards_dir / cid / "CARD.md").is_file():
            print(f"[verify][FAIL] {cid}/CARD.md 缺失")
            ok = False

    # 抽查：五要素非空 + code/ 三件齐（index.html 必有；TEMPLATE.md/motion.js 按源目录实际携带）
    spot = ["red-tech-brand-intro", "card-twitter"]
    sections = ("| 分类 |", "| 适用场景 |", "| 风格标签 |", "## AI 复刻提示词", "## 可替换字段")
    for cid in spot:
        d = cards_dir / cid
        md = (d / "CARD.md").read_text(encoding="utf-8") if (d / "CARD.md").is_file() else ""
        code = d / "code"
        files = sorted(p.name for p in code.iterdir()) if code.is_dir() else []
        n_ph = md.count("{{")
        print(f"[verify] 抽查 {cid}: CARD.md {len(md)} chars, 占位符 {n_ph} 个; "
              f"code/ = {files}")
        if len(md) < 200 or any(s not in md for s in sections) or "（未回填）" in md:
            print(f"[verify][FAIL] {cid} CARD.md 五要素有缺失"
                  f"（{[s for s in sections if s not in md]}）")
            ok = False
        if "index.html" not in files:
            print(f"[verify][FAIL] {cid} code/index.html 缺失")
            ok = False
        src = repo / "assets/templates/openmotion" / cid
        for must in ("TEMPLATE.md", "motion.js"):
            if (src / must).is_file() and must not in files:
                print(f"[verify][FAIL] {cid} code/{must} 缺失（源目录里有）")
                ok = False
        for pv in ("preview.mp4", "preview.png"):
            if (src / pv).is_file() and not (d / pv).is_file():
                print(f"[verify][FAIL] {cid} {pv} 缺失")
                ok = False
    print(f"[verify] RESULT: {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="导出 motion-card-skill 技能包")
    parser.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent),
                        help="video-workflow 仓库根目录")
    parser.add_argument("--target", default=str(DEFAULT_TARGET),
                        help="技能包输出目录（默认 D:/AgentDirs/.agents/skills/motion-card-skill）")
    parser.add_argument("--verify-only", action="store_true", help="只做验收自检，不重建")
    args = parser.parse_args()

    repo = Path(args.repo).resolve()
    target = Path(args.target)
    catalog_path = repo / "assets" / "templates" / "openmotion" / "catalog.json"
    templates = json.loads(catalog_path.read_text(encoding="utf-8"))["templates"]

    if args.verify_only:
        return verify(target, len(templates), repo)

    export(repo, target)
    return verify(target, len(templates), repo)


if __name__ == "__main__":
    main()
