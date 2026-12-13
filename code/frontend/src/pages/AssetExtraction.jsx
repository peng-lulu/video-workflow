import { useState, useEffect, useRef } from 'react'
import { Sparkles, ChevronRight, Save, User, MapPin, Package, Shirt, Upload, RefreshCw, Film, Music, FileText, Edit3, Check, X as XIcon, RotateCw, Eye, Link as LinkIcon, Trash2 } from 'lucide-react'
import axios from 'axios'
import Lightbox from '../components/Lightbox'
import { useAiModel } from '../hooks/useAiModel'
import { uploadToPicGo, readFileAsDataURI } from '../utils/picgo'

// 4 类图像尺寸
const IMAGE_SIZE = {
  card: '768x1024',     // 3:4 角色卡（WORKFLOW.md 2a）
  board: '768x1024',    // 3:4 身份板（与角色卡同比例，i2i 人物不会被横向拉伸）
  scene: '1024x576',    // 16:9 场景图（WORKFLOW.md 3a）
  prop: '1024x576',     // 16:9 道具三视图（WORKFLOW.md 4a）
  costume: '1024x576',  // 16:9 服化道四格服装板（与道具同比例）
}

// AI 可能把数组字段返回为字符串，这里统一规范化为数组
// 兼容: ["a", "b"] | "a、b" | "a,b" | "a b" | "a\nb" | 单个值
function toArray(v) {
  if (Array.isArray(v)) return v.filter(x => x !== null && x !== undefined)
  if (v === null || v === undefined || v === '') return []
  if (typeof v === 'string') {
    return v.split(/[、,,;;\n\r\t]+/).map(s => s.trim()).filter(Boolean)
  }
  return [v]
}

function normalizeSoundPlan(sp) {
  if (!sp || typeof sp !== 'object') return null
  return {
    ambient: toArray(sp.ambient),
    actionFx: toArray(sp.actionFx),
    dialogueNote: typeof sp.dialogueNote === 'string' ? sp.dialogueNote : '',
    musicMood: typeof sp.musicMood === 'string' ? sp.musicMood : '',
    musicStyle: typeof sp.musicStyle === 'string' ? sp.musicStyle : '',
  }
}

// 将图片 URL 下载并转为 base64 data URI
// 解决后端服务器无法直接访问前端图片 URL（如 Agnes 平台内网地址）导致 i2i 降级为 t2i 的问题
async function urlToBase64(url) {
  const response = await fetch(url, { mode: 'cors', credentials: 'omit' })
  if (!response.ok) throw new Error(`下载图片失败: ${response.status}`)
  const blob = await response.blob()
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onloadend = () => resolve(reader.result)
    reader.onerror = reject
    reader.readAsDataURL(blob)
  })
}

