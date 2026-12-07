#!/bin/bash
# W1-phase3: 批量拉取 5-10 个模板工程到本地库 assets/templates/openmotion/
# 用法: bash scripts/tpl_batch.sh
# 显式映射 localId:repoDir，避免子目录匹配问题
# 拉取走 jsdelivr（不用 raw.githubusercontent，本机超时）
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="nexu-io/openmotion"
BRANCH="${TPL_BRANCH:-main}"
OUT_ROOT="D:/Knowlege/Knowlege/video-generate/06-平台项目/video-workflow/assets/templates/openmotion"

# localId:repoDir 映射（repoDir 是仓库中的模板目录）
MAPPINGS=(
  "motion-studies:examples/motion-studies"
  "brand-anthropic:examples/brand-studies/anthropic"
  "brand-stripe:examples/brand-studies/stripe"
  "card-twitter:library/design/templates/card-twitter"
  "card-xiaohongshu:library/design/templates/card-xiaohongshu"
  "product-launch:library/design/templates/html-ppt-product-launch"
  "data-report:library/design/templates/data-report"
)

TREE="$SCRIPT_DIR/tpl_tree.json"
if [ ! -f "$TREE" ]; then
  echo "tree not found, fetching..."
  curl -sL --max-time 120 "https://api.github.com/repos/$REPO/git/trees/$BRANCH?recursive=1" > "$TREE"
fi
echo "tree bytes: $(wc -c < "$TREE")"

for entry in "${MAPPINGS[@]}"; do
  id="${entry%%:*}"
  dir="${entry#*:}"
  echo "=== [$id] repo dir: $dir ==="

  # 从 tree 提取该目录下所有文件路径（JSON 中 "path": 后有空格）
  PATHS=$(grep -oE '"path": "[^"]*'"$dir"'[^"]*"' "$TREE" | sed 's/"path": "//; s/"$//' | grep "^$dir/" | sort)
  if [ -z "$PATHS" ]; then
    echo "[$id] NOT_FOUND in repo tree"
    continue
  fi

  DEST="$OUT_ROOT/$id"
  mkdir -p "$DEST"
  COUNT=0
  while IFS= read -r p; do
    rel="${p#"$dir"/}"
    [ -z "$rel" ] && continue
    url="https://fastly.jsdelivr.net/gh/$REPO@$BRANCH/$p"
    code=$(curl -sL --max-time 60 -w '%{http_code}' -o "$DEST/$rel" "$url")
    if [ "$code" != "200" ]; then
      echo "[$id] FAIL $code $p"
      rm -f "$DEST/$rel"
    else
      COUNT=$((COUNT+1))
    fi
  done <<EOF
$PATHS
EOF
  echo "[$id] downloaded $COUNT files"
  find "$DEST" -type f | sort
done

echo "=== batch done ==="
