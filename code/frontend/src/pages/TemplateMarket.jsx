import { useState, useEffect, useRef, useMemo } from 'react'
import axios from 'axios'
import {
  LayoutTemplate, Film, Image as ImageIcon, Play, Loader2, X,
  Sparkles, AlertCircle, CheckCircle2, Clock, Monitor,
  Plus, Pencil, Trash2, MessageSquare, SlidersHorizontal,
} from 'lucide-react'
import TemplateChatPanel from '../components/TemplateChatPanel'
import TemplateAuthoringModal from '../components/TemplateAuthoringModal'
import TemplateCreatorModal from '../components/TemplateCreatorModal'

const POLL_INTERVAL = 2000        // 2s
const POLL_MAX_MS = 5 * 60 * 1000  // 最长 5 分钟

const DEFAULT_CATEGORIES = ['空间与运镜', '图片与转场', '数字与图表', '语义结构', '文字与标题']

// 模板 still 预览图：由后端 /templates/openmotion/** 静态映射提供，
// catalog.preview 为相对路径（如 "brand-stripe/preview.png"）。
const previewUrl = (tpl) =>
  tpl?.preview ? `/templates/openmotion/${tpl.preview}` : null

const previewVideoUrl = (tpl) =>
  tpl?.previewVideo ? `/templates/openmotion/${tpl.previewVideo}` : null

/**
 * 模板预览缩略图：16:9 容器。有 previewVideo 时 hover 播放 3s 短样片，
 * 静态 preview.png 作 poster/回退；加载失败回退占位块，不阻塞卡片其余信息。
 */
function TemplateThumb({ url, videoUrl, className = '' }) {
  const [imgFailed, setImgFailed] = useState(false)
  const [vidFailed, setVidFailed] = useState(false)
  const [playing, setPlaying] = useState(false)
  const vidRef = useRef(null)
  const canPlayVideo = Boolean(videoUrl) && !vidFailed

  if ((imgFailed && !canPlayVideo) || (!url && !videoUrl)) {
    return (
      <div className={`aspect-video rounded-lg bg-bg-elevated border border-border-default flex items-center justify-center ${className}`}>
        <ImageIcon className="w-5 h-5 text-text-muted" />
      </div>
    )
  }
  return (
    <div
      className={`relative aspect-video rounded-lg overflow-hidden bg-black/60 border border-border-default ${className}`}
      onMouseEnter={() => {
        if (!canPlayVideo) return
        setPlaying(true)
        vidRef.current?.play().catch(() => {})
      }}
      onMouseLeave={() => {
        if (!canPlayVideo) return
        setPlaying(false)
        if (vidRef.current) { vidRef.current.pause(); vidRef.current.currentTime = 0 }
      }}
    >
      {url && !imgFailed && (
        <img
          src={url}
          alt=""
          loading="lazy"
          onError={() => setImgFailed(true)}
          className={`w-full h-full object-contain transition-opacity duration-150 ${playing ? 'opacity-0' : 'opacity-100'}`}
        />
      )}
      {canPlayVideo && (
        <video
          ref={vidRef}
          src={videoUrl}
          muted
          loop
          playsInline
          preload="none"
          onError={() => setVidFailed(true)}
          className={`absolute inset-0 w-full h-full object-contain transition-opacity duration-150 ${playing ? 'opacity-100' : 'opacity-0'}`}
        />
      )}
      {canPlayVideo && !playing && (
        <span className="absolute bottom-1.5 right-1.5 px-1.5 py-0.5 rounded bg-black/60 text-[9px] text-white flex items-center gap-0.5">
          <Play className="w-2.5 h-2.5" /> hover 预览
        </span>
      )}
    </div>
  )
}

/**
 * 模板市场 / 模板工作台
 *
 * - 五类分类 + 标签 + 搜索
 * - 我的模板：新建 / 派生 / 编辑 / 删除（TemplateAuthoringModal）
 * - 模板详情：表单出片 + 对话出片（TemplateChatPanel）
 */
