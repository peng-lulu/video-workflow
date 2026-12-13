import { useState, useRef } from 'react'
import axios from 'axios'
import {
  Sparkles, Loader2, AlertCircle, CheckCircle2, Upload, Trash2, Save,
  MessageSquare, Send, Layers, Play, Image as ImageIcon, Wand2,
} from 'lucide-react'
import { TEMPLATE_AI_PRESETS } from '../config/promptPresets'

const AI_TIMEOUT = 10 * 60 * 1000
const ASPECTS = ['16:9', '9:16', '1:1', '4:3']

/**
 * AI 生成动效模板（一句话 → 模板包 → 3s 预览 → 参数编辑 → 对话微调）。
 *
 * - POST /api/templates/ai-generate  {requirement, images?, duration?, aspect?}
 * - POST /api/templates/{id}/refine   {instruction, texts}
 * - POST /api/templates/openmotion/library  改完参数后保存（同 id = 更新）
 *
 * 后端同步渲 3s 预览，所以请求可能跑几分钟：长超时 + 阶段文案。
 */
export default function TemplateAiCreator({ onSaved }) {
  const [requirement, setRequirement] = useState('')
  const [images, setImages] = useState([])       // [{ name, src(dataURL) }]
  const [duration, setDuration] = useState('')
  const [aspect, setAspect] = useState('')

  const [busy, setBusy] = useState(null)         // 'generate' | 'refine' | 'save'
  const [phase, setPhase] = useState('')
  const [error, setError] = useState(null)

  const [result, setResult] = useState(null)     // AI 端点响应
  const [fields, setFields] = useState([])       // 可编辑 schema
  const [texts, setTexts] = useState({})         // 默认文案（可编辑）
  const [chat, setChat] = useState([])           // [{ role, content }]
  const [instruction, setInstruction] = useState('')

  const fileRef = useRef(null)

  // ---------- 图片 ----------
  const upload = (fileList) => {
    const files = Array.from(fileList || [])
    files.forEach((file) => {
      const reader = new FileReader()
      reader.onload = () => setImages((prev) => (
        prev.length >= 6 ? prev : [...prev, { name: file.name, src: String(reader.result || '') }]
      ))
      reader.readAsDataURL(file)
    })
  }
  const removeImage = (idx) => setImages((prev) => prev.filter((_, i) => i !== idx))

  // ---------- 结果合并 ----------
  const applyResult = (data, fallbackReply) => {
    setResult(data)
    setFields((data.fields || []).map((f) => ({ ...f })))
    setTexts(data.texts || {})
    const reply = data.reply || fallbackReply
    if (reply) setChat((prev) => [...prev, { role: 'assistant', content: reply }])
  }

  // ---------- 生成 ----------
  const generate = async () => {
    const req = requirement.trim()
    if (!req || busy) return
    setBusy('generate')
    setError(null)
    setResult(null)
    setChat([])
    setPhase('AI 正在设计模板，随后会渲 3s 预览…')
    try {
      const res = await axios.post('/api/templates/ai-generate', {
        requirement: req,
        images: images.map((i) => i.src),
        ...(duration ? { duration: Number(duration) } : {}),
        ...(aspect ? { aspect } : {}),
      }, { timeout: AI_TIMEOUT })
      applyResult(res.data, null)
      onSaved?.()
    } catch (e) {
      setError(e.response?.data?.message || e.message || 'AI 生成失败')
    } finally {
      setBusy(null)
      setPhase('')
    }
  }

  // ---------- 保存（参数改过之后） ----------
  const save = async () => {
    if (!result || busy) return
    setBusy('save')
    setError(null)
    try {
      const entry = result.entry || {}
      const res = await axios.post('/api/templates/openmotion/library', {
        id: result.templateId,
        name: result.name,
        category: entry.category,
        styleTags: result.styleTags || [],
        useCase: entry.useCase,
        description: entry.description,
        render: entry.render,
        fields,
        html: result.html,
        motionJs: result.motionJs,
        templateMd: result.templateMd,
        layers: result.layers,
        motionPlan: result.motionPlan,
        source: 'ai-generate',
      }, { timeout: 30000 })
      onSaved?.()
      setChat((prev) => [...prev, {
        role: 'assistant',
        content: `已保存到模板库：${res.data?.id || result.templateId}（参数 ${fields.length} 个）`,
      }])
    } catch (e) {
      setError(e.response?.data?.message || e.message || '保存失败')
    } finally {
      setBusy(null)
    }
  }

  // ---------- 对话微调 ----------
  const refine = async () => {
    const msg = instruction.trim()
    if (!result || !msg || busy) return
    setChat((prev) => [...prev, { role: 'user', content: msg }])
    setInstruction('')
    setBusy('refine')
    setError(null)
    setPhase('AI 正在改模板并重渲预览…')
    try {
      const res = await axios.post(`/api/templates/${result.templateId}/refine`, {
        instruction: msg,
        texts,
        images: images.map((i) => i.src),
      }, { timeout: AI_TIMEOUT })
      applyResult(res.data, '已更新模板并重渲 3s 预览。')
      onSaved?.()
    } catch (e) {
      setError(e.response?.data?.message || e.message || '微调失败')
    } finally {
      setBusy(null)
      setPhase('')
    }
  }

  // ---------- schema / 文案编辑 ----------
  const updateField = (idx, key, value) =>
    setFields((prev) => prev.map((f, i) => (i === idx ? { ...f, [key]: value } : f)))
  const removeField = (idx) =>
    setFields((prev) => prev.filter((_, i) => i !== idx))

  const layerColor = { L1: 'text-[#22c55e]', L2: 'text-primary', L3: 'text-amber-400', L4: 'text-[#38bdf8]' }

  return (
    <div className="p-5 space-y-5">
      {/* 需求 */}
      <section className="space-y-3">
        <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1.5">
          <Wand2 className="w-3.5 h-3.5" /> 一句话需求
        </h3>
        <textarea
          value={requirement}
          onChange={(e) => setRequirement(e.target.value)}
          rows={3}
          placeholder="例：广告宣传片片头 15s 竖屏 品牌红 科技感"
          className="w-full px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary resize-y"
        />
        <div className="flex flex-wrap gap-1.5">
          {TEMPLATE_AI_PRESETS.map((p) => (
            <button
              key={p.id}
              onClick={() => setRequirement(p.text)}
              className="px-2 py-0.5 rounded-full text-[11px] border border-border-default bg-bg-surface text-text-secondary hover:text-text-primary hover:border-border-hover"
            >
              {p.label}
            </button>
          ))}
        </div>

        <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
          <label className="block">
            <span className="text-[11px] text-text-muted">时长(s)（留空=AI 判断）</span>
            <input type="number" min={3} max={60} value={duration} onChange={(e) => setDuration(e.target.value)}
              placeholder="自动"
              className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted" />
          </label>
          <label className="block">
            <span className="text-[11px] text-text-muted">画幅（留空=AI 判断）</span>
            <select value={aspect} onChange={(e) => setAspect(e.target.value)}
              className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary">
              <option value="">自动</option>
              {ASPECTS.map((a) => <option key={a} value={a}>{a}</option>)}
            </select>
          </label>
        </div>

        {/* 图片 */}
        <div className="space-y-2">
          <div className="flex items-center justify-between">
            <span className="text-[11px] text-text-muted">参考图 / 真图（可选，最多 6 张，按顺序对应 __IMG_n__）</span>
            <input ref={fileRef} type="file" multiple accept="image/png,image/jpeg,image/webp,image/gif,image/bmp"
              className="hidden" onChange={(e) => { upload(e.target.files); e.target.value = '' }} />
            <button onClick={() => fileRef.current?.click()}
              className="px-2 py-1 rounded-md text-[11px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
              <Upload className="w-3 h-3" /> 上传图片
            </button>
          </div>
          {images.length > 0 && (
            <div className="flex flex-wrap gap-2">
              {images.map((img, i) => (
                <div key={i} className="relative w-20 aspect-video rounded-md overflow-hidden border border-border-default bg-black/40 group">
                  <img src={img.src} alt={img.name} className="w-full h-full object-cover" />
                  <span className="absolute left-0.5 bottom-0.5 px-1 rounded bg-black/60 text-[9px] text-white font-mono">
                    {`IMG_${i + 1}`}
                  </span>
                  <button onClick={() => removeImage(i)}
                    className="absolute right-0.5 top-0.5 w-4 h-4 rounded bg-black/60 text-white/80 hover:text-red-400 flex items-center justify-center"
                    aria-label="移除图片">
                    <Trash2 className="w-2.5 h-2.5" />
                  </button>
                </div>
              ))}
            </div>
          )}
        </div>

        <button onClick={generate} disabled={Boolean(busy) || !requirement.trim()}
          className="w-full px-5 py-3 rounded-xl font-semibold text-sm flex items-center justify-center gap-2 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-[1.01] disabled:opacity-50 disabled:cursor-not-allowed transition-all">
          {busy === 'generate' ? <Loader2 className="w-4 h-4 animate-spin" /> : <Sparkles className="w-4 h-4" />}
          {busy === 'generate' ? '生成中（含 3s 预览渲染）…' : 'AI 生成模板'}
        </button>
        {phase && (
          <p className="text-[11px] text-text-muted flex items-center gap-1.5">
            <Loader2 className="w-3 h-3 animate-spin text-primary" /> {phase}
          </p>
        )}
      </section>

      {error && (
        <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 flex items-start gap-2">
          <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" /> <span>{error}</span>
        </div>
      )}

      {result && (
        <>
          {/* 概览 + 预览 */}
          <section className="space-y-2">
            <div className="flex items-center gap-2 flex-wrap">
              <h3 className="text-sm font-semibold text-text-primary">{result.name}</h3>
              <span className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary border border-border-default font-mono">
                {result.templateId}
              </span>
              <span className="px-1.5 py-0.5 rounded text-[10px] bg-primary-muted text-primary">
                {result.aspect} · {result.durationSec}s
              </span>
              {(result.styleTags || []).map((t) => (
                <span key={t} className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary border border-border-default">
                  {t}
                </span>
              ))}
            </div>

            {result.renderPreviewUrl ? (
              <div className="rounded-lg bg-bg-surface border border-border-default overflow-hidden">
                <div className="px-3 py-2 flex items-center justify-between border-b border-border-default">
                  <span className="flex items-center gap-2 text-xs font-medium text-text-primary">
                    <CheckCircle2 className="w-3.5 h-3.5 text-[#22c55e]" /> 3s 预览样片
                  </span>
                  <a href={result.renderPreviewUrl} target="_blank" rel="noreferrer"
                    className="text-[11px] text-primary hover:underline">新窗口打开</a>
                </div>
                <video src={result.renderPreviewUrl} controls autoPlay loop muted
                  className="w-full max-h-[420px] bg-black object-contain" />
              </div>
            ) : (
              <div className="p-3 rounded-lg bg-amber-500/10 border border-amber-500/30 text-xs text-amber-400 flex items-start gap-2">
                <AlertCircle className="w-3.5 h-3.5 mt-0.5 shrink-0" />
                <span>模板已保存，但 3s 预览渲染失败：{result.previewError || '未知原因'}。参数仍可编辑与保存。</span>
              </div>
            )}
          </section>

          {/* 分层结构 */}
          <section className="space-y-2">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1.5">
              <Layers className="w-3.5 h-3.5" /> 分层结构（L1 底片 / L2 信息 / L3 光学 / L4 秒表）
            </h3>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
              {(result.layers || []).map((l, i) => (
                <div key={`${l.role}-${i}`} className="p-2.5 rounded-lg bg-bg-surface border border-border-default">
                  <div className="flex items-center gap-1.5 mb-1">
                    <span className={`text-[11px] font-mono font-semibold ${layerColor[l.role] || 'text-text-primary'}`}>{l.role}</span>
                    <span className="text-xs font-medium text-text-primary">{l.name}</span>
                  </div>
                  <p className="text-[11px] text-text-muted leading-relaxed">{l.description}</p>
                </div>
              ))}
            </div>
            {(result.motionPlan?.beats || []).length > 0 && (
              <div className="p-2.5 rounded-lg bg-bg-surface border border-border-default">
                <span className="text-[11px] text-text-muted flex items-center gap-1 mb-1">
                  <Play className="w-3 h-3" /> 动效节拍（{result.motionPlan.easing || '默认缓动'}）
                </span>
                <div className="flex flex-wrap gap-1.5">
                  {result.motionPlan.beats.map((b, i) => (
                    <span key={i} title={b.description}
                      className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary border border-border-default">
                      {b.at}s · {b.name}
                    </span>
                  ))}
                </div>
              </div>
            )}
          </section>

          {/* 参数 schema */}
          <section className="space-y-2">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">参数 schema（可编辑）</h3>
              <span className="text-[10px] text-text-muted">{fields.length} 个字段</span>
            </div>
            <div className="space-y-1.5">
              <div className="grid grid-cols-12 gap-1.5 text-[10px] text-text-muted px-0.5">
                <span className="col-span-3">占位名</span>
                <span className="col-span-3">显示名</span>
                <span className="col-span-2">类型</span>
                <span className="col-span-3">默认文案</span>
                <span className="col-span-1" />
              </div>
              {fields.map((f, i) => (
                <div key={`${f.name}-${i}`} className="grid grid-cols-12 gap-1.5 items-center">
                  <input value={f.name} onChange={(e) => updateField(i, 'name', e.target.value)} placeholder="title"
                    className="col-span-3 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs font-mono text-text-primary" />
                  <input value={f.label || ''} onChange={(e) => updateField(i, 'label', e.target.value)} placeholder="主标题"
                    className="col-span-3 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <select value={f.type || 'text'} onChange={(e) => updateField(i, 'type', e.target.value)}
                    className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary">
                    <option value="text">text</option>
                    <option value="textarea">textarea</option>
                    <option value="color">color</option>
                  </select>
                  <input value={f.default ?? ''} onChange={(e) => updateField(i, 'default', e.target.value)} placeholder="默认文案"
                    className="col-span-3 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <button onClick={() => removeField(i)} className="col-span-1 text-text-muted hover:text-red-400 flex justify-center"
                    aria-label="删除字段">
                    <Trash2 className="w-3.5 h-3.5" />
                  </button>
                </div>
              ))}
              {fields.length === 0 && <p className="text-[11px] text-text-muted">没有可配置字段，模板只有动效。</p>}
            </div>
          </section>

          {/* 默认文案 */}
          <section className="space-y-2">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">默认文案（出片与预览共用）</h3>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
              {fields.map((f) => (
                <label key={f.name} className="block">
                  <span className="text-[11px] text-text-muted">{f.label || f.name}</span>
                  <input
                    value={texts[f.name] ?? ''}
                    onChange={(e) => setTexts((prev) => ({ ...prev, [f.name]: e.target.value }))}
                    placeholder={f.default || `输入 ${f.label || f.name}`}
                    className="w-full mt-0.5 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary"
                  />
                </label>
              ))}
            </div>
            <button onClick={save} disabled={Boolean(busy)}
              className="px-4 py-2 rounded-lg text-sm font-medium border border-border-default text-text-primary flex items-center gap-1.5 disabled:opacity-50 hover:border-border-hover">
              {busy === 'save' ? <Loader2 className="w-4 h-4 animate-spin" /> : <Save className="w-4 h-4" />}
              {busy === 'save' ? '保存中…' : '保存参数到模板库'}
            </button>
          </section>

          {/* 对话微调 */}
          <section className="space-y-2">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1.5">
              <MessageSquare className="w-3.5 h-3.5" /> 继续对话微调
            </h3>
            {chat.length > 0 && (
              <div className="max-h-48 overflow-y-auto space-y-1.5 p-2 rounded-lg bg-bg-surface border border-border-default">
                {chat.map((m, i) => (
                  <div key={i} className={`text-[11px] leading-relaxed ${m.role === 'user' ? 'text-text-primary' : 'text-text-secondary'}`}>
                    <span className="font-semibold mr-1">{m.role === 'user' ? '我' : 'AI'}：</span>{m.content}
                  </div>
                ))}
              </div>
            )}
            <div className="flex items-center gap-2">
              <input
                value={instruction}
                onChange={(e) => setInstruction(e.target.value)}
                onKeyDown={(e) => { if (e.key === 'Enter') refine() }}
                placeholder="例：主标题字号再大一点，红白对比更强，节奏快一点"
                className="flex-1 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary"
              />
              <button onClick={refine} disabled={Boolean(busy) || !instruction.trim()}
                className="px-4 py-2 rounded-lg text-sm font-medium bg-primary text-text-inverse flex items-center gap-1.5 disabled:opacity-50">
                {busy === 'refine' ? <Loader2 className="w-4 h-4 animate-spin" /> : <Send className="w-4 h-4" />}
                微调
              </button>
            </div>
            <p className="text-[10px] text-text-muted">
              微调只改这个模板的 motion.js / 文案 / schema（POST /api/templates/{'{id}'}/refine），改完自动重渲 3s 预览。
            </p>
          </section>
        </>
      )}

      {!result && images.length === 0 && (
        <p className="text-[11px] text-text-muted flex items-center gap-1.5">
          <ImageIcon className="w-3.5 h-3.5" />
          不传图片也能生成：AI 会用渐变、光效与图形做底片；传图则按顺序替换 __IMG_n__。
        </p>
      )}
    </div>
  )
}
