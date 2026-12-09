#!/bin/bash
# OpenMotion MCP 能力探测脚本（W1 工单第一步）
set -u
URL="https://apps.open-design.ai/mcp"
AUTH="Authorization: Bearer ${OPENMOTION_PAT:-}"
CT="Content-Type: application/json"
ACC="Accept: application/json, text/event-stream"

echo "=== [1] PAT 环境变量 ==="
if [ -n "${OPENMOTION_PAT:-}" ]; then echo "OPENMOTION_PAT: 已设置 (len=${#OPENMOTION_PAT})"; else echo "OPENMOTION_PAT: 未设置"; fi

echo ""
echo "=== [2] MCP initialize ==="
curl -s -o /tmp/omo_init.txt -w "HTTP %{http_code}\n" -X POST "$URL" \
  -H "$CT" -H "$ACC" -H "$AUTH" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"herdr-probe","version":"1.0"}}}' \
  --max-time 30
head -c 2000 /tmp/omo_init.txt; echo ""

echo ""
echo "=== [3] MCP notifications/initialized + tools/list ==="
curl -s -o /tmp/omo_tools.txt -w "HTTP %{http_code}\n" -X POST "$URL" \
  -H "$CT" -H "$ACC" -H "$AUTH" \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}' --max-time 15
curl -s -o /tmp/omo_tools.txt -w "HTTP %{http_code}\n" -X POST "$URL" \
  -H "$CT" -H "$ACC" -H "$AUTH" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}' \
  --max-time 30
head -c 6000 /tmp/omo_tools.txt; echo ""
