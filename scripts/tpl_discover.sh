#!/bin/bash
# W1-phase3: 探测 nexu-io/openmotion 仓库结构，定位 motion-134b4303 模板路径
# 走 GitHub API（tree 递归），不用 raw.githubusercontent（本机超时）
set -u
API="https://api.github.com/repos/nexu-io/openmotion/git/trees/main?recursive=1"
echo "=== fetching tree ==="
TREE=$(curl -sL --max-time 90 "$API")
if [ -z "$TREE" ]; then
  echo "TREE_EMPTY"
  exit 1
fi
echo "$TREE" | head -c 300
echo ""
echo "=== entries containing 134b4303 ==="
echo "$TREE" | grep -o '"path":"[^"]*134b4303[^"]*"' | head -60
echo "=== template-ish top dirs ==="
echo "$TREE" | grep -o '"path":"[^"/]*/[^"/]*"' | grep -iE 'template|motion|example|demo' | head -20
echo "=== top-level entries ==="
echo "$TREE" | grep -o '"path":"[^"/]*"' | head -40
