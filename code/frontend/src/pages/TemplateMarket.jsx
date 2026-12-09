import { useState, useEffect, useRef } from 'react'
import axios from 'axios'
import {
  LayoutTemplate, Film, Image as ImageIcon, Play, Loader2, X,
  Sparkles, AlertCircle, CheckCircle2, Clapperboard, Clock, Monitor,
} from 'lucide-react'

const POLL_INTERVAL = 2000        // 2s
const POLL_MAX_MS = 5 * 60 * 1000  // 最长 5 分钟

// 模板 still 预览图：由后端 /templates/openmotion/** 静态映射提供，
// catalog.preview 为相对路径（如 "brand-stripe/preview.png"）。
const previewUrl = (tpl) =>
  tpl?.preview ? `/templates/openmotion/${tpl.preview}` : null

/**
 * 模板预览缩略图：16:9 容器内 contain 显示；加载失败回退为占位块，
 * 不阻塞卡片其余信息。
 */
function TemplateThumb({ url, className = '' }) {
  const [failed, setFailed] = useState(false)
  if (failed || !url) {
    return (
      <div className={`aspect-video rounded-lg bg-bg-elevated border border-border-default flex items-center justify-center ${className}`}>
        <ImageIcon className="w-5 h-5 text-text-muted" />
      </div>
    )
  }
  return (
    <div className={`relative aspect-video rounded-lg overflow-hidden bg-black/60 border border-border-default ${className}`}>
      <img
        src={url}
        alt=""
        loading="lazy"
        onError={() => setFailed(true)}
        className="w-full h-full object-contain"
      />
    </div>
  )
}

/**
 * 模板市场页（W2）
 *
 * 浏览本地模板库 → 选模板 → 填文案 → 一键出片 → 在线播放。
 * - 挂载时 GET /api/templates/openmotion 拉 catalog
 * - 点击卡片 → 详情面板按 fields 渲染表单
 * - 生成 → POST /api/video/localtemplate/render → 轮询 GET /api/task/{taskId}
 * - 完成播放 / 失败红条 / 400·503 结构化错误显示在表单下方
 */