export default function TemplateMarket() {
  const [templates, setTemplates] = useState([])
  const [categories, setCategories] = useState(DEFAULT_CATEGORIES)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState(null)

  const [selected, setSelected] = useState(null)   // 当前选中模板
  const [panelMode, setPanelMode] = useState('form') // form | chat
  const [formValues, setFormValues] = useState({})
  const [formImages, setFormImages] = useState([])   // 真图素材（data URL 数组）
  const [submitting, setSubmitting] = useState(false)
  const [formError, setFormError] = useState(null) // 400/503 结构化错误

  const [task, setTask] = useState(null)           // { taskId, status, done, total, currentStep, error, results }
  const [resultVideo, setResultVideo] = useState(null) // { url, fileName, size }
  const [tagFilter, setTagFilter] = useState('')       // 风格标签筛选
  const [categoryFilter, setCategoryFilter] = useState('')
  const [searchText, setSearchText] = useState('')     // 名称/ID/标签搜索
  const [authoring, setAuthoring] = useState(null)     // null | { template }
  const [creating, setCreating] = useState(false)      // 一站式新建模板

  const allTags = useMemo(
    () => [...new Set(templates.flatMap((t) => t.styleTags || []))].sort(),
    [templates]
  )
  const filteredTemplates = useMemo(() => {
    const q = searchText.trim().toLowerCase()
    return templates.filter((t) => {
      if (categoryFilter && t.category !== categoryFilter) return false
      if (tagFilter && !(t.styleTags || []).includes(tagFilter)) return false
      if (!q) return true
      const hay = [t.name, t.id, t.category, t.useCase, ...(t.styleTags || [])].join(' ').toLowerCase()
      return hay.includes(q)
    })
  }, [templates, tagFilter, categoryFilter, searchText])

  const pollTimer = useRef(null)
  const pollStart = useRef(0)

  const fetchCatalog = () => {
    setLoading(true)
    axios.get('/api/templates/openmotion', { timeout: 15000 })
      .then((res) => {
        setTemplates(res.data?.templates || [])
        if (res.data?.categories?.length) setCategories(res.data.categories)
        setLoadError(null)
      })
      .catch((e) => setLoadError(e.response?.data?.error || e.message || '加载模板目录失败'))
      .finally(() => setLoading(false))
  }

  // 挂载时拉 catalog
  useEffect(() => { fetchCatalog() }, [])

  // 卸载时清轮询
  useEffect(() => () => { if (pollTimer.current) clearTimeout(pollTimer.current) }, [])

  const openTemplate = (tpl) => {
    setSelected(tpl)
    setPanelMode('form')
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
        images: formImages,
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

  const handleDelete = async (tpl) => {
    if (!window.confirm(`删除模板「${tpl.name}」？该操作不可恢复。`)) return
    try {
      await axios.delete(`/api/templates/openmotion/${tpl.id}`, { timeout: 15000 })
      if (selected?.id === tpl.id) closePanel()
      fetchCatalog()
    } catch (e) {
      window.alert(e.response?.data?.message || e.message || '删除失败')
    }
  }

  const handleSaved = () => {
    setAuthoring(null)
    fetchCatalog()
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
    return <TemplateThumb url={url} videoUrl={previewVideoUrl(tpl)} className="mb-3" />
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        {/* 标题 */}
        <div className="mb-6 flex items-start justify-between gap-3 flex-wrap">
          <div>
            <h1 className="text-2xl lg:text-3xl font-bold text-text-primary flex items-center gap-2">
              <LayoutTemplate className="w-7 h-7 text-primary" />
              模板工作台
            </h1>
            <p className="text-text-secondary text-sm mt-1">
              做模板 → 选模板 → 对话说内容 → 一键出片，零云端依赖
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={() => setCreating(true)}
              className="px-4 py-2 rounded-xl text-sm font-semibold bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse flex items-center gap-1.5 hover:scale-[1.02] transition-transform"
            >
              <Sparkles className="w-4 h-4" /> 一站式新建
            </button>
            <button
              onClick={() => setAuthoring({ template: null })}
              className="px-4 py-2 rounded-xl text-sm font-semibold bg-bg-surface border border-border-default text-text-primary flex items-center gap-1.5 hover:border-border-hover transition-colors"
            >
              <Plus className="w-4 h-4" /> 新建模板
            </button>
          </div>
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

        {/* 分类 + 风格筛选 + 搜索 */}
        {!loading && !loadError && (
          <div className="mb-4 space-y-2">
            <div className="flex items-center gap-2 flex-wrap">
              <input
                value={searchText}
                onChange={(e) => setSearchText(e.target.value)}
                placeholder="搜索模板名 / ID / 标签 / 场景…"
                className="px-3 py-1.5 rounded-md bg-bg-surface border border-border-default text-sm text-text-primary w-64 focus:outline-none focus:border-primary"
              />
              <span className="text-xs text-text-muted">{filteredTemplates.length} / {templates.length} 个模板</span>
            </div>
            <div className="flex items-center gap-1.5 flex-wrap">
              <button
                onClick={() => setCategoryFilter('')}
                className={`px-2.5 py-1 rounded-full text-[11px] border transition-colors ${
                  categoryFilter === '' ? 'bg-primary text-white border-primary' : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
                }`}
              >
                全部分类
              </button>
              {categories.map((cat) => (
                <button
                  key={cat}
                  onClick={() => setCategoryFilter(categoryFilter === cat ? '' : cat)}
                  className={`px-2.5 py-1 rounded-full text-[11px] border transition-colors ${
                    categoryFilter === cat ? 'bg-primary text-white border-primary' : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
                  }`}
                >
                  {cat}
                </button>
              ))}
            </div>
            <div className="flex items-center gap-1.5 flex-wrap">
              <button
                onClick={() => setTagFilter('')}
                className={`px-2 py-0.5 rounded-full text-[11px] border transition-colors ${
                  tagFilter === '' ? 'bg-primary text-white border-primary' : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
                }`}
              >
                全部标签
              </button>
              {allTags.map((tag) => (
                <button
                  key={tag}
                  onClick={() => setTagFilter(tagFilter === tag ? '' : tag)}
                  className={`px-2 py-0.5 rounded-full text-[11px] border transition-colors ${
                    tagFilter === tag ? 'bg-primary text-white border-primary' : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
                  }`}
                >
                  {tag}
                </button>
              ))}
            </div>
          </div>
        )}

        {/* 模板卡片网格 */}
        {!loading && !loadError && (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 gap-4">
            {filteredTemplates.map((tpl) => (
              <div
                key={tpl.id}
                onClick={() => openTemplate(tpl)}
                className={`relative cursor-pointer text-left p-4 rounded-xl bg-bg-surface border transition-all duration-150 hover:border-border-hover hover:bg-bg-elevated ${
                  selected?.id === tpl.id ? 'border-primary ring-1 ring-primary/40' : 'border-border-default'
                }`}
              >
                {/* 我的模板操作 */}
                {tpl.editable && (
                  <div className="absolute top-2 right-2 z-10 flex items-center gap-1">
                    <button
                      onClick={(e) => { e.stopPropagation(); setAuthoring({ template: tpl }) }}
                      className="w-6 h-6 rounded-md bg-black/40 text-white/80 hover:text-white hover:bg-black/60 flex items-center justify-center"
                      aria-label="编辑模板"
                    >
                      <Pencil className="w-3 h-3" />
                    </button>
                    <button
                      onClick={(e) => { e.stopPropagation(); handleDelete(tpl) }}
                      className="w-6 h-6 rounded-md bg-black/40 text-white/80 hover:text-red-400 hover:bg-black/60 flex items-center justify-center"
                      aria-label="删除模板"
                    >
                      <Trash2 className="w-3 h-3" />
                    </button>
                  </div>
                )}
                {/* still 预览缩略图 */}
                {cardThumb(tpl)}
                <div className="mb-2">
                  <h3 className="font-semibold text-text-primary leading-snug mb-1 pr-12">{tpl.name}</h3>
                  <div className="flex items-center gap-1.5 flex-wrap">
                    {renderBadge(tpl)}
                    <span className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary border border-border-default">
                      {tpl.category}
                    </span>
                    {tpl.editable && (
                      <span className="px-1.5 py-0.5 rounded text-[10px] bg-primary-muted text-primary">我的</span>
                    )}
                  </div>
                </div>
                <p className="text-[11px] text-text-muted mb-2 font-mono truncate">{tpl.id}</p>
                {tpl.useCase && <p className="text-[11px] text-text-secondary mb-2 line-clamp-1">{tpl.useCase}</p>}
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
              </div>
            ))}
            {filteredTemplates.length === 0 && (
              <div className="col-span-full p-8 text-center text-sm text-text-secondary">
                没有匹配的模板，换个筛选或搜索词试试
              </div>
            )}
          </div>
        )}
      </div>

      {/* 详情面板（抽屉） */}
      {selected && (
        <div className="fixed inset-0 z-modal flex justify-end">
          <div className="absolute inset-0 bg-black/50" onClick={closePanel} />
          <div className="relative w-full sm:w-[520px] h-full bg-bg-page border-l border-border-default overflow-y-auto">
            <div className="sticky top-0 z-10 bg-bg-overlay/90 backdrop-blur-md border-b border-border-default px-5 py-4 flex items-center justify-between">
              <div>
                <h2 className="font-semibold text-text-primary">{selected.name}</h2>
                <p className="text-[11px] text-text-muted font-mono">{selected.id} · {selected.category}</p>
              </div>
              <button onClick={closePanel} className="w-8 h-8 rounded-full flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-surface" aria-label="关闭">
                <X className="w-4 h-4" />
              </button>
            </div>

            <div className="p-5 space-y-4">
              {/* 详情预览 */}
              {previewUrl(selected) && (
                <TemplateThumb url={previewUrl(selected)} videoUrl={previewVideoUrl(selected)} />
              )}
              <div className="flex items-center gap-2 flex-wrap">
                {renderBadge(selected)}
                <span className="text-[11px] text-text-muted">
                  {selected.render?.width}×{selected.render?.height}
                  {selected.render?.fps ? ` · ${selected.render.fps}fps` : ''}
                  {selected.render?.duration != null ? ` · ${Number(selected.render.duration).toFixed(1)}s` : ''}
                </span>
                {selected.useCase && <span className="text-[11px] text-text-secondary">· {selected.useCase}</span>}
              </div>

              {/* 模式切换 */}
              <div className="grid grid-cols-2 gap-1 p-1 rounded-lg bg-bg-surface border border-border-default">
                <button
                  onClick={() => setPanelMode('form')}
                  className={`px-3 py-1.5 rounded-md text-xs font-medium flex items-center justify-center gap-1.5 transition-colors ${
                    panelMode === 'form' ? 'bg-primary text-text-inverse' : 'text-text-secondary hover:text-text-primary'
                  }`}
                >
                  <SlidersHorizontal className="w-3.5 h-3.5" /> 表单填参
                </button>
                <button
                  onClick={() => setPanelMode('chat')}
                  className={`px-3 py-1.5 rounded-md text-xs font-medium flex items-center justify-center gap-1.5 transition-colors ${
                    panelMode === 'chat' ? 'bg-primary text-text-inverse' : 'text-text-secondary hover:text-text-primary'
                  }`}
                >
                  <MessageSquare className="w-3.5 h-3.5" /> 对话出片
                </button>
              </div>

              {panelMode === 'chat' ? (
                <TemplateChatPanel
                  template={selected}
                  initialTexts={formValues}
                  onTextsChange={setFormValues}
                />
              ) : (
                <>
                  {/* 表单 */}
                  <div className="space-y-3">
                    {/* 真图素材（raster）：注入 __IMG_n__ 占位，与 texts 同路渲染 */}
                    <div className="mb-3">
                      <span className="flex items-center gap-1 text-xs font-medium text-text-secondary mb-1">
                        真图素材（可选 · 多张）
                      </span>
                      <input type="file" accept="image/png,image/jpeg,image/webp" multiple
                        onChange={(e) => {
                          const files = [...(e.target.files || [])]
                          files.forEach((file) => {
                            const rd = new FileReader()
                            rd.onload = () => setFormImages((arr) => [...arr, String(rd.result)])
                            rd.readAsDataURL(file)
                          })
                          e.target.value = ''
                        }}
                        className="block w-full text-xs text-text-secondary file:mr-2 file:px-2 file:py-1 file:rounded file:border-0 file:bg-bg-elevated file:text-text-primary" />
                      {formImages.length > 0 && (
                        <div className="flex gap-2 flex-wrap mt-2">
                          {formImages.map((src, i) => (
                            <div key={i} className="relative w-14 h-10 rounded overflow-hidden border border-border-default">
                              <img src={src} alt="" className="w-full h-full object-cover" />
                              <button
                                onClick={() => setFormImages((arr) => arr.filter((_, j) => j !== i))}
                                className="absolute top-0 right-0 px-1 bg-black/60 text-white text-[9px]">×</button>
                            </div>
                          ))}
                        </div>
                      )}
                    </div>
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
                  {task && !resultVideo && task.status !== 'failed' && !formError && (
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
                </>
              )}
            </div>
          </div>
        </div>
      )}

      {/* 新建 / 编辑模板 */}
      {authoring && (
        <TemplateAuthoringModal
          template={authoring.template}
          templates={templates}
          onClose={() => setAuthoring(null)}
          onSaved={handleSaved}
        />
      )}

      {/* 一站式新建模板（真图 + 动效 + 文案占位 + 实时预览） */}
      {creating && (
        <TemplateCreatorModal
          onClose={() => setCreating(false)}
          onSaved={handleSaved}
        />
      )}
    </div>
  )
}
