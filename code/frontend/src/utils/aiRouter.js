import axios from 'axios'

/**
 * AI 模型路由工具
 * 根据 aiModel 选择调用 Agnes 或豆包端点
 */

// 文本生成：豆包走 /api/ai/doubao/chat，Agnes 走原有端点
export async function aiChat(prompt, aiModel, agnesEndpoint, agnesPayload, timeout = 300000) {
  if (aiModel === 'doubao') {
    const resp = await axios.post('/api/ai/doubao/chat', { prompt, timeout: Math.round(timeout / 1000) }, { timeout: timeout + 30000 })
    return resp.data?.content || ''
  }
  // Agnes: 走原有端点
  const resp = await axios.post(agnesEndpoint, agnesPayload, { timeout })
  return resp.data?.content || ''
}

// 图片生成：豆包走 /api/ai/doubao/image，Agnes 走原有端点
export async function aiImage(prompt, aiModel, agnesEndpoint, agnesPayload, timeout = 300000) {
  if (aiModel === 'doubao') {
    const resp = await axios.post('/api/ai/doubao/image', { prompt }, { timeout })
    return resp.data // { url, localPath, model }
  }
  // Agnes: 走原有端点
  const resp = await axios.post(agnesEndpoint, agnesPayload, { timeout })
  return resp.data
}