export default function TemplateMarket() {
  const [templates, setTemplates] = useState([])
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState(null)

  const [selected, setSelected] = useState(null)   // 当前选中模板
  const [formValues, setFormValues] = useState({})
  const [submitting, setSubmitting] = useState(false)
  const [formError, setFormError] = useState(null) // 400/503 结构化错误

  const [task, setTask] = useState(null)           // { taskId, status, done, total, currentStep, error, results }
  const [resultVideo, setResultVideo] = useState(null) // { url, fileName, size }

  const pollTimer = useRef(null)
  const pollStart = useRef(0)

  // 挂载时拉 catalog
  useEffect(() => {
    let cancelled = false
    setLoading(true)
    axios.get('/api/templates/openmotion', { timeout: 15000 })
      .then((res) => {
        if (cancelled) return
        setTemplates(res.data?.templates || [])
        setLoadError(null)
      })
      .catch((e) => {
        if (cancelled) return
        setLoadError(e.response?.data?.error || e.message || '加载模板目录失败')
      })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [])

  // 卸载时清轮询
  useEffect(() => () => { if (pollTimer.current) clearTimeout(pollTimer.current) }, [])

  const openTemplate = (tpl) => {
    setSelected(tpl)
    setFormError(null)
    setTask(null)
    setResultVideo(null)
    // default 预填
    const initial = {}
    ;(tpl.fields || []).forEach((f) => {
      if (f.default != null) initial[f.name] = f.default
    })
    setFormValues(initial)
  }

  // 深链支持：#template-market/<templateId> 打开时自动选中该模板
  useEffect(() => {
    if (templates.length === 0) return
    const hash = typeof window !== 'undefined' ? window.location.hash.slice(1) : ''
    const [, tplId] = hash.split('/')
    if (tplId) {
      const tpl = templates.find((t) => t.id === tplId)
      if (tpl) openTemplate(tpl)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [templates])

  const closePanel = () => {
    if (pollTimer.current) clearTimeout(pollTimer.current)
    setSelected(null)
    setTask(null)
    setResultVideo(null)
    setFormError(null)
  }

  // 轮询任务
  const pollTask = (taskId) => {
    axios.get(`/api/task/${taskId}`, { timeout: 5000 })
      .then((res) => {
        const d = res.data || {}
        setTask((prev) => ({ ...prev, ...d }))
        if (d.status === 'completed') {
          const r = (d.results || [])[0]
          if (r?.url) setResultVideo(r)
          return
        }
        if (d.status === 'failed') {
          setFormError(d.error || '渲染失败')
          return
        }
        if (Date.now() - pollStart.current > POLL_MAX_MS) {
          setFormError('任务超时（>5 分钟），请重试')
          return
        }
        pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
      })
      .catch((e) => {
        setFormError(e.response?.data?.error || e.message || '任务查询失败')
      })
  }

  const handleGenerate = async () => {
    setFormError(null)
    setResultVideo(null)
    setTask(null)
    setSubmitting(true)
    try {
      // 空值字段不发送：让后端必填校验生效（避免空串被当作“已填”）
      const texts = {}
      Object.entries(formValues).forEach(([k, v]) => {
        if (v != null && String(v).trim() !== '') texts[k] = v
      })
      const res = await axios.post('/api/video/localtemplate/render', {
        templateId: selected.id,
        texts,
      }, { timeout: 15000 })
      const taskId = res.data?.taskId
      if (!taskId) throw new Error('未获取到 taskId')
      setTask({ taskId, status: 'running', done: 0, total: res.data?.total || 0, currentStep: '已提交，渲染中…' })
      pollStart.current = Date.now()
      pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
    } catch (e) {
      // 400/503 结构化错误
      const msg = e.response?.data?.error || e.message || '提交失败'
      setFormError(msg)
    } finally {
      setSubmitting(false)
    }
  }

  const renderBadge = (tpl) => {
    const isMotion = tpl.render?.type === 'motion'
    return (
      <span className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] font-medium ${
        isMotion
          ? 'bg-primary-muted text-primary'
          : 'bg-[#22c55e]/15 text-[#22c55e]'
      }`}>
        {isMotion ? <Film className="w-3 h-3" /> : <ImageIcon className="w-3 h-3" />}
        {isMotion ? '动效' : '静态'}
      </span>
    )
  }

  const busy = submitting || (task && task.status !== 'completed' && task.status !== 'failed' && !formError)

  // 卡片缩略图：有 preview 就显示，加载失败由 TemplateThumb 回退占位
  const cardThumb = (tpl) => {
    const url = previewUrl(tpl)
    if (!url) return null
    return <TemplateThumb url={url} className="mb-3" />
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        {/* 标题 */}
        <div className="mb-6">
          <h1 className="text-2xl lg:text-3xl font-bold text-text-primary flex items-center gap-2">
            <LayoutTemplate className="w-7 h-7 text-primary" />
            模板市场
          </h1>
          <p className="text-text-secondary text-sm mt-1">
            浏览本地模板库，选模板 → 填文案 → 一键出片，零云端依赖
          </p>
        </div>

        {/* 加载 / 错误 */}
        {loading && (
          <div className="flex items-center gap-2 text-text-secondary py-16 justify-center">
            <Loader2 className="w-5 h-5 animate-spin" /> 正在加载模板…
          </div>
        )}
        {loadError && (
          <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400">
            {loadError}
          </div>
        )}

        {/* 模板卡片网格 */}
        {!loading && !loadError && (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 gap-4">
            {templates.map((tpl) => (
              <button
                key={tpl.id}
                onClick={() => openTemplate(tpl)}
                className={`text-left p-4 rounded-xl bg-bg-surface border transition-all duration-150 hover:border-border-hover hover:bg-bg-elevated ${
                  selected?.id === tpl.id ? 'border-primary ring-1 ring-primary/40' : 'border-border-default'
                }`}
              >
                {/* still 预览缩略图 */}
                {cardThumb(tpl)}
                <div className="mb-2">
                  <h3 className="font-semibold text-text-primary leading-snug mb-1">{tpl.name}</h3>
                  {renderBadge(tpl)}
                </div>
                <p className="text-[11px] text-text-muted mb-2 font-mono">{tpl.id}</p>
                {/* 风格标签 */}
                <div className="flex flex-wrap gap-1 mb-3">
                  {(tpl.styleTags || []).slice(0, 4).map((tag) => (
                    <span key={tag} className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary border border-border-default">
                      {tag}
                    </span>
                  ))}
                </div>
                {/* 尺寸 / 时长 */}
                <div className="flex items-center gap-3 text-[11px] text-text-muted">
                  <span className="flex items-center gap-1">
                    <Monitor className="w-3 h-3" />
                    {tpl.render?.width}×{tpl.render?.height}
                  </span>
                  {tpl.render?.duration != null && (
                    <span className="flex items-center gap-1">
                      <Clock className="w-3 h-3" />
                      {Number(tpl.render.duration).toFixed(1)}s
                    </span>
                  )}
                </div>
              </button>
            ))}
          </div>
        )}
      </div>

      {/* 详情面板（抽屉） */}
      {selected && (
        <div className="fixed inset-0 z-modal flex justify-end">
          <div className="absolute inset-0 bg-black/50" onClick={closePanel} />
          <div className="relative w-full sm:w-[480px] h-full bg-bg-page border-l border-border-default overflow-y-auto">
            <div className="sticky top-0 z-10 bg-bg-overlay/90 backdrop-blur-md border-b border-border-default px-5 py-4 flex items-center justify-between">
              <div>
                <h2 className="font-semibold text-text-primary">{selected.name}</h2>
                <p className="text-[11px] text-text-muted font-mono">{selected.id}</p>
              </div>
              <button onClick={closePanel} className="w-8 h-8 rounded-full flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-surface" aria-label="关闭">
                <X className="w-4 h-4" />
              </button>
            </div>

            <div className="p-5 space-y-4">
              {/* 详情预览：hover 卡片缩略图的放大版（同图，详情里默认展示） */}
              {previewUrl(selected) && (
                <TemplateThumb url={previewUrl(selected)} />
              )}
              <div className="flex items-center gap-2">
                {renderBadge(selected)}
                <span className="text-[11px] text-text-muted">
                  {selected.render?.width}×{selected.render?.height}
                  {selected.render?.fps ? ` · ${selected.render.fps}fps` : ''}
                  {selected.render?.duration != null ? ` · ${Number(selected.render.duration).toFixed(1)}s` : ''}
                </span>
              </div>

              {/* 表单 */}
              <div className="space-y-3">
                {(selected.fields || []).map((f) => (
                  <label key={f.name} className="block">
                    <span className="flex items-center gap-1 text-xs font-medium text-text-secondary mb-1">
                      {f.label || f.name}
                      {f.required && <span className="text-red-400">*</span>}
                    </span>
                    <input
                      type="text"
                      value={formValues[f.name] ?? ''}
                      onChange={(e) => setFormValues((v) => ({ ...v, [f.name]: e.target.value }))}
                      placeholder={f.default ? String(f.default).replace(/<[^>]+>/g, '') : `输入 ${f.label || f.name}`}
                      className="w-full px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary"
                    />
                  </label>
                ))}
                {(selected.fields || []).length === 0 && (
                  <p className="text-xs text-text-muted">该模板无可配置文案字段，直接生成即可。</p>
                )}
              </div>

              {/* 生成按钮 */}
              <button
                onClick={handleGenerate}
                disabled={busy}
                className="w-full px-5 py-3 rounded-xl font-semibold text-sm flex items-center justify-center gap-2 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-[1.02] disabled:opacity-50 disabled:cursor-not-allowed transition-all"
              >
                {busy ? <Loader2 className="w-4 h-4 animate-spin" /> : <Sparkles className="w-4 h-4" />}
                {busy ? '生成中…' : '生成视频'}
              </button>

              {/* 400/503 结构化错误 */}
              {formError && (
                <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 flex items-start gap-2">
                  <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
                  <span>{formError}</span>
                </div>
              )}

              {/* 进度 */}
              {task && !resultVideo && task.status !== 'failed' && (
                <div className="p-4 rounded-lg bg-bg-surface border border-border-default">
                  <div className="flex items-center justify-between mb-2 text-sm">
                    <span className="text-text-primary flex items-center gap-2">
                      <Loader2 className="w-4 h-4 animate-spin text-primary" />
                      {task.currentStep || '渲染中…'}
                    </span>
                    <span className="text-text-muted text-xs">
                      {task.done ?? 0}/{task.total ?? 0}
                    </span>
                  </div>
                  <div className="h-1.5 rounded-full bg-bg-elevated overflow-hidden">
                    <div
                      className="h-full bg-primary transition-all duration-300"
                      style={{ width: `${task.total ? Math.min(100, ((task.done || 0) / task.total) * 100) : 5}%` }}
                    />
                  </div>
                </div>
              )}

              {/* 完成：视频播放 */}
              {resultVideo && (
                <div className="rounded-lg bg-bg-surface border border-border-default overflow-hidden">
                  <div className="px-3 py-2 flex items-center justify-between border-b border-border-default">
                    <span className="flex items-center gap-2 text-sm font-medium text-text-primary">
                      <CheckCircle2 className="w-4 h-4 text-[#22c55e]" />
                      成片已生成
                    </span>
                    <a href={resultVideo.url} target="_blank" rel="noreferrer" className="text-xs text-primary hover:underline">
                      新窗口打开
                    </a>
                  </div>
                  <video
                    src={resultVideo.url}
                    controls
                    autoPlay
                    className="w-full aspect-video bg-black"
                    preload="metadata"
                  />
                  <div className="px-3 py-2 text-[11px] text-text-muted font-mono">
                    {resultVideo.fileName}
                    {resultVideo.size ? ` · ${(resultVideo.size / 1024).toFixed(1)} KB` : ''}
                  </div>
                </div>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
