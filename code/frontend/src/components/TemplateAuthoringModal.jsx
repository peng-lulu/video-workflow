import { useState, useEffect } from 'react'
import axios from 'axios'
import {
  X, Plus, Trash2, Save, Loader2, Wand2, AlertCircle, Code2, SlidersHorizontal,
} from 'lucide-react'

const CATEGORIES = ['空间与运镜', '图片与转场', '数字与图表', '语义结构', '文字与标题']

const EMPTY_FIELD = { name: '', label: '', type: 'text', required: true, default: '' }

/**
 * 新建/编辑「我的模板」。
 *
 * 五要素对齐视频方法论：名字、适用场景、AI 描述、可替换参数、原始代码。
 * - 可从内置模板派生（复制目录与源码）
 * - AI 草稿：一句描述生成整套模板
 * - 保存后由父组件刷新目录
 */
export default function TemplateAuthoringModal({ template, templates, onClose, onSaved }) {
  const isEdit = Boolean(template)
  const [name, setName] = useState(template?.name || '')
  const [category, setCategory] = useState(template?.category || '文字与标题')
  const [useCase, setUseCase] = useState(template?.useCase || '')
  const [description, setDescription] = useState(template?.description || '')
  const [styleTags, setStyleTags] = useState((template?.styleTags || []).join(', '))
  const [renderType, setRenderType] = useState(template?.render?.type || 'static')
  const [width, setWidth] = useState(template?.render?.width || 1920)
  const [height, setHeight] = useState(template?.render?.height || 1080)
  const [duration, setDuration] = useState(template?.render?.duration || 5)
  const [fps, setFps] = useState(template?.render?.fps || 10)
  const [fields, setFields] = useState(template?.fields || [])
  const [html, setHtml] = useState('')
  const [baseTemplateId, setBaseTemplateId] = useState('')
  const [draftDesc, setDraftDesc] = useState('')
  const [drafting, setDrafting] = useState(false)
  const [saving, setSaving] = useState(false)
  const [loadingSource, setLoadingSource] = useState(false)
  const [error, setError] = useState(null)

  // 编辑：读源码
  useEffect(() => {
    if (!template) return
    let cancelled = false
    setLoadingSource(true)
    axios.get(`/api/templates/openmotion/${template.id}/source`, { timeout: 15000 })
      .then((res) => { if (!cancelled) setHtml(res.data?.html || '') })
      .catch((e) => { if (!cancelled) setError(e.response?.data?.message || e.message) })
      .finally(() => { if (!cancelled) setLoadingSource(false) })
    return () => { cancelled = true }
  }, [template?.id])

  // 派生：选基础模板后拉源码/字段
  const pickBase = (id) => {
    setBaseTemplateId(id)
    if (!id) return
    const base = templates.find((t) => t.id === id)
    if (!base) return
    setLoadingSource(true)
    axios.get(`/api/templates/openmotion/${id}/source`, { timeout: 15000 })
      .then((res) => {
        setHtml(res.data?.html || '')
        setFields(base.fields || [])
        if (base.render) {
          setRenderType(base.render.type || 'static')
          setWidth(base.render.width || 1920)
          setHeight(base.render.height || 1080)
          setDuration(base.render.duration || 5)
          setFps(base.render.fps || 10)
        }
        if (!name) setName(`${base.name} 副本`)
        if (!category || category === '文字与标题') setCategory(base.category || '文字与标题')
      })
      .catch((e) => setError(e.response?.data?.message || e.message))
      .finally(() => setLoadingSource(false))
  }

  const runDraft = () => {
    if (!draftDesc.trim() || drafting) return
    setDrafting(true)
    setError(null)
    axios.post('/api/templates/openmotion/draft', { description: draftDesc }, { timeout: 180000 })
      .then((res) => {
        const d = res.data || {}
        if (d.name) setName(d.name)
        if (d.category) setCategory(d.category)
        if (d.useCase) setUseCase(d.useCase)
        if (d.description) setDescription(d.description)
        if (d.styleTags) setStyleTags(d.styleTags.join(', '))
        if (d.render) {
          setRenderType(d.render.type || 'static')
          setWidth(d.render.width || 1920)
          setHeight(d.render.height || 1080)
          setDuration(d.render.duration || 5)
          setFps(d.render.fps || 10)
        }
        if (d.fields) setFields(d.fields)
        if (d.html) setHtml(d.html)
      })
      .catch((e) => setError(e.response?.data?.message || e.message || 'AI 草稿失败'))
      .finally(() => setDrafting(false))
  }

  const updateField = (idx, key, value) => {
    setFields((prev) => prev.map((f, i) => (i === idx ? { ...f, [key]: value } : f)))
  }

  const save = () => {
    if (!name.trim()) { setError('模板名称不能为空'); return }
    if (!html.trim()) { setError('模板代码不能为空（可以先用 AI 草稿生成）'); return }
    setSaving(true)
    setError(null)
    const body = {
      name: name.trim(),
      category,
      useCase,
      description,
      styleTags: styleTags.split(',').map((s) => s.trim()).filter(Boolean),
      render: { type: renderType, width: Number(width), height: Number(height), duration: Number(duration), fps: Number(fps) },
      fields: fields.filter((f) => f.name && /^[A-Za-z_][A-Za-z0-9_]*$/.test(f.name)),
      html,
      baseTemplateId: isEdit ? undefined : baseTemplateId || undefined,
    }
    const req = isEdit
      ? axios.put(`/api/templates/openmotion/${template.id}`, body, { timeout: 30000 })
      : axios.post('/api/templates/openmotion', body, { timeout: 30000 })
    req
      .then(() => onSaved?.())
      .catch((e) => setError(e.response?.data?.message || e.message || '保存失败'))
      .finally(() => setSaving(false))
  }

  return (
    <div className="fixed inset-0 z-modal flex items-center justify-center p-4">
      <div className="absolute inset-0 bg-black/60" onClick={onClose} />
      <div className="relative w-full max-w-4xl max-h-[92vh] overflow-y-auto rounded-2xl bg-bg-page border border-border-default shadow-2xl">
        <div className="sticky top-0 z-10 bg-bg-overlay/95 backdrop-blur-md border-b border-border-default px-5 py-4 flex items-center justify-between">
          <div>
            <h2 className="font-semibold text-text-primary flex items-center gap-2">
              <Code2 className="w-4 h-4 text-primary" />
              {isEdit ? `编辑模板：${template.name}` : '新建模板'}
            </h2>
            <p className="text-[11px] text-text-muted mt-0.5">
              五要素：名字 · 适用场景 · AI 描述 · 可替换参数 · 原始代码
            </p>
          </div>
          <button onClick={onClose} className="w-8 h-8 rounded-full flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-surface" aria-label="关闭">
            <X className="w-4 h-4" />
          </button>
        </div>

        <div className="p-5 space-y-5">
          {/* AI 草稿 */}
          <section className="rounded-xl bg-bg-surface border border-border-default p-3 space-y-2">
            <div className="flex items-center gap-1.5 text-xs font-medium text-text-secondary">
              <Wand2 className="w-3.5 h-3.5 text-primary" /> AI 草稿：一句描述生成整套模板
            </div>
            <div className="flex gap-2">
              <input
                value={draftDesc}
                onChange={(e) => setDraftDesc(e.target.value)}
                onKeyDown={(e) => { if (e.key === 'Enter') runDraft() }}
                placeholder="例：深色科技风数字滚动卡，大数字 + 一行说明，强调色薄荷绿"
                className="flex-1 px-3 py-2 rounded-lg bg-bg-page border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary"
              />
              <button
                onClick={runDraft}
                disabled={drafting || !draftDesc.trim()}
                className="px-3 py-2 rounded-lg text-sm font-medium bg-primary text-text-inverse disabled:opacity-50 flex items-center gap-1.5"
              >
                {drafting ? <Loader2 className="w-4 h-4 animate-spin" /> : <Wand2 className="w-4 h-4" />}
                {drafting ? '生成中…' : '生成草稿'}
              </button>
            </div>
          </section>

          {/* 基本信息 */}
          <section className="space-y-3">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">基本信息</h3>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <label className="block">
                <span className="text-[11px] text-text-muted">模板名称 *</span>
                <input value={name} onChange={(e) => setName(e.target.value)} className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary focus:outline-none focus:border-primary" />
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted">分类</span>
                <select value={category} onChange={(e) => setCategory(e.target.value)} className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary focus:outline-none focus:border-primary">
                  {CATEGORIES.map((c) => <option key={c} value={c}>{c}</option>)}
                </select>
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted">适用场景</span>
                <input value={useCase} onChange={(e) => setUseCase(e.target.value)} placeholder="口播讲数据时用" className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>
              <label className="block">
                <span className="text-[11px] text-text-muted">风格标签（逗号分隔）</span>
                <input value={styleTags} onChange={(e) => setStyleTags(e.target.value)} placeholder="motion-card, dark, mint" className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary" />
              </label>
              <label className="block sm:col-span-2">
                <span className="text-[11px] text-text-muted">AI 描述词（给对话助手看的效果说明）</span>
                <textarea value={description} onChange={(e) => setDescription(e.target.value)} rows={2} className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary resize-none focus:outline-none focus:border-primary" />
              </label>
            </div>

            {!isEdit && (
              <label className="block">
                <span className="text-[11px] text-text-muted">从现有模板派生（可选）</span>
                <select value={baseTemplateId} onChange={(e) => pickBase(e.target.value)} className="w-full mt-0.5 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary focus:outline-none focus:border-primary">
                  <option value="">从零开始</option>
                  {templates.filter((t) => t.render?.type === 'static').map((t) => (
                    <option key={t.id} value={t.id}>{t.name}（{t.category}）</option>
                  ))}
                </select>
              </label>
            )}
          </section>

          {/* 渲染设置 */}
          <section className="space-y-3">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1">
              <SlidersHorizontal className="w-3.5 h-3.5" /> 渲染设置
            </h3>
            <div className="grid grid-cols-2 sm:grid-cols-5 gap-3">
              <label className="block">
                <span className="text-[11px] text-text-muted">类型</span>
                <select value={renderType} onChange={(e) => setRenderType(e.target.value)} className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary">
                  <option value="static">静态</option>
                  <option value="motion">动效</option>
                </select>
              </label>
              {[['宽', width, setWidth], ['高', height, setHeight], ['时长(s)', duration, setDuration], ['fps', fps, setFps]].map(([label, value, set]) => (
                <label key={label} className="block">
                  <span className="text-[11px] text-text-muted">{label}</span>
                  <input type="number" value={value} onChange={(e) => set(Number(e.target.value))} className="w-full mt-0.5 px-2 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary" />
                </label>
              ))}
            </div>
          </section>

          {/* 参数 schema */}
          <section className="space-y-2">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide">可替换参数</h3>
              <button onClick={() => setFields((prev) => [...prev, { ...EMPTY_FIELD }])} className="text-xs text-primary flex items-center gap-1 hover:underline">
                <Plus className="w-3.5 h-3.5" /> 加一行
              </button>
            </div>
            <div className="space-y-2">
              {fields.map((f, i) => (
                <div key={i} className="grid grid-cols-12 gap-1.5 items-center">
                  <input value={f.name} onChange={(e) => updateField(i, 'name', e.target.value)} placeholder="name" className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs font-mono text-text-primary" />
                  <input value={f.label} onChange={(e) => updateField(i, 'label', e.target.value)} placeholder="显示名" className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <select value={f.type || 'text'} onChange={(e) => updateField(i, 'type', e.target.value)} className="col-span-2 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary">
                    <option value="text">text</option>
                    <option value="textarea">textarea</option>
                    <option value="color">color</option>
                  </select>
                  <input value={f.default ?? ''} onChange={(e) => updateField(i, 'default', e.target.value)} placeholder="默认值" className="col-span-3 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-xs text-text-primary" />
                  <label className="col-span-2 flex items-center gap-1 text-[11px] text-text-secondary">
                    <input type="checkbox" checked={Boolean(f.required)} onChange={(e) => updateField(i, 'required', e.target.checked)} /> 必填
                  </label>
                  <button onClick={() => setFields((prev) => prev.filter((_, idx) => idx !== i))} className="col-span-1 text-text-muted hover:text-red-400 flex justify-center" aria-label="删除字段">
                    <Trash2 className="w-3.5 h-3.5" />
                  </button>
                </div>
              ))}
              {fields.length === 0 && (
                <p className="text-[11px] text-text-muted">还没有参数。也可以在代码里写 {`{{title}}`} 占位符，保存时自动识别。</p>
              )}
            </div>
          </section>

          {/* 代码 */}
          <section className="space-y-2">
            <h3 className="text-xs font-semibold text-text-secondary uppercase tracking-wide flex items-center gap-1">
              <Code2 className="w-3.5 h-3.5" /> 模板代码 index.html
              {loadingSource && <Loader2 className="w-3 h-3 text-text-muted animate-spin" />}
            </h3>
            <textarea
              value={html}
              onChange={(e) => setHtml(e.target.value)}
              rows={14}
              spellCheck={false}
              placeholder="<!doctype html>… 用 {{title}} 作为占位符"
              className="w-full px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-xs font-mono text-text-primary resize-y focus:outline-none focus:border-primary"
            />
          </section>

          {error && (
            <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 flex items-start gap-2">
              <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" /> <span>{error}</span>
            </div>
          )}
        </div>

        <div className="sticky bottom-0 bg-bg-overlay/95 backdrop-blur-md border-t border-border-default px-5 py-3 flex items-center justify-end gap-2">
          <button onClick={onClose} className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary hover:bg-bg-surface">取消</button>
          <button
            onClick={save}
            disabled={saving}
            className="px-5 py-2 rounded-lg text-sm font-semibold bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse flex items-center gap-1.5 disabled:opacity-50"
          >
            {saving ? <Loader2 className="w-4 h-4 animate-spin" /> : <Save className="w-4 h-4" />}
            {saving ? '保存中…' : '保存模板'}
          </button>
        </div>
      </div>
    </div>
  )
}
