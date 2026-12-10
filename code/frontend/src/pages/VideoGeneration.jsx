import { useState, useEffect } from 'react'
import { Sparkles, Play, Film, Image, Video, Loader2, ChevronRight, RotateCcw, ArrowLeft, Wand2, Rewind, FastForward, SkipBack, SkipForward, Download, Check, ChevronDown } from 'lucide-react'
import axios from 'axios'
import ModelToggle from '../components/ModelToggle'
import { useTaskProgress } from '../hooks/useTaskProgress'
import BatchProgress from '../components/BatchProgress'

// timeline 归一化为字符串数组
function normalizeTimelineArr(t) {
  if (!t) return []
  if (Array.isArray(t)) return t.map(String).filter(Boolean)
  return String(t).split(',').map((s) => s.trim()).filter(Boolean)
}

// 关键帧 role 的元信息（与 Storyboard.jsx 保持一致）
// 基于 seedance-20 的 FLF2V（首尾帧）模式：
// - 1 帧：仅首帧（I2V）
// - 2 帧：首帧 + 尾帧（FLF2V，模型自生成过渡）
// - 3 帧：首帧 + 转折帧 + 尾帧
const ROLE_META = {
  start:    { label: '首帧',   sub: '动作开端',     Icon: Rewind },
  turn:     { label: '转折帧', sub: '核心转折瞬间', Icon: Sparkles },
  end:      { label: '尾帧',   sub: '动作收尾',     Icon: FastForward },
  // 以下保留用于向后兼容旧数据
  middle:   { label: '高潮帧', sub: '动作高潮瞬间', Icon: Sparkles },
  middle1:  { label: '中段1',  sub: '动作进行中',   Icon: Play },
  middle2:  { label: '中段2',  sub: '动作进行中',   Icon: Play },
  transit1: { label: '过渡1',  sub: '动作过渡',     Icon: SkipBack },
  transit2: { label: '过渡2',  sub: '动作过渡',     Icon: SkipForward },
}

// 兼容旧数据：旧分镜没有 frames 字段，按旧 complexity 计算帧数补上
function ensureFrames(data) {
  if (!Array.isArray(data)) return data
  return data.map((s, i) => {
    const count = pickKeyframeCount(s.complexity, s.duration)
    const roles = buildKeyframeRoles(count)
    const frames = s.frames || {}
    // 确保所有 role 都存在
    roles.forEach((role) => {
      if (!frames[role]) frames[role] = { url: '', prompt: '' }
    })
    return {
      id: s.id || i + 1,
      ...s,
      complexity: s.complexity || 'normal',
      keyframeCount: count,
      frames,
    }
  })
}

// 关键帧数量：基于 seedance-20 的 FLF2V（首尾帧）模式
// simple = 1 张（仅首帧，I2V 模式）
// normal = 2 张（首帧+尾帧，FLF2V 模式，视频模型自生成过渡）
// complex = 3 张（首帧+转折帧+尾帧，仅当中间有重大转折时）
function pickKeyframeCount(complexity, duration) {
  // 短时长强制减少帧数
  if (duration === '5s') return 1
  if (duration === '8s') {
    if (complexity === 'simple') return 1
    return 2  // 8s 最多2帧
  }
  // 10s 和 15s
  if (complexity === 'simple') return 1
  if (complexity === 'complex') return 3
  return 2  // normal
}

// 根据关键帧数量生成 role 列表
// 1: [start]            — I2V 模式，仅首帧
// 2: [start, end]       — FLF2V 模式，首帧+尾帧
// 3: [start, turn, end] — 带转折的 FLF2V，首帧+转折帧+尾帧
function buildKeyframeRoles(count) {
  if (count === 1) return ['start']
  if (count === 2) return ['start', 'end']
  if (count >= 3) return ['start', 'turn', 'end']
  return ['start', 'end']
}

// 按 shot.duration 选 numFrames（必须 8n+1，最大 441）
// 5s=121, 8s=193, 10s=241, 15s=361
function pickNumFrames(duration) {
  if (duration === '5s') return 121
  if (duration === '8s') return 193
  if (duration === '10s') return 241
  if (duration === '15s') return 361
  return 121
}

