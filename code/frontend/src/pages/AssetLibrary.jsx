import { useState, useEffect } from 'react'
import { Plus, Trash2, Sparkles, Upload, Save, User, MapPin, Package, ChevronRight, ChevronLeft, Edit3, X, Check, Download, Image as ImageIcon, RefreshCw, Rocket, Loader2, Eye, Link as LinkIcon } from 'lucide-react'
import axios from 'axios'
import { useTaskProgress } from '../hooks/useTaskProgress'
import BatchProgress from '../components/BatchProgress'
import Lightbox from '../components/Lightbox'
import { uploadToPicGo, readFileAsDataURI } from '../utils/picgo'

// 资产类型配置
const TYPE_META = {
  character: { label: '角色', icon: User, color: 'text-blue-400', bg: 'bg-blue-500/10' },
  scene:     { label: '场景', icon: MapPin, color: 'text-green-400', bg: 'bg-green-500/10' },
  prop:      { label: '道具', icon: Package, color: 'text-orange-400', bg: 'bg-orange-500/10' },
}

// 单数 activeType → 复数 library key（统一用复数存取，避免刷新丢失）
const PLURAL_KEY = { character: 'characters', scene: 'scenes', prop: 'props' }

// 衣帽间：每个套装可参数化生成的多视图定妆（同一角色卡，不同机位/景别）
const VIEW_PRESETS = [
  { id: 'front',   label: '正面',   prompt: '正面全身站姿，中性表情，双臂自然下垂，纯色背景' },
  { id: 'side',    label: '侧面',   prompt: '3/4 侧面半身，展示脸型与肩线，纯色背景' },
  { id: 'back',    label: '背面',   prompt: '背面全身，展示发型与套装背面结构，纯色背景' },
  { id: 'closeup', label: '特写',   prompt: '面部特写，五官清晰，眼神有戏，浅景深，纯色背景' },
]

// 空库默认结构
function emptyLibrary() {
  return { characters: [], scenes: [], props: [] }
}

function normalizeAssetsData(s) {
  if (!s) return emptyLibrary()
  try {
    const obj = typeof s === 'string' ? JSON.parse(s) : s
    return {
      characters: Array.isArray(obj.characters) ? obj.characters : (Array.isArray(obj.character) ? obj.character : []),
      scenes:     Array.isArray(obj.scenes)     ? obj.scenes     : (Array.isArray(obj.scene) ? obj.scene : []),
      props:      Array.isArray(obj.props)      ? obj.props      : (Array.isArray(obj.prop) ? obj.prop : []),
    }
  } catch (_) { return emptyLibrary() }
}

// 资产通用 ID 生成
function newId() {
  return 'a_' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6)
}

// 远程图片 → base64 data URI（走后端代理避开 CORS；失败由调用方回退纯文本生成）
async function urlToDataUri(url) {
  const r = await axios.get('/api/image/proxy', { params: { url }, timeout: 60000 })
  const dataUri = r.data?.dataUri
  if (!dataUri) throw new Error('图片代理未返回 dataUri')
  return dataUri
}

