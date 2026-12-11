import { useState, useEffect, useMemo } from 'react'
import axios from 'axios'
import {
  Film, Clock, Save, Trash2, Copy, RefreshCw, ChevronUp, ChevronDown,
  Play, LayoutGrid, AlertTriangle, Loader2, Wand2, ArrowLeft,
} from 'lucide-react'

const MODE_META = {
  firstlast: { label: '首尾帧', cls: 'bg-primary-muted text-primary' },
  omniref: { label: '全能参考', cls: 'bg-bg-elevated text-text-secondary' },
}
const STATUS_META = {
  draft: { label: '草稿', cls: 'text-text-muted' },
  framed: { label: '帧图就绪', cls: 'text-primary' },
  generating: { label: '生成中', cls: 'text-amber-400' },
  done: { label: '已完成', cls: 'text-emerald-400' },
  failed: { label: '失败', cls: 'text-red-400' },
}

const EMPTY_CANVAS = JSON.stringify({ version: 1, clips: [], timeline: { totalDuration: 0 } })

export default function Canvas({ currentProject, onNavigate, onSave }) {
  const [canvas, setCanvas] = useState(null)
  const [loading, setLoading] = useState(false)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState(null)
  const [expanded, setExpanded] = useState({})   // clipId -> bool
  const [genLoading, setGenLoading] = useState({}) // clipId -> bool
  const [rendering, setRendering] = useState(false)
  const [renderResult, setRenderResult] = useState(null) // {url, expectedDuration, actualDuration, durationMatch}
  const [missingIds, setMissingIds] = useState([])       // 后端返回的缺视频镜号
  // 双模式：接续模式（从分镜初始化）| 独立模式（一句话剧情经老李 director 生成）
  const [sourceMode, setSourceMode] = useState('storyboard')
  const [storyIdea, setStoryIdea] = useState('')
  const [generatingStory, setGeneratingStory] = useState(false)
  const [filling, setFilling] = useState({})            // clipId -> 补图中

  const projectId = currentProject?.id

  useEffect(() => {
    if (projectId) loadCanvas()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [projectId])

  const loadCanvas = async () => {
    setLoading(true); setError(null); setNotice(null)
    try {
      const res = await axios.get(`/api/projects/${projectId}/canvas`)
      const raw = res.data?.canvasData
      setCanvas(raw ? JSON.parse(raw) : JSON.parse(EMPTY_CANVAS))
    } catch (e) {
      setError('读取画布失败：' + (e.response?.data?.error || e.message))
      setCanvas(JSON.parse(EMPTY_CANVAS))
    } finally {
      setLoading(false)
    }
  }

  const initFromStoryboard = async () => {
    setLoading(true); setError(null); setNotice(null)
    try {
      const res = await axios.post(`/api/projects/${projectId}/canvas/init`)
      setCanvas(JSON.parse(res.data.canvasData))
      setNotice(res.data.initialized
        ? `已从分镜生成画布：${res.data.clipCount} 镜 / ${res.data.mappedFrames} 帧 / 总时长 ${res.data.totalDuration}s`
        : '画布已存在，未覆盖（幂等）')
    } catch (e) {
      setError('生成画布失败：' + (e.response?.data?.error || e.message))
    } finally {
      setLoading(false)
    }
  }

  const clips = canvas?.clips || []
  const totalDuration = useMemo(
    () => clips.reduce((s, c) => s + (Number(c.duration) || 0), 0),
    [clips]
  )

  const saveCanvas = async () => {
    if (!canvas) return
    setSaving(true); setError(null); setNotice(null)
    try {
      const payload = {
        ...canvas,
        clips: clips.map((c, i) => ({ ...c, order: i + 1 })),
        timeline: { ...(canvas.timeline || {}), totalDuration },
      }
      await axios.put(`/api/projects/${projectId}`, {
        canvasData: JSON.stringify(payload),
      }, { timeout: 30000 })
      setCanvas(payload)
      setNotice('已保存')
    } catch (e) {
      setError('保存失败：' + (e.response?.data?.error || e.message))
    } finally {
      setSaving(false)
    }
  }

  const patchClip = (index, patch) => {
    setCanvas((prev) => {
      const next = { ...prev, clips: [...prev.clips] }
      next.clips[index] = { ...next.clips[index], ...patch }
      return next
    })
  }

  const moveClip = (index, dir) => {
    const j = index + dir
    if (j < 0 || j >= clips.length) return
    setCanvas((prev) => {
      const next = { ...prev, clips: [...prev.clips] }
      const tmp = next.clips[index]
      next.clips[index] = next.clips[j]
      next.clips[j] = tmp
      return next
    })
  }

  const deleteClip = (index) => {
    if (!window.confirm('删除这个镜头卡？')) return
    setCanvas((prev) => ({ ...prev, clips: prev.clips.filter((_, i) => i !== index) }))
  }

  const duplicateClip = (index) => {
    setCanvas((prev) => {
      const next = { ...prev, clips: [...prev.clips] }
      const src = next.clips[index]
      next.clips.splice(index + 1, 0, {
        ...JSON.parse(JSON.stringify(src)),
        id: src.id + '_copy',
        status: 'draft',
        videoUrl: null,
      })
      return next
    })
  }

  // 单镜重生成视频（占位实现：调现有视频接口，先确认防误触）
  const regenerateVideo = async (clip, index) => {
    if (!window.confirm(`重生成镜头 ${clip.id} 的视频？（消耗一次视频额度）`)) return
    setGenLoading((s) => ({ ...s, [clip.id]: true }))
    patchClip(index, { status: 'generating' })
    try {
      const numFrames = Math.max(97, Math.round((Number(clip.duration) || 5) * 24))
      const res = await axios.post('/api/ai/video/generate', {
        prompt: clip.prompt || '',
        numFrames,
        frameRate: 24,
        firstFrameUrl: clip.startFrameUrl || '',
        endFrameUrl: clip.endFrameUrl || '',
        model: clip.model || 'doubao',
      }, { timeout: 600000 })
      patchClip(index, { status: 'done', videoUrl: res.data?.url || null })
      setNotice(`镜头 ${clip.id} 视频已生成：${res.data?.url || ''}`)
    } catch (e) {
      patchClip(index, { status: 'failed' })
      setError(`镜头 ${clip.id} 视频生成失败：` + (e.response?.data?.error || e.message))
    } finally {
      setGenLoading((s) => ({ ...s, [clip.id]: false }))
    }
  }

  // 一键成片：POST /canvas/render（长任务，直接等待；后端对每镜做归一化拼接）
  const renderCanvas = async () => {
    setRendering(true); setError(null); setNotice(null); setMissingIds([]); setRenderResult(null)
    try {
      const res = await axios.post(`/api/projects/${projectId}/canvas/render`, {}, { timeout: 600000 })
      setRenderResult(res.data)
      await loadCanvas()
    } catch (e) {
      const data = e.response?.data
      if (data?.missing) setMissingIds(data.missing)
      setError(data?.error || e.message)
    } finally {
      setRendering(false)
    }
  }

  const jumpToClip = (clipId) => {
    const el = document.getElementById(`clip-card-${clipId}`)
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' })
  }

  // 独立模式：一句话剧情 → 老李 director → 分镜结构 → canvas clips
  const generateFromStory = async () => {
    if (!storyIdea.trim()) return
    setGeneratingStory(true); setError(null); setNotice(null); setMissingIds([]); setRenderResult(null)
    try {
      const res = await axios.post(`/api/projects/${projectId}/canvas/generate`, { story: storyIdea.trim() }, { timeout: 600000 })
      setCanvas(JSON.parse(res.data.canvasData))
      setSourceMode('independent')
      setNotice(`独立模式生成完成：${res.data.clipCount} 镜 / 总时长 ${res.data.totalDuration}s（文字占位，可逐镜补图/出视频）`)
    } catch (e) {
      setError('独立模式生成失败：' + (e.response?.data?.error || e.message))
    } finally {
      setGeneratingStory(false)
    }
  }

  // 单镜补图：复用现有生图接口 /api/ai/image/generate
  const fillFrame = async (clip, index) => {
    if (!clip.prompt) { setError('该镜没有提示词，无法补图'); return }
    if (!window.confirm(`为镜头 ${clip.id} 生成首帧图？（消耗一次生图额度）`)) return
    setFilling((s) => ({ ...s, [clip.id]: true }))
    try {
      const res = await axios.post('/api/ai/image/generate', {
        prompt: clip.prompt,
        size: '1024x576',
        model: 'doubao',
        mode: (clip.frameRefs || []).length ? 'i2i' : 't2i',
        refImages: (clip.frameRefs || []).map((r) => r.url).filter(Boolean),
      }, { timeout: 300000 })
      const url = res.data?.url
      if (url) {
        patchClip(index, {
          startFrameUrl: url,
          frameRefs: [{ role: 'start', url }],
        })
        setNotice(`镜头 ${clip.id} 首帧已生成`)
      }
    } catch (e) {
      setError(`镜头 ${clip.id} 补图失败：` + (e.response?.data?.error || e.message))
    } finally {
      setFilling((s) => ({ ...s, [clip.id]: false }))
    }
  }

  if (!projectId) {
    return (
      <div className="min-h-screen pt-16 bg-bg-page">
        <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
          <div className="p-4 rounded-lg bg-bg-surface border border-border-default text-sm text-text-secondary flex items-center gap-2">
            <AlertTriangle className="w-4 h-4" /> 请先在工作台选择一个项目
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        {/* 头部 */}
        <div className="flex flex-wrap items-center justify-between gap-3 mb-6">
          <div>
            <h1 className="text-xl font-semibold text-text-primary flex items-center gap-2">
              <LayoutGrid className="w-5 h-5 text-primary" /> 画布 · 导演视图
            </h1>
            <p className="text-sm text-text-secondary mt-1">
              {currentProject?.name || '项目'} · {clips.length} 镜 · 总时长 {totalDuration}s
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button onClick={() => onNavigate('canvas')}
              className="px-3 py-2 rounded-md text-sm bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1.5">
              <ArrowLeft className="w-4 h-4" /> 独立画布列表
            </button>
            <button onClick={loadCanvas} disabled={loading}
              className="px-3 py-2 rounded-md text-sm bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1.5">
              <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} /> 刷新
            </button>
            <button onClick={initFromStoryboard} disabled={loading}
              className="px-3 py-2 rounded-md text-sm bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1.5">
              <Wand2 className="w-4 h-4" /> 从分镜生成
            </button>
            <button onClick={saveCanvas} disabled={saving || !canvas}
              className="px-3 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 flex items-center gap-1.5">
              <Save className="w-4 h-4" /> {saving ? '保存中…' : '保存'}
            </button>
            <button onClick={renderCanvas} disabled={rendering || clips.length === 0}
              className="px-3 py-2 rounded-md text-sm bg-emerald-600 text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
              {rendering ? <Loader2 className="w-4 h-4 animate-spin" /> : <Film className="w-4 h-4" />}
              {rendering ? `成片中…（预计约 ${totalDuration}s）` : '一键成片'}
            </button>
          </div>
        </div>

        {/* 双模式来源切换：接续模式（分镜初始化）| 独立模式（一句话剧情 → 老李 director） */}
        <div className="flex items-center gap-2 mb-4 flex-wrap">
          <span className="text-xs text-text-muted">来源：</span>
          <button onClick={() => setSourceMode('storyboard')}
            className={`px-2.5 py-1 rounded-full text-xs border transition-colors ${
              sourceMode === 'storyboard'
                ? 'bg-primary text-white border-primary'
                : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
            }`}>
            接续模式 · 从分镜初始化
          </button>
          <button onClick={() => setSourceMode('independent')}
            className={`px-2.5 py-1 rounded-full text-xs border transition-colors ${
              sourceMode === 'independent'
                ? 'bg-primary text-white border-primary'
                : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
            }`}>
            独立模式 · 一句话剧情
          </button>
          {canvas?.generatedFrom === 'manju-laoli-director' && (
            <span className="text-[10px] text-text-muted">当前画布由老李 director 生成</span>
          )}
        </div>

        {sourceMode === 'independent' && (
          <div className="mb-4 p-3 rounded-lg bg-bg-surface border border-border-default space-y-2">
            <textarea rows={2} value={storyIdea}
              onChange={(e) => setStoryIdea(e.target.value)}
              placeholder="一句话剧情，如：雨夜少年在废弃车站等一班不存在的末班车，墙上的钟倒着走，他终于看见列车灯光里站着小时候的自己。"
              className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
            <div className="flex items-center gap-2 flex-wrap">
              <button onClick={generateFromStory} disabled={generatingStory || !storyIdea.trim()}
                className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1 disabled:opacity-50">
                {generatingStory ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Wand2 className="w-3.5 h-3.5" />}
                {generatingStory ? '老李 director 生成中…' : '生成分镜结构'}
              </button>
              <span className="text-[11px] text-text-muted">
                由老李 short-drama-director 流程生成每镜 prompt/景别/时长/角色；frameRefs 为文字占位，可逐镜补图/出视频
              </span>
            </div>
          </div>
        )}

        {error && <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 mb-4">{error}</div>}
        {notice && <div className="p-3 rounded-lg bg-emerald-500/10 border border-emerald-500/30 text-sm text-emerald-400 mb-4">{notice}</div>}

        {/* 缺视频镜号列表（点击跳转卡片） */}
        {missingIds.length > 0 && (
          <div className="p-3 rounded-lg bg-amber-500/10 border border-amber-500/30 text-sm mb-4">
            <div className="text-amber-400 mb-2 flex items-center gap-1.5">
              <AlertTriangle className="w-4 h-4" /> 以下镜头缺少视频，无法拼接（点击跳转到卡片，先在详情里生成）：
            </div>
            <div className="flex flex-wrap gap-1.5">
              {missingIds.map((cid) => (
                <button key={cid} onClick={() => jumpToClip(cid)}
                  className="px-2 py-0.5 rounded bg-bg-surface border border-amber-500/40 text-amber-300 text-xs font-mono hover:bg-amber-500/20">
                  {cid}
                </button>
              ))}
            </div>
          </div>
        )}

        {/* 成品播放器 + 时长核对 */}
        {(renderResult?.url || canvas?.timeline?.renderedUrl) && (
          <div className="p-4 rounded-lg bg-bg-surface border border-border-default mb-6">
            <div className="flex flex-wrap items-center justify-between gap-2 mb-3">
              <span className="text-sm font-medium text-text-primary flex items-center gap-1.5">
                <Play className="w-4 h-4 text-emerald-400" /> 成品成片
              </span>
              <div className="flex items-center gap-3 text-xs">
                {renderResult && (
                  <>
                    <span className="text-text-secondary">
                      计划 {renderResult.expectedDuration}s · 实际 {renderResult.actualDuration}s
                    </span>
                    <span className={`px-1.5 py-0.5 rounded font-medium ${
                      renderResult.durationMatch
                        ? 'bg-emerald-500/15 text-emerald-400'
                        : 'bg-red-500/15 text-red-400'
                    }`}>
                      {renderResult.durationMatch ? '时长匹配' : '时长不匹配'}
                    </span>
                  </>
                )}
                <a href={renderResult?.url || canvas?.timeline?.renderedUrl} target="_blank" rel="noreferrer"
                  className="text-primary hover:underline">打开原片</a>
              </div>
            </div>
            <video controls className="w-full max-h-[420px] rounded-md bg-black"
              src={renderResult?.url || canvas?.timeline?.renderedUrl} />
          </div>
        )}

        {loading && !canvas ? (
          <div className="flex items-center gap-2 text-text-secondary py-16 justify-center">
            <Loader2 className="w-4 h-4 animate-spin" /> 加载画布…
          </div>
        ) : clips.length === 0 ? (
          <div className="p-8 rounded-lg bg-bg-surface border border-border-default text-center">
            <Film className="w-8 h-8 text-text-muted mx-auto mb-3" />
            <p className="text-sm text-text-secondary mb-4">画布还是空的。先从分镜数据一键生成初始画布。</p>
            <button onClick={initFromStoryboard} disabled={loading}
              className="px-4 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 inline-flex items-center gap-1.5">
              <Wand2 className="w-4 h-4" /> 从分镜生成画布
            </button>
          </div>
        ) : (
          <>
            {/* 镜头卡片流 */}
            <div className="space-y-3 mb-8">
              {clips.map((clip, i) => (
                <ClipCard key={clip.id + '_' + i} clip={clip} index={i} total={clips.length}
                  expanded={!!expanded[clip.id]} genLoading={!!genLoading[clip.id]}
                  filling={!!filling[clip.id]}
                  onFill={() => fillFrame(clip, i)}
                  missing={missingIds.includes(clip.id)}
                  onToggle={() => setExpanded((s) => ({ ...s, [clip.id]: !s[clip.id] }))}
                  onPatch={(patch) => patchClip(i, patch)}
                  onMove={(d) => moveClip(i, d)}
                  onDelete={() => deleteClip(i)}
                  onDuplicate={() => duplicateClip(i)}
                  onRegenerate={() => regenerateVideo(clip, i)} />
              ))}
            </div>

            {/* 时间轴 */}
            <div className="rounded-lg bg-bg-surface border border-border-default p-4">
              <div className="flex items-center justify-between mb-3">
                <span className="text-sm font-medium text-text-primary flex items-center gap-1.5">
                  <Clock className="w-4 h-4" /> 时间轴（成片顺序）
                </span>
                <span className="text-xs text-text-secondary">合计 {totalDuration}s</span>
              </div>
              <div className="flex h-10 rounded-md overflow-hidden border border-border-default">
                {clips.map((clip, i) => {
                  const w = totalDuration > 0 ? ((Number(clip.duration) || 0) / totalDuration) * 100 : 0
                  return (
                    <div key={clip.id + '_tl' + i} title={`${clip.id} · ${clip.duration}s`}
                      className="h-full flex items-center justify-center text-[9px] text-white overflow-hidden whitespace-nowrap cursor-default"
                      style={{
                        width: `${w}%`, minWidth: '18px',
                        background: i % 2 ? '#6366f1' : '#818cf8',
                        opacity: 0.55 + 0.45 * ((i % 3) / 2),
                      }}>
                      {w > 5 ? clip.id.replace('S01_', '') : ''}
                    </div>
                  )
                })}
              </div>
              <div className="flex justify-between text-[10px] text-text-muted mt-1">
                <span>0s</span><span>{totalDuration}s</span>
              </div>
            </div>
          </>
        )}
      </div>
    </div>
  )
}

function ClipCard({ clip, index, total, expanded, genLoading, filling, missing, onToggle, onPatch, onMove, onDelete, onDuplicate, onRegenerate, onFill }) {
  const mode = MODE_META[clip.mode] || MODE_META.omniref
  const status = STATUS_META[clip.status] || STATUS_META.draft
  return (
    <div id={`clip-card-${clip.id}`}
      className={`rounded-lg bg-bg-surface border overflow-hidden ${missing ? 'border-amber-500/60 ring-1 ring-amber-500/30' : 'border-border-default'}`}>
      <div className="flex items-stretch">
        {/* 帧图缩略 */}
        <div className="flex shrink-0">
          <div className="w-28 h-20 bg-bg-elevated relative">
            {clip.startFrameUrl
              ? <img src={clip.startFrameUrl} alt="start" className="w-full h-full object-cover" loading="lazy" />
              : <div className="w-full h-full flex items-center justify-center text-[10px] text-text-muted">无首帧</div>}
            <span className="absolute bottom-0.5 left-0.5 px-1 rounded bg-black/60 text-[9px] text-white">首</span>
          </div>
          <div className="w-28 h-20 bg-bg-elevated relative border-l border-border-default">
            {clip.endFrameUrl
              ? <img src={clip.endFrameUrl} alt="end" className="w-full h-full object-cover" loading="lazy" />
              : <div className="w-full h-full flex items-center justify-center text-[10px] text-text-muted">无尾帧</div>}
            <span className="absolute bottom-0.5 left-0.5 px-1 rounded bg-black/60 text-[9px] text-white">尾</span>
          </div>
        </div>

        {/* 信息区 */}
        <div className="flex-1 min-w-0 p-3">
          <div className="flex items-center gap-2 flex-wrap">
            <span className="font-mono text-xs text-text-muted">#{index + 1}</span>
            <span className="font-semibold text-sm text-text-primary">{clip.id}</span>
            <span className="text-xs text-text-muted">{clip.name}</span>
            <span className={`px-1.5 py-0.5 rounded text-[10px] font-medium ${mode.cls}`}>{mode.label}</span>
            <span className={`text-[10px] ${status.cls}`}>{status.label}</span>
            {clip.videoUrl && (
              <a href={clip.videoUrl} target="_blank" rel="noreferrer"
                className="text-[10px] text-emerald-400 flex items-center gap-0.5">
                <Play className="w-3 h-3" />视频就绪
              </a>
            )}
          </div>
          <p className={`text-xs text-text-secondary mt-1 ${expanded ? '' : 'truncate'}`}>
            {clip.prompt || '（无提示词）'}
          </p>
          <div className="flex items-center gap-3 mt-1.5 text-[11px] text-text-muted flex-wrap">
            <span className="flex items-center gap-0.5"><Clock className="w-3 h-3" />{clip.duration}s</span>
            <span>转场 {clip.transitionMs}ms</span>
            <span>{clip.frameRefs?.length || 0} 帧引用</span>
            <span>model: {clip.model || 'doubao'}</span>
            {!clip.videoUrl && (
              <span className="text-amber-400">无视频片段：展开详情先点「重生成视频」生成此镜，才能一键成片</span>
            )}
          </div>
        </div>

        {/* 操作区 */}
        <div className="flex flex-col justify-center gap-1 px-2 border-l border-border-default">
          <button onClick={() => onMove(-1)} disabled={index === 0} title="上移"
            className="p-1 rounded text-text-secondary hover:text-text-primary disabled:opacity-30">
            <ChevronUp className="w-4 h-4" />
          </button>
          <button onClick={() => onMove(1)} disabled={index === total - 1} title="下移"
            className="p-1 rounded text-text-secondary hover:text-text-primary disabled:opacity-30">
            <ChevronDown className="w-4 h-4" />
          </button>
          <button onClick={onToggle} className="p-1 rounded text-text-secondary hover:text-text-primary text-[10px]">
            {expanded ? '收起' : '详情'}
          </button>
        </div>
      </div>

      {/* 详情编辑区 */}
      {expanded && (
        <div className="border-t border-border-default p-3 space-y-3 bg-bg-elevated/40">
          <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
            <label className="text-xs text-text-secondary">
              时长 (s)
              <input type="number" min={1} max={15} value={clip.duration}
                onChange={(e) => onPatch({ duration: Number(e.target.value) || 1 })}
                className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary" />
            </label>
            <label className="text-xs text-text-secondary">
              转场 (ms)
              <input type="number" min={0} step={100} value={clip.transitionMs}
                onChange={(e) => onPatch({ transitionMs: Number(e.target.value) || 0 })}
                className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary" />
            </label>
            <label className="text-xs text-text-secondary">
              模式
              <select value={clip.mode} onChange={(e) => onPatch({ mode: e.target.value })}
                className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary">
                <option value="firstlast">首尾帧</option>
                <option value="omniref">全能参考</option>
              </select>
            </label>
            <label className="text-xs text-text-secondary">
              模型
              <select value={clip.model || 'doubao'} onChange={(e) => onPatch({ model: e.target.value })}
                className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary">
                <option value="doubao">豆包</option>
                <option value="qwen">千问</option>
                <option value="magpie">星辰</option>
              </select>
            </label>
          </div>

          <label className="block text-xs text-text-secondary">
            提示词
            <textarea rows={3} value={clip.prompt || ''}
              onChange={(e) => onPatch({ prompt: e.target.value })}
              className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary" />
          </label>

          <div className="flex items-center gap-2 flex-wrap">
            <button onClick={onFill} disabled={filling}
              className="px-3 py-1.5 rounded-md text-xs bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1 disabled:opacity-50">
              {filling ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Film className="w-3.5 h-3.5" />}
              {filling ? '补图中…' : (clip.startFrameUrl ? '重补首帧' : '补首帧图')}
            </button>
            <button onClick={onRegenerate} disabled={genLoading}
              className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1 disabled:opacity-50">
              <RefreshCw className={`w-3.5 h-3.5 ${genLoading ? 'animate-spin' : ''}`} />
              {genLoading ? '生成中…' : '重生成视频'}
            </button>
            <button onClick={onDuplicate}
              className="px-3 py-1.5 rounded-md text-xs bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1">
              <Copy className="w-3.5 h-3.5" /> 复制镜头
            </button>
            <button onClick={onDelete}
              className="px-3 py-1.5 rounded-md text-xs bg-red-500/10 text-red-400 hover:bg-red-500/20 border border-red-500/30 flex items-center gap-1">
              <Trash2 className="w-3.5 h-3.5" /> 删除
            </button>
            <span className="text-[10px] text-text-muted ml-auto">
              帧引用：{(clip.frameRefs || []).map((r) => r.role).join(' / ') || '无'}
            </span>
          </div>
        </div>
      )}
    </div>
  )
}
