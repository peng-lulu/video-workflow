#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""批量给画布 cast 台账的角色/场景/道具生成资产图（走 POST /api/ai/image/generate）。

用法（需 PYTHONUTF8=1）：
  PYTHONUTF8=1 python tools/gen_cast_cards.py --canvas 40 --kinds characters scenes props
  PYTHONUTF8=1 python tools/gen_cast_cards.py --canvas 40 --only CH01 SC01 --dry-run
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("VW_BASE", "http://localhost:8081")


def http_json(url, payload=None, method="GET", timeout=900):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def build_prompt(kind: str, item: dict, style: str) -> str:
    """与后端 AssetLedgerService.buildAssetPrompt 同构的兜底提示词（AI 提取失败时用）。"""
    name = item.get("name") or ""
    identity = (item.get("identity") or "").strip() or "待补（按剧情补：外观 / 材质 / 锚点）"
    appearance = (item.get("appearance") or "").strip()
    if kind == "characters":
        return (
            f"{name} 角色资产板：16:9 横版单张四格纯图板（面部特写 + 无脸正面 / 90°侧面 / 背面全身，"
            f"全图共 4 格，不设独立大图、不得出现第 5 格），50mm 等效无畸变。\n"
            f"【身份锚点】{identity}\n【外观】{appearance}\n"
            f"【图面纪律】单一面部锚点：全图只允许一张可辨识的脸且必须落在面部特写格；"
            f"其余三格无脸（无面部细节）、头部完整入画；三格全身完整到鞋（头顶至鞋）；"
            f"除图底声纹波形与 ≤8 词英文音色速览标签外零文字。\n"
            f"【风格】{style}，国潮3D卡通动画质感，皮克斯式夸张比例，暖色调\n"
            f"【负向约束】fifth panel, different face, duplicate front view, extra character, text watermark, mosaic, headless"
        )
    if kind == "scenes":
        return (
            f"{name} 场景资产图：16:9 五宫格场景拼接图（左 2/3 室内无剖面高角全景 + "
            f"右 1/3 纵向四格：正面 / 背面 / 左侧 / 右侧，全图共 5 格，不多不少），50mm 等效无畸变，统一摄影参数。\n"
            f"【空间锚点】{identity}\n【外观】{appearance}\n"
            f"【画面纪律】纯场景无人空镜，禁止人物 / 人影 / 动物入画；固定物方位与数量跨图一致，不得增删移位。\n"
            f"【风格】{style}，国潮3D卡通动画质感\n"
            f"【负向约束】person, human silhouette, animal, extra panel, warped perspective, text watermark"
        )
    return (
        f"{name} 道具设定图（左上角标注：{name}）：16:9 横版纯净单体静物图，全画幅仅此一件，"
        f"45° 轻俯或水平平拍居中。\n【身份锚点】{identity}\n【外观】{appearance}\n"
        f"【画面纪律】纯中性哑光单色背景；禁止人物、手、肢体、剪影；不拆分四宫格。\n"
        f"【风格】{style}，国潮3D卡通动画质感\n"
        f"【负向约束】human hand, person, silhouette, duplicate view, fifth panel, text watermark"
    )


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--canvas", type=int, required=True)
    ap.add_argument("--kinds", default="characters,scenes,props")
    ap.add_argument("--only", default="", help="逗号分隔的资产 id，如 CH01,SC01")
    ap.add_argument("--model", default="doubao")
    ap.add_argument("--size", default="1024x1024")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--sleep", type=float, default=2.0)
    args = ap.parse_args(argv)

    base = f"{BASE}/api/canvas-projects/{args.canvas}"
    doc = http_json(base)
    graph = json.loads(doc["clipsData"]) if doc.get("clipsData") else {}
    style = "国潮3D卡通动画"
    for n in graph.get("nodes") or []:
        if n.get("type") == "cast":
            d = n.get("data") or {}
            style = d.get("style") or style
            break

    only = {x for x in args.only.split(",") if x}
    kinds = [k for k in args.kinds.split(",") if k]
    done, failed, skipped = 0, 0, 0
    for n in graph.get("nodes") or []:
        if n.get("type") != "cast":
            continue
        d = n.get("data") or {}
        for kind in kinds:
            for it in d.get(kind) or []:
                iid = it.get("id") or ""
                if only and iid not in only:
                    skipped += 1
                    continue
                if it.get("cardUrl"):
                    skipped += 1
                    continue
                prompt = build_prompt(kind, it, style)
                if args.dry_run:
                    print(f"[dry] {kind}/{iid} {it.get('name')}\n{prompt[:200]}\n")
                    continue
                t0 = time.time()
                try:
                    r = http_json(f"{BASE}/api/ai/image/generate",
                                  {"prompt": prompt, "size": args.size, "model": args.model},
                                  method="POST")
                    url = r.get("url") or ""
                    if not url:
                        raise RuntimeError("no url")
                    it["cardUrl"] = url
                    done += 1
                    print(f"[ok] {kind}/{iid} {it.get('name')} {url} ({time.time()-t0:.0f}s)")
                except Exception as e:
                    failed += 1
                    print(f"[fail] {kind}/{iid} {it.get('name')}: {e}")
                time.sleep(args.sleep)
        if not args.dry_run:
            http_json(f"{base}/graph", graph, method="PUT")
            print("[saved] graph")
    print(f"done={done} failed={failed} skipped={skipped}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