export default function AssetLibrary({ currentProject, onNavigate, onSave }) {
  const [activeType, setActiveType] = useState('character')  // 当前 tab
  const [library, setLibrary] = useState(emptyLibrary())
  const [editingAsset, setEditingAsset] = useState(null)  // 正在编辑的资产（含新创建/导入）
  const [generating, setGenerating] = useState(false)
  const [showImport, setShowImport] = useState(false)
  const [importCandidates, setImportCandidates] = useState({ characters: [], scenes: [], props: [] })
  // 批量生成（Pavo 风格 X steps 进度）
  const [showBatchModal, setShowBatchModal] = useState(false)
  const [batchPrompts, setBatchPrompts] = useState('')  // 一行一条，每行：资产名 | 关键特征（可选）
  const [batchTaskId, setBatchTaskId] = useState(null)
  const [batchGlobalFeatures, setBatchGlobalFeatures] = useState('')  // 批量共享特征（用于一致性）
  const batchProgress = useTaskProgress(batchTaskId, { interval: 1500 })
  const [lightbox, setLightbox] = useState({ isOpen: false, src: '', alt: '' })
  const [uploading, setUploading] = useState(false)
  const [series, setSeries] = useState(null)      // 所属剧组：存在时资产库读写全剧库
  const [syncMsg, setSyncMsg] = useState('')
  const [wardrobeBusy, setWardrobeBusy] = useState({})  // `${outfitId}:${viewId}` -> true

  // 恢复资产库：属于剧组时读全剧资产库（跨集共享），否则读 project.libraryData
  useEffect(() => {
    let cancelled = false
    const load = async () => {
      if (!currentProject?.id) {
        if (!cancelled) { setSeries(null); setLibrary(emptyLibrary()) }
        return
      }
      if (currentProject.seriesId) {
        try {
          const res = await axios.get(`/api/series/${currentProject.seriesId}`, { timeout: 15000 })
          if (cancelled) return
          setSeries(res.data)
          setLibrary(normalizeAssetsData(res.data.globalLibraryData))
          return
        } catch (e) {
          console.warn('Load series library failed, fallback to project:', e)
        }
      }
      if (!cancelled) {
        setSeries(null)
        setLibrary(normalizeAssetsData(currentProject.libraryData))
      }
    }
    load()
    return () => { cancelled = true }
  }, [currentProject?.id, currentProject?.seriesId])

  // 落库：剧组 → 全剧资产库；独立项目 → project.libraryData
  const persist = async (next) => {
    setLibrary(next)
    if (!currentProject) return
    try {
      if (series) {
        const res = await axios.put(`/api/series/${series.id}`, {
          globalLibraryData: JSON.stringify(next),
        }, { timeout: 30000 })
        setSeries((s) => ({ ...s, ...res.data }))
        return
      }
      const res = await axios.put(`/api/projects/${currentProject.id}`, {
        ...currentProject,
        libraryData: JSON.stringify(next),
      }, { timeout: 30000 })
      if (onSave) onSave(res.data)
    } catch (e) {
      console.warn('Save library failed:', e)
    }
  }

  // 全剧同步：全剧库合并进每一集（同 id/同名覆盖，各集独有资产保留）
  const syncToEpisodes = async () => {
    if (!series) return
    try {
      const res = await axios.post(`/api/series/${series.id}/sync`, {}, { timeout: 60000 })
      setSyncMsg(`已同步 ${res.data.synced} 集，更新 ${res.data.changed} 集，全剧资产 ${res.data.assets} 项`)
    } catch (e) {
      setSyncMsg('同步失败：' + (e.response?.data?.error || e.message))
    }
  }

  // 当前 tab 的资产列表（统一用复数 key）
  const listKey = PLURAL_KEY[activeType] || activeType
  const currentList = library[listKey] || []

  // ===== 编辑资产 =====
  const openNew = () => {
    setEditingAsset({
      id: null, _new: true,
      name: '',
      prompt: '',
      imageUrl: '',
      keyFeatures: [],
      tags: [],
      notes: '',
      outfits: [],
      canvasX: 0, canvasY: 0,
    })
  }
  const openEdit = (asset) => {
    setEditingAsset({ ...asset, _new: false })
  }
  const closeEdit = () => setEditingAsset(null)
  const saveEdit = async () => {
    if (!editingAsset) return
    const next = { ...library }
    const lk = PLURAL_KEY[activeType] || activeType
    const list = next[lk] || []
    const a = { ...editingAsset }
    delete a._new
    if (!a.id) {
      a.id = newId()
      a.createdAt = new Date().toISOString()
      list.push(a)
    } else {
      const idx = list.findIndex((x) => x.id === a.id)
      if (idx >= 0) list[idx] = a
    }
    next[lk] = list
    await persist(next)
    setEditingAsset(null)
  }

  // ===== 删除 =====
  const remove = async (id) => {
    if (!confirm('确定删除此资产？')) return
    const lk = PLURAL_KEY[activeType] || activeType
    const asset = (library[lk] || []).find(a => a.id === id)
    const assetName = asset?.name
    const next = { ...library }
    next[lk] = (next[lk] || []).filter((a) => a.id !== id)
    await persist(next)

    if (assetName && currentProject) {
      try {
        const updateData = { ...currentProject, libraryData: JSON.stringify(next) }
        if (currentProject.assetsData) {
          const assetsObj = typeof currentProject.assetsData === 'string'
            ? JSON.parse(currentProject.assetsData) : currentProject.assetsData
          const typeKey = activeType === 'character' ? 'characters' : activeType === 'scene' ? 'scenes' : 'props'
          if (Array.isArray(assetsObj[typeKey])) {
            assetsObj[typeKey] = assetsObj[typeKey].filter(a => a.name !== assetName)
            updateData.assetsData = JSON.stringify(assetsObj)
          }
        }
        if (currentProject.imageData) {
          const imageObj = typeof currentProject.imageData === 'string'
            ? JSON.parse(currentProject.imageData) : currentProject.imageData
          const typeKey = activeType === 'character' ? 'characters' : activeType === 'scene' ? 'scenes' : 'props'
          if (imageObj[typeKey] && imageObj[typeKey][assetName]) {
            delete imageObj[typeKey][assetName]
            updateData.imageData = JSON.stringify(imageObj)
          }
        }
        const res = await axios.put(`/api/projects/${currentProject.id}`, updateData, { timeout: 30000 })
        if (onSave) onSave(res.data)
        console.log(`[AssetLibrary] 已从 libraryData/assetsData/imageData 中删除 "${assetName}"`)
      } catch (e) {
        console.warn('[AssetLibrary] 清理 assetsData/imageData 失败:', e)
      }
    }
  }

  // ===== 批量生成当前类型资产（Pavo 风格 X steps） =====
  const runBatchGenerate = async () => {
    const lines = batchPrompts.split('\n').map(s => s.trim()).filter(Boolean)
    if (lines.length === 0) return
    const isChar = activeType === 'character'
    const size = isChar ? '1024x1536' : '1024x576'
    const aspectHint = isChar ? '9:16 竖版人物全身' : '16:9 横版环境'
    const typeLabel = TYPE_META[activeType].label
    const globalFeat = batchGlobalFeatures.trim()
    const jobs = lines.map((line, i) => {
      // 支持 "资产名 | 关键特征" 格式，特征可空
      const [name, ...rest] = line.split('|')
      const assetName = name.trim()
      const localFeat = rest.join('|').trim()
      const features = [globalFeat, localFeat].filter(Boolean).join('、')
      const prompt = [
        isChar
          ? `【角色卡】3D国漫风格角色设定图，${aspectHint}，单角色，正面/3/4侧视角，电影级CG质感，PBR材质，体积光，纯色背景`
          : `【${typeLabel}图】${aspectHint}，3D国漫风格，电影级CG质感，PBR材质，体积光，${activeType === 'scene' ? '环境氛围，构图简洁干净，无杂乱悬浮碎片、无文字水印、无人物' : '物品细节，纯色简洁背景，无杂乱碎片'}`,
        `【名称】${assetName}`,
        features ? `【特征】${features}` : '',
        '【负面提示】NOT text, NOT UI, NOT watermark, NOT multiple characters, NOT 2D anime, NOT blurry, NOT deformed',
      ].filter(Boolean).join('\n')
      return { label: assetName || `图 ${i + 1}`, prompt, size, mode: 't2i' }
    })
    setBatchTaskId(null)
    setTimeout(async () => {
      try {
        const res = await axios.post('/api/ai/image/batch', { jobs }, { timeout: 10000 })
        setBatchTaskId(res.data.taskId)
      } catch (e) {
        alert('提交批量任务失败：' + (e.message || '未知错误'))
      }
    }, 50)
  }

  // 批量生成完成 → 把结果批量入库
  const finishBatchImport = async () => {
    const results = batchProgress.results || []
    if (results.length === 0) return
    const next = { ...library }
    const lk = PLURAL_KEY[activeType] || activeType
    const list = next[lk] || []
    results.forEach((r) => {
      if (!r.url) return
      // label 是资产名（runBatchGenerate 里传的）
      list.push({
        id: newId(),
        name: r.label,
        imageUrl: r.url,
        prompt: r.prompt || '',
        keyFeatures: batchGlobalFeatures ? [batchGlobalFeatures] : [],
        tags: ['批量生成'],
        notes: '',
        canvasX: 0, canvasY: 0,
        source: 'batch-generate',
        createdAt: new Date().toISOString(),
      })
    })
    next[lk] = list
    await persist(next)
    setShowBatchModal(false)
    setBatchPrompts('')
    setBatchTaskId(null)
  }

  const closeBatchModal = () => {
    if (batchTaskId && batchProgress.status === 'running') {
      if (!confirm('任务还在进行中，确定关闭吗？')) return
    }
    setShowBatchModal(false)
    setBatchPrompts('')
    setBatchTaskId(null)
  }

  // ===== AI 生成资产图 =====
  const aiGenerate = async () => {
    if (!editingAsset?.name) {
      alert('请先填写资产名称')
      return
    }
    setGenerating(true)
    try {
      // 按类型构造 prompt（角色：角色卡 9:16；场景/道具：16:9）
      const isChar = activeType === 'character'
      const size = isChar ? '1024x1536' : '1024x576'
      const aspectHint = isChar ? '9:16 竖版人物全身' : '16:9 横版环境'
      const features = (editingAsset.keyFeatures || []).join('、')
      const prompt = [
        isChar
          ? '【角色卡】3D国漫风格角色设定图，' + aspectHint + '，单角色，正面/3/4侧视角，电影级CG质感，PBR材质，体积光，纯色背景'
          : '【场景/道具图】' + aspectHint + '，3D国漫风格，电影级CG质感，PBR材质，体积光，' + (activeType === 'scene' ? '环境氛围，构图简洁干净，无杂乱悬浮碎片、无文字水印、无人物' : '物品细节，纯色简洁背景，无杂乱碎片'),
        `【名称】${editingAsset.name}`,
        features ? `【特征】${features}` : '',
        editingAsset.notes ? `【备注】${editingAsset.notes}` : '',
        '【负面提示】NOT text, NOT UI, NOT watermark, NOT multiple characters, NOT 2D anime, NOT blurry, NOT deformed',
      ].filter(Boolean).join('\n')
      const res = await axios.post('/api/ai/image/generate', {
        prompt, size, mode: 't2i',
      }, { timeout: 300000 })
      const url = res.data?.url
      if (!url) throw new Error('未获取到图片 URL')
      setEditingAsset({ ...editingAsset, imageUrl: url })
    } catch (e) {
      console.error('aiGenerate failed:', e)
      const msg = e.code === 'ECONNABORTED' ? '生成超时' : (e.message || '生成失败')
      alert('AI 生成失败: ' + msg)
    }
    setGenerating(false)
  }

  // ===== 上传图片（上传到后端本地存储） =====
  const onUpload = async (file) => {
    if (!file) return
    if (file.size > 10 * 1024 * 1024) {
      alert('图片不能超过 10MB')
      return
    }
    setUploading(true)
    try {
      const formData = new FormData()
      formData.append('file', file)
      const resp = await axios.post('/api/image/upload', formData, { timeout: 60000 })
      const url = resp.data?.url
      if (!url) throw new Error('上传失败: ' + JSON.stringify(resp.data))
      setEditingAsset({ ...editingAsset, imageUrl: url })
    } catch (e) {
      console.error('Upload to PicGo failed:', e)
      alert(`上传失败: ${e.message || ''}`)
    }
    setUploading(false)
  }

  // ===== 通过 URL 替换图片 =====
  const onSetImageUrl = () => {
    const url = prompt('请输入图片 URL 地址：')
    if (url && url.trim()) {
      setEditingAsset({ ...editingAsset, imageUrl: url.trim() })
    }
  }

  // ===== 从素材提取导入 =====
  const openImportPicker = () => {
    const hasAssets = currentProject?.assetsData
    const hasImages = currentProject?.imageData
    if (!hasAssets && !hasImages) {
      alert('当前项目没有素材提取数据，请先在素材提取页完成提取')
      return
    }
    try {
      let assetsObj = {}
      if (hasAssets) {
        assetsObj = typeof currentProject.assetsData === 'string'
          ? JSON.parse(currentProject.assetsData)
          : currentProject.assetsData
      }
      let imagesObj = {}
      if (hasImages) {
        imagesObj = typeof currentProject.imageData === 'string'
          ? JSON.parse(currentProject.imageData)
          : currentProject.imageData
      }
      const getUrl = (slot) => {
        if (!slot) return null
        if (typeof slot === 'string') return slot
        return slot.url || slot.card?.url || slot.prop?.url || slot.character?.url || slot.scene?.url || null
      }
      const merge = (assetsList, imageMap, type) => {
        const singularType = type.replace(/s$/, '')
        const imgMap = imageMap?.[type] || imageMap?.[singularType]
        const result = []
        if (Array.isArray(assetsList) && assetsList.length > 0) {
          assetsList.forEach(item => {
            const imgEntry = imgMap?.[item.name]
            const imageUrl = item.imageUrl || (imgEntry ? getUrl(imgEntry) : null)
            if (imageUrl || item.name) {
              result.push({ ...item, imageUrl })
            }
          })
        }
        if (imgMap && typeof imgMap === 'object' && Object.keys(imgMap).length > 0) {
          const existingNames = new Set(result.map(r => r.name))
          Object.entries(imgMap).forEach(([name, entry]) => {
            if (!existingNames.has(name)) {
              const imageUrl = getUrl(entry)
              if (imageUrl) {
                result.push({ name, imageUrl })
              }
            }
          })
        }
        return result
      }
      const chars = merge(assetsObj.characters, imagesObj, 'characters')
      const scns = merge(assetsObj.scenes, imagesObj, 'scenes')
      const prps = merge(assetsObj.props, imagesObj, 'props')
      console.log('[openImportPicker] merge result:', { characters: chars.length, scenes: scns.length, props: prps.length })
      console.log('[openImportPicker] imagesObj keys:', { characters: Object.keys(imagesObj.characters || {}), scenes: Object.keys(imagesObj.scenes || {}), props: Object.keys(imagesObj.props || {}) })
      setImportCandidates({
        characters: chars,
        scenes: scns,
        props: prps,
      })
      setShowImport(true)
    } catch (e) {
      console.error('Import picker error:', e)
      alert('素材数据解析失败: ' + (e.message || ''))
    }
  }
  const doImport = async (type, items) => {
    if (!items?.length) return
    // type 已经是复数 (characters/scenes/props)，直接用作 library key
    const next = { ...library }
    const list = next[type] || []
    items.forEach((it) => {
      list.push({
        id: newId(),
        name: it.name || it.id || '未命名',
        imageUrl: it.imageUrl || it.url || '',
        prompt: it.prompt || JSON.stringify(it).slice(0, 300),
        keyFeatures: it.keyFeatures || it.features || [],
        tags: ['从素材提取导入'],
        notes: it.notes || '',
        canvasX: 0, canvasY: 0,
        source: 'asset-extraction',
        createdAt: new Date().toISOString(),
      })
    })
    next[type] = list
    await persist(next)
    setShowImport(false)
  }

  // ===== 编辑表单辅助 =====
  const setField = (k, v) => setEditingAsset({ ...editingAsset, [k]: v })
  const setListField = (k, arr) => setEditingAsset({ ...editingAsset, [k]: Array.isArray(arr) ? arr : String(arr || '').split(/[,，;；\n]/).map((s) => s.trim()).filter(Boolean) })
  const addListItem = (k) => {
    const v = prompt('请输入标签/特征，多个用逗号分隔：')
    if (v) setListField(k, [...(editingAsset[k] || []), ...v.split(/[,，;；]/).map((s) => s.trim()).filter(Boolean)])
  }
  const removeListItem = (k, idx) => {
    const arr = [...(editingAsset[k] || [])]
    arr.splice(idx, 1)
    setEditingAsset({ ...editingAsset, [k]: arr })
  }

  // ===== 衣帽间：多套装 + 多视图参数化定妆 =====
  const outfits = editingAsset?.outfits || []
  const patchOutfit = (oid, patch) => setEditingAsset((a) => ({
    ...a, outfits: (a.outfits || []).map((o) => (o.id === oid ? { ...o, ...patch } : o)),
  }))
  const addOutfit = () => setEditingAsset((a) => {
    const list = a.outfits || []
    return {
      ...a,
      outfits: [...list, {
        id: 'o_' + Date.now().toString(36) + Math.random().toString(36).slice(2, 5),
        name: `套装 ${list.length + 1}`, prompt: '', imageUrl: '', views: {},
      }],
    }
  })
  const removeOutfit = (oid) => setEditingAsset((a) => ({
    ...a, outfits: (a.outfits || []).filter((o) => o.id !== oid),
  }))

  /**
   * 参数化定妆：角色身份（名称/特征/备注）+ 套装描述 + 视图机位 → 生图。
   * 有参考图时走 i2i 保人脸/套装一致；结果存进 outfit.views[viewId]，正面图优先作为套装主图。
   */
  const generateOutfitView = async (outfit, view) => {
    if (!editingAsset?.name) { alert('请先填写角色名称'); return }
    const key = `${outfit.id}:${view.id}`
    setWardrobeBusy((s) => ({ ...s, [key]: true }))
    try {
      // 参考图优先级：该套装的正面图（保套装一致）→ 角色主卡（保人脸一致）
      const reference = outfit.views?.front || outfit.imageUrl || editingAsset.imageUrl
      let mode = 't2i'
      let refImages = null
      if (reference) {
        try {
          refImages = [await urlToDataUri(reference)]
          mode = 'i2i'
        } catch (_) { refImages = null }
      }
      const prompt = [
        '【角色定妆】3D国漫风格角色设定图，9:16 竖版，单角色，电影级CG质感，PBR材质，体积光，纯色背景',
        mode === 'i2i' ? '【一致性】保持参考图的脸型、五官、发型不变，只更换套装与机位' : '',
        `【角色】${editingAsset.name}`,
        (editingAsset.keyFeatures || []).length ? `【特征】${(editingAsset.keyFeatures || []).join('、')}` : '',
        editingAsset.notes ? `【备注】${editingAsset.notes}` : '',
        outfit.prompt ? `【套装】${outfit.prompt}` : '',
        `【视图】${view.prompt}`,
        '【负面提示】NOT text, NOT UI, NOT watermark, NOT multiple characters, NOT 2D anime, NOT blurry, NOT deformed',
      ].filter(Boolean).join('\n')
      const body = { prompt, size: '1024x1536', mode }
      if (refImages) body.refImages = refImages
      const res = await axios.post('/api/ai/image/generate', body, { timeout: 300000 })
      const url = res.data?.url
      if (!url) throw new Error('未获取到图片 URL')
      setEditingAsset((a) => ({
        ...a,
        outfits: (a.outfits || []).map((o) => {
          if (o.id !== outfit.id) return o
          const views = { ...(o.views || {}), [view.id]: url }
          return { ...o, views, imageUrl: views.front || o.imageUrl || url }
        }),
      }))
    } catch (e) {
      alert('定妆图生成失败: ' + (e.code === 'ECONNABORTED' ? '生成超时' : (e.message || '生成失败')))
    } finally {
      setWardrobeBusy((s) => ({ ...s, [key]: false }))
    }
  }

  if (!currentProject) {
    return (
      <div className="min-h-screen pt-16 bg-bg-page">
        <div className="max-w-4xl mx-auto px-4 lg:px-8 py-16 text-center">
          <Package className="w-16 h-16 text-text-muted mx-auto mb-4" />
          <h2 className="text-2xl font-bold text-text-primary mb-2">请先选择项目</h2>
          <button onClick={() => onNavigate('workspace')} className="mt-4 px-6 py-3 rounded-xl font-semibold bg-primary text-text-inverse hover:bg-primary-hover">
            返回工作台
          </button>
        </div>
      </div>
    )
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        {/* 顶部 */}
        <div className="mb-6 flex flex-col lg:flex-row lg:items-end justify-between gap-4">
          <div>
            <h1 className="text-2xl lg:text-3xl font-bold text-text-primary mb-2 flex items-center gap-2">
              <Package className="w-7 h-7 text-primary" />
              资产库
              <span className="text-xs text-text-muted font-normal mt-2">
                （为无限画布功能预留坐标）
              </span>
            </h1>
            <p className="text-text-secondary text-sm">
              {series
                ? `全剧资产库《${series.name}》：角色 / 场景 / 道具 / 服装 / 音色跨集共享，改一处同步全剧`
                : '统一管理角色 / 场景 / 道具，分镜图和视频生成时可引用同一资产保持一致性'}
            </p>
            {series && (
              <p className="text-xs text-text-muted mt-1">
                {syncMsg || `当前编辑的是全剧资产库；保存即写回剧组，点「同步到全剧」推到各集。`}
              </p>
            )}
          </div>
          <div className="flex items-center gap-2">
            {series && (
              <button onClick={syncToEpisodes} className="px-4 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary" title="把全剧资产库合并进每一集（同 id/同名覆盖，各集独有资产保留）">
                <RefreshCw className="w-4 h-4" />同步到全剧
              </button>
            )}
            <button onClick={() => setShowBatchModal(true)} className="px-4 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-gradient-to-r from-amber-500 to-orange-500 text-text-inverse hover:scale-105 transition-transform" title="批量生成当前类型所有资产（Pavo 风格 X steps 进度）">
              <Rocket className="w-4 h-4" />批量生成
            </button>
            <button onClick={openImportPicker} className="px-4 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary">
              <Download className="w-4 h-4" />从素材提取导入
            </button>
            <button onClick={openNew} className="px-5 py-2.5 rounded-xl font-semibold text-sm flex items-center gap-2 bg-primary text-text-inverse hover:bg-primary-hover">
              <Plus className="w-4 h-4" />新建{currentList && TYPE_META[activeType]?.label}
            </button>
          </div>
        </div>

        {/* 类型 tab */}
        <div className="mb-4 flex items-center gap-1 p-1 rounded-xl bg-bg-surface border border-border-default w-fit">
          {Object.entries(TYPE_META).map(([key, meta]) => {
            const Icon = meta.icon
            const count = (library[PLURAL_KEY[key] || key] || []).length
            return (
              <button
                key={key}
                onClick={() => setActiveType(key)}
                className={`px-4 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 transition-all ${
                  activeType === key
                    ? `${meta.bg} ${meta.color}`
                    : 'text-text-secondary hover:text-text-primary'
                }`}
              >
                <Icon className="w-4 h-4" />
                {meta.label}
                <span className={`text-[10px] px-1.5 py-0.5 rounded-full ${
                  activeType === key ? 'bg-bg-elevated' : 'bg-bg-elevated text-text-muted'
                }`}>
                  {count}
                </span>
              </button>
            )
          })}
        </div>

        {/* 资产列表 */}
        {currentList.length === 0 ? (
          <div className="p-16 rounded-xl bg-bg-surface border border-border-default text-center">
            <ImageIcon className="w-16 h-16 text-text-muted mx-auto mb-4" />
              <h3 className="text-lg font-semibold text-text-primary mb-2">还没有{TYPE_META[activeType].label}资产</h3>
              <p className="text-sm text-text-secondary">点右上角「新建」创建一个资产，或「从素材提取导入」把素材提取页的结果搬进来</p>
          </div>
        ) : (
          <div className="grid grid-cols-2 md:grid-cols-3 lg:grid-cols-4 gap-4">
            {currentList.map((asset) => (
              <div key={asset.id} className="rounded-xl bg-bg-surface border border-border-default overflow-hidden group">
                <div className={`relative ${activeType === 'character' ? 'aspect-[3/4]' : 'aspect-video'} bg-bg-elevated cursor-pointer`} onClick={() => asset.imageUrl && setLightbox({ isOpen: true, src: asset.imageUrl, alt: asset.name })}>
                  {asset.imageUrl ? (
                    <img src={asset.imageUrl} alt={asset.name} className="w-full h-full object-contain" referrerPolicy="no-referrer" />
                  ) : (
                    <div className="w-full h-full flex items-center justify-center text-text-muted">
                      <ImageIcon className="w-10 h-10" />
                    </div>
                  )}
                  {/* 悬浮操作 */}
                  <div className="absolute inset-0 bg-black/40 opacity-0 group-hover:opacity-100 transition-opacity flex items-center justify-center gap-2">
                    {asset.imageUrl && (
                      <button onClick={(e) => { e.stopPropagation(); setLightbox({ isOpen: true, src: asset.imageUrl, alt: asset.name }); }} className="w-8 h-8 rounded-full flex items-center justify-center bg-white/90 text-bg-page hover:bg-white" title="预览">
                        <Eye className="w-4 h-4" />
                      </button>
                    )}
                    <button onClick={(e) => { e.stopPropagation(); openEdit(asset); }} className="px-3 py-1.5 rounded-lg text-xs font-medium bg-white/90 text-bg-page hover:bg-white">
                      <Edit3 className="w-3 h-3 inline mr-1" />编辑
                    </button>
                    <button onClick={(e) => { e.stopPropagation(); remove(asset.id); }} className="px-3 py-1.5 rounded-lg text-xs font-medium bg-red-500/90 text-white hover:bg-red-500">
                      <Trash2 className="w-3 h-3 inline mr-1" />删除
                    </button>
                  </div>
                </div>
                <div className="p-3">
                  <h4 className="text-sm font-semibold text-text-primary truncate" title={asset.name}>
                    {asset.name}
                  </h4>
                  {activeType === 'character' && (asset.outfits?.length || 0) > 0 && (
                    <span className="mt-1 inline-flex items-center gap-0.5 text-[10px] px-1.5 py-0.5 rounded bg-primary/15 text-primary">
                      衣帽间 {asset.outfits.length} 套
                    </span>
                  )}
                  {(() => {
                    const feats = Array.isArray(asset.keyFeatures) ? asset.keyFeatures
                      : (asset.keyFeatures ? String(asset.keyFeatures).split(/[,，;；]/).map(s => s.trim()).filter(Boolean) : [])
                    if (feats.length === 0) return null
                    return (
                      <div className="mt-1.5 flex flex-wrap gap-1">
                        {feats.slice(0, 3).map((f, i) => (
                          <span key={i} className="text-[10px] px-1.5 py-0.5 rounded bg-bg-elevated text-text-muted">
                            {f}
                          </span>
                        ))}
                        {feats.length > 3 && (
                          <span className="text-[10px] text-text-muted">+{feats.length - 3}</span>
                        )}
                      </div>
                    )
                  })()}
                </div>
              </div>
            ))}
          </div>
        )}

        {/* 编辑 modal */}
        {editingAsset && (
          <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
            <div className="w-full max-w-2xl max-h-[90vh] overflow-y-auto rounded-2xl bg-bg-surface border border-border-default">
              <div className="px-5 py-3 flex items-center justify-between border-b border-border-default sticky top-0 bg-bg-surface z-10">
                <h3 className="font-semibold text-text-primary">
                  {editingAsset._new ? '新建' : '编辑'}{TYPE_META[activeType].label}
                </h3>
                <button onClick={closeEdit} className="text-text-muted hover:text-text-primary">
                  <X className="w-5 h-5" />
                </button>
              </div>
              <div className="p-5 space-y-4">
                {/* 资产图 + 生成/上传 */}
                <div>
                  <label className="block text-xs font-semibold text-text-muted mb-1.5">资产图</label>
                  <div className={`flex gap-3 ${activeType === 'character' ? '' : ''}`}>
                    <div className={`${activeType === 'character' ? 'w-40 aspect-[3/4]' : 'w-full aspect-video'} flex-shrink-0 rounded-lg overflow-hidden bg-bg-elevated border border-border-default relative cursor-pointer group`} onClick={() => editingAsset.imageUrl && setLightbox({ isOpen: true, src: editingAsset.imageUrl, alt: editingAsset.name })}>
                      {editingAsset.imageUrl ? (
                        <img src={editingAsset.imageUrl} alt="" className="w-full h-full object-contain" referrerPolicy="no-referrer" />
                      ) : (
                        <div className="w-full h-full flex items-center justify-center text-text-muted">
                          <ImageIcon className="w-10 h-10" />
                        </div>
                      )}
                      {editingAsset.imageUrl && (
                        <div className="absolute inset-0 bg-black/30 opacity-0 group-hover:opacity-100 transition-opacity flex items-center justify-center">
                          <div className="w-10 h-10 rounded-full bg-white/90 flex items-center justify-center">
                            <Eye className="w-5 h-5 text-bg-page" />
                          </div>
                        </div>
                      )}
                    </div>
                    <div className="flex flex-col gap-2 flex-1">
                      <button onClick={aiGenerate} disabled={generating || !editingAsset.name} className="px-4 py-2 rounded-lg text-sm font-medium flex items-center justify-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50">
                        {generating ? <RefreshCw className="w-4 h-4 animate-spin" /> : <Sparkles className="w-4 h-4" />}
                        {generating ? 'AI 生成中...' : 'AI 生成'}
                      </button>
                      <label className="px-4 py-2 rounded-lg text-sm font-medium flex items-center justify-center gap-1.5 bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default cursor-pointer disabled:opacity-50">
                        {uploading ? <RefreshCw className="w-4 h-4 animate-spin" /> : <Upload className="w-4 h-4" />}
                        {uploading ? '上传中...' : '上传图片'}
                        <input type="file" accept="image/*" className="hidden" disabled={uploading} onChange={(e) => onUpload(e.target.files?.[0])} />
                      </label>
                      <button onClick={onSetImageUrl} disabled={uploading} className="px-4 py-2 rounded-lg text-sm font-medium flex items-center justify-center gap-1.5 bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default">
                        <LinkIcon className="w-4 h-4" />输入图片URL
                      </button>
                    </div>
                  </div>
                </div>
                {/* 名字 */}
                <div>
                  <label className="block text-xs font-semibold text-text-muted mb-1.5">名称 *</label>
                  <input
                    type="text"
                    value={editingAsset.name || ''}
                    onChange={(e) => setField('name', e.target.value)}
                    placeholder="如：苏惊鸿 / 青云山巅 / 碧玉剑"
                    className="w-full px-3 py-2 rounded-lg bg-bg-elevated border border-border-default text-text-primary focus:outline-none focus:ring-1 focus:ring-primary"
                  />
                </div>
                {/* 特征/标签 */}
                <div>
                  <label className="block text-xs font-semibold text-text-muted mb-1.5">
                    {activeType === 'character' ? '关键特征（用于保持一致性）' : '标签'}
                  </label>
                  <div className="flex flex-wrap gap-1.5 mb-1.5 min-h-[28px]">
                    {(editingAsset.keyFeatures || []).map((t, i) => (
                      <span key={i} className="px-2 py-0.5 rounded-md text-xs bg-primary/20 text-primary flex items-center gap-1">
                        {t}
                        <button onClick={() => removeListItem('keyFeatures', i)} className="hover:text-red-400"><X className="w-3 h-3" /></button>
                      </span>
                    ))}
                  </div>
                  <button onClick={() => addListItem('keyFeatures')} className="text-xs text-primary hover:underline">
                    <Plus className="w-3 h-3 inline" /> 添加特征
                  </button>
                </div>
                {/* 备注 */}
                <div>
                  <label className="block text-xs font-semibold text-text-muted mb-1.5">备注 / 补充描述</label>
                  <textarea
                    value={editingAsset.notes || ''}
                    onChange={(e) => setField('notes', e.target.value)}
                    rows={2}
                    placeholder="可选：补充外貌、背景、使用场景..."
                    className="w-full px-3 py-2 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm focus:outline-none focus:ring-1 focus:ring-primary resize-none"
                  />
                </div>
                {/* 提示词（自动生成，可手改） */}
                {editingAsset.imageUrl && (
                  <div>
                    <label className="block text-xs font-semibold text-text-muted mb-1.5">
                      当前提示词
                      <span className="text-[10px] text-text-muted font-normal ml-1">（用于复现/扩展）</span>
                    </label>
                    <textarea
                      value={editingAsset.prompt || ''}
                      onChange={(e) => setField('prompt', e.target.value)}
                      rows={3}
                      className="w-full px-3 py-2 rounded-lg bg-bg-elevated border border-border-default text-text-secondary text-xs focus:outline-none focus:ring-1 focus:ring-primary resize-none"
                    />
                  </div>
                )}
                {/* 衣帽间：多套装 + 多视图参数化定妆（仅角色） */}
                {activeType === 'character' && (
                  <div className="rounded-xl border border-border-default bg-bg-elevated/40 p-3 space-y-3">
                    <div className="flex items-center justify-between">
                      <label className="text-xs font-semibold text-text-muted">
                        衣帽间 · 多套装定妆
                        <span className="text-[10px] font-normal ml-1">（每套可生成正面 / 侧面 / 背面 / 特写）</span>
                      </label>
                      <button onClick={addOutfit} className="text-xs text-primary hover:underline flex items-center gap-0.5">
                        <Plus className="w-3 h-3" />添加套装
                      </button>
                    </div>
                    {outfits.length === 0 && (
                      <p className="text-[11px] text-text-muted">
                        暂无套装。点「添加套装」写清款式 / 颜色 / 材质，再按机位生成定妆图，同一角色卡可保持人脸一致。
                      </p>
                    )}
                    {outfits.map((o) => (
                      <div key={o.id} className="rounded-lg border border-border-default bg-bg-surface p-2.5 space-y-2">
                        <div className="flex gap-2 items-start">
                          <div
                            className="w-16 aspect-[3/4] flex-shrink-0 rounded-md overflow-hidden bg-bg-elevated border border-border-default flex items-center justify-center cursor-pointer"
                            onClick={() => o.imageUrl && setLightbox({ isOpen: true, src: o.imageUrl, alt: o.name })}
                          >
                            {o.imageUrl
                              ? <img src={o.imageUrl} alt="" className="w-full h-full object-contain" referrerPolicy="no-referrer" />
                              : <ImageIcon className="w-6 h-6 text-text-muted" />}
                          </div>
                          <div className="flex-1 space-y-1.5">
                            <input
                              type="text"
                              value={o.name || ''}
                              onChange={(e) => patchOutfit(o.id, { name: e.target.value })}
                              placeholder="套装名，如：朝服 / 常服 / 战袍"
                              className="w-full px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-primary text-xs focus:outline-none focus:ring-1 focus:ring-primary"
                            />
                            <textarea
                              value={o.prompt || ''}
                              onChange={(e) => patchOutfit(o.id, { prompt: e.target.value })}
                              rows={2}
                              placeholder="套装描述：款式、颜色、材质、配饰（会拼进定妆提示词）"
                              className="w-full px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-secondary text-xs focus:outline-none focus:ring-1 focus:ring-primary resize-none"
                            />
                          </div>
                          <button onClick={() => removeOutfit(o.id)} className="text-text-muted hover:text-red-400" title="删除套装">
                            <Trash2 className="w-4 h-4" />
                          </button>
                        </div>
                        <div className="grid grid-cols-4 gap-2">
                          {VIEW_PRESETS.map((view) => {
                            const url = o.views?.[view.id]
                            const busy = !!wardrobeBusy[`${o.id}:${view.id}`]
                            return (
                              <div key={view.id} className="space-y-1">
                                <div
                                  className="group aspect-[3/4] rounded-md overflow-hidden bg-bg-elevated border border-border-default relative flex items-center justify-center cursor-pointer"
                                  onClick={() => url && setLightbox({ isOpen: true, src: url, alt: `${o.name} ${view.label}` })}
                                >
                                  {url
                                    ? <img src={url} alt="" className="w-full h-full object-contain" referrerPolicy="no-referrer" />
                                    : <span className="text-[10px] text-text-muted">{view.label}</span>}
                                  {url && (
                                    <button
                                      onClick={(e) => { e.stopPropagation(); setField('imageUrl', url) }}
                                      title="设为角色主图（分镜/视频引用这张）"
                                      className="absolute top-0.5 right-0.5 w-5 h-5 rounded bg-white/90 text-bg-page flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity"
                                    >
                                      <Check className="w-3 h-3" />
                                    </button>
                                  )}
                                  {busy && (
                                    <div className="absolute inset-0 bg-black/50 flex items-center justify-center">
                                      <RefreshCw className="w-4 h-4 text-white animate-spin" />
                                    </div>
                                  )}
                                </div>
                                <button
                                  onClick={() => generateOutfitView(o, view)}
                                  disabled={busy}
                                  className="w-full px-1 py-0.5 rounded text-[10px] font-medium bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50 flex items-center justify-center gap-0.5"
                                >
                                  <Sparkles className="w-2.5 h-2.5" />{url ? '重生成' : '生成'} {view.label}
                                </button>
                              </div>
                            )
                          })}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
              <div className="px-5 py-3 border-t border-border-default flex items-center justify-end gap-2 sticky bottom-0 bg-bg-surface">
                <button onClick={closeEdit} className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary">取消</button>
                <button onClick={saveEdit} className="px-4 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover">
                  <Check className="w-4 h-4" />保存
                </button>
              </div>
            </div>
          </div>
        )}

        {/* 导入选择 modal */}
        {showImport && (
          <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
            <div className="w-full max-w-3xl max-h-[90vh] overflow-y-auto rounded-2xl bg-bg-surface border border-border-default">
              <div className="px-5 py-3 flex items-center justify-between border-b border-border-default sticky top-0 bg-bg-surface z-10">
                <h3 className="font-semibold text-text-primary">从素材提取导入资产</h3>
                <button onClick={() => setShowImport(false)} className="text-text-muted hover:text-text-primary"><X className="w-5 h-5" /></button>
              </div>
              <div className="p-5 space-y-4">
                {Object.entries(importCandidates).map(([type, items]) => {
                  // importCandidates key 是复数 (characters/scenes/props)，TYPE_META key 是单数 (character/scene/prop)
                  const meta = TYPE_META[type.replace(/s$/, '')] || { label: type, icon: Package }
                  const Icon = meta.icon
                  return (
                    <div key={type}>
                      <div className="flex items-center justify-between mb-2">
                        <h4 className="text-sm font-semibold text-text-primary flex items-center gap-1.5">
                          <Icon className="w-4 h-4" />
                          {meta.label}（{items.length}）
                        </h4>
                        <button
                          onClick={() => doImport(type, items)}
                          disabled={items.length === 0}
                          className="px-3 py-1.5 rounded-md text-xs font-medium bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50"
                        >
                          全部导入
                        </button>
                      </div>
                    {items.length === 0 ? (
                      <p className="text-xs text-text-muted">无数据</p>
                    ) : (
                      <div className="grid grid-cols-3 md:grid-cols-4 gap-2 max-h-40 overflow-y-auto">
                        {items.map((it, i) => (
                          <div key={i} className="p-2 rounded-md bg-bg-elevated border border-border-default text-xs">
                            <div className="font-medium text-text-primary truncate">{it.name || it.id}</div>
                            {it.imageUrl && (
                              <div className="relative w-full aspect-video mt-1 rounded overflow-hidden cursor-pointer group" onClick={() => setLightbox({ isOpen: true, src: it.imageUrl, alt: it.name })}>
                                <img src={it.imageUrl} className="w-full h-full object-contain" referrerPolicy="no-referrer" />
                                <div className="absolute inset-0 bg-black/30 opacity-0 group-hover:opacity-100 transition-opacity flex items-center justify-center">
                                  <Eye className="w-5 h-5 text-white" />
                                </div>
                              </div>
                            )}
                          </div>
                        ))}
                      </div>
                    )}
                    </div>
                  )
                })}
              </div>
            </div>
          </div>
        )}

        {/* 批量生成 modal（Pavo 风格 X steps 进度） */}
        {showBatchModal && (
          <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
            <div className="w-full max-w-3xl max-h-[90vh] overflow-hidden flex flex-col rounded-2xl bg-bg-surface border border-border-default shadow-xl">
              <div className="px-5 py-3 flex items-center justify-between border-b border-border-default">
                <h3 className="font-semibold text-text-primary flex items-center gap-1.5">
                  <Rocket className="w-4 h-4 text-orange-500" />
                  批量生成{TYPE_META[activeType].label}
                  <span className="text-xs text-text-muted font-normal ml-1">（Pavo 风格 X steps 进度）</span>
                </h3>
                <button onClick={closeBatchModal} className="text-text-muted hover:text-text-primary">
                  <X className="w-5 h-5" />
                </button>
              </div>
              <div className="flex-1 overflow-y-auto p-5 space-y-4">
                {!batchTaskId ? (
                  <>
                    <div>
                      <label className="block text-xs font-semibold text-text-muted mb-1.5">
                        共享特征 <span className="text-text-muted font-normal">（可选，用于保持一致性）</span>
                      </label>
                      <input
                        type="text"
                        value={batchGlobalFeatures}
                        onChange={(e) => setBatchGlobalFeatures(e.target.value)}
                        placeholder="例：3D国漫风格 / 玄幻风 / 电影质感"
                        className="w-full px-3 py-2 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm focus:outline-none focus:ring-1 focus:ring-primary"
                      />
                    </div>
                    <div>
                      <label className="block text-xs font-semibold text-text-muted mb-1.5">
                        资产列表（一行一条，可选 <code className="text-xs bg-bg-elevated px-1 rounded">资产名 | 单独特征</code> 格式）
                      </label>
                      <textarea
                        value={batchPrompts}
                        onChange={(e) => setBatchPrompts(e.target.value)}
                        placeholder={`苏惊鸿 | 18岁少年将军，银白长发，红色战甲
林婉儿 | 16岁少女医师，黑色双马尾，碧绿长裙
青云山主 | 50岁道长，白发白须，紫色道袍`}
                        rows={8}
                        className="w-full px-3 py-2 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm font-mono focus:outline-none focus:ring-1 focus:ring-primary resize-none"
                      />
                      <div className="mt-1.5 flex items-center justify-between text-xs text-text-muted">
                        <span>已输入 <b className="text-text-primary">{batchPrompts.split('\n').filter(s => s.trim()).length}</b> 条</span>
                        <span>预计耗时：~30-60s/张（并行）</span>
                      </div>
                    </div>
                  </>
                ) : (
                  <BatchProgress
                    progress={batchProgress.progress}
                    done={batchProgress.done}
                    total={batchProgress.total}
                    currentStep={batchProgress.currentStep}
                    status={batchProgress.status}
                    results={batchProgress.results}
                    error={batchProgress.error}
                    title="批量生成中"
                  />
                )}
              </div>
              <div className="px-5 py-3 border-t border-border-default flex items-center justify-end gap-2">
                <button onClick={closeBatchModal} className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary">
                  关闭
                </button>
                {!batchTaskId && (
                  <button
                    onClick={runBatchGenerate}
                    disabled={!batchPrompts.split('\n').some(s => s.trim())}
                    className="px-5 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-gradient-to-r from-amber-500 to-orange-500 text-text-inverse hover:scale-105 disabled:opacity-50 disabled:cursor-not-allowed transition-transform"
                  >
                    <Rocket className="w-4 h-4" />开始批量生成
                  </button>
                )}
                {batchTaskId && batchProgress.status === 'completed' && (
                  <button
                    onClick={finishBatchImport}
                    disabled={(batchProgress.results || []).filter(r => r.url).length === 0}
                    className="px-5 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50"
                  >
                    <Check className="w-4 h-4" />
                    导入到资产库（{(batchProgress.results || []).filter(r => r.url).length} 个）
                  </button>
                )}
              </div>
            </div>
          </div>
        )}

        {/* 底部 */}
        <div className="mt-8 flex items-center justify-between">
          <button onClick={() => onNavigate('asset')} className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary">
            <ChevronLeft className="w-4 h-4 inline" /> 返回素材提取
          </button>
          <button onClick={() => onNavigate('storyboard')} className="px-5 py-2.5 rounded-xl font-medium text-text-secondary hover:text-text-primary flex items-center gap-1.5">
            继续分镜 <ChevronRight className="w-4 h-4" />
          </button>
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