export default function AssetExtraction({ currentProject, onNavigate, onSave }) {
  const { aiModel } = useAiModel()
  const [storyContent, setStoryContent] = useState('')
  const [assetsData, setAssetsData] = useState(null)
  // imageMap 数据结构：
  //   characters: { [name]: { card: {url, prompt}, board: {url, prompt} } }
  //   scenes:     { [name]: { url, prompt } }
  //   props:      { [name]: { url, prompt } }
  const [imageMap, setImageMap] = useState({ characters: {}, scenes: {}, props: {}, costumes: {} })
  const [loading, setLoading] = useState(false)
  const [genLoading, setGenLoading] = useState({}) // { `${type}:${name}:${slot}`: true }
  const fileInputRefs = useRef({})
  const [expandedPrompts, setExpandedPrompts] = useState({}) // { key: true } 展开状态
  const [editingPrompts, setEditingPrompts] = useState({})   // { key: "编辑中内容" }
  const [lightbox, setLightbox] = useState({ isOpen: false, src: '', alt: '' })
  const [pipeline, setPipeline] = useState({ active: false, phase: '', done: 0, total: 0, current: '' }) // 自动串联进度
  const autoRunRef = useRef(false) // 防止重复触发自动流程

  // 需求卡 → 视觉风格 token（Pavo 精髓：需求确认锁风格，素材/分镜/视频全链路锚定）
  const requirement = currentProject?.requirementData
    ? (() => { try { return JSON.parse(currentProject.requirementData) } catch { return null } })()
    : null
  const styleToken = requirement
    ? [requirement.visualStyle, requirement.supplementary].filter(Boolean).join('；')
    : ''
  const styleLine = styleToken
    ? `【全局视觉风格（强制锚定）】${styleToken}。所有材质/色调/光影/渲染手法必须服从此风格；严禁出现与该风格冲突的超写实CG/UE5/PBR 等描述。`
    : ''
  // 角色/道具设定板专用风格行：只取 visualStyle（风格类型），不拼 supplementary（运镜/特效/色调叙事）
  // 设定板是静态参考图，supplementary 中的"手持摄影""K线图动态""仰拍镜头"等描述会污染AI注意力
  const sheetStyleToken = requirement?.visualStyle || ''
  const styleLineForSheet = sheetStyleToken
    ? `【全局视觉风格（设定板适用）】${sheetStyleToken}。角色/道具的材质质感、渲染风格、配色基调服从此风格。`
    : ''

  // 恢复数据
  useEffect(() => {
    if (currentProject?.storyContent) {
      setStoryContent(currentProject.storyContent)
    }
    if (currentProject?.assetsData) {
      try {
        const parsed = JSON.parse(currentProject.assetsData)
        setAssetsData({
          characters: Array.isArray(parsed?.characters) ? parsed.characters : [],
          scenes: Array.isArray(parsed?.scenes) ? parsed.scenes : [],
          props: Array.isArray(parsed?.props) ? parsed.props : [],
          costumes: Array.isArray(parsed?.costumes) ? parsed.costumes : [],
          shotSequence: Array.isArray(parsed?.shotSequence) ? parsed.shotSequence : [],
          soundPlan: normalizeSoundPlan(parsed?.soundPlan),
        })
      } catch (e) { console.error('Failed to parse assets data:', e) }
    }
    if (currentProject?.imageData) {
      try {
        const parsed = JSON.parse(currentProject.imageData)
        setImageMap({
          characters: normalizeCharacterMap(parsed?.characters),
          scenes: normalizeSingleMap(parsed?.scenes),
          props: normalizeSingleMap(parsed?.props),
          costumes: normalizeSingleMap(parsed?.costumes),
        })
      } catch (e) { console.error('Failed to parse image data:', e) }
    }
  }, [currentProject])

  // 需求卡项目且后端尚未存过素材 → 进页面自动串联：提取 → 批量生成参考图
  // 需等恢复 effect 把 storyContent 填好后再触发（否则 extractAssets 会因剧本为空直接返回）
  useEffect(() => {
    if (autoRunRef.current) return
    if (requirement && !currentProject?.assetsData && storyContent.trim()) {
      autoRunRef.current = true
      runAutoPipeline()
    }
  }, [currentProject, storyContent])

  // 旧数据结构兼容
  const normalizeCharacterMap = (raw) => {
    if (!raw) return {}
    const out = {}
    Object.entries(raw).forEach(([k, v]) => {
      if (typeof v === 'string') {
        out[k] = { card: { url: v, prompt: null } }
      } else if (v && typeof v === 'object') {
        out[k] = {
          card: normalizeSlot(v.card),
          board: normalizeSlot(v.board),
        }
      }
    })
    return out
  }
  const normalizeSingleMap = (raw) => {
    if (!raw) return {}
    const out = {}
    Object.entries(raw).forEach(([k, v]) => {
      if (typeof v === 'string') out[k] = { url: v, prompt: null }
      else if (v && typeof v === 'object') {
        // 修复旧版 bug: scene/prop 可能被错误存为 {null: {url, prompt}} 格式，自动解包
        if (v[null] && typeof v[null] === 'object') {
          out[k] = normalizeSlot(v[null])
          return
        }
        // 兼容新结构: { prop: { url, prompt } } (嵌套) 和旧 {url, prompt} (扁平)
        const inner = (v.prop && typeof v.prop === 'object' && (v.prop.url || v.prop.prompt)) ? v.prop : v
        out[k] = normalizeSlot(inner)
      }
    })
    return out
  }
  const normalizeSlot = (v) => {
    if (!v) return null
    if (typeof v === 'string') return { url: v, prompt: null }
    return { url: v.url || null, prompt: v.prompt || null }
  }

  // 持久化 imageMap（只写 imageData，不触碰其他字段，避免覆盖刚提取的 assetsData/storyContent）
  const persistImageMap = async (nextMap) => {
    if (!currentProject) return
    try {
      await axios.put(`/api/projects/${currentProject.id}`, {
        imageData: JSON.stringify(nextMap),
      }, { timeout: 30000 })
    } catch (e) { console.error('Failed to persist image data:', e) }
  }

  // 1. 提取素材
  const extractAssets = async () => {
    if (!storyContent.trim()) { alert('请先输入故事内容'); return }
    setLoading(true)
    try {
      const response = await axios.post('/api/ai/assets/extract',
        { storyText: storyContent, style: styleToken || undefined, model: aiModel },
        { timeout: 300000 })
      let data
      // 兼容两种后端响应格式：
      //   格式A：{ content: "json_string" }  → 取 response.data.content 再 parse
      //   格式B：直接 { characters, scenes, props, ... } → 即 response.data 本身
      if (response.data.content) {
        const raw = response.data.content
        try { data = typeof raw === 'string' ? JSON.parse(raw) : raw }
        catch (parseErr) { console.error(parseErr, raw); throw new Error('AI 返回的格式无法解析，请重试') }
      } else if (response.data.characters || response.data.scenes || response.data.props) {
        data = response.data
      } else {
        throw new Error('AI 返回的素材数据为空')
      }
      const newAssets = {
        characters: Array.isArray(data?.characters) ? data.characters : [],
        scenes: Array.isArray(data?.scenes) ? data.scenes : [],
        props: Array.isArray(data?.props) ? data.props : [],
        costumes: Array.isArray(data?.costumes) ? data.costumes : [],
        shotSequence: Array.isArray(data?.shotSequence) ? data.shotSequence : [],
        soundPlan: normalizeSoundPlan(data?.soundPlan),
      }

      // 合并：保留原素材，新提取的追加到后面（模糊去重）
      const existing = assetsData || { characters: [], scenes: [], props: [], costumes: [], shotSequence: [], soundPlan: null }
      
      // 模糊去重：名字包含关系或高度相似视为重复
      const isSimilarName = (a, b) => {
        if (!a || !b) return false
        const na = a.replace(/[^\u4e00-\u9fa5a-zA-Z0-9]/g, '')
        const nb = b.replace(/[^\u4e00-\u9fa5a-zA-Z0-9]/g, '')
        if (!na || !nb) return false
        // 完全包含
        if (na.includes(nb) || nb.includes(na)) return true
        // 共同字符占比 > 60%
        const setA = new Set(na)
        const setB = new Set(nb)
        let common = 0
        setA.forEach(c => { if (setB.has(c)) common++ })
        const minLen = Math.min(setA.size, setB.size)
        return minLen > 0 && common / minLen > 0.6
      }
      
      const mergeSmart = (oldList, newList) => {
        const result = [...oldList]
        for (const item of newList) {
          const dup = result.find(x => isSimilarName(x.name, item.name))
          if (!dup) result.push(item)
        }
        return result
      }
      
      const merged = {
        characters: mergeSmart(existing.characters, newAssets.characters),
        scenes: mergeSmart(existing.scenes, newAssets.scenes),
        props: mergeSmart(existing.props, newAssets.props),
        costumes: mergeSmart(existing.costumes, newAssets.costumes),
        shotSequence: newAssets.shotSequence,  // 镜头序列用新的替换
        soundPlan: newAssets.soundPlan || existing.soundPlan,
      }

      setAssetsData(merged)

      // 智能迁移：重新提取后道具/场景名可能变化（"御批密折"→"密折"），把旧图片迁移到新名称
      const migratedImageMap = JSON.parse(JSON.stringify(imageMap)) // 深拷贝
      const migrateEntry = (type, oldKey, newKey) => {
        if (oldKey === newKey) return false
        const oldEntry = migratedImageMap[type]?.[oldKey]
        const newEntry = migratedImageMap[type]?.[newKey]
        if (!oldEntry) return false
        if (type === 'characters') {
          let changed = false
          if (oldEntry.card?.url && !newEntry?.card?.url) { migratedImageMap[type][newKey] = { ...newEntry, card: oldEntry.card }; changed = true }
          if (oldEntry.board?.url && !newEntry?.board?.url) { migratedImageMap[type][newKey] = { ...migratedImageMap[type][newKey], board: oldEntry.board }; changed = true }
          return changed
        } else {
          if (oldEntry.url && !newEntry?.url) { migratedImageMap[type][newKey] = oldEntry; return true }
        }
        return false
      }
      for (const type of ['scenes', 'props', 'costumes']) {
        const entries = merged[type] || []
        const oldKeys = Object.keys(migratedImageMap[type] || {})
        for (const entry of entries) {
          for (const oldKey of oldKeys) {
            if (oldKey !== entry.name && (oldKey.includes(entry.name) || entry.name.includes(oldKey))) {
              migrateEntry(type, oldKey, entry.name)
            }
          }
        }
      }
      setImageMap(migratedImageMap)
      persistImageMap(migratedImageMap)

      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, {
          assetsData: JSON.stringify(merged),
        }, { timeout: 30000 })
        // 同步更新 App 层的 currentProject，避免其他页面拿到旧数据
        if (onSave) onSave({ ...currentProject, assetsData: JSON.stringify(merged) })
      }
      return merged
    } catch (error) {
      console.error('Failed to extract assets:', error)
      const msg = error.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试或缩短故事长度'
        : (error.response?.data?.error || error.response?.data?.detail || error.message || '提取素材失败，请稍后重试')
      alert(msg)
      } finally {
        setLoading(false)
      }
    }

    // 1.5 重新提取素材（手动按钮）：只重建素材数据 + 用最新提示词模板刷新所有参考图的提示词文本，
    // 不直接生图。旧图 url 保留，用户可自行单张重画。
    // 关键：extractAssets 之后界面可能还在显示旧图的旧提示词，这里把每个 slot 的 prompt 改写为
    // 基于最新角色/场景/道具数据生成的提示词，使「重新提取」= 数据 + 提示词修复（图片不重画）。
    const handleReExtract = async () => {
      const merged = await extractAssets()
      if (!merged) return
      setImageMap(prev => {
        const next = { ...prev }
        const findIn = (type, name) => {
          if (type === 'characters') return merged.characters?.find(c => c.name === name)
          if (type === 'scenes') return merged.scenes?.find(s => s.name === name)
          if (type === 'props') return merged.props?.find(p => p.name === name)
          if (type === 'costumes') return merged.costumes?.find(p => p.name === name)
          return null
        }
        const refresh = (type, name, slot) => {
          const entry = next[type]?.[name]
          if (!entry) return
          const item = findIn(type, name)
          if (!item) return
          const newPrompt = buildPromptFor(type, slot, name, item)
          if (slot === 'card' || slot === 'board' || slot === 'card_transformed') {
            next[type] = { ...next[type], [name]: { ...entry, [slot]: { ...entry[slot], prompt: newPrompt } } }
          } else {
            next[type] = { ...next[type], [name]: { ...entry, prompt: newPrompt } }
          }
        }
        ;(merged.characters || []).forEach(c => {
          refresh('characters', c.name, 'card')
          refresh('characters', c.name, 'board')
          if (c.transformed && c.transformed !== '无' && typeof c.transformed === 'object') {
            refresh('characters', c.name, 'card_transformed')
          }
        })
        ;(merged.scenes || []).forEach(s => refresh('scenes', s.name, null))
        ;(merged.props || []).forEach(p => refresh('props', p.name, null))
        ;(merged.costumes || []).forEach(p => refresh('costumes', p.name, null))
        persistImageMap(next)
        return next
      })
    }

    // 2. 保存（手动）
  const saveAssets = async () => {
    if (!assetsData) return
    try {
      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, {
          ...currentProject,
          assetsData: JSON.stringify(assetsData),
          imageData: JSON.stringify(imageMap),
        }, { timeout: 30000 })
      }
      if (onSave) {
        onSave({ ...currentProject, assetsData: JSON.stringify(assetsData), imageData: JSON.stringify(imageMap) })
      }
      alert('保存成功')
    } catch (error) {
      console.error('Failed to save assets:', error)
      alert('保存失败')
    }
  }

  // 3. 生成图像（使用传入的 prompt 字符串）
  // 按 WORKFLOW.md：
  //   2a 角色卡    → t2i（agne 2.1）
  //   2b 身份板    → i2i @角色卡（agne 2.0）
  //   3a 场景图    → t2i
  //   4a 道具三视图 → t2i
  const generateImage = async (type, name, slot, item, customPrompt) => {
    if (!item) return
    const key = `${type}:${name}:${slot}`
    setGenLoading((s) => ({ ...s, [key]: true }))
    try {
      const prompt = customPrompt != null ? customPrompt : buildPromptFor(type, slot, name, item)
      const size = IMAGE_SIZE[slot] || '1024x1024'
      // 决定调用模式 + 参考图
      let mode = 't2i'
      let refImages = null
      if (type === 'characters' && slot === 'board') {
        // 身份板必须参考角色卡（图生图 @角色卡）
        const cardSlot = imageMap.characters?.[name]?.card
        if (cardSlot?.url) {
          mode = 'i2i'
          try {
            // 前端把角色卡图片转 base64 传给后端，避免后端服务器无法访问前端 URL
            refImages = [await urlToBase64(cardSlot.url)]
          } catch (downloadErr) {
            console.warn('角色卡图片转 base64 失败，尝试传 URL:', downloadErr)
            refImages = [cardSlot.url]
          }
        } else {
          alert('请先生成「角色卡」再生成「身份板」（身份板需要参考角色卡）')
          setGenLoading((s) => ({ ...s, [key]: false }))
          return
        }
      }
      const requestBody = { prompt, size, mode, model: aiModel }
      if (refImages) requestBody.refImages = refImages
      const response = await axios.post('/api/ai/image/generate', requestBody, { timeout: 300000 })
      const url = response.data?.url
      if (!url) throw new Error('未获取到图片 URL')
      const newSlot = { url, prompt }
      const nextMap = { ...imageMap, [type]: { ...imageMap[type], [name]: updateSlotInEntry(imageMap[type][name], slot, newSlot) } }
      setImageMap(nextMap)
      await persistImageMap(nextMap)
    } catch (e) {
      console.error('Generate image failed:', e)
      const msg = e.code === 'ECONNABORTED' ? '生成超时，请重试' : (e.response?.data?.error || e.response?.data?.detail || e.message || '生成失败')
      alert(`生成失败：${msg}`)
    }
    setGenLoading((s) => ({ ...s, [key]: false }))
  }

  // 4. 替换图片：上传本地图片到后端（media/uploads/）
  const replaceImage = async (type, name, slot, item) => {
    const key = `${type}:${name}:${slot}`
    const file = await pickFile(key)
    if (!file) return
    setGenLoading((s) => ({ ...s, [key]: true }))
    try {
      // 优先上传到 PicGo 图床（/picgo/upload 经 Vite 代理到本机 PicGo 服务 127.0.0.1:36677），
      // 失败再兜底到后端 /api/image/upload 本地存储。与分镜页关键帧上传逻辑保持一致。
      const dataUri = await readFileAsDataURI(file)
      const url = await uploadToPicGo(dataUri)
      if (!url) throw new Error('上传失败：未获取到图片 URL')
      const currentEntry = imageMap[type][name]
      const basePrompt = currentEntry?.[slot]?.prompt || buildPromptFor(type, slot, name, item)
      const newSlot = { url, prompt: basePrompt }
      const nextMap = { ...imageMap, [type]: { ...imageMap[type], [name]: updateSlotInEntry(imageMap[type][name], slot, newSlot) } }
      setImageMap(nextMap)
      await persistImageMap(nextMap)
    } catch (e) {
      console.error('Replace image failed:', e)
      const msg = e.code === 'ECONNABORTED' ? '上传超时，请重试' : (e.message || '替换失败')
      alert(`替换失败：${msg}`)
    }
    setGenLoading((s) => ({ ...s, [key]: false }))
  }

  // 4b. 通过 URL 替换图片
  const replaceImageByUrl = async (type, name, slot, item) => {
    const url = window.prompt('请输入图片 URL 地址：')
    if (!url || !url.trim()) return
    const trimmedUrl = url.trim()
    // 验证 URL 格式
    try { new URL(trimmedUrl) } catch { alert('URL 格式不正确'); return }
    const key = `${type}:${name}:${slot}`
    setGenLoading((s) => ({ ...s, [key]: true }))
    try {
      const currentEntry = imageMap[type][name]
      const basePrompt = currentEntry?.[slot]?.prompt || buildPromptFor(type, slot, name, item)
      const newSlot = { url: trimmedUrl, prompt: basePrompt }
      const nextMap = { ...imageMap, [type]: { ...imageMap[type], [name]: updateSlotInEntry(imageMap[type][name], slot, newSlot) } }
      setImageMap(nextMap)
      await persistImageMap(nextMap)
      console.log('[replaceImageByUrl] URL set:', trimmedUrl)
    } catch (e) {
      console.error('Replace image by URL failed:', e)
      alert(`替换失败：${e.message || ''}`)
    }
    setGenLoading((s) => ({ ...s, [key]: false }))
  }

  const deleteAsset = async (type, name) => {
    if (!window.confirm(`确定删除「${name}」吗？删除后无法恢复。`)) return
    try {
      const nextAssets = { ...assetsData }
      nextAssets[type] = nextAssets[type].filter(x => x.name !== name)
      setAssetsData(nextAssets)
      
      const nextImageMap = { ...imageMap }
      delete nextImageMap[type]?.[name]
      setImageMap(nextImageMap)
      
      await axios.put(`/api/projects/${currentProject.id}`, {
        assetsData: JSON.stringify(nextAssets),
        imageData: JSON.stringify(nextImageMap),
      }, { timeout: 30000 })
      console.log('[deleteAsset] deleted:', type, name)
    } catch (e) {
      console.error('Delete asset failed:', e)
      alert('删除失败')
    }
  }

  // 5. 保存编辑过的提示词
  const savePrompt = (type, name, slot, newPrompt) => {
    const currentEntry = imageMap[type][name]
    const oldSlot = currentEntry?.[slot] || { url: null, prompt: null }
    const newSlot = { ...oldSlot, prompt: newPrompt }
    const nextMap = { ...imageMap, [type]: { ...imageMap[type], [name]: updateSlotInEntry(currentEntry, slot, newSlot) } }
    setImageMap(nextMap)
    persistImageMap(nextMap)
  }

  // ===== 自动串联：提取 → 批量生成全部参考图（需求卡项目进页面自动跑）=====
  const applySlot = (type, name, slot, newSlot) => {
    setImageMap(prev => {
      const next = { ...prev, [type]: { ...prev[type], [name]: updateSlotInEntry(prev[type]?.[name], slot, newSlot) } }
      persistImageMap(next) // 幂等，StrictMode 双调用无害
      return next
    })
  }
  const genImageFor = async (type, name, slot, item, explicitCardUrl) => {
    const key = `${type}:${name}:${slot}`
    setGenLoading(s => ({ ...s, [key]: true }))
    try {
      const prompt = buildPromptFor(type, slot, name, item)
      const size = IMAGE_SIZE[slot] || '1024x1024'
      let mode = 't2i', refImages = null
      if (type === 'characters' && slot === 'board') {
        const cardUrl = explicitCardUrl || imageMap.characters?.[name]?.card?.url
        if (!cardUrl) throw new Error('请先生成角色卡')
        mode = 'i2i'
        try { refImages = [await urlToBase64(cardUrl)] } catch { refImages = [cardUrl] }
      }
      const body = { prompt, size, mode, model: aiModel }
      if (refImages) body.refImages = refImages
      const resp = await axios.post('/api/ai/image/generate', body, { timeout: 300000 })
      const url = resp.data?.url
      if (!url) throw new Error('未获取到图片 URL')
      applySlot(type, name, slot, { url, prompt })
      return url
    } finally {
      setGenLoading(s => ({ ...s, [key]: false }))
    }
  }
  const generateAllFromAssets = async (assets) => {
    const chars = assets?.characters || []
    const scenes = assets?.scenes || []
    const props = assets?.props || []
    const costumes = assets?.costumes || []
    const transformedChars = chars.filter(c => c.transformed && c.transformed !== '无' && typeof c.transformed === 'object')
    const total = chars.length * 2 + transformedChars.length + scenes.length + props.length + costumes.length
    if (total === 0) return
    let done = 0
    setPipeline(p => ({ ...p, phase: '生成参考图', total, done: 0, current: '' }))
    // 1) 角色卡（t2i）
    const cardUrls = {}
    for (const c of chars) {
      setPipeline(p => ({ ...p, current: `角色卡：${c.name}` }))
      cardUrls[c.name] = await genImageFor('characters', c.name, 'card', c)
      done++; setPipeline(p => ({ ...p, done }))
    }
    // 1b) 变形后角色卡（t2i，仅有 transformed 数据的角色）
    for (const c of transformedChars) {
      setPipeline(p => ({ ...p, current: `变形后角色卡：${c.name}` }))
      await genImageFor('characters', c.name, 'card_transformed', c)
      done++; setPipeline(p => ({ ...p, done }))
    }
    // 2) 身份板（i2i @角色卡）
    for (const c of chars) {
      setPipeline(p => ({ ...p, current: `身份板：${c.name}` }))
      await genImageFor('characters', c.name, 'board', c, cardUrls[c.name])
      done++; setPipeline(p => ({ ...p, done }))
    }
    // 3) 场景图 + 道具图（t2i，串行避免限流）
    const singles = [
      ...scenes.map(s => ['scenes', s.name, null, s]),
      ...props.map(p => ['props', p.name, null, p]),
      ...costumes.map(p => ['costumes', p.name, null, p]),
    ]
    const singleLabels = { scenes: '场景图', props: '道具图', costumes: '服化道图' }
    for (const [type, name, slot, item] of singles) {
      setPipeline(p => ({ ...p, current: `${singleLabels[type] || '素材图'}：${name}` }))
      await genImageFor(type, name, slot, item)
      done++; setPipeline(p => ({ ...p, done }))
    }
  }
  const runAutoPipeline = async () => {
    if (!requirement || assetsData) return
    setPipeline({ active: true, phase: '提取素材', done: 0, total: 1, current: 'AI 解析角色 / 场景 / 道具…' })
    try {
      const merged = await extractAssets()
      if (!merged) { setPipeline({ active: false }); return }
      await generateAllFromAssets(merged)
    } catch (e) {
      console.error('[runAutoPipeline] failed', e)
    } finally {
      setPipeline({ active: false })
    }
  }

  // 更新 entry（characters 多 slot，scenes/props 单 slot）
  const updateSlotInEntry = (entry, slot, newSlot) => {
    // scenes/props: 整个 entry 就是一个 slot（无 card/board 之分）
    if (slot === 'card' || slot === 'board' || slot === 'card_transformed') {
      if (!entry) return { [slot]: newSlot }
      return { ...entry, [slot]: newSlot }
    }
    return newSlot
  }

  const getSlot = (entry, slot) => {
    if (!entry) return null
    if (slot === 'card' || slot === 'board' || slot === 'card_transformed') return entry[slot] || null
    return entry  // scene/prop 整个 entry 就是 slot
  }

  // 提示词模板（按 WORKFLOW.md 2.1 / 2.2 / 1.3 / 1.4 编写）
  const buildPromptFor = (type, slot, name, item) => {
    if (!item) return ''
    if (type === 'characters') {
      if (slot === 'card') return buildCharacterCardPrompt(name, item)
      if (slot === 'card_transformed') return buildTransformedCardPrompt(name, item)
      if (slot === 'board') return buildIdentityBoardPrompt(name, item)
    }
    if (type === 'scenes') return buildScenePrompt(name, item)
    if (type === 'props') return buildPropPrompt(name, item)
    if (type === 'costumes') return buildCostumePrompt(name, item)
    return ''
  }

  // 辅助：过滤空值后用指定分隔符连接
  const join = (items, sep = ' · ') => items.filter((x) => x != null && x !== false && String(x).trim() !== '').map((x) => String(x).trim()).join(sep)
  // 辅助：判断是否为空
  const isEmpty = (v) => v == null || String(v).trim() === ''
  // 辅助：从对象中取第一个非空值
  const firstVal = (...vals) => vals.find((v) => !isEmpty(v))
  // 辅助：单行字段——非空才返回
  const lineIf = (k, v) => !isEmpty(v) ? `【${k}】${v}` : null
  // 辅助：把若干行用换行拼接，过滤空行
  const lines = (...rows) => rows.filter((x) => x != null && x !== '').join('\n')

  // 兜底：基于角色推断通用气质词
  const fallbackVibe = (c) => {
    const role = (c?.role || '').toLowerCase()
    if (role.includes('主角')) return '坚毅果敢，沉稳内敛，锋芒内敛'
    if (role.includes('反派')) return '阴沉凌厉，心机深沉，危险迷人'
    if (role.includes('配')) return '鲜活立体，性格鲜明，令人印象深刻'
    return '气质独特，形象鲜明，令人过目难忘'
  }

  // 兜底：补全角色缺失字段（AI偶尔留空时给合理默认值）
  const fillCharDefaults = (c) => {
    const isFemale = (c.gender || '').includes('女')
    const isMale = (c.gender || '').includes('男')
    return {
      ...c,
      ageRange: firstVal(c.ageRange, '青年约20岁'),
      bodyType: firstVal(c.bodyType, isFemale ? '高挑纤细' : isMale ? '挺拔修长' : '匀称'),
      faceShape: firstVal(c.faceShape, isFemale ? '鹅蛋脸' : '棱角分明'),
      features: firstVal(c.features, isFemale ? '丹凤眼,柳叶眉,高鼻梁,薄唇' : '剑眉星目,高鼻薄唇,棱角分明'),
      skinColor: firstVal(c.skinColor, '白皙'),
      hairColor: firstVal(c.hairColor, '乌黑'),
      hairstyle: firstVal(c.hairstyle, isFemale ? '及腰长发,半束半散' : '及腰长发,高束马尾'),
      hairAccessory: firstVal(c.hairAccessory, isFemale ? '白玉簪' : '黑玉发冠'),
      costumeMaterial: firstVal(c.costumeMaterial, '丝绸'),
      accessory: firstVal(c.accessory, '无'),
      footwear: firstVal(c.footwear, isFemale ? '黑皮长靴' : '黑皮长靴'),
      darkSide: firstVal(c.darkSide, '暂未揭示'),
    }
  }

  // 角色卡 prompt：严格按 WORKFLOW.md 2a 模板，逐字段填入，空值用 fallback 补齐
  const buildCharacterCardPrompt = (name, c) => {
    const ch = fillCharDefaults(c)
    const vibe = firstVal(ch.vibe, ch.personality, fallbackVibe(ch))
    const linesList = [
      (styleLineForSheet || '【画面类型】3D次世代角色设定图，电影级CG质感，超写实渲染，Unreal Engine 5风格，PBR物理材质，全局光照，体积光，柔和暖调自然光，8K超高清'),
      '【镜头】全身参考 + 3 视角（正面/侧面/背面）水平排列，规整排版，角色设定板风格',
      '【构图】9:16竖版，下方附带面部表情特写和服装细节特写',
      lineIf('基础信息', join([ch.gender, ch.ageRange, ch.role])),
      lineIf('角色背景', ch.darkSide !== '暂未揭示' ? ch.darkSide : null),
      lineIf('脸部特征', join([ch.faceShape && '脸型' + ch.faceShape, ch.features, ch.skinColor && '肤色' + ch.skinColor])),
      lineIf('发型与发饰', join([ch.hairstyle, ch.hairColor && ch.hairColor + '发色', ch.hairAccessory && '发饰' + ch.hairAccessory])),
      lineIf('服装设计', join([ch.costume, ch.costumeColor && '配色' + ch.costumeColor, ch.costumeMaterial && '材质' + ch.costumeMaterial])),
      lineIf('体型', ch.bodyType),
      lineIf('配饰', ch.accessory !== '无' ? ch.accessory : null),
      lineIf('鞋履', ch.footwear),
      lineIf('气质与状态', vibe),
      lineIf('暗面设定', ch.darkSide),
      // 设定板背景：正向描述干净背景，不引用任何特定风格元素
      (styleLineForSheet
        ? '【背景】纯色简洁背景（中性灰），均匀柔光，无环境元素、无杂物、无特效粒子，角色主体清晰突出于纯色之上。（角色设定板专用背景，不继承场景镜头的背景/氛围设定）'
        : '【风格词】cinematic character design, clean solid background, multiple views, concept art, clean face, fair skin, natural look, masterpiece, best quality'),
      `【角色名】${name}（${ch.role || '角色'}）`,
    ].filter(x => x != null && x.trim() !== '')
    // 保底：如果所有字段都被过滤了（AI截断导致全部空），至少保留基础框架
    if (linesList.length === 0) {
      return lines(
        '【画面类型】3D次世代角色设定图，电影级CG质感，超写实渲染，Unreal Engine 5风格，PBR物理材质，全局光照，体积光，柔和暖调自然光，8K超高清',
        '【镜头】全身参考 + 3 视角（正面/侧面/背面）水平排列，规整排版，角色设定板风格',
        '【构图】9:16竖版，下方附带面部表情特写和服装细节特写',
        '【角色名】' + name,
        '【风格词】cinematic character design, multiple views, concept art, clean face, fair skin, natural look, masterpiece, best quality'
      )
    }
    return linesList.join('\n')
  }

  // 变形后角色卡 prompt：当角色有 transformed 字段时，生成第二张设定板（觉醒/崛起/换装后状态）
  const buildTransformedCardPrompt = (name, c) => {
    const ch = fillCharDefaults(c)
    const t = c.transformed
    if (!t || t === '无' || typeof t !== 'object') return ''
    const transformedCostume = t.costume || ch.costume
    const transformedHairstyle = t.hairstyle || ch.hairstyle
    const transformedVibe = t.vibe || ch.vibe
    const transformedFeatures = t.features || ch.features
    const trigger = t.trigger || ''

    const linesList = [
      (styleLineForSheet || '【画面类型】3D次世代角色设定图，电影级CG质感，超写实渲染，8K超高清'),
      '【镜头】全身参考 + 3 视角（正面/侧面/背面）水平排列，规整排版，角色设定板风格',
      '【构图】9:16竖版，下方附带面部表情特写和服装细节特写',
      lineIf('基础信息', join([ch.gender, ch.ageRange, ch.role, '（变形后状态）'])),
      trigger ? `【变化触发】${trigger}` : null,
      lineIf('脸部特征', join([ch.faceShape && '脸型' + ch.faceShape, transformedFeatures, ch.skinColor && '肤色' + ch.skinColor])),
      lineIf('发型与发饰', join([transformedHairstyle, ch.hairColor && ch.hairColor + '发色', ch.hairAccessory && ch.hairAccessory !== '无' ? '发饰' + ch.hairAccessory : null])),
      lineIf('服装设计', transformedCostume),
      lineIf('体型', ch.bodyType),
      lineIf('配饰', ch.accessory !== '无' ? ch.accessory : null),
      lineIf('鞋履', ch.footwear),
      lineIf('气质与状态', transformedVibe),
      (styleLineForSheet
        ? '【背景】纯色简洁背景（中性灰），均匀柔光，无环境元素、无杂物、无特效粒子，角色主体清晰突出于纯色之上。（角色设定板专用背景，不继承场景镜头的背景/氛围设定）'
        : '【风格词】cinematic character design, clean solid background, multiple views, concept art, masterpiece, best quality'),
      `【角色名】${name}·变形后（${ch.role || '角色'}）`,
    ].filter(x => x != null && x.trim() !== '')
    return linesList.join('\n')
  }
  // 必须配合 i2i 模式 + @角色卡参考图
  // 关键约束：16:9 横向构图，单一角色不应被拉宽——必须用"小主体+多研究+大量留白"
  const buildIdentityBoardPrompt = (name, c) => {
    const role = c.role || '角色'
    const vibe = firstVal(c.vibe, c.personality, '气质鲜明')
    const signature = firstVal(c.signature, c.accessory, '形象识别度高')
    return lines(
      // ===== 信号层：声明 16:9 横向身份板 =====
      (styleLineForSheet || '创建一张艺术性的 16:9 横向电影级角色身份板（horizontal cinematic character identity board）。'),
      '',
      // ===== 16:9 防变形硬性约束（关键）=====
      '【16:9 防变形硬性约束】',
      '画面比例严格保持 16:9 横向（wide horizontal）。',
      '人物绝对不能被横向拉宽 / 压扁 / 变形。',
      '人物主体在画面中的高度占比控制在 35%–45%（不要占满高度），其余画面用于研究和留白。',
      '人物采用站姿或近站姿（不要 100% 全身大特写），整体保持正确的人体比例与解剖结构。',
      'no horizontal stretching, no body squashing, no wide-body distortion, anatomically correct proportions',
      '',
      // ===== 参考层 =====
      '【参考】',
      '使用参考图像 [@character_card.png]（由 i2i 模式传入，prompt 内不重复描述角色外观细节）',
      '纯白色 / 柔和的米白色背景，均匀柔光，无环境元素。（身份板专用背景，不继承场景镜头的背景/氛围设定）',
      `姓名：${name}`,
      '无环境、无道具、无标志、无水印。',
      '',
      // ===== 设计方向 =====
      '【设计方向】',
      '不要创建标准的角色参考表。',
      '创建一张电影般的身份板，感觉像是高端动画工作室的角色研究与艺术书布局的结合。',
      '布局应不对称、优雅且视觉上令人难忘。',
      '使用大片留白、多样化的图像比例和有意的不平衡。',
      '避免网格、蓝图设计、目录布局和重复的转场展示。',
      '整体感觉像是一页电影概念艺术书（concept art book spread）。',
      '',
      // ===== 布局规则 =====
      '【布局规则】',
      '不要重叠任何角色图像。',
      '每个视角必须有清晰的分离和呼吸空间。',
      '保持所有身体、肖像、轮廓和细节研究的视觉区分。',
      '无裁剪面部、无隐藏肢体、无堆叠人物、无合并姿势。',
      '主体放置在画面左 1/3 或右 1/3（不要绝对居中）。',
      '',
      // ===== 主要构图（强化多研究，少单一全身）=====
      '【主要构图】',
      '主体：放置一个中等大小的英雄近站姿视角（knees-up or three-quarter view），',
      '略微偏离中心（off-center）作为视觉锚点，高度不超过画面的 45%。',
      '周围：以干净的间距排列较小的辅助研究（每个占画面 8–15% 高度）：',
      '- 三个表情研究（中性、专注、情绪化）',
      '- 三个姿态剪影（黑色或单色剪影）',
      '- 2 个动态姿势研究（战斗 / 行动 / 戏剧姿势）',
      '- 1 个服装/细节特写（手部或面部细节）',
      '- 1 个背面视角小图',
      '每个研究都必须保持正确的人体比例，单独看都是一个干净的站立研究。',
      '',
      // ===== 身份锁定 =====
      '【身份锁定】',
      '在所有视角中保持严格的身份一致性：',
      '相同面部、相同面部比例、相同发型、相同服装、相同身体比例、相同姿势语言、相同视觉个性。',
      '不要变脸、不要换装、不要改变发型、不要变形。',
      '',
      // ===== 面部干净度 =====
      '【面部干净度硬性要求】',
      '人物面部必须干净、白皙、清透、自然。',
      '不要烟熏妆、黑眼圈、脸部墨迹、脏污、变形、模糊。',
      'Clean face, fair skin, natural look, no dark circles, no smudges, no distortion.',
      '',
      // ===== 有用参考细节 =====
      '【有用参考细节】',
      '使角色便于未来的图像和视频生成：',
      '清晰的面部形状、清晰的发型轮廓、清晰的服装轮廓、清晰的身体形状、清晰的手部、清晰的姿势、清晰的表情范围。',
      '',
      // ===== 艺术性部分 =====
      '【艺术性部分】',
      '包含小轮廓研究区域（黑色剪影）。',
      '包含小表情研究区域（细微情感变化）。',
      '包含小细节研究区域（面部/头发/服装关键特征）。',
      '',
      // ===== 文本设计 =====
      '【文本设计】',
      '添加一个时尚的角色 ID 块（小型，不抢戏）。',
      '保持简约、大胆且艺术导向。',
      '仅使用：名称、角色、核心情绪、视觉标志。',
      '仅在有帮助的地方使用小型手写风格标签。',
      '',
      // ===== 风格 =====
      '【风格】',
      'horizontal 16:9 wide cinematic identity board, concept art book spread, minimal, high-end,',
      'studio lighting on white background, off-center subject, generous negative space,',
      'multiple supporting studies around main figure, no full-body filling frame, no stretching.',
      '',
      // ===== 变量锚点 =====
      '【变量】',
      `姓名：${name}`,
      `角色：${role}`,
      `核心情绪：${vibe}`,
      `视觉标志：${signature}`,
      '',
      // ===== 负面提示（强化）=====
      '【负面提示】',
      '不要脏脸、不要变形、不要模糊、不要多余文字、不要水印、不要复杂背景。',
      '不要全身填满画面、不要横向拉宽、不要把人物做成 4:3 标准全身。',
      'NOT dirty face, NOT deformed, NOT blurry, NOT extra text, NOT watermark, NOT complex background,',
      'NOT horizontal stretching, NOT wide-body distortion, NOT full-body filling frame.',
    )
  }

  // 场景图 prompt：严格按 WORKFLOW.md 3a 模板，逐字段填入
  const buildScenePrompt = (name, s) => {
    // 场景风格行：只取 visualStyle 第一个分句（核心风格词），避免运镜/角色/特效描述污染
    const sceneStyleCore = (requirement?.visualStyle || '').split(/[；;。，,]/)[0].trim()
    const sceneStyleLine = sceneStyleCore
      ? `【全局视觉风格】${sceneStyleCore}。材质/色调/光影/渲染手法服从此风格。`
      : ''
    return lines(
      (sceneStyleLine || '【画面类型】电影感场景环境图，纯环境，超写实渲染，体积光，8K超高清'),
      '【镜头】16:9横版广角，自然光氛围',
      `【场景】${name}（${s.type || '场景'}）`,
      '【环境要求】纯环境图，画面中无任何人物/角色/生物；保持完整场景氛围、光影与层次；本图作为后续视频分镜的背景底。',
      lineIf('时间与天气', join([s.time, s.weather])),
      lineIf('季节', s.season),
      lineIf('场景细节', join([s.coreElements, s.layout])),
      lineIf('光影', join([s.lightDirection, s.ambient])),
      lineIf('色调', s.colorTone),
      lineIf('视觉风格', s.styleKeywords),
    )
  }

  // 道具图 prompt：严格按 WORKFLOW.md 4a 模板，逐字段填入
  const buildPropPrompt = (name, p) => {
    return lines(
      (styleLineForSheet || '【画面类型】道具三视图设定图，16:9横版构图，正面|侧面|背面三视图水平排列，纯白/纯灰背景'),
      '【镜头】平视特写，干净棚拍',
      `【道具名称】${name}`,
      lineIf('道具类型', p.type),
      '【三视图布局】正面视图 | 侧面45度视图 | 背面视图，三视图水平排列，间距均匀，背景统一。',
      lineIf('整体造型', p.shape),
      lineIf('材质', p.material),
      lineIf('配色', p.colorScheme),
      lineIf('纹理图案', p.pattern),
      lineIf('显著细节', p.signatureDetail),
      lineIf('持有关系', p.ownerRelation),
      (styleLineForSheet ? '【风格】道具的材质/造型/配色服从全局视觉风格。（道具设定图专用，不继承场景镜头的背景/氛围设定）' : '【风格】电影级质感，PBR材质，超写实渲染，写实风格'),
      '【背景】纯灰色影棚背景，均匀柔光，画面仅含道具本体，无环境元素、无人物、无文字。',
    )
  }

  // 服化道图 prompt：后端已返回可直接出图的四格服装板提示词（item.prompt），
  // 优先直接使用；仅在缺失时用身份/外观字段兜底拼装。
  const buildCostumePrompt = (name, cs) => {
    if (!cs) return ''
    if (!isEmpty(cs.prompt)) return cs.prompt
    return lines(
      (styleLineForSheet || '【画面类型】四格服装设定图，16:9横版构图，正面|侧面|背面服装三视图 + 细节特写水平排列'),
      '【镜头】平视全身，干净棚拍',
      `【服化道名称】${name}`,
      lineIf('身份/所属', cs.identity),
      lineIf('外观描述', cs.appearance),
      '【四格布局】正面视图 | 侧面45度视图 | 背面视图 | 面料细节特写，四格均匀排列，背景统一。',
      (styleLineForSheet ? '【风格】服化道的材质/造型/配色服从全局视觉风格。（服化道设定图专用，不继承场景镜头的背景/氛围设定）' : '【风格】电影级质感，超写实渲染，写实风格'),
      '【背景】纯灰色影棚背景，均匀柔光，画面仅含服装本体，无环境元素、无人物、无文字。',
    )
  }

  // 文件选择
  const pickFile = (key) => {
    return new Promise((resolve) => {
      let input = fileInputRefs.current[key]
      if (!input) {
        input = document.createElement('input')
        input.type = 'file'
        input.accept = 'image/*'
        input.style.display = 'none'
        input.onchange = (e) => {
          const f = e.target.files?.[0] || null
          input.value = ''
          resolve(f)
        }
        document.body.appendChild(input)
        fileInputRefs.current[key] = input
      }
      input.click()
    })
  }

  const readAsDataURI = (file) => new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = (e) => resolve(e.target.result)
    reader.onerror = reject
    reader.readAsDataURL(file)
  })

  // 提示词展开/编辑
  const togglePrompt = (key) => setExpandedPrompts((s) => ({ ...s, [key]: !s[key] }))
  const startEdit = (key, current) => setEditingPrompts((s) => ({ ...s, [key]: current }))
  const cancelEdit = (key) => setEditingPrompts((s) => { const n = { ...s }; delete n[key]; return n })
  const commitEdit = (type, name, slot) => {
    const key = `${type}:${name}:${slot}`
    const text = editingPrompts[key]
    if (text != null) {
      savePrompt(type, name, slot, text)
    }
    cancelEdit(key)
  }
  const getEditingText = (type, name, slot) => {
    const key = `${type}:${name}:${slot}`
    return editingPrompts[key] !== undefined ? editingPrompts[key] : getCurrentPrompt(type, name, slot)
  }
  const getCurrentPrompt = (type, name, slot) => {
    const entry = imageMap[type][name]
    const slotData = getSlot(entry, slot)
    if (slotData?.prompt) return slotData.prompt
    const item = findItem(type, name)
    return buildPromptFor(type, slot, name, item)
  }
  const findItem = (type, name) => {
    if (type === 'characters') return assetsData?.characters?.find((c) => c.name === name)
    if (type === 'scenes') return assetsData?.scenes?.find((s) => s.name === name)
    if (type === 'props') return assetsData?.props?.find((p) => p.name === name)
    if (type === 'costumes') return assetsData?.costumes?.find((p) => p.name === name)
    return null
  }

  // 渲染：单个图像槽（角色卡/身份板/场景/道具通用）
  // 9:16 用 3/4 竖版，其它（16:9）用 16/9 横版
  const renderImageSlot = (type, name, slot, item, slotLabel) => {
    const key = `${type}:${name}:${slot}`
    const entry = imageMap[type][name]
    const slotData = getSlot(entry, slot)
    const img = slotData?.url
    const isGen = !!genLoading[key]
    const isExpanded = !!expandedPrompts[key]
    const isEditing = editingPrompts[key] !== undefined
    // 当前显示的 prompt：编辑中用编辑内容，否则用保存的（没有则用默认新模板）
    const defaultNewPrompt = buildPromptFor(type, slot, name, item)
    const currentPrompt = isEditing ? editingPrompts[key] : (slotData?.prompt || defaultNewPrompt)
    const aspectClass = 'aspect-[3/4]'
    // 把当前 prompt 重置为最新默认模板
    const handleReset = () => {
      setEditingPrompts((s) => ({ ...s, [key]: defaultNewPrompt }))
    }

    return (
      <div className="rounded-xl bg-bg-elevated border border-border-default overflow-hidden">
        {/* 图像区域 */}
        <div className={`${aspectClass} bg-bg-page relative flex items-center justify-center border-b border-border-default cursor-pointer group`} onClick={() => img && setLightbox({ isOpen: true, src: img, alt: name })}>
          {img ? (
            <>
              <img src={img} alt={name} className="w-full h-full object-contain" referrerPolicy="no-referrer" />
              <div className="absolute inset-0 bg-black/30 opacity-0 group-hover:opacity-100 transition-opacity flex items-center justify-center">
                <div className="w-10 h-10 rounded-full bg-white/90 flex items-center justify-center">
                  <Eye className="w-5 h-5 text-bg-page" />
                </div>
              </div>
            </>
          ) : (
            <div className="flex flex-col items-center justify-center text-text-muted">
              {type === 'characters' ? <User className="w-10 h-10 mb-2" /> : type === 'scenes' ? <MapPin className="w-10 h-10 mb-2" /> : type === 'costumes' ? <Shirt className="w-10 h-10 mb-2" /> : <Package className="w-10 h-10 mb-2" />}
              <span className="text-xs">暂无图像</span>
            </div>
          )}
          {isGen && (
            <div className="absolute inset-0 bg-black/60 flex items-center justify-center">
              <div className="w-8 h-8 border-4 border-primary border-t-transparent rounded-full animate-spin" />
            </div>
          )}
          <div className="absolute top-2 left-2 px-2 py-0.5 rounded bg-black/60 text-white text-[10px] font-medium">
            {slotLabel}
          </div>
        </div>

        {/* 操作按钮 */}
        <div className="p-2 flex items-center gap-2 border-b border-border-default">
          {img ? (
            <>
              <button onClick={() => generateImage(type, name, slot, item)} disabled={isGen}
                className="flex-1 h-7 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50">
                <RefreshCw className={`w-3 h-3 ${isGen ? 'animate-spin' : ''}`} />重新生成
              </button>
              <button onClick={() => replaceImage(type, name, slot, item)} disabled={isGen}
                className="flex-1 h-7 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary disabled:opacity-50">
                <Upload className="w-3 h-3" />替换图片
              </button>
              <button onClick={() => replaceImageByUrl(type, name, slot, item)} disabled={isGen}
                className="h-7 px-2 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary disabled:opacity-50" title="输入图片URL">
                <LinkIcon className="w-3 h-3" />
              </button>
            </>
          ) : (
            <>
              <button onClick={() => generateImage(type, name, slot, item)} disabled={isGen}
                className="flex-1 h-7 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:opacity-90 disabled:opacity-50">
                <Sparkles className="w-3 h-3" />{isGen ? '生成中...' : '生成图像'}
              </button>
              <button onClick={() => replaceImage(type, name, slot, item)} disabled={isGen}
                className="h-7 px-2 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary disabled:opacity-50" title="上传本地图片">
                <Upload className="w-3 h-3" />
              </button>
              <button onClick={() => replaceImageByUrl(type, name, slot, item)} disabled={isGen}
                className="h-7 px-2 rounded-md text-xs font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary disabled:opacity-50" title="输入图片URL">
                <LinkIcon className="w-3 h-3" />
              </button>
            </>
          )}
        </div>

        {/* 提示词区域（可折叠/可编辑） */}
        <div className="p-2">
          <button onClick={() => togglePrompt(key)}
            className="w-full flex items-center justify-between text-[11px] text-text-secondary hover:text-text-primary transition-colors py-1">
            <span className="flex items-center gap-1">
              <FileText className="w-3 h-3" />
              {isExpanded ? '收起提示词' : '查看/编辑提示词'}
            </span>
            <span className="text-text-muted text-[10px]">{isExpanded ? '▲' : '▼'}</span>
          </button>
          {isExpanded && (
            <div className="mt-2 space-y-2">
              <textarea
                value={currentPrompt}
                onChange={(e) => isEditing ? setEditingPrompts((s) => ({ ...s, [key]: e.target.value })) : null}
                onFocus={() => { if (!isEditing) startEdit(key, currentPrompt) }}
                readOnly={!isEditing}
                className={`w-full text-[11px] leading-relaxed p-2 rounded-md border border-border-default bg-bg-page text-text-primary resize-y ${isEditing ? 'min-h-[120px]' : 'min-h-[60px] cursor-pointer'}`}
              />
              <div className="flex items-center gap-1.5">
                {isEditing ? (
                  <>
                    <button onClick={() => commitEdit(type, name, slot)}
                      className="flex-1 h-7 rounded-md text-[11px] font-medium flex items-center justify-center gap-1 bg-primary text-text-inverse hover:bg-primary-hover">
                      <Check className="w-3 h-3" />保存提示词
                    </button>
                    <button onClick={() => cancelEdit(key)}
                      className="flex-1 h-7 rounded-md text-[11px] font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary">
                      <XIcon className="w-3 h-3" />取消
                    </button>
                  </>
                ) : (
                  <>
                    <button onClick={() => startEdit(key, currentPrompt)}
                      className="flex-1 h-7 rounded-md text-[11px] font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary">
                      <Edit3 className="w-3 h-3" />编辑提示词
                    </button>
                    <button
                      onClick={handleReset}
                      title="用最新默认模板替换当前提示词（不自动保存，需配合「用此提示词重新生图」生效）"
                      className="flex-1 h-7 rounded-md text-[11px] font-medium flex items-center justify-center gap-1 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-primary"
                    >
                      <RotateCw className="w-3 h-3" />重置
                    </button>
                  </>
                )}
                <button onClick={() => generateImage(type, name, slot, item, isEditing ? editingPrompts[key] : currentPrompt)}
                  disabled={isGen}
                  className="flex-1 h-7 rounded-md text-[11px] font-medium flex items-center justify-center gap-1 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:opacity-90 disabled:opacity-50">
                  <Sparkles className="w-3 h-3" />{isGen ? '生成中...' : '用此提示词重新生图'}
                </button>
              </div>
            </div>
          )}
        </div>
      </div>
    )
  }

  // 角色卡：双图（角色卡 + 身份板）+ 文字素材卡
  const renderCharacter = (c, idx) => {
    // 渲染时用 fillCharDefaults 补齐空字段，确保 19 项全部可见且有合理默认值
    const ch = fillCharDefaults(c)
    return (
      <div key={idx} className="rounded-xl bg-bg-surface border border-border-default overflow-hidden">
        <div className="px-4 pt-4 pb-2 flex items-center justify-between border-b border-border-default">
          <div className="flex items-center gap-2">
            <User className="w-4 h-4 text-primary" />
            <h3 className="font-semibold text-text-primary">{ch.name}</h3>
            {ch.role && <span className="px-1.5 py-0.5 rounded bg-primary/15 text-primary text-[10px]">{ch.role}</span>}
          </div>
          <button onClick={() => deleteAsset('characters', ch.name)}
            className="p-1 rounded hover:bg-red-500/15 text-text-muted hover:text-red-500 transition-colors"
            title="删除角色">
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        </div>

        {/* 音色描述（跨镜头一致性约束，voiceRef 为空时不显示） */}
        {!isEmpty(ch.voiceRef) && (
          <div className="px-4 py-1.5 text-[11px] text-text-secondary border-b border-border-default leading-relaxed">
            🎙 音色：{ch.voiceRef}
          </div>
        )}

        {/* 双图/三图区域（有变形数据时显示第三张） */}
        <div className={`p-3 grid gap-3 ${c.transformed && c.transformed !== '无' && typeof c.transformed === 'object' ? 'grid-cols-3' : 'grid-cols-2'}`}>
          {renderImageSlot('characters', ch.name, 'card', ch, '角色卡')}
          {renderImageSlot('characters', ch.name, 'board', ch, '身份板')}
          {c.transformed && c.transformed !== '无' && typeof c.transformed === 'object' &&
            renderImageSlot('characters', ch.name, 'card_transformed', ch, '变形后')}
        </div>

        {/* 文字素材卡（按 WORKFLOW.md 1.2 19 字段），空字段用默认值补齐显示 */}
        <details className="px-4 pb-3 text-xs">
          <summary className="cursor-pointer text-text-secondary hover:text-text-primary py-1 select-none">查看角色字段（19 项）</summary>
          <div className="mt-2 space-y-2">
            <Row k="角色类型" v={ch.role} />
            <Row k="性别" v={ch.gender} />
            <Row k="年龄" v={ch.ageRange} />
            <Row k="体型" v={ch.bodyType} />
            <Row k="脸型" v={ch.faceShape} />
            <Paragraph k="五官" v={ch.features} />
            <Row k="肤色" v={ch.skinColor} />
            <Row k="发色" v={ch.hairColor} />
            <Row k="发型" v={ch.hairstyle} />
            <Row k="发饰" v={ch.hairAccessory} />
            <Paragraph k="服装款式" v={ch.costume} />
            <Row k="服装配色" v={ch.costumeColor} />
            <Row k="服装材质" v={ch.costumeMaterial} />
            <Paragraph k="配饰" v={ch.accessory} />
            <Row k="鞋履" v={ch.footwear} />
            <Row k="气质" v={ch.vibe} />
            <Row k="标志" v={ch.signature} />
            <Row k="暗面" v={ch.darkSide} highlight />
            {/* 旧字段兼容：appearance / personality / identity */}
            {ch.appearance && <Paragraph k="外貌（旧）" v={ch.appearance} />}
            {ch.personality && !ch.vibe && <Paragraph k="性格（旧）" v={ch.personality} />}
            {ch.identity && <Paragraph k="身份（旧）" v={ch.identity} />}
          </div>
        </details>
      </div>
    )
  }

  // 场景卡：单图 + 文字
  const renderScene = (s, idx) => (
    <div key={idx} className="rounded-xl bg-bg-surface border border-border-default overflow-hidden">
      <div className="px-4 pt-4 pb-2 flex items-center justify-between border-b border-border-default">
        <div className="flex items-center gap-2">
          <MapPin className="w-4 h-4 text-[#8b5cf6]" />
          <h3 className="font-semibold text-text-primary">{s.name}</h3>
        </div>
        <button onClick={() => deleteAsset('scenes', s.name)}
          className="p-1 rounded hover:bg-red-500/15 text-text-muted hover:text-red-500 transition-colors"
          title="删除场景">
          <Trash2 className="w-3.5 h-3.5" />
        </button>
      </div>
      <div className="p-3">
        {renderImageSlot('scenes', s.name, 'scene', s, '场景图')}
      </div>
      <details className="px-4 pb-3 text-xs">
        <summary className="cursor-pointer text-text-secondary hover:text-text-primary py-1 select-none">查看场景字段（11 项）</summary>
        <div className="mt-2 space-y-2">
          <Row k="类型" v={s.type} />
          <Row k="时间" v={s.time} />
          <Row k="天气" v={s.weather} />
          <Row k="季节" v={s.season} />
          <Paragraph k="核心元素" v={s.coreElements} />
          <Paragraph k="空间布局" v={s.layout} />
          <Row k="主光" v={s.lightDirection} />
          <Paragraph k="环境光" v={s.ambient} />
          <Row k="色调" v={s.colorTone} />
          <Row k="风格词" v={s.styleKeywords} />
          {/* 旧字段兼容 */}
          {s.atmosphere && <Paragraph k="氛围（旧）" v={s.atmosphere} />}
          {s.visualElements && <Paragraph k="视觉元素（旧）" v={s.visualElements} />}
        </div>
      </details>
    </div>
  )

  // 道具卡：单图 + 文字
  const renderProp = (p, idx) => (
    <div key={idx} className="rounded-xl bg-bg-surface border border-border-default overflow-hidden">
      <div className="px-4 pt-4 pb-2 flex items-center justify-between border-b border-border-default">
        <div className="flex items-center gap-2">
          <Package className="w-4 h-4 text-[#ec4899]" />
          <h3 className="font-semibold text-text-primary">{p.name}</h3>
        </div>
        <div className="flex items-center gap-1">
          {p.type && <span className="px-1.5 py-0.5 rounded bg-[#ec4899]/15 text-[#ec4899] text-[10px]">{p.type}</span>}
          <button onClick={() => deleteAsset('props', p.name)}
            className="p-1 rounded hover:bg-red-500/15 text-text-muted hover:text-red-500 transition-colors"
            title="删除道具">
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>
      <div className="p-3">
        {renderImageSlot('props', p.name, 'prop', p, '道具图')}
      </div>
      <details className="px-4 pb-3 text-xs">
        <summary className="cursor-pointer text-text-secondary hover:text-text-primary py-1 select-none">查看道具字段（8 项）</summary>
        <div className="mt-2 space-y-2">
          <Row k="类型" v={p.type} />
          <Paragraph k="整体造型" v={p.shape} />
          <Row k="材质" v={p.material} />
          <Row k="配色" v={p.colorScheme} />
          <Row k="纹理" v={p.pattern} />
          <Paragraph k="显著细节" v={p.signatureDetail} />
          <Row k="持有" v={p.ownerRelation} />
          {/* 旧字段兼容 */}
          {p.description && <Paragraph k="描述（旧）" v={p.description} />}
        </div>
      </details>
    </div>
  )

  // 服化道卡：单图 + 文字（结构与道具一致，配色用青色系）
  const renderCostume = (cs, idx) => (
    <div key={idx} className="rounded-xl bg-bg-surface border border-border-default overflow-hidden">
      <div className="px-4 pt-4 pb-2 flex items-center justify-between border-b border-border-default">
        <div className="flex items-center gap-2">
          <Shirt className="w-4 h-4 text-[#14b8a6]" />
          <h3 className="font-semibold text-text-primary">{cs.name}</h3>
        </div>
        <div className="flex items-center gap-1">
          {cs.id && <span className="px-1.5 py-0.5 rounded bg-[#14b8a6]/15 text-[#14b8a6] text-[10px]">{cs.id}</span>}
          <button onClick={() => deleteAsset('costumes', cs.name)}
            className="p-1 rounded hover:bg-red-500/15 text-text-muted hover:text-red-500 transition-colors"
            title="删除服化道">
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>
      <div className="p-3">
        {renderImageSlot('costumes', cs.name, 'costume', cs, '服化道图')}
      </div>
      <details className="px-4 pb-3 text-xs">
        <summary className="cursor-pointer text-text-secondary hover:text-text-primary py-1 select-none">查看服化道字段</summary>
        <div className="mt-2 space-y-2">
          <Row k="编号" v={cs.id} />
          <Row k="身份" v={cs.identity} />
          <Paragraph k="外观" v={cs.appearance} />
          <Paragraph k="提示词" v={cs.prompt} />
        </div>
      </details>
    </div>
  )

  // 镜头序列草案
  const renderShotSequence = () => {
    if (!assetsData?.shotSequence || assetsData.shotSequence.length === 0) return null
    return (
      <div className="p-6 rounded-xl bg-bg-surface border border-border-default">
        <h2 className="text-lg font-semibold text-text-primary mb-4 flex items-center gap-2">
          <Film className="w-5 h-5 text-primary" />镜头序列草案
          <span className="text-xs text-text-muted font-normal">({assetsData.shotSequence.length} 镜)</span>
        </h2>
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead>
              <tr className="border-b border-border-default text-text-muted text-xs">
                <th className="text-left py-2 px-2 whitespace-nowrap">编号</th>
                <th className="text-left py-2 px-2 whitespace-nowrap">剧情段落</th>
                <th className="text-left py-2 px-2 whitespace-nowrap">景别</th>
                <th className="text-left py-2 px-2 whitespace-nowrap">机位</th>
                <th className="text-left py-2 px-2">核心动作/情绪</th>
                <th className="text-left py-2 px-2 whitespace-nowrap">备注</th>
              </tr>
            </thead>
            <tbody>
              {assetsData.shotSequence.map((shot, idx) => (
                <tr key={idx} className="border-b border-border-default last:border-0">
                  <td className="py-2 px-2 text-primary font-medium whitespace-nowrap">{shot.frameId}</td>
                  <td className="py-2 px-2 text-text-secondary whitespace-nowrap">{shot.storyBeat}</td>
                  <td className="py-2 px-2 text-text-secondary whitespace-nowrap">{shot.shotSize}</td>
                  <td className="py-2 px-2 text-text-secondary whitespace-nowrap">{shot.cameraAngle}</td>
                  <td className="py-2 px-2 text-text-primary">{shot.coreAction}</td>
                  <td className="py-2 px-2 text-text-muted">{shot.note}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    )
  }

  // 声音规划卡
  const renderSoundPlan = () => {
    const sp = assetsData?.soundPlan
    if (!sp) return null
    const ambient = toArray(sp.ambient)
    const actionFx = toArray(sp.actionFx)
    return (
      <div className="p-6 rounded-xl bg-bg-surface border border-border-default">
        <h2 className="text-lg font-semibold text-text-primary mb-4 flex items-center gap-2">
          <Music className="w-5 h-5 text-[#f59e0b]" />声音规划卡
        </h2>
        <div className="grid grid-cols-1 md:grid-cols-2 gap-4 text-sm">
          <div>
            <label className="block text-xs text-text-muted mb-1.5">环境音</label>
            <div className="flex flex-wrap gap-1.5">
              {ambient.length > 0 ? ambient.map((s, i) => (
                <span key={i} className="px-2 py-1 rounded bg-bg-elevated text-text-secondary text-xs">{s}</span>
              )) : <span className="text-text-muted text-xs">未规划</span>}
            </div>
          </div>
          <div>
            <label className="block text-xs text-text-muted mb-1.5">动作音效</label>
            <div className="flex flex-wrap gap-1.5">
              {actionFx.length > 0 ? actionFx.map((s, i) => (
                <span key={i} className="px-2 py-1 rounded bg-bg-elevated text-text-secondary text-xs">{s}</span>
              )) : <span className="text-text-muted text-xs">未规划</span>}
            </div>
          </div>
          <div className="md:col-span-2">
            <label className="block text-xs text-text-muted mb-1.5">对白/旁白要点</label>
            <p className="text-text-primary text-sm leading-relaxed">{sp.dialogueNote || '（未规划）'}</p>
          </div>
          <div>
            <label className="block text-xs text-text-muted mb-1.5">配乐情绪</label>
            <p className="text-text-primary">{sp.musicMood || '（未规划）'}</p>
          </div>
          <div>
            <label className="block text-xs text-text-muted mb-1.5">配乐风格</label>
            <p className="text-text-primary">{sp.musicStyle || '（未规划）'}</p>
          </div>
        </div>
      </div>
    )
  }

  if (!storyContent) {
    return (
      <div className="min-h-screen pt-16 bg-bg-page">
        <div className="max-w-4xl mx-auto px-4 lg:px-8 py-16">
          <div className="text-center">
            <FileText className="w-16 h-16 text-text-muted mx-auto mb-4" />
            <h2 className="text-2xl font-bold text-text-primary mb-2">暂无故事内容</h2>
            <p className="text-text-secondary mb-6">请先在故事创作页面生成或输入故事内容</p>
            <button onClick={() => onNavigate('story')}
              className="px-6 py-3 rounded-xl font-semibold bg-primary text-text-inverse hover:bg-primary-hover transition-colors">
              前往故事创作
            </button>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        <div className="flex flex-col lg:flex-row gap-6">
          {/* 左侧操作面板 */}
          <div className="lg:w-72 flex-shrink-0">
            <div className="sticky top-20">
              <h1 className="text-xl font-bold text-text-primary mb-1">素材提取</h1>
              <div className="flex items-center gap-2 mb-4">
                <p className="text-xs text-text-secondary">AI智能解析，生成视觉/听觉素材清单</p>
              </div>

              <div className="p-4 rounded-xl bg-bg-surface border border-border-default mb-3">
                <h2 className="text-sm font-semibold text-text-primary mb-2 flex items-center gap-1.5">
                  <Sparkles className="w-4 h-4 text-primary" />文字素材提取
                </h2>
                <p className="text-xs text-text-secondary mb-3 line-clamp-4 leading-relaxed">{storyContent}</p>
                <button onClick={handleReExtract} disabled={loading}
                  className="w-full px-4 py-2.5 rounded-lg text-sm font-semibold flex items-center justify-center gap-1.5 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:opacity-90 disabled:opacity-50">
                  <Sparkles className="w-4 h-4" />
                  {loading ? 'AI分析中...' : (assetsData ? '重新提取素材' : '提取素材')}
                </button>
              </div>

              {assetsData && (
                <div className="p-4 rounded-xl bg-bg-surface border border-border-default mb-3">
                  <button onClick={async () => {
                    if (!window.confirm('重新生成全部参考图？将按顺序覆盖现有图片（角色卡→身份板→场景/道具/服化道），耗时较长。')) return
                    setPipeline({ active: true, phase: '生成参考图', done: 0, total: 0, current: '' })
                    try { await generateAllFromAssets(assetsData) } catch (e) { alert('生成失败：' + (e.message || '')) } finally { setPipeline({ active: false }) }
                  }}
                    className="w-full px-4 py-2.5 rounded-lg text-sm font-semibold flex items-center justify-center gap-1.5 bg-[#8b5cf6] text-white hover:opacity-90">
                    <RefreshCw className="w-4 h-4" />重新生成全部参考图
                  </button>
                </div>
              )}

              {assetsData && (
                <div className="p-4 rounded-xl bg-bg-surface border border-border-default mb-3">
                  <h2 className="text-sm font-semibold text-text-primary mb-2">当前已提取</h2>
                  <div className="space-y-1.5 text-xs">
                    <Stat k="角色卡" v={assetsData.characters?.length || 0} color="text-primary" />
                    <Stat k="场景卡" v={assetsData.scenes?.length || 0} color="text-[#8b5cf6]" />
                    <Stat k="道具卡" v={assetsData.props?.length || 0} color="text-[#ec4899]" />
                    <Stat k="服化道" v={assetsData.costumes?.length || 0} color="text-[#14b8a6]" />
                    <Stat k="镜头序列" v={assetsData.shotSequence?.length || 0} color="text-text-primary" />
                  </div>
                </div>
              )}

              <div className="p-3 rounded-xl bg-bg-surface border border-border-default">
                <button onClick={() => onNavigate('workspace')}
                  className="w-full px-3 py-2 rounded-lg text-xs font-medium text-text-secondary hover:text-text-primary hover:bg-bg-elevated transition-colors">
                  返回工作台
                </button>
              </div>
            </div>
          </div>

          {/* 右侧素材展示 */}
          <div className="flex-1 min-w-0 space-y-6">
            {pipeline.active ? (
              <div className="p-10 rounded-xl bg-bg-surface border border-border-default">
                <div className="flex items-center gap-3 mb-4">
                  <RefreshCw className={`w-5 h-5 text-primary ${pipeline.phase ? 'animate-spin' : ''}`} />
                  <div>
                    <h3 className="text-lg font-semibold text-text-primary">{pipeline.phase || '智能生成中…'}</h3>
                    {pipeline.total > 0 && (
                      <p className="text-xs text-text-secondary mt-0.5">已完成 {pipeline.done} / {pipeline.total}{pipeline.current ? ` · ${pipeline.current}` : ''}</p>
                    )}
                  </div>
                </div>
                {pipeline.total > 0 && (
                  <div className="w-full h-2 rounded-full bg-bg-elevated overflow-hidden">
                    <div className="h-full bg-primary transition-all duration-300" style={{ width: `${Math.round((pipeline.done / pipeline.total) * 100)}%` }} />
                  </div>
                )}
                <p className="text-xs text-text-muted mt-3">AI 正在按需求卡视觉风格（{styleToken ? styleToken.slice(0, 24) + (styleToken.length > 24 ? '…' : '') : '默认'}）自动生成参考图，请勿关闭页面</p>
              </div>
            ) : !assetsData ? (
              <div className="p-16 rounded-xl bg-bg-surface border border-border-default text-center">
                <Sparkles className="w-16 h-16 text-text-muted mx-auto mb-4" />
                <h3 className="text-lg font-semibold text-text-primary mb-2">点击「提取素材」开始</h3>
                <p className="text-sm text-text-secondary">AI 将按 WORKFLOW.md 规范提取角色/场景/道具/服化道/镜头/声音素材</p>
              </div>
            ) : (
              <>
                {assetsData.characters && assetsData.characters.length > 0 && (
                  <section>
                    <div className="flex items-center justify-between mb-3">
                      <h2 className="text-base font-semibold text-text-primary flex items-center gap-2">
                        <User className="w-4 h-4 text-primary" />角色素材卡
                        <span className="text-xs text-text-muted font-normal">({assetsData.characters.length} · 每角色 角色卡+身份板)</span>
                      </h2>
                    </div>
                    <div className="space-y-4">
                      {assetsData.characters.map((c, i) => renderCharacter(c, i))}
                    </div>
                    {/* 重复角色检测：仅当名字完全相同、或互为别名时才提示（role 相同不等于重复，双主角/双反派是正常设定） */}
                    {(() => {
                      const chars = assetsData.characters || []
                      const alerts = []
                      // 1. 完全同名检测
                      const nameGroups = {}
                      chars.forEach(c => {
                        const n = (c.name || '').trim()
                        if (!n) return
                        if (!nameGroups[n]) nameGroups[n] = []
                        nameGroups[n].push(c)
                      })
                      Object.entries(nameGroups).forEach(([name, group]) => {
                        if (group.length > 1) {
                          alerts.push(`「${name}」出现 ${group.length} 次，存在同名重复角色，建议删除多余的并保留一个`)
                        }
                      })
                      // 2. 别名互指检测：A 的 aliases 包含 B 的名字，或 B 的 aliases 包含 A 的名字
                      for (let i = 0; i < chars.length; i++) {
                        for (let j = i + 1; j < chars.length; j++) {
                          const a = chars[i], b = chars[j]
                          if (a.name === b.name) continue // 已由同名检测处理
                          const aAliases = String(a.aliases || a.alias || '').split(/[,，、\s]+/).filter(Boolean)
                          const bAliases = String(b.aliases || b.alias || '').split(/[,，、\s]+/).filter(Boolean)
                          if (aAliases.includes(b.name) || bAliases.includes(a.name)) {
                            alerts.push(`「${a.name}」和「${b.name}」互为别名，可能是同一人，建议合并`)
                          }
                        }
                      }
                      return alerts.length > 0 ? (
                        <div className="mt-3 px-3 py-2 rounded-lg bg-yellow-500/10 border border-yellow-500/20 text-xs text-yellow-600 leading-relaxed">
                          ⚠ {alerts.join('；')}
                        </div>
                      ) : null
                    })()}
                  </section>
                )}

                {assetsData.scenes && assetsData.scenes.length > 0 && (
                  <section>
                    <div className="flex items-center justify-between mb-3">
                      <h2 className="text-base font-semibold text-text-primary flex items-center gap-2">
                        <MapPin className="w-4 h-4 text-[#8b5cf6]" />场景素材卡
                        <span className="text-xs text-text-muted font-normal">({assetsData.scenes.length})</span>
                      </h2>
                    </div>
                    <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                      {assetsData.scenes.map((s, i) => renderScene(s, i))}
                    </div>
                  </section>
                )}

                {assetsData.props && assetsData.props.length > 0 && (
                  <section>
                    <div className="flex items-center justify-between mb-3">
                      <h2 className="text-base font-semibold text-text-primary flex items-center gap-2">
                        <Package className="w-4 h-4 text-[#ec4899]" />道具素材卡
                        <span className="text-xs text-text-muted font-normal">({assetsData.props.length})</span>
                      </h2>
                    </div>
                    <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                      {assetsData.props.map((p, i) => renderProp(p, i))}
                    </div>
                  </section>
                )}

                {assetsData.costumes && assetsData.costumes.length > 0 && (
                  <section>
                    <div className="flex items-center justify-between mb-3">
                      <h2 className="text-base font-semibold text-text-primary flex items-center gap-2">
                        <Shirt className="w-4 h-4 text-[#14b8a6]" />服化道素材卡
                        <span className="text-xs text-text-muted font-normal">({assetsData.costumes.length})</span>
                      </h2>
                    </div>
                    <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                      {assetsData.costumes.map((cs, i) => renderCostume(cs, i))}
                    </div>
                  </section>
                )}

                {renderShotSequence()}
                {renderSoundPlan()}

                <div className="flex items-center justify-end gap-3 pt-4">
                  <button onClick={saveAssets}
                    className="px-4 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-primary-muted text-primary hover:bg-primary/20 transition-colors">
                    <Save className="w-4 h-4" />保存
                  </button>
                  <button onClick={() => onNavigate('story')}
                    className="px-4 py-2 rounded-lg text-sm font-medium text-text-secondary hover:text-text-primary transition-colors">
                    返回故事创作
                  </button>
                  <button onClick={() => {
                    // 校验：所有角色/场景/道具图片是否都已生成
                    const missing = []
                    if (assetsData?.characters) {
                      assetsData.characters.forEach(c => {
                        const entry = imageMap.characters?.[c.name]
                        if (!entry?.card?.url) missing.push(`角色「${c.name}」角色卡`)
                        if (!entry?.board?.url) missing.push(`角色「${c.name}」身份板`)
                      })
                    }
                    if (assetsData?.scenes) {
                      assetsData.scenes.forEach(s => {
                        if (!imageMap.scenes?.[s.name]?.url) missing.push(`场景「${s.name}」`)
                      })
                    }
                    if (assetsData?.props) {
                      assetsData.props.forEach(p => {
                        if (!imageMap.props?.[p.name]?.url) missing.push(`道具「${p.name}」`)
                      })
                    }
                    if (assetsData?.costumes) {
                      assetsData.costumes.forEach(p => {
                        if (!imageMap.costumes?.[p.name]?.url) missing.push(`服化道「${p.name}」`)
                      })
                    }
                    if (missing.length > 0) {
                      alert('以下素材图片尚未生成，请先生成后再进入分镜制作：\n' + missing.join('\n'))
                      return
                    }
                    // 图片全部就绪，设 currentStep=6 并进入分镜
                    if (onSave) onSave({ ...currentProject, currentStep: 6 })
                    // 同步持久化到后端（否则刷新后 currentStep 会回退到旧值）
                    axios.put(`/api/projects/${currentProject.id}`, { currentStep: 6 }, { timeout: 10000 }).catch(err => {
                      console.error('保存步骤状态失败:', err)
                    })
                    onNavigate('storyboard')
                  }}
                    className="px-4 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover transition-colors">
                    分镜制作<ChevronRight className="w-4 h-4" />
                  </button>
                </div>
              </>
            )}
          </div>
        </div>
      </div>

      <Lightbox 
        src={lightbox.src} 
        alt={lightbox.alt} 
        isOpen={lightbox.isOpen} 
        onClose={() => setLightbox({ isOpen: false, src: '', alt: '' })} 
      />
    </div>
  )
}

function Row({ k, v, highlight }) {
  // v=null/undefined 时不渲染（字段完全不存在），空字符串显示"——"占位
  if (v === null || v === undefined) return null
  const display = (v && String(v).trim()) ? v : '——'
  return (
    <div className="flex items-start gap-2 leading-relaxed">
      <span className="text-text-muted flex-shrink-0 w-12">{k}</span>
      <span className={`flex-1 ${display === '——' ? 'text-text-muted italic' : highlight ? 'text-[#ef4444]' : 'text-text-primary'}`}>{display}</span>
    </div>
  )
}

function Paragraph({ k, v, highlight }) {
  if (v === null || v === undefined) return null
  const display = (v && String(v).trim()) ? v : '——'
  return (
    <div className="leading-relaxed">
      <div className="text-text-muted mb-1">{k}</div>
      <div className={`${display === '——' ? 'text-text-muted italic' : highlight ? 'text-[#ef4444]' : 'text-text-primary'} whitespace-pre-wrap`}>{display}</div>
    </div>
  )
}

function Stat({ k, v, color }) {
  return (
    <div className="flex items-center justify-between">
      <span className="text-text-secondary">{k}</span>
      <span className={`${color} font-medium`}>{v}</span>
    </div>
  )
}
