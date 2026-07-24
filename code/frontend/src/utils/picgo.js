import axios from 'axios'

/**
 * 上传图片：优先 PicGo 图床（公网地址），失败则兜底到后端本地存储
 * @param {string} dataUri - base64 data URI (FileReader.readAsDataURL 的结果)
 * @returns {Promise<string>} 上传后的可访问 URL
 */
export async function uploadToPicGo(dataUri) {
  // 1. 优先走后端中转：后端把文件落盘后用「文件路径」方式调本机 PicGo Server。
  //    关键：PicGo Server 的 /upload 只认文件路径、不认 base64，浏览器拿不到本地路径，
  //    因此必须经后端中转（已验证路径方式可拿到 GitHub 图床 URL）。
  try {
    // dataUri -> File（multipart 上传到后端）
    const res = await fetch(dataUri)
    const blob = await res.blob()
    const ext = (blob.type.split('/')[1] || 'png').replace('+xml', '')
    const file = new File([blob], `upload.${ext}`, { type: blob.type })
    const formData = new FormData()
    formData.append('file', file)

    const resp = await axios.post('/api/image/upload-to-picgo', formData, { timeout: 60000 })
    if (resp.data?.url) {
      return resp.data.url
    }
    console.warn('[uploadToPicGo] 后端 PicGo 中转未返回 url，尝试本地兜底:', resp.data)
  } catch (e) {
    console.warn('[uploadToPicGo] 后端 PicGo 中转失败，尝试本地兜底:', e.message)
  }

  // 2. 兜底到后端 /api/image/upload（本地存储）
  return await uploadToBackend(dataUri)
}

/**
 * 上传图片到后端本地存储（media/uploads/）
 * @param {string} dataUri - base64 data URI
 * @returns {Promise<string>} 可访问的 URL（如 /media/uploads/xxx.png）
 */
async function uploadToBackend(dataUri) {
  const res = await fetch(dataUri)
  const blob = await res.blob()
  const ext = blob.type.split('/')[1] || 'png'
  const file = new File([blob], `upload.${ext}`, { type: blob.type })

  const formData = new FormData()
  formData.append('file', file)

  const resp = await axios.post('/api/image/upload', formData, {
    timeout: 60000,
  })
  if (resp.data?.url) {
    return resp.data.url
  }
  throw new Error('图片上传失败（PicGo 和后端均失败）: ' + JSON.stringify(resp.data))
}

/**
 * 读取 File 为 data URI
 */
export function readFileAsDataURI(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = reject
    reader.readAsDataURL(file)
  })
}