// FLF2V 视频提示词（基于 seedance-20 首尾帧过渡模式）
// 视频模型接收首帧（+尾帧）图片，自动生成中间过渡
// 提示词只需描述：
//   1. 起始状态（首帧已由图片确立）
//   2. 结束状态（尾帧已由图片确立，2帧/3帧模式时）
//   3. 中间过渡的运动轨迹和节奏指引
// 不再逐帧 step 列出，避免视频模型误解为多次剪辑或重复渲染
function buildVideoPrompt(shot) {
  const scene = shot.scene || ''
  const character = shot.character || ''
  const shotType = shot.shotType || '中景'
  const duration = shot.duration || 5
  const durNum = typeof duration === 'string' ? parseInt(duration) || 5 : duration
  const environment = shot.environment || ''
  const segments = Array.isArray(shot.segments) ? shot.segments : []

  // 兼容旧数据：如果没有 keyframeCount 则按 complexity+duration 推算
  const count = shot.keyframeCount || pickKeyframeCount(shot.complexity, shot.duration)
  const roles = buildKeyframeRoles(count)

  const shotTypeMap = {
    '远景': 'wide shot', '中远景': 'medium wide shot', '中景': 'medium shot',
    '近景': 'close-up shot', '特写': 'extreme close-up', '中近景': 'medium close-up',
    '俯拍': 'top-down shot', '仰拍': 'low-angle shot', '过肩': 'over-the-shoulder',
  }
  const shotTypeEn = shotTypeMap[shotType] || shotType

  // 从帧提示词提取状态（适配新Pavo结构化格式）
  const framePrompts = {}
  roles.forEach(role => {
    framePrompts[role] = shot.frames?.[role]?.prompt || ''
  })

  const startState = extractActionFromPrompt(framePrompts.start) || `${character}初始状态`
  const endState = extractActionFromPrompt(framePrompts.end) || `${character}完成动作`
  const turnState = framePrompts.turn ? extractActionFromPrompt(framePrompts.turn) : ''

  // Pavo时间戳结构：将时长均分为动作节拍
  const beats = buildTimestampBeats(durNum, startState, turnState, endState, roles.length, segments)

  // 运镜
  const movement = segments[0]?.movement || '固定'
  const cameraDesc = buildCameraDesc(movement, shotTypeEn)

  // 组装Pavo风格视频prompt
  const parts = [
    `[风格] 3D国风写实电影质感，PBR材质，电影级体积光，16:9宽银幕，8K画质`,
    `[场景] ${scene}${environment ? '，' + environment : ''}`,
    `[角色] ${character}——全程保持面部特征、发型、服装一致`,
    `[景别] ${shotTypeEn}`,
    `[摄影] ${cameraDesc}`,
    `[时间线]`,
    ...beats,
    `[约束] 动作连贯无跳帧，角色身份全程锁定，无多余角色出现，无画面闪烁`,
  ]
  // 参考图声明：让视频模型知道上传图控制什么（豆包=全能参考/首帧；星辰=input_reference）
  const hasStartFrame = Boolean(shot.frames?.start?.url)
  if (hasStartFrame) {
    parts.push(`[参考图] 上传的首帧图 = 镜头 start 帧：控制人物形象、服装、构图与初始状态，视频从该画面开始运动；人物面部与服装以图为准，提示词只补充动作与运镜`)
  }
  return parts.filter(Boolean).join('\n')
}

// 构建时间戳动作节拍
function buildTimestampBeats(durNum, startState, turnState, endState, frameCount, segments) {
  const beats = []
  if (frameCount === 1) {
    // 单帧模式：从首帧状态自然延展
    beats.push(`0-${durNum}s: ${startState}，动作自然延展至静止收束`)
  } else if (frameCount === 2) {
    // 双帧模式：首→尾
    const mid = Math.round(durNum / 2)
    beats.push(`0-${mid}s: ${startState}，动作启动并加速`)
    beats.push(`${mid}-${durNum}s: 动作过渡至${endState}，减速收束定格`)
  } else {
    // 三帧模式：首→转折→尾
    const t1 = Math.round(durNum / 3)
    const t2 = Math.round(durNum * 2 / 3)
    beats.push(`0-${t1}s: ${startState}，蓄力启动`)
    beats.push(`${t1}-${t2}s: ${turnState || '动作推进至高潮转折点'}，速度达到峰值`)
    beats.push(`${t2}-${durNum}s: 从转折收束至${endState}，减速定格`)
  }
  // 如果有segments中的action描述，补充细节
  if (segments.length > 0 && segments[0]?.action) {
    beats.push(`[动作细节] ${segments.map(s => s.action).filter(Boolean).join('；')}`)
  }
  return beats
}

// 运镜描述
function buildCameraDesc(movement, shotTypeEn) {
  const moveMap = {
    '推': 'slow push-in toward subject',
    '拉': 'gradual pull-back revealing environment',
    '摇': 'smooth pan following subject',
    '移': 'lateral tracking shot',
    '跟': 'dynamic tracking locked on subject',
    '升': 'crane up revealing scale',
    '降': 'crane down to eye level',
    '固定': 'static locked-off camera',
  }
  const moveEn = moveMap[movement] || `smooth cinematic ${movement}`
  return `${moveEn}, ${shotTypeEn}, cinematic framing, identity-locked`
}

