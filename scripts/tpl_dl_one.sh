#!/bin/bash
# W1-phase3: 从 nexu-io/openmotion 经 jsdelivr 下载指定仓库路径（可行性分析用）
# 用法: bash scripts/tpl_dl_one.sh <repoPath> [<repoPath>...]
set -u
REPO="nexu-io/openmotion"
BRANCH="main"
BASE="https://fastly.jsdelivr.net/gh/$REPO@$BRANCH"
DEST="D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow/scripts/scratch"
mkdir -p "$DEST"
for p in "$@"; do
  out="$DEST/$(basename "$p")"
  code=$(curl -sL --max-time 60 -w '%{http_code}' -o "$out" "$BASE/$p")
  size=$(wc -c < "$out" 2>/dev/null || echo 0)
  echo "$code $p -> $out ($size bytes)"
done
