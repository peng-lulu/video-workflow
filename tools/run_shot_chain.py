#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""批量执行画布上的帧图/视频节点（按镜序，可断点续跑）。

用法（需 PYTHONUTF8=1）：
  PYTHONUTF8=1 python tools/run_shot_chain.py --canvas 40 --kind keyframe
  PYTHONUTF8=1 python tools/run_shot_chain.py --canvas 40 --kind video --only 1,2,3
  PYTHONUTF8=1 python tools/run_shot_chain.py --canvas 40 --kind both --sleep 5
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.request

BASE = os.environ.get("VW_BASE", "http://localhost:8081")


def http_json(url, payload=None, method="GET", timeout=1800):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--canvas", type=int, required=True)
    ap.add_argument("--kind", default="keyframe", choices=["keyframe", "video", "both"])
    ap.add_argument("--only", default="", help="逗号分隔的镜序，如 1,2")
    ap.add_argument("--sleep", type=float, default=3.0)
    ap.add_argument("--force", action="store_true", help="已有产物也重跑")
    args = ap.parse_args(argv)

    base = f"{BASE}/api/canvas-projects/{args.canvas}"
    doc = http_json(base)
    graph = json.loads(doc["clipsData"]) if doc.get("clipsData") else {"nodes": []}
    nodes = graph.get("nodes") or []
    only = {int(x) for x in args.only.split(",") if x.strip()}

    kinds = ["keyframe", "video"] if args.kind == "both" else [args.kind]
    ok = fail = skip = 0
    for kind in kinds:
        targets = [n for n in nodes if n.get("type") == kind]
        targets.sort(key=lambda n: (n.get("data") or {}).get("shotIndex") or 0)
        for n in targets:
            idx = (n.get("data") or {}).get("shotIndex") or 0
            if only and idx not in only:
                skip += 1
                continue
            outs = (n.get("data") or {}).get("outputs") or {}
            if outs.get("url") and not args.force:
                print(f"[skip] {kind}#{idx} 已有产物 {outs.get('url')}")
                skip += 1
                continue
            t0 = time.time()
            try:
                r = http_json(f"{base}/nodes/{n['id']}/run", {}, method="POST")
                if r.get("ok") is False:
                    print(f"[fail] {kind}#{idx} {(n.get('data') or {}).get('title','')}: {r.get('error')}")
                    fail += 1
                else:
                    o = r.get("outputs") or {}
                    print(f"[ok] {kind}#{idx} {(n.get('data') or {}).get('title','')} "
                          f"{o.get('url','')} ({time.time()-t0:.0f}s)")
                    ok += 1
            except Exception as e:
                print(f"[fail] {kind}#{idx} {n.get('id')}: {e}")
                fail += 1
            time.sleep(args.sleep)
    print(f"ok={ok} fail={fail} skip={skip}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
