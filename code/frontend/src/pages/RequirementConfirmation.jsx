import { useState } from 'react'
import { ArrowLeft, Sparkles, Loader2, ChevronRight, RotateCcw, Wand2, Clock, Film, Palette, FileText } from 'lucide-react'
import axios from 'axios'

function cleanJson(s) {
  if (!s || typeof s !== 'string') return ''
  let t = s.trim()
  t = t.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '')
  return t.trim()
}

const ASPECT_RATIO_OPTIONS = [
  { value: '9:16', label: '9:16\uFF08\u7AD6\u5C4F\u77ED\u89C6\u9891\uFF09' },
  { value: '16:9', label: '16:09\uFF08\u6A2A\u5C4F\u5F71\u89C6\uFF09' },
  { value: '1:1', label: '1:1\uFF08\u65B9\u5C4F\uFF09' },
]

export default function RequirementConfirmation({ onNavigate, onSelectProject }) {
  const [phase, setPhase] = useState('input')
  const [idea, setIdea] = useState('')
  const [generating, setGenerating] = useState(false)

  const [form, setForm] = useState({
    title: '',
    synopsis: '',
    duration: 90,
    aspectRatio: '9:16',
    visualStyle: '',
    supplementary: '',
  })
  const [saving, setSaving] = useState(false)

  const generateRequirement = async () => {
    if (!idea.trim()) { alert('请输入创意描述'); return }
    setGenerating(true)
    try {
      const r = await axios.post('/api/ai/requirement/generate', { idea: idea.trim() }, { timeout: 300000 })
      const text = cleanJson(r.data?.content || '')
      const data = JSON.parse(text)
      setForm({
        title: data.title || '',
        synopsis: data.synopsis || '',
        duration: data.duration || 90,
        aspectRatio: data.aspectRatio || '9:16',
        visualStyle: data.visualStyle || '',
        supplementary: data.supplementary || '',
      })
      setPhase('edit')
    } catch (e) {
      console.error('requirement generate failed:', e)
      const msg = e.code === 'ECONNABORTED' ? 'AI 思考超时（>5 分钟），请重试' : (e.message || '生成失败')
      alert(msg)
    }
    setGenerating(false)
  }

  const confirmAndProceed = async () => {
    if (!form.title.trim()) { alert('请填写标题'); return }
    if (!form.synopsis.trim()) { alert('请填写梗概'); return }
    if (!form.visualStyle.trim()) { alert('请填写视觉风格'); return }
    if (form.duration < 10 || form.duration > 600) { alert('时长应在 10-600 秒之间'); return }

    setSaving(true)
    try {
      const r = await axios.post('/api/projects', {
        name: form.title,
        description: form.synopsis,
        currentStep: 0,
        requirementData: JSON.stringify(form),
      })
      onSelectProject(r.data)
      onNavigate('story')
    } catch (e) {
      console.error('create project failed:', e)
      alert('创建项目失败')
    }
    setSaving(false)
  }

  const resetToInput = () => {
    setPhase('input')
    setForm({ title: '', synopsis: '', duration: 90, aspectRatio: '9:16', visualStyle: '', supplementary: '' })
  }

  const updateField = (key, value) => {
    setForm(prev => ({ ...prev, [key]: value }))
  }

  const BTN_GENERATING = (
    <span style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
      <Loader2 className="w-5 h-5 animate-spin" />
      <span>AI 正在分析创意并生成需求卡...</span>
    </span>
  )

  const BTN_GENERATE = (
    <span style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
      <Wand2 className="w-5 h-5" />
      <span>生成需求卡</span>
    </span>
  )

  const BTN_SAVING = (
    <span style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
      <Loader2 className="w-4 h-4 animate-spin" />
      <span>创建中...</span>
    </span>
  )

  const BTN_CONFIRM = (
    <span style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
      <span>确认并开始创作</span>
      <ChevronRight className="w-4 h-4" />
    </span>
  )

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-3xl mx-auto px-4 lg:px-8 py-8">

        <div className="flex items-center gap-3 mb-8">
          {phase === 'edit' && (
            <button onClick={resetToInput} className="w-9 h-9 rounded-lg flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-elevated transition-colors">
              <ArrowLeft className="w-4 h-4" />
            </button>
          )}
          <div>
            <h1 className="text-xl lg:text-2xl font-bold text-text-primary">需求确认</h1>
            <p className="text-xs text-text-muted mt-0.5">
              {phase === 'input' ? '输入一句话剧情，AI 自动生成结构化需求卡' : '检查并调整以下信息，确认后进入剧本创作'}
            </p>
          </div>
          <div className="ml-auto flex items-center gap-2">
            <span className={`text-xs px-2.5 py-1 rounded-full font-medium ${phase === 'input' ? 'bg-primary text-text-inverse' : 'bg-[#22c55e]/15 text-[#22c55e]'}`}>
              {phase === 'input' ? '第 1 步 · 输入创意' : '第 2 步 · 确认需求'}
            </span>
          </div>
        </div>

        {phase === 'input' ? (
          <div className="space-y-6">
            <div className="rounded-xl bg-bg-surface border border-border-default p-6 space-y-4">
              <label className="block text-sm font-medium text-text-secondary">
                创意描述 <span className="text-text-muted text-xs">（用一句话描述你想拍的短剧，越具体越好）</span>
              </label>
              <textarea
                value={idea}
                onChange={(e) => setIdea(e.target.value)}
                placeholder={"例：高中女生机甲变身并召唤宠物站在头上\n\n或：丧尸病毒爆发，世界沦为废墟，幸存者林夜在末日中觉醒了一项特殊能力"}
                rows={5}
                disabled={generating}
                className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none text-sm leading-relaxed"
                onKeyDown={(e) => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) generateRequirement() }}
              />
              <p className="text-[11px] text-text-muted">
                按 Ctrl+Enter 快速生成 ｜ AI 将自动分析创意并推断出合适的标题、时长、画幅、视觉风格等参数
              </p>
              <button
                onClick={generateRequirement}
                disabled={generating || !idea.trim()}
                className="w-full px-6 py-3.5 rounded-xl font-semibold text-base flex items-center justify-center gap-2 transition-all duration-200 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-[1.02] disabled:opacity-50 disabled:cursor-not-allowed"
              >
                {generating ? BTN_GENERATING : BTN_GENERATE}
              </button>
              {generating && (
                <p className="text-xs text-text-muted text-center animate-pulse">
                  AI 正在推断故事类型、合理时长、画幅比例与视觉风格...
                </p>
              )}
            </div>

            <div className="rounded-xl bg-bg-surface/60 border border-dashed border-border-default p-5">
              <p className="text-xs font-medium text-text-muted mb-3 flex items-center gap-1.5">
                <Sparkles className="w-3.5 h-3.5" /> <span>AI 会根据你的创意自动填充以下字段</span>
              </p>
              <div className="grid grid-cols-2 gap-3 text-xs text-text-secondary">
                <div className="flex items-center gap-2"><Film className="w-3.5 h-3.5 text-text-muted shrink-0" /><span>标题 + 故事梗概</span></div>
                <div className="flex items-center gap-2"><Clock className="w-3.5 h-3.5 text-text-muted shrink-0" /><span>时长（秒）</span></div>
                <div className="flex items-center gap-2"><Palette className="w-3.5 h-3.5 text-text-muted shrink-0" /><span>画幅 + 视觉风格</span></div>
                <div className="flex items-center gap-2"><FileText className="w-3.5 h-3.5 text-text-muted shrink-0" /><span>艺术指导 / 补充说明</span></div>
              </div>
            </div>
          </div>
        ) : (
          <div className="space-y-5">
            <FormField label="标题" required icon={<Film className="w-4 h-4" />}>
              <input
                type="text"
                value={form.title}
                onChange={(e) => updateField('title', e.target.value)}
                placeholder="输入项目标题..."
                className="form-input"
              />
            </FormField>

            <FormField label="梗概" required icon={<FileText className="w-4 h-4" />} hint="80-150字，包含世界观、主角能力、核心冲突、叙事走向">
              <textarea
                value={form.synopsis}
                onChange={(e) => updateField('synopsis', e.target.value)}
                placeholder="描述故事的核心内容..."
                rows={5}
                className="form-input resize-none"
              />
            </FormField>

            {/* 时长 + 画幅 同行 */}
            <div className="grid grid-cols-2 gap-4">
              <FormField label="时长(秒)" required icon={<Clock className="w-4 h-4" />} hint="建议 30-180 秒">
                <input
                  type="number"
                  min={10}
                  max={600}
                  value={form.duration}
                  onChange={(e) => updateField('duration', parseInt(e.target.value) || 0)}
                  className="form-input w-full"
                />
              </FormField>
              <FormField label="画幅" required hint="竖屏短视频 / 横屏影视 / 方屏">
                <select
                  value={form.aspectRatio}
                  onChange={(e) => updateField('aspectRatio', e.target.value)}
                  className="form-select"
                >
                  {ASPECT_RATIO_OPTIONS.map(o => (
                    <option key={o.value} value={o.value}>{o.label}</option>
                  ))}
                </select>
              </FormField>
            </div>

            <FormField label="视觉风格" required icon={<Palette className="w-4 h-4" />} hint="全局风格锚点，后续所有图像生成分镜都会复用这句话。必须具体到能用AI绘图prompt还原的程度">
              <textarea
                value={form.visualStyle}
                onChange={(e) => updateField('visualStyle', e.target.value)}
                placeholder={"例：暗黑写实风，末日废土质感，低饱和度青灰色调，血红色点缀，阴云密布的天空与破败城市\n\n或：日系动漫风格，明亮清新的校园配色，机甲变身有炫酷光效，宠物萌系可爱"}
                rows={5}
                className="form-input resize-none"
              />
            </FormField>

            <FormField label="补充说明" hint="给美术/AI绘图团队的执行级备注，详细展开色彩参考影片、角色设计方向、特效要求等（选填）">
              <textarea
                value={form.supplementary}
                onChange={(e) => updateField('supplementary', e.target.value)}
                placeholder={"例：实拍电影感风格。暗黑写实画面，废土末日氛围，低饱和度青灰色调，强对比光影。丧尸造型狰狞残破，血腥战斗场面，掉落物品带有微光特效。"}
                rows={5}
                className="form-input resize-none"
              />
            </FormField>

            <div className="flex items-center justify-between pt-4 border-t border-border-default">
              <button
                onClick={resetToInput}
                disabled={saving}
                className="px-4 py-2.5 rounded-lg text-sm font-medium flex items-center gap-1.5 text-text-secondary hover:text-text-primary hover:bg-bg-elevated transition-colors"
              >
                <RotateCcw className="w-4 h-4" />
                <span>重新生成</span>
              </button>
              <button
                onClick={confirmAndProceed}
                disabled={saving}
                className="px-6 py-2.5 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-[1.02] transition-all disabled:opacity-50"
              >
                {saving ? BTN_SAVING : BTN_CONFIRM}
              </button>
            </div>
          </div>
        )}

      </div>

      {/* 内联样式：表单控件 + select 深色化 */}
      <style>{`
        .form-input {
          width: 100%;
          padding: 0.75rem 1rem;
          border-radius: 0.75rem;
          background: var(--bg-elevated, #1a1a2e);
          border: 1px solid var(--border-default, #2a2a3e);
          color: var(--text-primary, #e2e8f0);
          font-size: 0.875rem;
          line-height: 1.6;
          transition: border-color 0.15s, box-shadow 0.15s;
          outline: none;
        }
        .form-input:focus {
          border-color: var(--primary, #6366f1);
          box-shadow: 0 0 0 3px rgba(99,102,241,0.15);
        }
        .form-input::placeholder {
          color: var(--text-muted, #64748b);
        }
        .form-select {
          width: 100%;
          padding: 0.75rem 1rem;
          padding-right: 2.5rem;
          border-radius: 0.75rem;
          background: var(--bg-elevated, #1a1a2e);
          border: 1px solid var(--border-default, #2a2a3e);
          color: var(--text-primary, #e2e8f0);
          font-size: 0.875rem;
          line-height: 1.6;
          transition: border-color 0.15s, box-shadow 0.15s;
          outline: none;
          appearance: none;
          background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 12 12'%3E%3Cpath fill='%2364748b' d='M3 4.5l3 3 3-3'/%3E%3C/svg%3E");
          background-repeat: no-repeat;
          background-position: right 0.85rem center;
          cursor: pointer;
        }
        .form-select:focus {
          border-color: var(--primary, #6366f1);
          box-shadow: 0 0 0 3px rgba(99,102,241,0.15);
        }
      `}</style>
    </div>
  )
}

function FormField({ label, children, required, hint, icon }) {
  return (
    <div className="rounded-xl bg-bg-surface border border-border-default p-5 space-y-2.5">
      <div className="flex items-center gap-2">
        {icon && <span className="text-text-muted">{icon}</span>}
        <label className="text-sm font-medium text-text-secondary">
          {label}
          {required && <span className="text-red-500 ml-0.5">*</span>}
        </label>
      </div>
      {hint && <p className="text-[11px] text-text-muted">{hint}</p>}
      {children}
    </div>
  )
}
