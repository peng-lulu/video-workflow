import { useState, useEffect, useMemo } from 'react'
import axios from 'axios'
import {
  Sparkles, Search, Loader2, X, Play, Image as ImageIcon, FileText, Film,
  Music, ShieldCheck, Bot, AlertCircle, CheckCircle2, ChevronRight, Copy,
  MessageSquare, Send,
} from 'lucide-react'
import { TEMPLATE_CHAT_PRESETS } from '../config/promptPresets'

/**
 * Skill 中心（MVP）
 *
 * 卡片列表 → 详情抽屉 → 参数表单 → 运行 → 按类型展示产物（文本 / 图片 / 视频 / 音频 / JSON / 质检评分卡）。
 * 数据：GET /api/skills 清单；POST /api/skills/{id}/run 同步执行。
 * 执行器：text / image / video / audio / template / qa（video 走豆包或星辰，audio 走 magpie 语音，qa 复用画布审片）。
 */

const CATEGORY_META = {
  all: { label: '全部', icon: Sparkles },
  text: { label: '文本', icon: FileText },
  image: { label: '图像', icon: ImageIcon },
  video: { label: '视频', icon: Film },
  audio: { label: '音频', icon: Music },
  template: { label: '动效模板', icon: Film },
  qa: { label: '质检', icon: ShieldCheck },
  agent: { label: 'Agent Skill', icon: Bot },
}

const EXEC_LABEL = { text: '文本', image: '图像', video: '视频', audio: '音频', template: '动效模板', qa: '质检' }

const IMAGE_RE = /\.(png|jpe?g|webp|gif|bmp)(\?|$)/i
const VIDEO_RE = /\.(mp4|webm|mov|m4v)(\?|$)/i
const AUDIO_RE = /\.(mp3|wav|m4a|ogg|aac)(\?|$)/i

const categoryOf = (s) => CATEGORY_META[s.category] || { label: s.category || '其他', icon: Sparkles }

