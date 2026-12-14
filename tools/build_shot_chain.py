#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按分镜结果批量建「帧图 → 视频」节点链并连线（画布上批量出片用）。

用法（需 PYTHONUTF8=1）：
  PYTHONUTF8=1 python tools/build_shot_chain.py --canvas 40
  PYTHONUTF8=1 python tools/build_shot_chain.py --canvas 40 --dry-run
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.request

BASE = os.environ.get("VW_BASE", "http://localhost:8081")


def http_json(url, payload=None, method="GET", timeout=900):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


_SEQ = [0]


def uid(prefix):
    """唯一 id：毫秒时间戳 + 自增序号（同一毫秒内也不重复）"""
    import time
    _SEQ[0] += 1
    return f"{prefix}{int(time.time() * 1000)}_{_SEQ[0]}"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--canvas", type=int, required=True)
    ap.add_argument("--video-model", default="magpie", help="magpie=星辰Xing-Video2.1 / doubao / qwen")
    ap.add_argument("--frame-model", default="doubao")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args(argv)

    base = f"{BASE}/api/canvas-projects/{args.canvas}"
    doc = http_json(base)
    graph = json.loads(doc["clipsData"]) if doc.get("clipsData") else {"nodes": [], "edges": []}
    nodes = graph.get("nodes") or []
    edges = graph.get("edges") or []

    sb = next((n for n in nodes if n.get("type") in ("storyboard", "director")), None)
    if not sb:
        print("没有分镜节点")
        return 1
    cast = next((n for n in nodes if n.get("type") == "cast"), None)
    shots = ((sb.get("data") or {}).get("outputs") or {}).get("shots") or []
    if not shots:
        print("分镜还没有产物（shots 为空），先生成分镜")
        return 1

    # 已有帧图/视频节点 → 先删掉旧的（它们绑的是旧分镜的镜序），再按新分镜重建
    old_ids = {n["id"] for n in nodes if n.get("type") in ("keyframe", "video")}
    if old_ids:
        nodes = [n for n in nodes if n["id"] not in old_ids]
        edges = [e for e in edges if e.get("source") not in old_ids and e.get("target") not in old_ids]
        print(f"清掉旧帧图/视频节点 {len(old_ids)} 个（含相关连线）")
    todo = list(enumerate(shots, 1))
    if not todo:
        print("没有镜头")
        return 0

    # 布局：分镜右侧，每镜一组（帧图在上，视频在下）
    base_x = (sb.get("position") or {}).get("x", 760) + 380
    base_y = (sb.get("position") or {}).get("y", 0)
    new_nodes, new_edges = [], []
    for i, s in todo:
        shot_id = s.get("id")
        dur = max(4, min(10, int(s.get("duration") or 6)))
        col = (i - 1) // 4
        row = (i - 1) % 4
        x = base_x + col * 320
        y = base_y + row * 260
        kf_id = uid("kf")
        vd_id = uid("vd")
        new_nodes.append({
            "id": kf_id, "type": "keyframe", "position": {"x": x, "y": y},
            "data": {"title": f"帧图 {i:02d} {s.get('name', '')}", "status": "idle",
                     "shotIndex": i, "shotId": shot_id, "size": "1024x576",
                     "model": args.frame_model, "prompt": s.get("prompt") or ""},
        })
        new_nodes.append({
            "id": vd_id, "type": "video", "position": {"x": x + 170, "y": y},
            "data": {"title": f"视频 {i:02d} {s.get('name', '')}", "status": "idle",
                     "shotIndex": i, "shotId": shot_id, "duration": dur,
                     "model": args.video_model, "prompt": s.get("prompt") or ""},
        })
        # 分镜 → 帧图（本镜）→ 视频（首帧）
        new_edges.append({"id": uid("e"), "source": sb["id"], "sourceHandle": "shots",
                          "target": kf_id, "targetHandle": "shot"})
        new_edges.append({"id": uid("e"), "source": sb["id"], "sourceHandle": "shots",
                          "target": vd_id, "targetHandle": "shot"})
        if cast:
            new_edges.append({"id": uid("e"), "source": cast["id"], "sourceHandle": "cast",
                              "target": kf_id, "targetHandle": "cast"})
            new_edges.append({"id": uid("e"), "source": cast["id"], "sourceHandle": "cast",
                              "target": vd_id, "targetHandle": "cast"})
        new_edges.append({"id": uid("e"), "source": kf_id, "sourceHandle": "image",
                          "target": vd_id, "targetHandle": "firstFrame"})

    if args.dry_run:
        print(f"[dry] 将建 {len(new_nodes)} 节点 / {len(new_edges)} 连线，覆盖 {len(todo)} 镜")
        for n in new_nodes[:6]:
            print("  ", n["id"], n["type"], n["data"]["title"])
        return 0

    graph["nodes"] = nodes + new_nodes
    graph["edges"] = edges + new_edges
    http_json(f"{base}/graph", graph, method="PUT")
    print(f"已建 {len(new_nodes)} 节点 / {len(new_edges)} 连线（{len(todo)} 镜）")
    print("帧图节点：", " ".join(n["id"] for n in new_nodes if n["type"] == "keyframe"))
    print("视频节点：", " ".join(n["id"] for n in new_nodes if n["type"] == "video"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
