#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""sha 回归：同一输入两遍本地渲染，输出图片 sha256 必须一致（W3-P0c ⑥）。

原理：local headless Chrome 用 `--virtual-time-budget` 跑虚拟时钟，
不依赖真实时间/网络抖动；同一张卡 + 同一套占位符参数 → 两遍截图应逐字节一致。
若不一致，说明渲染链路里还有时间戳 / random / 字体未就绪等不确定性来源。

用法（需 PYTHONUTF8=1）：
  PYTHONUTF8=1 python tools/sha_regression.py                 # 默认 card-twitter
  PYTHONUTF8=1 python tools/sha_regression.py --card data-report
  PYTHONUTF8=1 python tools/sha_regression.py --keep          # 保留临时目录
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
CATALOG = REPO / "assets/templates/openmotion/catalog.json"
TPL_ROOT = REPO / "assets/templates/openmotion"

CHROME_CANDIDATES = [
    Path("C:/Program Files/Google/Chrome/Application/chrome.exe"),
    Path("C:/Program Files (x86)/Google/Chrome/Application/chrome.exe"),
    Path(os.environ.get("CHROME_PATH", "")),
]
TEXT_EXTS = {".html", ".js", ".css", ".json", ".md", ".txt", ".svg"}


def find_chrome() -> Path:
    for p in CHROME_CANDIDATES:
        if p and p.is_file():
            return p
    raise SystemExit("找不到 Chrome，设置 CHROME_PATH 环境变量")


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_card(card_id: str) -> dict:
    data = json.loads(CATALOG.read_text(encoding="utf-8"))
    for t in data["templates"]:
        if t["id"] == card_id:
            return t
    raise SystemExit(f"catalog 里没有 {card_id}")


def default_values(card: dict) -> dict[str, str]:
    vals = {}
    for f in card.get("fields") or []:
        name = f.get("name")
        if not name or f.get("type") in ("image", "file"):
            continue
        d = f.get("default")
        if d is None:
            d = ""
        vals[name] = str(d)
    return vals


def prepare(tmp: Path, card: dict, values: dict[str, str]) -> Path:
    """复制模板到 tmp，替换 {{field}} 占位符，返回 index.html 路径。"""
    src = TPL_ROOT / card["path"] if not (TPL_ROOT / card["path"]).is_dir() else TPL_ROOT / card["path"]
    if not src.is_dir():
        src = TPL_ROOT / card["id"]
    dst = tmp / "tpl"
    shutil.copytree(src, dst)
    for p in dst.rglob("*"):
        if not p.is_file() or p.suffix.lower() not in TEXT_EXTS:
            continue
        txt = p.read_text(encoding="utf-8", errors="ignore")
        new = txt
        for k, v in values.items():
            new = new.replace("{{" + k + "}}", v)
        # 未提供的占位符保留原样（不引入随机替换）
        if new != txt:
            p.write_text(new, encoding="utf-8", newline="\n")
    idx = dst / "index.html"
    if not idx.is_file():
        raise SystemExit(f"{card['id']} 没有 index.html")
    return idx


def render_once(chrome: Path, idx: Path, out: Path, w: int, h: int, budget: int) -> None:
    if out.exists():
        out.unlink()
    uri = idx.resolve().as_uri()
    cmd = [
        str(chrome),
        "--headless=new",
        "--disable-gpu",
        "--no-sandbox",
        "--hide-scrollbars",
        f"--screenshot={out}",
        f"--window-size={w},{h}",
        f"--virtual-time-budget={budget}",
        uri,
    ]
    r = subprocess.run(cmd, capture_output=True, timeout=180)
    if not out.is_file():
        raise SystemExit(
            "Chrome 截图失败\ncmd=%s\nstdout=%s\nstderr=%s"
            % (" ".join(cmd), r.stdout.decode("utf-8", "ignore")[-800:], r.stderr.decode("utf-8", "ignore")[-800:])
        )


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="同一渲染两遍 sha256 一致性回归")
    ap.add_argument("--card", default="card-twitter")
    ap.add_argument("--budget", type=int, default=10000, help="virtual-time-budget ms")
    ap.add_argument("--keep", action="store_true")
    args = ap.parse_args(argv)

    chrome = find_chrome()
    card = load_card(args.card)
    r = card.get("render") or {}
    w, h = int(r.get("width") or 1200), int(r.get("height") or 900)
    values = default_values(card)
    print(f"[card] {card['id']} {w}x{h} type={r.get('type')} fields={len(values)}")
    print(f"[chrome] {chrome}")

    tmp = Path(tempfile.mkdtemp(prefix="sha_reg_"))
    try:
        idx = prepare(tmp, card, values)
        shas = []
        for i in (1, 2):
            out = tmp / f"run{i}.png"
            render_once(chrome, idx, out, w, h, args.budget)
            s = sha256(out)
            shas.append(s)
            print(f"[run{i}] {out.name} {out.stat().st_size} B sha256={s}")
        ok = shas[0] == shas[1]
        print(f"[result] {'PASS' if ok else 'FAIL'} — 两遍 sha256 {'一致' if ok else '不一致'}")
        if not ok:
            print("提示：检查页面内 Date.now/Math.random/网络字体/动画时钟，渲染前需冻结")
        return 0 if ok else 1
    finally:
        if args.keep:
            print(f"[keep] {tmp}")
        else:
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
