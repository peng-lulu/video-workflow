import { useState, useEffect, useRef, useMemo } from 'react'
import axios from 'axios'
import {
  X, Plus, Trash2, Save, Loader2, AlertCircle, CheckCircle2, Code2, Eye,
  Upload, Wand2, Image as ImageIcon, Film, Sparkles, Palette,
} from 'lucide-react'
import {
  KIND_OPTIONS, DEFAULT_TEXT_SLOTS, DEFAULT_IMAGE_SLOTS,
  buildScaffold, buildFields, buildTexts, kindMeta,
} from '../utils/templateScaffold'
import TemplateAiCreator from './TemplateAiCreator'

const POLL_INTERVAL = 2000
const POLL_MAX_MS = 5 * 60 * 1000

const visibleImageSrc = (src) =>
  src && (/^data:image\//.test(src) || /^https?:\/\//.test(src) || src.startsWith('/media/') || src.startsWith('/templates/'))
    ? src
    : null

/**
 * 一站式新建模板。
 *
 * 一份表单产出整套模板目录：index.html + motion.js + TEMPLATE.md + catalog 条目
 * （后端 POST /api/templates/openmotion/library 落盘）。
 *
 * - 类型：动效（满屏真图 + 大字运动） / 包装（真图卡片 + 字幕条）
 * - 文案占位 + 默认文案 + 参数 schema：同一张表（name / label / type / 默认值 / 必填）
 * - 图片占位：上传真图、调 magpie 生图（/api/ai/image/generate）或填 URL/路径
 * - 实时预览：保存后走现有 preview 渲染（3s 短样片）
 */
export default function TemplateCreatorModal({ onClose, onSaved }) {
  // 两种产路：表单拼装（form） / 一句话 AI 生成（ai）
  const [mode, setMode] = useState('form')
  const [name, setName] = useState('')
  const [kind, setKind] = useState('motion')
  const [tags, setTags] = useState('motion-card, real-photo, dark')
  const [accent, setAccent] = useState('#7c5cff')
  const [useCase, setUseCase] = useState('')
  const [description, setDescription] = useState('')

  const [width, setWidth] = useState(1280)
  const [height, setHeight] = useState(720)
  const [duration, setDuration] = useState(5)
  const [fps, setFps] = useState(10)

  const [textSlots, setTextSlots] = useState(DEFAULT_TEXT_SLOTS.map((s) => ({ ...s })))
  const [imageSlots, setImageSlots] = useState(DEFAULT_IMAGE_SLOTS.map((s) => ({ ...s })))

  // 代码覆盖：null = 跟随表单自动生成
  const [htmlOverride, setHtmlOverride] = useState(null)
  const [jsOverride, setJsOverride] = useState(null)
  const [showCode, setShowCode] = useState(false)

  const [savedId, setSavedId] = useState(null)
  const [savedPreview, setSavedPreview] = useState(null)
  const [saving, setSaving] = useState(false)
  const [previewTask, setPreviewTask] = useState(null)
  const [previewVideo, setPreviewVideo] = useState(null)
  const [error, setError] = useState(null)
  const [generating, setGenerating] = useState(-1)

  const pollTimer = useRef(null)
  const pollStart = useRef(0)
  const fileRefs = useRef([])

  const scaffold = useMemo(
    () => buildScaffold({
      kind, name: name || '未命名模板', textSlots, imageSlots, accent,
      width: Number(width), height: Number(height), duration: Number(duration), fps: Number(fps),
    }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [kind, name, textSlots, imageSlots.length, accent, width, height, duration, fps],
  )
  const html = htmlOverride ?? scaffold.html
  const motionJs = jsOverride ?? scaffold.motionJs
  const fields = useMemo(() => buildFields(textSlots), [textSlots])

  useEffect(() => () => { if (pollTimer.current) clearTimeout(pollTimer.current) }, [])

  // ---------- 文案占位 ----------
  const updateText = (idx, key, value) =>
    setTextSlots((prev) => prev.map((s, i) => (i === idx ? { ...s, [key]: value } : s)))
  const addText = () =>
    setTextSlots((prev) => [...prev, { name: `text${prev.length + 1}`, label: '新文案', type: 'text', required: false, default: '' }])
  const removeText = (idx) => setTextSlots((prev) => prev.filter((_, i) => i !== idx))

  // ---------- 图片占位 ----------
  const updateImage = (idx, patch) =>
    setImageSlots((prev) => prev.map((s, i) => (i === idx ? { ...s, ...patch } : s)))
  const addImage = () =>
    setImageSlots((prev) => [...prev, { name: `IMG_${prev.length + 1}`, src: '', prompt: '' }])
  const removeImage = (idx) =>
    setImageSlots((prev) => prev.filter((_, i) => i !== idx).map((s, i) => ({ ...s, name: `IMG_${i + 1}` })))

  const uploadImage = (idx, file) => {
    if (!file) return
    const reader = new FileReader()
    reader.onload = () => updateImage(idx, { src: String(reader.result || '') })
    reader.readAsDataURL(file)
  }

  const generateImage = async (idx) => {
    const slot = imageSlots[idx]
    if (!slot?.prompt?.trim() || generating >= 0) return
    setGenerating(idx)
    setError(null)
    try {
      const res = await axios.post('/api/ai/image/generate',
        { prompt: slot.prompt.trim(), size: '1024x1024' }, { timeout: 300000 })
      const url = res.data?.url
      if (!url) throw new Error('生图接口未返回 url')
      updateImage(idx, { src: url })
    } catch (e) {
      setError(e.response?.data?.error || e.message || '生图失败')
    } finally {
      setGenerating(-1)
    }
  }

  // ---------- 保存 / 预览 ----------
  const payload = (id) => ({
    id: id || undefined,
    name: name.trim(),
    category: kindMeta(kind).category,
    styleTags: tags.split(/[,，]/).map((s) => s.trim()).filter(Boolean),
    useCase: useCase.trim(),
    description: description.trim(),
    render: {
      type: 'motion', width: Number(width), height: Number(height),
      fps: Number(fps), duration: Number(duration),
      protocol: 'window.__timelines.main.render(t)',
    },
    fields,
    html,
    motionJs,
  })

  const save = async () => {
    if (!name.trim()) { setError('模板名称不能为空'); return null }
    if (!html.trim()) { setError('模板 HTML 不能为空'); return null }
    setSaving(true)
    setError(null)
    try {
      const res = await axios.post('/api/templates/openmotion/library', payload(savedId), { timeout: 30000 })
      const id = res.data?.id
      setSavedId(id)
      setSavedPreview(res.data?.preview || null)
      onSaved?.()
      return id
    } catch (e) {
      setError(e.response?.data?.message || e.message || '保存失败')
      return null
    } finally {
      setSaving(false)
    }
  }

  const pollTask = (taskId) => {
    axios.get(`/api/task/${taskId}`, { timeout: 5000 })
      .then((res) => {
        const d = res.data || {}
        setPreviewTask((prev) => ({ ...prev, ...d }))
        if (d.status === 'completed') {
          const r = (d.results || [])[0]
          if (r?.url) setPreviewVideo(r)
          return
        }
        if (d.status === 'failed') {
          setError(d.error || '预览渲染失败')
          return
        }
        if (Date.now() - pollStart.current > POLL_MAX_MS) {
          setError('预览超时（>5 分钟），请重试')
          return
        }
        pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
      })
      .catch((e) => setError(e.response?.data?.error || e.message || '任务查询失败'))
  }

  const preview = async () => {
    setPreviewVideo(null)
    setPreviewTask(null)
    setError(null)
    // 预览走现有 render 端点：先落盘模板（catalog 才能定位），再 preview:true 渲 3s 样片
    const id = await save()
    if (!id) return
    setPreviewTask({ status: 'submitting', currentStep: '已保存，提交预览渲染…', done: 0, total: 4 })
    try {
      const res = await axios.post('/api/video/localtemplate/render', {
        templateId: id,
        texts: buildTexts(textSlots),
        images: imageSlots.map((s) => s.src).filter(Boolean),
        preview: true,
      }, { timeout: 30000 })
      const taskId = res.data?.taskId
      if (!taskId) throw new Error('未获取到 taskId')
      setPreviewTask({ taskId, status: 'running', currentStep: '渲染中…', done: 0, total: res.data?.total || 4 })
      pollStart.current = Date.now()
      pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
    } catch (e) {
      setError(e.response?.data?.error || e.message || '预览提交失败')
      setPreviewTask(null)
    }
  }

  const previewBusy = previewTask && previewTask.status !== 'completed' && previewTask.status !== 'failed'

  return (
    <div className="fixed inset-0 z-modal flex items-center justify-center p-4">
      <div className="absolute inset-0 bg-black/60" onClick={onClose} />
      <div className="relative w-full max-w-5xl max-h-[92vh] overflow-y-auto rounded-2xl bg-bg-page border border-border-default shadow-2xl">
        {/* 头部 */}
        <div className="sticky top-0 z-10 bg-bg-overlay/95 backdrop-blur-md border-b border-border-default px-5 py-4 flex items-center justify-between">
          <div>
            <h2 className="font-semibold text-text-primary flex items-center gap-2">
              <Sparkles className="w-4 h-4 text-primary" /> 一站式新建模板
            </h2>
            <p className="text-[11px] text-text-muted mt-0.5">
              模板名 · 类型 · 风格 · 文案占位 · 图片占位 · 参数 schema · 默认文案 · 实时预览
            </p>
            {/* 产路切换：表单拼装 / 一句话 AI 生成 */}
            <div className="mt-2 inline-flex p-0.5 rounded-lg bg-bg-surface border border-border-default">
              {[
                { value: 'form', label: '表单模式', icon: <Palette className="w-3 h-3" /> },
                { value: 'ai', label: 'AI 生成', icon: <Sparkles className="w-3 h-3" /> },
              ].map((m) => (
                <button
                  key={m.value}
                  onClick={() => setMode(m.value)}
                  className={`px-2.5 py-1 rounded-md text-[11px] font-medium flex items-center gap-1 transition-colors ${
                    mode === m.value ? 'bg-primary text-text-inverse' : 'text-text-secondary hover:text-text-primary'
                  }`}
                >
                  {m.icon}{m.label}
                </button>
              ))}
            </div>
          </div>
          <button onClick={onClose} className="w-8 h-8 rounded-full flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-surface" aria-label="关闭">
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* AI 生成：一句话需求 → 模板包 → 3s 预览 → 参数编辑 → 对话微调 */}
        {mode === 'ai' && <TemplateAiCreator onSaved={onSaved} />}

        <div className={`p-5 space-y-5 ${mode === 'ai' ? 'hidden' : ''}`}>
          {/* 基本信息 */}
          <section className="space-y-3">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">基本信息</h3>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <label className="block sm:col-span-2">
                <span className="text-[11px] text-text-muted">模板名 *</span>
                <input value={name} onChange={(e) => setName(e.target.value)} placeholder="例：真图包装 · 产品卡"
                  className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>

              <div className="block sm:col-span-2">
                <span className="text-[11px] text-text-muted">类型</span>
                <div className="mt-1 grid grid-cols-2 gap-2">
                  {KIND_OPTIONS.map((k) => (
                    <button key={k.value} onClick={() => setKind(k.value)}
                      className={`px-3 py-2 rounded-lg border text-left transition-colors ${
                        kind === k.value
                          ? 'border-primary bg-primary-muted text-text-primary'
                          : 'border-border-default bg-bg-surface text-text-secondary hover:text-text-primary'
                      }`}>
                      <span className="flex items-center gap-1.5 text-sm font-medium">
                        {k.value === 'motion' ? <Film className="w-3.5 h-3.5" /> : <ImageIcon className="w-3.5 h-3.5" />}
                        {k.label}
                      </span>
                      <span className="block text-[10px] text-text-muted mt-0.5">{k.hint}</span>
                    </button>
                  ))}
                </div>
              </div>

              <label className="block">
                <span className="text-[11px] text-text-muted">风格标签（逗号分隔）</span>
                <input value={tags} onChange={(e) => setTags(e.target.value)} placeholder="motion-card, real-photo, dark"
                  className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted flex items-center gap-1"><Palette className="w-3 h-3" /> 强调色</span>
                <div className="flex items-center gap-2 mt-0.5">
                  <input type="color" value={accent} onChange={(e) => setAccent(e.target.value)}
                    className="w-10 h-9 rounded-md bg-bg-surface border border-border-default" />
                  <input value={accent} onChange={(e) => setAccent(e.target.value)}
                    className="flex-1 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm font-mono text-text-primary" />
                </div>
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted">适用场景</span>
                <input value={useCase} onChange={(e) => setUseCase(e.target.value)} placeholder="产品口播配图包装"
                  className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted">说明（给对话助手看）</span>
                <input value={description} onChange={(e) => setDescription(e.target.value)} placeholder="真图入场 + 字幕条 + 收尾扫光"
                  className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>
            </div>

            {/* 渲染参数 */}
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
              {[['宽', width, setWidth], ['高', height, setHeight], ['时长(s)', duration, setDuration], ['fps', fps, setFps]].map(([label, value, set]) => (
                <label key={label} className="block">
                  <span className="text-[11px] text-text-muted">{label}</span>
                  <input type="number" value={value} onChange={(e) => set(Number(e.target.value))}
                    className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary" />
                </label>
              ))}
            </div>
          </section>

          {/* 文案占位 + 参数 schema + 默认文案 */}
          <section className="space-y-2">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">
                文案占位 · 参数 schema · 默认文案
              </h3>
              <button onClick={addText} className="text-xs text-primary flex items-center gap-1 hover:underline">
                <Plus className="w-3.5 h-3.5" /> 加一条
              </button>
            </div>
            <div className="space-y-2">
              <div className="grid grid-cols-12 gap-1.5 text-[10px] text-text-muted px-0.5">
                <span className="col-span-2">占位名</span>
                <span className="col-span-2">显示名</span>
                <span className="col-span-2">类型</span>
                <span className="col-span-4">默认文案</span>
                <span className="col-span-1">必填</span>
                <span className="col-span-1" />
              </div>
              {textSlots.map((s, i) => (
                <div key={i} className="grid grid-cols-12 gap-1.5 items-center">
                  <input value={s.name} onChange={(e) => updateText(i, 'name', e.target.value)} placeholder="title"
                    className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs font-mono text-text-primary" />
                  <input value={s.label} onChange={(e) => updateText(i, 'label', e.target.value)} placeholder="主标题"
                    className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <select value={s.type || 'text'} onChange={(e) => updateText(i, 'type', e.target.value)}
                    className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary">
                    <option value="text">text</option>
                    <option value="textarea">textarea</option>
                    <option value="color">color</option>
                  </select>
                  <input value={s.default ?? ''} onChange={(e) => updateText(i, 'default', e.target.value)} placeholder="默认文案"
                    className="col-span-4 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <label className="col-span-1 flex items-center justify-center">
                    <input type="checkbox" checked={s.required !== false} onChange={(e) => updateText(i, 'required', e.target.checked)} />
                  </label>
                  <button onClick={() => removeText(i)} className="col-span-1 text-text-muted hover:text-red-400 flex justify-center" aria-label="删除文案占位">
                    <Trash2 className="w-3.5 h-3.5" />
                  </button>
                </div>
              ))}
              {textSlots.length === 0 && (
                <p className="text-[11px] text-text-muted">还没有文案占位，模板将只有图片动效。</p>
              )}
            </div>
            <p className="text-[10px] text-text-muted">
              HTML 里写作 <code className="font-mono">{'{{title}}'}</code>；默认文案会写进 catalog fields 的 default，预览与出片共用。
            </p>
          </section>

          {/* 图片占位 */}
          <section className="space-y-2">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">图片占位（真图）</h3>
              <button onClick={addImage} className="text-xs text-primary flex items-center gap-1 hover:underline">
                <Plus className="w-3.5 h-3.5" /> 加一张
              </button>
            </div>
            <div className="space-y-2">
              {imageSlots.map((s, i) => (
                <div key={i} className="rounded-xl bg-bg-surface border border-border-default p-2.5">
                  <div className="flex items-start gap-2.5">
                    <div className="w-24 aspect-video rounded-md overflow-hidden bg-black/40 border border-border-default flex items-center justify-center shrink-0">
                      {visibleImageSrc(s.src) ? (
                        <img src={visibleImageSrc(s.src)} alt="" className="w-full h-full object-cover" />
                      ) : (
                        <span className="text-[9px] font-mono text-text-muted px-1 truncate">
                          {s.src ? '本地路径' : `__IMG_${i + 1}__`}
                        </span>
                      )}
                    </div>
                    <div className="flex-1 min-w-0 space-y-1.5">
                      <div className="flex items-center gap-1.5">
                        <span className="text-[11px] font-mono text-primary shrink-0">{`__IMG_${i + 1}__`}</span>
                        <input value={s.src} onChange={(e) => updateImage(i, 'src', e.target.value)}
                          placeholder="图片 URL / /media/... / 本地路径"
                          className="flex-1 min-w-0 px-2 py-1 rounded-md bg-bg-page border border-border-default text-[11px] font-mono text-text-primary placeholder:text-text-muted" />
                      </div>
                      <div className="flex items-center gap-1.5 flex-wrap">
                        <input ref={(el) => { fileRefs.current[i] = el }} type="file" accept="image/png,image/jpeg,image/webp,image/gif,image/bmp"
                          className="hidden" onChange={(e) => uploadImage(i, e.target.files?.[0])} />
                        <button onClick={() => fileRefs.current[i]?.click()}
                          className="px-2 py-1 rounded-md text-[11px] bg-bg-page border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
                          <Upload className="w-3 h-3" /> 上传真图
                        </button>
                        <input value={s.prompt} onChange={(e) => updateImage(i, 'prompt', e.target.value)}
                          placeholder="生图提示词…"
                          className="flex-1 min-w-[140px] px-2 py-1 rounded-md bg-bg-page border border-border-default text-[11px] text-text-primary placeholder:text-text-muted" />
                        <button onClick={() => generateImage(i)} disabled={generating >= 0 || !s.prompt?.trim()}
                          className="px-2 py-1 rounded-md text-[11px] bg-primary text-text-inverse disabled:opacity-40 flex items-center gap-1">
                          {generating === i ? <Loader2 className="w-3 h-3 animate-spin" /> : <Wand2 className="w-3 h-3" />}
                          {generating === i ? '生成中' : '生图'}
                        </button>
                        <button onClick={() => removeImage(i)} className="px-1.5 py-1 text-text-muted hover:text-red-400" aria-label="删除图片占位">
                          <Trash2 className="w-3.5 h-3.5" />
                        </button>
                      </div>
                    </div>
                  </div>
                </div>
              ))}
              {imageSlots.length === 0 && (
                <p className="text-[11px] text-text-muted">没有图片占位：模板只有文字与动效。</p>
              )}
            </div>
            <p className="text-[10px] text-text-muted">
              渲染时按顺序替换 <code className="font-mono">__IMG_1__</code>…；支持 png/jpg/jpeg/webp/gif/bmp（栅格）。上传图片会转 data URL 随预览请求发送。
            </p>
          </section>

          {/* 代码（高级） */}
          <section className="space-y-2">
            <div className="flex items-center justify-between">
              <button onClick={() => setShowCode((v) => !v)} className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1">
                <Code2 className="w-3.5 h-3.5" /> 模板代码（高级）
                {(htmlOverride != null || jsOverride != null) && <span className="text-[10px] text-amber-400 normal-case">已手改</span>}
              </button>
              <div className="flex items-center gap-2">
                {(htmlOverride != null || jsOverride != null) && (
                  <button onClick={() => { setHtmlOverride(null); setJsOverride(null) }}
                    className="text-[11px] text-primary hover:underline">恢复自动生成</button>
                )}
                <button onClick={() => setShowCode((v) => !v)} className="text-[11px] text-text-muted hover:text-text-primary">
                  {showCode ? '收起' : '展开'}
                </button>
              </div>
            </div>
            {showCode && (
              <div className="grid grid-cols-1 lg:grid-cols-2 gap-2">
                <label className="block">
                  <span className="text-[10px] text-text-muted font-mono">index.html</span>
                  <textarea value={html} onChange={(e) => setHtmlOverride(e.target.value)} rows={16} spellCheck={false}
                    className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-[11px] font-mono text-text-primary resize-y" />
                </label>
                <label className="block">
                  <span className="text-[10px] text-text-muted font-mono">motion.js</span>
                  <textarea value={motionJs} onChange={(e) => setJsOverride(e.target.value)} rows={16} spellCheck={false}
                    className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-[11px] font-mono text-text-primary resize-y" />
                </label>
              </div>
            )}
          </section>

          {error && (
            <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 flex items-start gap-2">
              <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" /> <span>{error}</span>
            </div>
          )}

          {/* 预览 */}
          <section className="space-y-2">
            {previewBusy && (
              <div className="p-3 rounded-lg bg-bg-surface border border-border-default">
                <div className="flex items-center justify-between text-xs mb-2">
                  <span className="text-text-primary flex items-center gap-2">
                    <Loader2 className="w-3.5 h-3.5 animate-spin text-primary" />
                    {previewTask.currentStep || '预览渲染中…'}
                  </span>
                  <span className="text-text-muted">{previewTask.done ?? 0}/{previewTask.total ?? 4}</span>
                </div>
                <div className="h-1.5 rounded-full bg-bg-elevated overflow-hidden">
                  <div className="h-full bg-primary transition-all duration-300"
                    style={{ width: `${previewTask.total ? Math.min(100, ((previewTask.done || 0) / previewTask.total) * 100) : 5}%` }} />
                </div>
              </div>
            )}
            {previewVideo && (
              <div className="rounded-lg bg-bg-surface border border-border-default overflow-hidden">
                <div className="px-3 py-2 flex items-center justify-between border-b border-border-default">
                  <span className="flex items-center gap-2 text-xs font-medium text-text-primary">
                    <CheckCircle2 className="w-3.5 h-3.5 text-[#22c55e]" /> 3s 预览样片
                  </span>
                  <a href={previewVideo.url} target="_blank" rel="noreferrer" className="text-[11px] text-primary hover:underline">新窗口打开</a>
                </div>
                <video src={previewVideo.url} controls autoPlay loop muted className="w-full aspect-video bg-black" />
              </div>
            )}
            {savedId && !previewVideo && !previewBusy && (
              <p className="text-[11px] text-text-muted font-mono">
                已保存模板：{savedId}{savedPreview ? ` · 预览图 ${savedPreview}` : ''}
              </p>
            )}
          </section>
        </div>

        {/* 底部操作 */}
        <div className={`sticky bottom-0 bg-bg-overlay/95 backdrop-blur-md border-t border-border-default px-5 py-3 flex items-center justify-between gap-2 ${mode === 'ai' ? 'hidden' : ''}`}>
          <span className="text-[11px] text-text-muted">
            {savedId ? `模板 ID：${savedId}（再次保存为更新）` : '保存后写入模板库 assets/templates/openmotion/<id>/'}
          </span>
          <div className="flex items-center gap-2">
            <button onClick={onClose} className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary hover:bg-bg-surface">取消</button>
            <button onClick={preview} disabled={saving || Boolean(previewBusy)}
              className="px-4 py-2 rounded-lg text-sm font-medium border border-border-default text-text-primary flex items-center gap-1.5 disabled:opacity-50">
              {previewBusy ? <Loader2 className="w-4 h-4 animate-spin" /> : <Eye className="w-4 h-4" />} 实时预览
            </button>
            <button onClick={save} disabled={saving}
              className="px-5 py-2 rounded-lg text-sm font-semibold bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse flex items-center gap-1.5 disabled:opacity-50">
              {saving ? <Loader2 className="w-4 h-4 animate-spin" /> : <Save className="w-4 h-4" />}
              {saving ? '保存中…' : '保存模板'}
            </button>
          </div>
        </div>
      </div>
    </div>
  )
}