// 从帧图提示词中提取核心动作描述（适配Pavo结构化格式）
function extractActionFromPrompt(prompt) {
  if (!prompt) return ''
  // Pavo新格式：【画面内容】\nxxx
  const m1 = prompt.match(/【画面内容】\s*\n?\s*([^\n【]+)/)
  if (m1) return m1[1].trim()
  // 兼容旧格式：【核心瞬间】
  const m2 = prompt.match(/【核心瞬间】\s*\n?\s*([^\n]+)/)
  if (m2) return m2[1].trim()
  // 兼容更旧格式：Action: xxx
  const m3 = prompt.match(/Action:\s*(.+?)(\n|$)/i)
  if (m3) return m3[1].trim()
  // 兜底：取第一行非【】开头的内容
  const lines = prompt.split('\n').filter(l => l.trim() && !l.startsWith('【'))
  return lines.length > 0 ? lines[0].trim().slice(0, 80) : ''
}

export default function VideoGeneration({ currentProject, onNavigate }) {
  const [aiModel, setAiModel] = useState('doubao')
  const [storyboardData, setStoryboardData] = useState(null)
  const [videoClips, setVideoClips] = useState({})  // { [shotId]: { url, duration, prompt, status } }
  // 提示词润化（方向2）：每镜独立的面板状态
  const [polishOpen, setPolishOpen] = useState({})     // { [shotId]: bool }
  const [polishIdea, setPolishIdea] = useState({})     // { [shotId]: 输入想法 }
  const [polishStyle, setPolishStyle] = useState({})   // { [shotId]: 风格 id }
  const [polishResult, setPolishResult] = useState({}) // { [shotId]: { polished, original } }
  const [polishing, setPolishing] = useState({})       // { [shotId]: bool }
  const [promptOverrides, setPromptOverrides] = useState({}) // { [shotId]: 确认使用的润化提示词 }
  const [styleOptions, setStyleOptions] = useState([]) // 风格库
  const [loading, setLoading] = useState({})  // { [shotId]: true/false }
  const [globalLoading, setGlobalLoading] = useState(false)
  const [error, setError] = useState(null)
  const [mergedVideo, setMergedVideo] = useState(null)  // 合成后的成片
  const [merging, setMerging] = useState(false)  // 正在合成
  // 🚀 视频批量生成 sub-step 进度（Pavo 风格 X steps）
  const [batchTaskId, setBatchTaskId] = useState(null)
  const batchProgress = useTaskProgress(batchTaskId, { interval: 2000 })  // 视频生成慢，2s 轮询一次

  // 从 currentProject 恢复分镜数据 + 视频数据
  useEffect(() => {
    if (!currentProject?.storyboardData) {
      setStoryboardData(null)
      return
    }
    try {
      const parsed = ensureFrames(JSON.parse(currentProject.storyboardData))
      setStoryboardData(parsed)
    } catch (e) {
      console.error('Failed to parse storyboard data:', e)
      setStoryboardData(null)
    }
    // 恢复 videoData
    if (currentProject?.videoData) {
      try {
        setVideoClips(JSON.parse(currentProject.videoData))
      } catch (e) {
        console.warn('videoData parse failed:', e)
      }
    }
  }, [currentProject])

  // 检查某个分镜是否已生成全部关键帧图
  const allFramesReady = (shot) => {
    if (!shot?.frames) return false
    return Object.values(shot.frames).every((f) => f?.url)
  }

  // 保存分镜+视频数据到 project（落库）
  const persistVideoData = async (nextClips) => {
    if (!currentProject) return
    try {
      await axios.put(`/api/projects/${currentProject.id}`, {
        videoData: JSON.stringify(nextClips),
        currentStep: 8,
      }, { timeout: 30000 })
    } catch (e) {
      console.warn('Save videoData failed:', e)
    }
  }

  // 该镜角色 → 角色卡 URL（cast 参考，多图一致性）
  const buildCharacterCardRefs = (shot) => {
    const refs = []
    try {
      const imageData = currentProject?.imageData ? JSON.parse(currentProject.imageData) : {}
      const chars = imageData.characters || {}
      const names = shot.characters || (shot.character ? [shot.character] : [])
      for (const name of names) {
        const key = Object.keys(chars).find((k) => k.trim() === String(name).trim())
        const url = key ? chars[key]?.card?.url : null
        if (url) refs.push(url)
      }
    } catch (e) { console.warn('角色卡解析失败', e) }
    return refs
  }

  // 风格库加载
  useEffect(() => {
    axios.get('/api/ai/video/prompt/styles')
      .then((res) => setStyleOptions(res.data?.styles || []))
      .catch(() => setStyleOptions([]))
  }, [])

  // 润化提示词：粗想法（默认用当前镜头自动拼的提示词）+ 风格 → 规范视频提示词
  const polishPrompt = async (shot) => {
    const shotId = shot.id
    const idea = (polishIdea[shotId] ?? '').trim() || buildVideoPrompt(shot)
    setPolishing((s) => ({ ...s, [shotId]: true }))
    try {
      const res = await axios.post('/api/ai/video/prompt/polish', {
        idea,
        styleId: polishStyle[shotId] || '',
      }, { timeout: 300000 })
      setPolishResult((s) => ({
        ...s,
        [shotId]: { polished: res.data?.polished || '', original: res.data?.original || idea },
      }))
    } catch (e) {
      alert('润化失败：' + (e.response?.data?.error || e.message))
    } finally {
      setPolishing((s) => ({ ...s, [shotId]: false }))
    }
  }

  const updatePolished = (shotId, text) => {
    setPolishResult((s) => ({ ...s, [shotId]: { ...(s[shotId] || {}), polished: text } }))
  }

  // 单个分镜生成视频
  const generateClip = async (shot) => {
    const shotId = shot.id
    if (!allFramesReady(shot)) {
      alert('请先在分镜页生成该镜头的全部关键帧图')
      return
    }
    setLoading((s) => ({ ...s, [shotId]: true }))
    setError(null)
    try {
      const prompt = promptOverrides[shotId] || buildVideoPrompt(shot)
      const numFrames = pickNumFrames(shot.duration)
      // 首帧图片 URL：用于首尾帧引导，确保视频与关键帧视觉一致
      const firstFrameUrl = shot.frames?.start?.url || ''
      // 角色卡参考图（cast 参考，多图一致性）
      const refImages = buildCharacterCardRefs(shot)
      // 视频生成耗时 2-3 分钟，前端 axios timeout 5 分钟
      const response = await axios.post('/api/ai/video/generate', {
        prompt,
        numFrames,
        frameRate: 24,
        firstFrameUrl,
        refImages,
        model: aiModel,
      }, { timeout: 300000 })
      const url = response.data?.url
      if (!url) throw new Error('未获取到视频 URL')
      const next = {
        ...videoClips,
        [shotId]: {
          url,
          duration: response.data?.duration || (numFrames / 24),
          prompt,
          status: 'completed',
          generatedAt: new Date().toISOString(),
        }
      }
      setVideoClips(next)
      await persistVideoData(next)
    } catch (e) {
      console.error('Generate video failed:', e)
      const msg = e.code === 'ECONNABORTED'
        ? '视频生成超时（>5 分钟），请重试'
        : (e.message || '视频生成失败')
      setError(`镜头 ${shotId}: ${msg}`)
    }
    setLoading((s) => ({ ...s, [shotId]: false }))
  }

  // 一键生成所有分镜视频（并行批量 + sub-step 进度）⭐
  // 灵感来自 Pavo 14 镜头并行生成：调用 /api/ai/video/batch（Flux.parallel 限 8 路并发）
  // 跳过已完成的 shot，已完成的不重复生成
  const generateAll = async () => {
    if (!storyboardData) return
    const ready = storyboardData.filter(allFramesReady)
    if (ready.length === 0) {
      alert('还没有分镜的关键帧齐全，请先在分镜页生成所有关键帧图')
      return
    }
    // 过滤掉已完成的 shot
    const pending = ready.filter((s) => videoClips[s.id]?.status !== 'completed')
    if (pending.length === 0) {
      alert('所有分镜视频都已生成完毕！如需重新生成单个，请用「重新生成」按钮')
      return
    }

    setGlobalLoading(true)
    setError(null)
    setMergedVideo(null)  // 重新生成时清空成片

    // 构造 jobs：每个 shot 一个 job，传入首帧图片 URL 用于首尾帧引导
    const jobs = pending.map((shot) => {
      const prompt = buildVideoPrompt(shot)
      const numFrames = pickNumFrames(shot.duration)
      const firstFrameUrl = shot.frames?.start?.url || ''
      return {
        shotId: String(shot.id),
        label: `镜头 ${shot.id} · ${shot.shotType || '中景'}`,
        prompt,
        numFrames,
        frameRate: 24,
        firstFrameUrl,
        refImages: buildCharacterCardRefs(shot),
        model: aiModel,
      }
    })

    // 提交批量任务（后端立即返回 taskId）
    setBatchTaskId(null)
    setTimeout(async () => {
      try {
        const res = await axios.post('/api/ai/video/batch', { jobs }, { timeout: 15000 })
        setBatchTaskId(res.data.taskId)
        console.log('[视频批量] 任务已提交:', res.data)
      } catch (e) {
        console.error('[视频批量] 提交失败:', e)
        setError('提交批量任务失败：' + (e.response?.data?.error || e.message))
        setGlobalLoading(false)
      }
    }, 50)
  }

  // 监听 batchProgress 变化，completed 时把结果合并到 videoClips
  useEffect(() => {
    if (batchProgress.status === 'completed' && batchProgress.results?.length > 0) {
      const next = { ...videoClips }
      let successCount = 0
      batchProgress.results.forEach((r) => {
        if (r.url && r.shotId) {
          next[r.shotId] = {
            url: r.url,
            duration: r.duration,
            prompt: r.prompt,
            status: 'completed',
            generatedAt: new Date().toISOString(),
          }
          successCount += 1
        } else if (r.error && r.shotId) {
          console.warn(`[视频批量] 镜头 ${r.shotId} 生成失败:`, r.error)
        }
      })
      setVideoClips(next)
      persistVideoData(next)
      setGlobalLoading(false)
      console.log(`[视频批量] 完成: ${successCount}/${batchProgress.results.length} 个视频`)
      // 5s 后自动隐藏进度面板（让用户看结果）
      setTimeout(() => setBatchTaskId(null), 5000)
    } else if (batchProgress.status === 'failed') {
      setError('批量视频生成失败：' + (batchProgress.error || '未知错误'))
      setGlobalLoading(false)
    }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [batchProgress.status])

  // 清空某个分镜视频（重新生成用）
  const clearClip = (shotId) => {
    const next = { ...videoClips }
    delete next[shotId]
    setVideoClips(next)
    persistVideoData(next)
  }

  // 自动合成成片：把所有已生成的 videoClips 按 shotId 顺序拼接
  const mergeFinalVideo = async () => {
    if (!storyboardData) return
    const completedShots = storyboardData.filter((s) => videoClips[s.id]?.status === 'completed')
    if (completedShots.length === 0) {
      alert('还没有已生成的视频片段，请先生成所有分镜视频')
      return
    }
    if (completedShots.length < storyboardData.length) {
      const confirmed = confirm(`还有 ${storyboardData.length - completedShots.length} 个分镜未生成视频，是否仍要合成现有 ${completedShots.length} 段？`)
      if (!confirmed) return
    }
    setMerging(true)
    setError(null)
    setMergedVideo(null)
    try {
      const videoUrls = completedShots.map((s) => videoClips[s.id].url)
      const r = await axios.post('/api/video/merge', {
        videoUrls,
      }, { timeout: 600000 })  // 10 分钟（含下载 + 拼接 + 上传）
      setMergedVideo(r.data)
    } catch (e) {
      console.error('Merge failed:', e)
      const msg = e.code === 'ECONNABORTED' ? '成片合成超时（>10 分钟）' : (e.response?.data?.error || e.message || '成片失败')
      setError('合成失败：' + msg)
    }
    setMerging(false)
  }

  // 统计
  const totalShots = storyboardData?.length || 0
  const readyShots = storyboardData?.filter(allFramesReady).length || 0
  const completedClips = storyboardData?.filter((s) => videoClips[s.id]?.status === 'completed').length || 0

  // ===== 空状态 =====
  if (!storyboardData || totalShots === 0) {
    return (
      <div className="min-h-screen pt-16 bg-bg-page">
        <div className="max-w-4xl mx-auto px-4 lg:px-8 py-16">
          <div className="text-center">
            <Film className="w-16 h-16 text-text-muted mx-auto mb-4" />
            <h2 className="text-2xl font-bold text-text-primary mb-2">暂无分镜脚本</h2>
            <p className="text-text-secondary mb-6">
              请先在分镜制作页面生成分镜和关键帧图
            </p>
            <button
              onClick={() => onNavigate('storyboard')}
              className="px-6 py-3 rounded-xl font-semibold bg-primary text-text-inverse hover:bg-primary-hover transition-colors"
            >
              前往分镜制作
            </button>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        {/* 顶部标题 + 概览 */}
        <div className="mb-6 flex flex-col lg:flex-row lg:items-end justify-between gap-4">
          <div>
            <div className="flex items-center gap-3 mb-2">
              <h1 className="text-2xl lg:text-3xl font-bold text-text-primary">视频生成</h1>
              <ModelToggle aiModel={aiModel} setAiModel={setAiModel} />
            </div>
            <p className="text-text-secondary text-sm">
              每个分镜用全部关键帧（首帧 → 中间帧 → 尾帧，按 AI 评估的复杂度智能张数）按动作流生成视频片段
            </p>
          </div>
          <div className="flex items-center gap-3">
            <div className="px-4 py-2 rounded-lg bg-bg-surface border border-border-default text-sm">
              <span className="text-text-muted">分镜 </span>
              <span className="font-semibold text-text-primary">{totalShots}</span>
              <span className="text-text-muted mx-2">·</span>
              <span className="text-text-muted">关键帧齐全 </span>
              <span className={`font-semibold ${readyShots === totalShots ? 'text-[#22c55e]' : 'text-text-primary'}`}>
                {readyShots}/{totalShots}
              </span>
              <span className="text-text-muted mx-2">·</span>
              <span className="text-text-muted">已生视频 </span>
              <span className="font-semibold text-primary">{completedClips}/{totalShots}</span>
            </div>
            <button
              onClick={generateAll}
              disabled={globalLoading || readyShots === 0}
              className="px-5 py-2.5 rounded-xl font-semibold text-sm flex items-center gap-2 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-105 disabled:opacity-50 disabled:cursor-not-allowed transition-all"
            >
              {globalLoading ? <Loader2 className="w-4 h-4 animate-spin" /> : <Wand2 className="w-4 h-4" />}
              {globalLoading ? '批量生成中...' : '一键生成所有视频'}
            </button>
            <button
              onClick={mergeFinalVideo}
              disabled={merging || completedClips === 0}
              className="px-5 py-2.5 rounded-xl font-semibold text-sm flex items-center gap-2 bg-[#22c55e] text-text-inverse hover:bg-[#22c55e]/90 disabled:opacity-50 disabled:cursor-not-allowed transition-all"
              title="用 ffmpeg 拼接所有已生成视频片段为最终成片"
            >
              {merging ? <Loader2 className="w-4 h-4 animate-spin" /> : <Film className="w-4 h-4" />}
              {merging ? '合成中...' : '合成成片'}
            </button>
          </div>
        </div>

        {/* 🚀 视频批量生成 sub-step 进度面板（Pavo 风格 X steps） */}
        {batchTaskId && (
          <div className="mb-6">
            <BatchProgress
              progress={batchProgress.progress}
              done={batchProgress.done}
              total={batchProgress.total}
              currentStep={batchProgress.currentStep}
              status={batchProgress.status}
              results={batchProgress.results}
              error={batchProgress.error}
              title="视频批量生成中"
            />
          </div>
        )}

        {/* 成片展示 */}
        {mergedVideo && (
          <div className="mb-6 p-5 rounded-xl bg-gradient-to-r from-[#22c55e]/10 to-primary/10 border border-[#22c55e]/30">
            <div className="flex items-center justify-between mb-3">
              <div className="flex items-center gap-2">
                <Check className="w-5 h-5 text-[#22c55e]" />
                <h3 className="text-lg font-bold text-text-primary">成片已生成</h3>
                <span className="text-xs text-text-muted">
                  {(mergedVideo.size / 1024 / 1024).toFixed(1)} MB
                </span>
              </div>
              <a
                href={mergedVideo.url}
                target="_blank"
                rel="noreferrer"
                className="px-4 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default"
              >
                <Download className="w-4 h-4" />下载 / 新窗口打开
              </a>
            </div>
            <video
              src={mergedVideo.url}
              controls
              className="w-full max-w-4xl mx-auto aspect-video bg-black rounded-lg"
              preload="metadata"
            />
          </div>
        )}

        {error && (
          <div className="mb-4 p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400">
            {error}
          </div>
        )}

        {/* 分镜视频列表 */}
        <div className="space-y-6">
          {storyboardData.map((shot, idx) => {
            const shotId = shot.id
            const clip = videoClips[shotId]
            const isGen = !!loading[shotId] || globalLoading
            const ready = allFramesReady(shot)
            const roles = Object.keys(shot.frames || {})
            const gridCols = roles.length <= 1 ? 'grid-cols-1'
              : roles.length === 2 ? 'grid-cols-2'
              : roles.length <= 3 ? 'grid-cols-3'
              : roles.length === 4 ? 'grid-cols-4'
              : 'grid-cols-5'
            return (
              <div key={shotId} className="p-6 rounded-xl bg-bg-surface border border-border-default">
                {/* 标题 */}
                <div className="flex items-center justify-between mb-4">
                  <div className="flex items-center gap-3">
                    <div className="w-10 h-10 rounded-lg bg-primary/20 flex items-center justify-center text-lg font-bold text-primary">
                      {shotId}
                    </div>
                    <div>
                      <h3 className="font-semibold text-text-primary">
                        镜头 {shotId} · {shot.shotType}
                      </h3>
                      <p className="text-xs text-text-muted">
                        时长 {shot.duration || '15s'} · {shot.complexity === 'simple' ? '简单镜头' : shot.complexity === 'complex' ? '复杂镜头' : '普通镜头'} · {roles.length} 个关键帧
                        {!ready && <span className="text-yellow-400 ml-2">· 关键帧未齐全</span>}
                      </p>
                    </div>
                  </div>
                  <div className="flex items-center gap-2">
                    {clip?.status === 'completed' && (
                      <button
                        onClick={() => clearClip(shotId)}
                        className="px-3 py-1.5 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default transition-colors"
                        title="清空后重新生成"
                      >
                        <RotateCcw className="w-3 h-3" />清空
                      </button>
                    )}
                    <button
                      onClick={() => setPolishOpen((s) => ({ ...s, [shotId]: !s[shotId] }))}
                      className={`px-3 py-1.5 rounded-lg text-xs font-medium flex items-center gap-1.5 border transition-colors ${
                        promptOverrides[shotId]
                          ? 'bg-emerald-500/10 text-emerald-400 border-emerald-500/30'
                          : 'bg-bg-elevated text-text-secondary hover:text-text-primary border-border-default'
                      }`}
                      title="润化提示词（可编辑后再生成）"
                    >
                      <Wand2 className="w-3 h-3" />{promptOverrides[shotId] ? '润化✓' : '润化'}
                    </button>
                    <button
                      onClick={() => generateClip(shot)}
                      disabled={isGen || !ready}
                      className="px-4 py-2 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                    >
                      {isGen && !clip ? (
                        <Loader2 className="w-4 h-4 animate-spin" />
                      ) : (
                        <Video className="w-4 h-4" />
                      )}
                      {isGen && !clip ? '生成中...' : (clip ? '重新生成' : '生成本镜头视频')}
                    </button>
                  </div>
                </div>

                {/* 提示词润化面板（方向2） */}
                {polishOpen[shotId] && (
                  <div className="mb-4 p-4 rounded-lg bg-bg-elevated border border-border-default space-y-3">
                    <div className="flex items-center justify-between">
                      <span className="text-sm font-medium text-text-primary flex items-center gap-1.5">
                        <Wand2 className="w-4 h-4 text-primary" /> 润化提示词
                      </span>
                      {promptOverrides[shotId] && (
                        <span className="text-[11px] text-emerald-400 flex items-center gap-1">
                          <Check className="w-3 h-3" /> 已使用润化提示词生成
                          <button onClick={() => setPromptOverrides((s) => { const n = { ...s }; delete n[shotId]; return n })}
                            className="text-text-muted hover:text-text-primary underline ml-1">还原</button>
                        </span>
                      )}
                    </div>
                    <div className="grid grid-cols-1 md:grid-cols-3 gap-2">
                      <textarea
                        rows={2}
                        value={polishIdea[shotId] ?? ''}
                        onChange={(e) => setPolishIdea((s) => ({ ...s, [shotId]: e.target.value }))}
                        placeholder="粗糙想法（留空 = 用当前镜头自动拼的提示词）"
                        className="md:col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary"
                      />
                      <div className="flex flex-col gap-2">
                        <select
                          value={polishStyle[shotId] || ''}
                          onChange={(e) => setPolishStyle((s) => ({ ...s, [shotId]: e.target.value }))}
                          className="px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary"
                        >
                          <option value="">默认风格（写实电影感）</option>
                          {styleOptions.map((st) => (
                            <option key={st.id} value={st.id}>{st.label}</option>
                          ))}
                        </select>
                        <button
                          onClick={() => polishPrompt(shot)}
                          disabled={!!polishing[shotId]}
                          className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center justify-center gap-1 disabled:opacity-50"
                        >
                          {polishing[shotId] ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Sparkles className="w-3.5 h-3.5" />}
                          {polishing[shotId] ? '润化中…（约 1 分钟）' : '润化'}
                        </button>
                      </div>
                    </div>
                    {polishResult[shotId] && (
                      <div className="space-y-2">
                        <label className="block text-xs text-text-secondary">
                          润化结果（可编辑）
                          <textarea
                            rows={7}
                            value={polishResult[shotId].polished}
                            onChange={(e) => updatePolished(shotId, e.target.value)}
                            className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary font-mono"
                          />
                        </label>
                        <details className="text-xs text-text-muted">
                          <summary className="cursor-pointer hover:text-text-primary">原文对照</summary>
                          <pre className="mt-1 p-2 rounded bg-bg-page whitespace-pre-wrap break-all">{polishResult[shotId].original}</pre>
                        </details>
                        <div className="flex items-center gap-2">
                          <button
                            onClick={() => {
                              setPromptOverrides((s) => ({ ...s, [shotId]: polishResult[shotId].polished }))
                              setPolishOpen((s) => ({ ...s, [shotId]: false }))
                            }}
                            className="px-3 py-1.5 rounded-md text-xs bg-emerald-600 text-white hover:opacity-90 flex items-center gap-1"
                          >
                            <Check className="w-3.5 h-3.5" /> 确认使用此提示词
                          </button>
                          <button
                            onClick={() => updatePolished(shotId, polishResult[shotId].original)}
                            className="px-3 py-1.5 rounded-md text-xs bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default"
                          >
                            还原为原文
                          </button>
                        </div>
                      </div>
                    )}
                  </div>
                )}

                {/* 关键帧预览（动态 N 张） */}
                <div className={`grid ${gridCols} gap-3 mb-4`}>
                  {roles.map((role) => {
                    const meta = ROLE_META[role] || { label: role, sub: '', Icon: Image }
                    const Icon = meta.Icon
                    const f = shot.frames?.[role] || { url: '', prompt: '' }
                    return (
                      <div key={role} className="rounded-lg bg-bg-elevated border border-border-default overflow-hidden">
                        <div className="px-2.5 py-1.5 flex items-center justify-between border-b border-border-default">
                          <span className="flex items-center gap-1.5 text-xs font-medium text-text-primary">
                            <Icon className="w-3 h-3 text-primary" />{meta.label}
                          </span>
                          <span className="text-[10px] text-text-muted">{meta.sub}</span>
                        </div>
                        <div className="aspect-video bg-bg-page relative">
                          {f.url ? (
                            <img src={f.url} alt={`${meta.label}-${shotId}`} className="w-full h-full object-contain" />
                          ) : (
                            <div className="w-full h-full flex items-center justify-center text-text-muted">
                              <div className="text-center">
                                <Image className="w-6 h-6 mx-auto mb-1" />
                                <span className="text-[10px]">未生成</span>
                              </div>
                            </div>
                          )}
                        </div>
                      </div>
                    )
                  })}
                </div>

                {/* 分镜提示词展示（含时间轴各段剧情 + 视频生成提示词） */}
                <details className="mb-4 group">
                  <summary className="flex items-center justify-between cursor-pointer px-3 py-2 rounded-lg bg-bg-elevated/50 hover:bg-bg-elevated transition-colors list-none">
                    <span className="flex items-center gap-1.5 text-xs font-medium text-text-primary">
                      <Film className="w-3.5 h-3.5 text-primary" />
                      分镜提示词
                    </span>
                    <ChevronDown className="w-3.5 h-3.5 text-text-muted group-open:rotate-180 transition-transform" />
                  </summary>
                  <div className="mt-2 space-y-3 p-3 rounded-lg bg-bg-page border border-border-default">
                    {/* 时间轴各段剧情 */}
                    {shot.timeline && normalizeTimelineArr(shot.timeline).length > 0 && (
                      <div>
                        <p className="text-[11px] font-medium text-text-muted mb-1.5">时间轴剧情</p>
                        <div className="space-y-1">
                          {normalizeTimelineArr(shot.timeline).map((part, i) => {
                            const actions = normalizeTimelineArr(shot.timelineActions)
                            const actionText = actions[i] || ''
                            return (
                              <div key={i} className="text-xs text-text-secondary break-words leading-relaxed">
                                <span className="text-primary font-medium">[{part}]</span> {actionText || '—'}
                              </div>
                            )
                          })}
                        </div>
                      </div>
                    )}
                    {/* 视频生成提示词 */}
                    <div>
                      <p className="text-[11px] font-medium text-text-muted mb-1.5">视频生成提示词</p>
                      <textarea
                        readOnly
                        value={buildVideoPrompt(shot)}
                        className="w-full px-3 py-2 bg-bg-elevated text-[10px] text-text-secondary font-mono leading-relaxed resize-none border border-border-default rounded focus:outline-none"
                        style={{ minHeight: '100px' }}
                      />
                    </div>
                  </div>
                </details>

                {/* 视频结果 */}
                {clip?.status === 'completed' ? (
                  <div className="rounded-lg bg-bg-elevated border border-border-default overflow-hidden">
                    <div className="px-3 py-2 flex items-center justify-between border-b border-border-default">
                      <span className="flex items-center gap-2 text-sm font-medium text-text-primary">
                        <Play className="w-4 h-4 text-primary" />视频片段
                        <span className="text-[11px] text-text-muted font-normal">
                          时长 {clip.duration?.toFixed(1) || '?'}s · {shot.keyframeCount || 3} 个关键帧动作流
                        </span>
                      </span>
                      <a
                        href={clip.url}
                        target="_blank"
                        rel="noreferrer"
                        className="text-xs text-primary hover:underline"
                      >
                        新窗口打开
                      </a>
                    </div>
                    <video
                      src={clip.url}
                      controls
                      className="w-full aspect-video bg-black"
                      preload="metadata"
                    />
                  </div>
                ) : isGen ? (
                  <div className="rounded-lg bg-bg-elevated border border-border-default p-8 text-center">
                    <Loader2 className="w-10 h-10 text-primary animate-spin mx-auto mb-3" />
                    <p className="text-sm text-text-primary font-medium">
                      正在生成镜头 {shotId} 的视频...
                    </p>
                    <p className="text-xs text-text-muted mt-1">
                      基于 {shot.keyframeCount || 3} 个关键帧（{buildKeyframeRoles(shot.keyframeCount || 3).join(' → ')}）按动作流生成
                    </p>
                  </div>
                ) : (
                  <div className="rounded-lg bg-bg-elevated border border-dashed border-border-default p-6 text-center text-text-muted">
                    <Video className="w-8 h-8 mx-auto mb-2 opacity-50" />
                    <p className="text-sm">点击「生成本镜头视频」开始</p>
                    {!ready && (
                      <p className="text-xs text-yellow-400 mt-1">
                        请先在分镜页生成全部关键帧
                      </p>
                    )}
                  </div>
                )}
              </div>
            )
          })}
        </div>

        {/* 底部按钮 */}
        <div className="mt-8 flex items-center justify-between">
          <button
            onClick={() => onNavigate('storyboard')}
            className="px-5 py-2.5 rounded-xl font-medium flex items-center gap-2 text-text-secondary hover:text-text-primary transition-colors"
          >
            <ArrowLeft className="w-4 h-4" />
            返回分镜制作
          </button>
          <div className="flex items-center gap-3">
            <button
              onClick={() => onNavigate('workspace')}
              disabled={completedClips === 0}
              className="px-6 py-3 rounded-xl font-semibold flex items-center gap-2 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
            >
              完成并返回工作台
              <ChevronRight className="w-5 h-5" />
            </button>
          </div>
        </div>
      </div>
    </div>
  )
}