function sourceBadge(s) {
  return s.source === 'agents'
    ? { label: 'Agent SKILL.md', cls: 'bg-blue-500/15 text-blue-300 border-blue-500/30' }
    : { label: '内置', cls: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30' }
}

export default function SkillCenter({ skillId }) {
  const [skills, setSkills] = useState([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState(null)
  const [q, setQ] = useState('')
  const [category, setCategory] = useState('all')

  const [selected, setSelected] = useState(null)
  const [values, setValues] = useState({})
  const [running, setRunning] = useState(false)
  const [result, setResult] = useState(null)
  const [runError, setRunError] = useState(null)
  // 模板出片的对话入口：自然语言 → 后端选模板填参 → 出片
  const [chatMessages, setChatMessages] = useState([])
  const [chatInput, setChatInput] = useState('')

  useEffect(() => {
    let cancelled = false
    setLoading(true)
    axios.get('/api/skills', { timeout: 30000 })
      .then((res) => { if (!cancelled) { setSkills(res.data || []); setError(null) } })
      .catch((e) => { if (!cancelled) setError(e.response?.data?.error || e.message || '加载 Skill 清单失败') })
      .finally(() => { if (!cancelled) setLoading(false) })
    return () => { cancelled = true }
  }, [])

  // 深链 #skills/<id>
  useEffect(() => {
    if (!skillId || skills.length === 0) return
    const s = skills.find((x) => x.id === skillId)
    if (s) openSkill(s)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [skillId, skills])

  const categories = useMemo(() => {
    const set = new Set(skills.map((s) => s.category).filter(Boolean))
    return ['all', ...Object.keys(CATEGORY_META).filter((k) => k !== 'all' && set.has(k))]
  }, [skills])

  const filtered = useMemo(() => {
    const needle = q.trim().toLowerCase()
    return skills.filter((s) => {
      if (category !== 'all' && s.category !== category) return false
      if (!needle) return true
      const hay = [s.id, s.name, s.description, s.category, ...(s.tags || [])].join(' ').toLowerCase()
      return hay.includes(needle)
    })
  }, [skills, q, category])

  const openSkill = (s) => {
    setSelected(s)
    setResult(null)
    setRunError(null)
    setChatMessages([])
    setChatInput('')
    const initial = {}
    for (const f of s.inputs || []) {
      if (f.default != null) initial[f.name] = f.default
    }
    setValues(initial)
  }

  const closePanel = () => {
    if (running) return
    setSelected(null)
    setResult(null)
    setRunError(null)
    setChatMessages([])
  }

  const setField = (name, v) => setValues((prev) => ({ ...prev, [name]: v }))

  const isTemplateSkill = selected?.executor?.type === 'template'

  /** 表单值 → 请求参数（空值不发，让后端 required 校验生效）。 */
  const formParams = () => {
    const params = {}
    for (const [k, v] of Object.entries(values)) {
      if (v == null) continue
      if (typeof v === 'string' && v.trim() === '') continue
      params[k] = v
    }
    return params
  }

  /** 统一执行：extra 覆盖表单值（对话式入口用它带 prompt / history / 当前模板与文案）。 */
  const execute = async (extra) => {
    if (!selected || running) return null
    setRunning(true)
    setRunError(null)
    setResult(null)
    try {
      const params = { ...formParams(), ...(extra || {}) }
      const res = await axios.post(`/api/skills/${selected.id}/run`, params, { timeout: 960000 })
      setResult(res.data)
      return res.data
    } catch (e) {
      const d = e.response?.data
      const msg = d?.error || e.message || '运行失败'
      setRunError({
        message: msg,
        code: d?.code || null,
        status: e.response?.status || null,
        executorType: d?.executorType || null,
        implemented: d?.implemented || null,
      })
      return null
    } finally {
      setRunning(false)
    }
  }

  const run = () => execute()

  /** 对话式出片：一句话描述 → 模型选模板 + 填参数 → 齐了直接渲染。 */
  const runChat = async (text) => {
    const message = (text ?? chatInput).trim()
    if (!message || running) return
    const history = chatMessages.map((m) => ({ role: m.role, content: m.text }))
    setChatMessages((prev) => [...prev, { role: 'user', text: message }])
    setChatInput('')
    const data = await execute({
      prompt: message,
      history,
      templateId: values.templateId || '',
      texts: typeof values.texts === 'string' ? values.texts : values.texts ? JSON.stringify(values.texts) : '',
    })
    if (!data) {
      setChatMessages((prev) => [...prev, { role: 'assistant', text: '这次没跑通，看下面的报错。', error: true }])
      return
    }
    const o = data.outputs || {}
    setChatMessages((prev) => [...prev, {
      role: 'assistant',
      text: o.reply || (o.video ? '已出片。' : '已处理。'),
      templateId: o.templateId,
      missing: o.missing,
      video: o.video || o.url,
    }])
    if (o.templateId) {
      setValues((prev) => ({
        ...prev,
        templateId: o.templateId,
        ...(o.texts ? { texts: JSON.stringify(o.texts, null, 2) } : {}),
      }))
    }
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        <div className="mb-6">
          <h1 className="text-2xl lg:text-3xl font-bold text-text-primary flex items-center gap-2">
            <Sparkles className="w-7 h-7 text-primary" />
            Skill 中心
          </h1>
          <p className="text-sm text-text-secondary mt-1">
            能力即卡片：选一个 Skill → 填参数 → 运行 → 产物可直接回看。内置文本 / 图像 / 视频 / 音频 / 模板出片 / 成片质检，另收录本机 {skills.filter((s) => s.source === 'agents').length} 个 Agent Skill。
          </p>
        </div>

        {/* 搜索 + 分类 */}
        <div className="flex flex-wrap items-center gap-2 mb-5">
          <div className="relative flex-1 min-w-[220px] max-w-md">
            <Search className="w-4 h-4 text-text-muted absolute left-3 top-1/2 -translate-y-1/2" />
            <input
              value={q}
              onChange={(e) => setQ(e.target.value)}
              placeholder="搜索 skill：名称 / 描述 / 标签…"
              className="w-full pl-9 pr-3 py-2 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:border-border-active outline-none"
            />
          </div>
          <div className="flex flex-wrap items-center gap-1">
            {categories.map((c) => {
              const meta = CATEGORY_META[c] || { label: c, icon: Sparkles }
              const Icon = meta.icon
              const active = category === c
              return (
                <button
                  key={c}
                  onClick={() => setCategory(c)}
                  className={`px-2.5 py-1.5 rounded-md text-xs border flex items-center gap-1 transition-colors ${
                    active
                      ? 'bg-primary-muted text-primary border-primary/40'
                      : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'
                  }`}
                >
                  <Icon className="w-3.5 h-3.5" /> {meta.label}
                </button>
              )
            })}
          </div>
          <span className="ml-auto text-xs text-text-muted">{filtered.length} / {skills.length} 个 Skill</span>
        </div>

        {/* 列表 */}
        {loading && (
          <div className="flex items-center justify-center gap-2 py-20 text-text-secondary text-sm">
            <Loader2 className="w-4 h-4 animate-spin" /> 加载 Skill 清单…
          </div>
        )}
        {!loading && error && (
          <div className="px-4 py-3 rounded-md bg-red-500/10 border border-red-500/30 text-sm text-red-400 flex items-start gap-2">
            <AlertCircle className="w-4 h-4 shrink-0 mt-0.5" /> {error}
          </div>
        )}
        {!loading && !error && filtered.length === 0 && (
          <div className="py-20 text-center text-sm text-text-muted">没有匹配的 Skill</div>
        )}
        {!loading && !error && filtered.length > 0 && (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4">
            {filtered.map((s) => {
              const cat = categoryOf(s)
              const CatIcon = cat.icon
              const src = sourceBadge(s)
              const exec = EXEC_LABEL[s.executor?.type] || s.executor?.type || '—'
              return (
                <button
                  key={s.id}
                  onClick={() => openSkill(s)}
                  className="text-left rounded-lg bg-bg-surface border border-border-default hover:border-border-active transition-colors p-4 flex flex-col gap-2"
                >
                  <div className="flex items-start gap-2">
                    <span className="w-9 h-9 rounded-md bg-primary-muted text-primary flex items-center justify-center text-lg shrink-0">
                      {s.icon || <CatIcon className="w-4 h-4" />}
                    </span>
                    <div className="min-w-0 flex-1">
                      <p className="text-sm font-semibold text-text-primary truncate">{s.name}</p>
                      <p className="text-[11px] text-text-muted font-mono truncate">{s.id}</p>
                    </div>
                    <ChevronRight className="w-4 h-4 text-text-muted shrink-0" />
                  </div>
                  <p className="text-xs text-text-secondary leading-relaxed line-clamp-2 min-h-[2rem]">
                    {s.description || '（无描述）'}
                  </p>
                  <div className="flex items-center gap-1 flex-wrap mt-auto">
                    <span className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary">{cat.label}</span>
                    <span className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary">执行器 {exec}</span>
                    <span className={`px-1.5 py-0.5 rounded text-[10px] border ${src.cls}`}>{src.label}</span>
                  </div>
                </button>
              )
            })}
          </div>
        )}
      </div>

      {/* 详情抽屉 */}
      {selected && (
        <div className="fixed inset-0 z-50 flex justify-end">
          <div className="absolute inset-0 bg-black/50" onClick={closePanel} />
          <aside className="relative w-full max-w-xl h-full bg-bg-surface border-l border-border-default flex flex-col">
            <div className="shrink-0 px-5 py-4 border-b border-border-default flex items-start gap-3">
              <span className="w-10 h-10 rounded-md bg-primary-muted text-primary flex items-center justify-center text-xl shrink-0">
                {selected.icon || '🧩'}
              </span>
              <div className="min-w-0 flex-1">
                <h2 className="text-base font-semibold text-text-primary truncate">{selected.name}</h2>
                <p className="text-[11px] text-text-muted font-mono truncate">{selected.id} · {EXEC_LABEL[selected.executor?.type] || selected.executor?.type}</p>
              </div>
              <button onClick={closePanel} disabled={running} className="text-text-muted hover:text-text-primary disabled:opacity-40">
                <X className="w-5 h-5" />
              </button>
            </div>

            <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
              <p className="text-sm text-text-secondary leading-relaxed">{selected.description || '（无描述）'}</p>

              {selected.tags?.length > 0 && (
                <div className="flex flex-wrap gap-1">
                  {selected.tags.map((t) => (
                    <span key={t} className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-muted">#{t}</span>
                  ))}
                </div>
              )}

              {selected.path && (
                <p className="text-[11px] text-text-muted font-mono break-all">{selected.path}</p>
              )}

              {/* 模板出片：对话式入口（自然语言 → 选模板 + 填参数 → 出片） */}
              {isTemplateSkill && (
                <div className="rounded-lg border border-border-default bg-bg-elevated/50 overflow-hidden">
                  <div className="px-3 py-2 border-b border-border-default flex items-center gap-2">
                    <MessageSquare className="w-3.5 h-3.5 text-primary" />
                    <span className="text-xs font-medium text-text-primary">对话式出片</span>
                    <span className="text-[10px] text-text-muted">一句话说清包装，模型自己选模板填参数</span>
                  </div>
                  <div className="max-h-64 overflow-y-auto px-3 py-2 space-y-2">
                    {chatMessages.length === 0 && (
                      <p className="text-[11px] text-text-muted leading-relaxed">
                        例：「做一个 5 秒片头，标题《雨夜修表匠》，副标题『陈默 · 倒着走的怀表』，冷色霓虹」。
                        点下面的快捷描述也可以直接发送。
                      </p>
                    )}
                    {chatMessages.map((m, i) => (
                      <div key={i} className={`text-[11px] leading-snug ${m.role === 'user' ? 'text-right' : ''}`}>
                        <div className={`inline-block max-w-[92%] rounded-md px-2 py-1.5 text-left ${
                          m.role === 'user'
                            ? 'bg-primary-muted text-text-primary'
                            : m.error
                              ? 'bg-red-500/10 border border-red-500/30 text-red-400'
                              : 'bg-bg-surface border border-border-default text-text-primary'
                        }`}>
                          <p className="whitespace-pre-wrap">{m.text}</p>
                          {m.templateId && (
                            <p className="mt-1 text-[10px] text-text-muted font-mono">模板：{m.templateId}</p>
                          )}
                          {Array.isArray(m.missing) && m.missing.length > 0 && (
                            <p className="mt-1 text-[10px] text-amber-400">还差：{m.missing.join('、')}</p>
                          )}
                          {m.video && (
                            <video controls src={m.video} className="mt-1.5 w-full max-h-48 rounded bg-black" />
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                  <div className="px-3 pb-2 flex flex-wrap gap-1">
                    {TEMPLATE_CHAT_PRESETS.map((p) => (
                      <button key={p.id} onClick={() => runChat(p.text)} disabled={running}
                        title={p.text}
                        className="px-1.5 py-0.5 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-border-active disabled:opacity-40">
                        {p.label}
                      </button>
                    ))}
                  </div>
                  <div className="px-3 pb-3 flex items-end gap-1.5">
                    <textarea rows={2} value={chatInput} disabled={running}
                      onChange={(e) => setChatInput(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); runChat() }
                      }}
                      placeholder="描述你想要的包装：片头 / 字幕条 / 数据卡…"
                      className="flex-1 min-w-0 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-[11px] text-text-primary resize-none leading-snug" />
                    <button onClick={() => runChat()} disabled={running || !chatInput.trim()}
                      className="px-2 py-1.5 rounded-md bg-primary text-white hover:opacity-90 disabled:opacity-40">
                      {running ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Send className="w-3.5 h-3.5" />}
                    </button>
                  </div>
                </div>
              )}

              {(selected.inputs || []).length > 0 && (
                isTemplateSkill ? (
                  <details className="rounded-md border border-border-default bg-bg-elevated/30">
                    <summary className="px-3 py-2 text-xs text-text-secondary cursor-pointer hover:text-text-primary">
                      手动参数（模板 / 文案 JSON / 预览）
                    </summary>
                    <div className="px-3 pb-3 space-y-3">
                      {selected.inputs.map((f) => (
                        <Field key={f.name} def={f} value={values[f.name]} disabled={running}
                          onChange={(v) => setField(f.name, v)} />
                      ))}
                    </div>
                  </details>
                ) : (
                  <div className="space-y-3">
                    <p className="text-xs font-medium text-text-primary">参数</p>
                    {selected.inputs.map((f) => (
                      <Field
                        key={f.name}
                        def={f}
                        value={values[f.name]}
                        disabled={running}
                        onChange={(v) => setField(f.name, v)}
                      />
                    ))}
                  </div>
                )
              )}

              {selected.outputs?.length > 0 && (
                <div className="space-y-1">
                  <p className="text-xs font-medium text-text-primary">产物</p>
                  <div className="flex flex-wrap gap-1">
                    {selected.outputs.map((o) => (
                      <span key={o.name} className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary">
                        {o.label || o.name} · {o.kind}
                      </span>
                    ))}
                  </div>
                </div>
              )}

              {runError && (
                <div className="rounded-md bg-red-500/10 border border-red-500/30 px-3 py-2 text-xs text-red-400 space-y-1">
                  <p className="flex items-start gap-1.5"><AlertCircle className="w-3.5 h-3.5 shrink-0 mt-0.5" /> {runError.message}</p>
                  {runError.code === 'NOT_IMPLEMENTED' && (
                    <p className="text-red-300/80">
                      执行器「{runError.executorType}」MVP 未实现{runError.implemented ? `（已实现：${runError.implemented.join(' / ')}）` : ''}。
                    </p>
                  )}
                  {runError.status && <p className="text-red-300/60 font-mono">HTTP {runError.status}</p>}
                </div>
              )}

              {result && !(isTemplateSkill && chatMessages.some((m) => m.video)) && (
                <div className="space-y-2">
                  <div className="flex items-center gap-2 text-xs text-emerald-400">
                    <CheckCircle2 className="w-3.5 h-3.5" />
                    运行完成 · {result.runId} · {Math.round((result.elapsedMs || 0) / 100) / 10}s
                  </div>
                  {selected.executor?.type === 'qa' && Array.isArray(result.outputs?.scores)
                    ? <QaScoreCard outputs={result.outputs} />
                    : <OutputView outputs={result.outputs} defs={selected.outputs} />}
                </div>
              )}
            </div>

            <div className="shrink-0 px-5 py-3 border-t border-border-default flex items-center gap-2">
              <button
                onClick={run}
                disabled={running}
                className="flex-1 px-3 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 disabled:opacity-50 flex items-center justify-center gap-1.5"
              >
                {running ? <Loader2 className="w-4 h-4 animate-spin" /> : <Play className="w-4 h-4" />}
                {running ? '运行中…' : isTemplateSkill ? '按手动参数运行' : '运行'}
              </button>
              <button onClick={closePanel} disabled={running}
                className="px-3 py-2 rounded-md text-sm bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-40">
                关闭
              </button>
            </div>
          </aside>
        </div>
      )}
    </div>
  )
}

// ==================== 表单 ====================

function Field({ def, value, onChange, disabled }) {
  const label = (
    <label className="text-[11px] text-text-secondary flex items-center gap-1">
      {def.label || def.name}
      {def.required && <span className="text-red-400">*</span>}
      <span className="text-text-muted font-mono">({def.name})</span>
      {def.source === 'upstream' && <span className="text-text-muted">· 画布上游注入</span>}
    </label>
  )
  const common = 'w-full px-2.5 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary focus:border-border-active outline-none disabled:opacity-50'
  const v = value ?? def.default ?? ''
  let control
  switch (def.type) {
    case 'textarea':
      control = <textarea rows={4} value={v} placeholder={def.placeholder || ''} disabled={disabled}
        onChange={(e) => onChange(e.target.value)} className={common + ' resize-y'} />
      break
    case 'number':
      control = <input type="number" value={v} placeholder={def.placeholder || ''} disabled={disabled}
        onChange={(e) => onChange(e.target.value === '' ? '' : Number(e.target.value))} className={common} />
      break
    case 'select':
      control = (
        <select value={v} disabled={disabled} onChange={(e) => onChange(e.target.value)} className={common}>
          <option value="">请选择…</option>
          {(def.options || []).map((o) => <option key={o} value={o}>{o}</option>)}
        </select>
      )
      break
    case 'switch':
      control = (
        <label className="flex items-center gap-2 text-sm text-text-secondary">
          <input type="checkbox" checked={Boolean(v)} disabled={disabled}
            onChange={(e) => onChange(e.target.checked)} className="accent-indigo-500" />
          {v ? '开启' : '关闭'}
        </label>
      )
      break
    case 'list': {
      // 数组参数（如视频参考图）：一行一项；保留空行，方便继续换行编辑
      const text = Array.isArray(v) ? v.join('\n') : (v ?? '')
      control = (
        <textarea rows={3} value={text} placeholder={def.placeholder || '每行一项'} disabled={disabled}
          onChange={(e) => onChange(e.target.value.split('\n'))}
          className={common + ' resize-y font-mono text-xs'} />
      )
      break
    }
    case 'color':
      control = (
        <div className="flex items-center gap-2">
          <input type="color" value={v || '#6366f1'} disabled={disabled}
            onChange={(e) => onChange(e.target.value)} className="w-9 h-9 rounded border border-border-default bg-bg-elevated" />
          <input value={v} disabled={disabled} onChange={(e) => onChange(e.target.value)} className={common} />
        </div>
      )
      break
    default:
      control = <input value={v} placeholder={def.placeholder || ''} disabled={disabled}
        onChange={(e) => onChange(e.target.value)} className={common} />
  }
  return (
    <div className="space-y-1">
      {label}
      {control}
      {def.description && <p className="text-[10px] text-text-muted">{def.description}</p>}
    </div>
  )
}

// ==================== 质检评分卡 ====================

const SEVERITY_META = {
  high: { label: '严重', cls: 'bg-red-500/15 text-red-300 border-red-500/30' },
  medium: { label: '中等', cls: 'bg-amber-500/15 text-amber-300 border-amber-500/30' },
  low: { label: '轻微', cls: 'bg-blue-500/15 text-blue-300 border-blue-500/30' },
}

function scoreColor(v) {
  if (v >= 85) return 'bg-emerald-500'
  if (v >= 70) return 'bg-amber-500'
  return 'bg-red-500'
}

function QaScoreCard({ outputs }) {
  const scores = Array.isArray(outputs?.scores) ? outputs.scores : []
  const issues = Array.isArray(outputs?.issues) ? outputs.issues : []
  const total = outputs?.total
  const grade = outputs?.grade
  const tech = outputs?.technical?.score
  return (
    <div className="rounded-lg bg-bg-elevated border border-border-default overflow-hidden">
      <div className="px-3 py-2 border-b border-border-default flex items-center gap-2">
        <ShieldCheck className="w-4 h-4 text-primary" />
        <span className="text-xs font-medium text-text-primary">质检评分卡</span>
        {total != null && (
          <span className="ml-auto flex items-center gap-1.5">
            <span className={`text-lg font-bold ${total >= 80 ? 'text-emerald-400' : total >= 60 ? 'text-amber-400' : 'text-red-400'}`}>{total}</span>
            <span className="text-[10px] text-text-muted">/ 100</span>
            {grade && <span className="px-1.5 py-0.5 rounded text-[10px] bg-primary-muted text-primary border border-primary/30">等级 {grade}</span>}
          </span>
        )}
      </div>

      <div className="px-3 py-2.5 space-y-3">
        {outputs?.verdict && (
          <p className="text-sm text-text-primary font-medium">{outputs.verdict}</p>
        )}
        {outputs?.summary && (
          <p className="text-[11px] text-text-secondary leading-relaxed">{outputs.summary}</p>
        )}
        {tech != null && (
          <p className="text-[10px] text-text-muted">技术检测 {tech} 分 · 内容评分按维度加权</p>
        )}

        {scores.length > 0 && (
          <div className="space-y-2">
            {scores.map((s) => (
              <div key={s.id || s.label} className="space-y-1">
                <div className="flex items-center gap-1.5 text-[11px]">
                  <span className="text-text-primary">{s.label || s.id}</span>
                  {s.weight != null && <span className="text-text-muted">权重 {Math.round(s.weight * 100)}%</span>}
                  <span className={`ml-auto font-mono ${s.score == null ? 'text-text-muted' : s.score >= 80 ? 'text-emerald-400' : s.score >= 60 ? 'text-amber-400' : 'text-red-400'}`}>
                    {s.score == null ? '未评' : s.score}
                  </span>
                </div>
                <div className="h-1.5 rounded-full bg-bg-surface overflow-hidden">
                  <div className={`h-full ${scoreColor(s.score || 0)}`} style={{ width: `${Math.max(0, Math.min(100, s.score || 0))}%` }} />
                </div>
                {s.comment && <p className="text-[10px] text-text-muted leading-snug">{s.comment}</p>}
              </div>
            ))}
          </div>
        )}

        <div>
          <p className="text-[11px] text-text-primary mb-1">问题清单 · {issues.length}</p>
          {issues.length === 0 && <p className="text-[10px] text-emerald-400">没有发现明显问题。</p>}
          <div className="space-y-1.5">
            {issues.map((it, i) => {
              const sev = SEVERITY_META[it.severity] || SEVERITY_META.medium
              return (
                <div key={i} className="rounded-md bg-bg-surface border border-border-default px-2 py-1.5 space-y-0.5">
                  <div className="flex items-center gap-1.5">
                    <span className={`px-1 py-0.5 rounded text-[9px] border ${sev.cls}`}>{sev.label}</span>
                    <span className="text-[11px] text-text-primary">{it.title || '问题'}</span>
                  </div>
                  {it.detail && <p className="text-[10px] text-text-secondary leading-snug">{it.detail}</p>}
                  {it.suggestion && <p className="text-[10px] text-text-muted leading-snug">建议：{it.suggestion}</p>}
                </div>
              )
            })}
          </div>
        </div>

        {outputs?.reportUrl && (
          <a href={outputs.reportUrl} target="_blank" rel="noreferrer"
            className="inline-flex items-center gap-1 text-[10px] text-primary hover:underline">
            <FileText className="w-3 h-3" /> 完整报告 JSON
          </a>
        )}
      </div>
    </div>
  )
}

// ==================== 产物展示 ====================

function OutputView({ outputs, defs }) {
  if (!outputs || Object.keys(outputs).length === 0) {
    return <p className="text-xs text-text-muted">（无产物）</p>
  }
  const defByName = Object.fromEntries((defs || []).map((d) => [d.name, d]))
  const entries = Object.entries(outputs).filter(([, v]) => v != null && v !== '')
  return (
    <div className="space-y-2">
      {entries.map(([name, value]) => (
        <OutputItem key={name} name={name} def={defByName[name]} value={value} />
      ))}
    </div>
  )
}

function OutputItem({ name, def, value }) {
  const kind = def?.kind || inferKind(value)
  const label = def?.label || name
  return (
    <div className="rounded-md bg-bg-elevated border border-border-default overflow-hidden">
      <div className="px-2.5 py-1.5 border-b border-border-default flex items-center gap-1.5">
        <span className="text-[11px] text-text-primary font-medium">{label}</span>
        <span className="text-[10px] text-text-muted font-mono">{name}</span>
        {typeof value === 'string' && (
          <button
            onClick={() => navigator.clipboard?.writeText(value)}
            title="复制"
            className="ml-auto text-text-muted hover:text-text-primary"
          >
            <Copy className="w-3 h-3" />
          </button>
        )}
      </div>
      <div className="p-2.5">
        {kind === 'image' && typeof value === 'string' && (
          <a href={value} target="_blank" rel="noreferrer" className="block">
            <img src={value} alt={name} className="max-h-[320px] w-auto rounded border border-border-default" />
          </a>
        )}
        {kind === 'video' && typeof value === 'string' && (
          <video controls src={value} className="w-full max-h-[320px] rounded bg-black" />
        )}
        {kind === 'audio' && typeof value === 'string' && (
          <audio controls src={value} className="w-full" />
        )}
        {(kind === 'text' || kind === 'json') && (
          <pre className="text-[11px] text-text-secondary whitespace-pre-wrap break-words max-h-[360px] overflow-y-auto font-mono">
            {typeof value === 'string' ? value : JSON.stringify(value, null, 2)}
          </pre>
        )}
        {!['image', 'video', 'audio', 'text', 'json'].includes(kind) && (
          <pre className="text-[11px] text-text-secondary whitespace-pre-wrap break-words max-h-[360px] overflow-y-auto font-mono">
            {typeof value === 'string' ? value : JSON.stringify(value, null, 2)}
          </pre>
        )}
      </div>
    </div>
  )
}

function inferKind(value) {
  if (typeof value !== 'string') return 'json'
  if (IMAGE_RE.test(value)) return 'image'
  if (VIDEO_RE.test(value)) return 'video'
  if (AUDIO_RE.test(value)) return 'audio'
  return 'text'
}
