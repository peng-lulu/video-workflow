#!/bin/bash
# W1-phase3: 从 nexu-io/openmotion 拉模板工程到本地库
# 用法: bash scripts/tpl_fetch.sh <templateId>...
# 步骤: GitHub tree API 定位模板目录 → jsdelivr 逐文件下载
# 不用 raw.githubusercontent（本机超时）
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="nexu-io/openmotion"
BRANCH="${TPL_BRANCH:-main}"
OUT_ROOT="D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow/assets/templates/openmotion"
IDS=("$@")
[ ${#IDS[@]} -eq 0 ] && IDS=("motion-134b4303")

TREE=$(curl -sL --max-time 120 "https://api.github.com/repos/$REPO/git/trees/$BRANCH?recursive=1")
if [ -z "$TREE" ] || echo "$TREE" | head -c 200 | grep -qi "message\|Not Found\|rate limit"; then
  echo "TREE_FETCH_FAILED"
  exit 1
fi
echo "$TREE" > "$SCRIPT_DIR/tpl_tree.json"
echo "tree bytes: $(wc -c < "$SCRIPT_DIR/tpl_tree.json")"

for id in "${IDS[@]}"; do
  DIR=""
  echo "=== [$id] matching paths ==="
  # 所有包含该模板 id 的路径，取共同父目录
  PATHS=$(grep -oE '"path": "[^"]*'"$id"'[^"]*"' "$SCRIPT_DIR/tpl_tree.json" | sed 's/"path": "//; s/"$//')
  if [ -z "$PATHS" ]; then
    echo "[$id] NOT_FOUND in repo tree"
    continue
  fi
  echo "$PATHS" | head -40
  # 共同父目录 = 第一条路径去掉最后一段
  FIRST=$(echo "$PATHS" | head -1)
  DIR=$(dirname "$FIRST")
  echo "[$id] template dir: $DIR"
  DEST="$OUT_ROOT/$id"
  mkdir -p "$DEST"
  COUNT=0
  while IFS= read -r p; do
    # 只下载模板目录内的文件
    case "$p" in "$DIR"/*)
      [ "$p" = "$DIR" ] && continue
      rel="${p#"$DIR"/}"
      [ -z "$rel" ] && continue
      url="https://fastly.jsdelivr.net/gh/$REPO@$BRANCH/$p"
      code=$(curl -sL --max-time 60 -w '%{http_code}' -o "$DEST/$rel" "$url")
      if [ "$code" != "200" ]; then
        echo "[$id] FAIL $code $p"
        rm -f "$DEST/$rel"
      else
        COUNT=$((COUNT+1))
      fi
    esac
  done <<EOF
$PATHS
EOF
  echo "[$id] downloaded $COUNT files into $DEST"
  find "$DEST" -type f | sort
done
