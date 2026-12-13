import { useState, useEffect } from 'react'
import axios from 'axios'
import {
  LayoutGrid, Plus, Loader2, AlertTriangle, Trash2, Film, Users,
  ArrowRight, FolderInput, Wand2, Clapperboard, RefreshCw, LayoutTemplate,
} from 'lucide-react'

/**
 * 画布 v2 · C2 入口页：独立画布列表（不再依附项目）。
 * 三种创建入口：①从项目转入（storyboardData 快照）②一句话剧情（老李 director）③复刻导入（structure.json）
 */

const SOURCE_META = {
  continue: { label: '从项目转入', cls: 'bg-blue-500/10 text-blue-300 border-blue-500/30', icon: FolderInput },
  idea: { label: '一句话剧情', cls: 'bg-primary-muted text-primary border-primary/30', icon: Wand2 },
  replicate: { label: '爆款复刻', cls: 'bg-emerald-500/10 text-emerald-300 border-emerald-500/30', icon: Clapperboard },
}

const STATUS_LABEL = { draft: '草稿', ready: '可出片', rendering: '成片中', done: '已完成' }

export default function CanvasList({ onNavigate, onOpenCanvas }) {
  const [items, setItems] = useState([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState(null)
  const [creating, setCreating] = useState(false)
  const [panel, setPanel] = useState('') // '' | 'continue' | 'idea' | 'replicate'

  const load = async () => {
    setLoading(true); setError(null)
    try {
      const res = await axios.get('/api/canvas-projects', { timeout: 30000 })
      setItems(res.data || [])
    } catch (e) {
      setError('读取画布列表失败：' + (e.response?.data?.error || e.message))
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => { load() }, [])

  const open = (id) => {
    if (onOpenCanvas) onOpenCanvas(id)
    else window.location.hash = `canvas/${id}`
  }

  const remove = async (it) => {
    if (!window.confirm(`删除画布「${it.title}」？（只删画布，不影响任何项目）`)) return
    try {
      await axios.delete(`/api/canvas-projects/${it.id}`, { timeout: 30000 })
      setItems((s) => s.filter((x) => x.id !== it.id))
      setNotice('已删除画布')
    } catch (e) {
      setError('删除失败：' + (e.response?.data?.error || e.message))
    }
  }

  const createCanvas = async (payload, then) => {
    setCreating(true); setError(null); setNotice(null)
    try {
      const { styleId, ...body } = payload || {}
      const res = await axios.post('/api/canvas-projects', body, { timeout: 120000 })
      const canvas = res.data?.canvas
      // 没有后续生成步骤时，建完画布直接落画风（有 then 时由 then 负责，避免被生成覆盖）
      if (canvas && styleId && !then) {
        await axios.post(`/api/canvas-projects/${canvas.id}/style`, { styleId }, { timeout: 120000 })
          .catch(() => {})
      }
      setPanel('')
      if (canvas && then) return then(canvas)
      if (canvas) open(canvas.id)
      else setError('创建失败：后端未返回画布')
    } catch (e) {
      setError('创建失败：' + (e.response?.data?.error || e.message))
    } finally {
      setCreating(false)
    }
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-6xl mx-auto px-4 lg:px-8 py-8">
        <div className="flex flex-wrap items-start justify-between gap-3 mb-6">
          <div>
            <h1 className="text-xl font-semibold text-text-primary flex items-center gap-2">
              <LayoutGrid className="w-5 h-5 text-primary" /> 画布
            </h1>
            <p className="text-sm text-text-secondary mt-1">
              独立创作空间 · 每个画布自带 cast 台账与镜头序列，不与项目流程搅合
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button onClick={load} disabled={loading}
              className="px-3 py-2 rounded-md text-sm bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1.5">
              <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} /> 刷新
            </button>
            <button onClick={() => onNavigate('replicate')}
              className="px-3 py-2 rounded-md text-sm bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default flex items-center gap-1.5">
              <Clapperboard className="w-4 h-4" /> 爆款复刻
            </button>
            <button onClick={() => setPanel(panel ? '' : 'idea')}
              className="px-3 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 flex items-center gap-1.5">
              <Plus className="w-4 h-4" /> 新建画布
            </button>
          </div>
        </div>

        {/* 三种创建入口 */}
        {panel && (
          <div className="mb-6 rounded-lg bg-bg-surface border border-border-default p-4">
            <div className="flex items-center gap-2 mb-3 flex-wrap">
              {[
                { id: 'template', label: '标准模板', icon: LayoutTemplate },
                { id: 'idea', label: '一句话剧情', icon: Wand2 },
                { id: 'continue', label: '从项目转入', icon: FolderInput },
                { id: 'replicate', label: '复刻导入', icon: Clapperboard },
              ].map((t) => {
                const Ic = t.icon
                return (
                  <button key={t.id} onClick={() => setPanel(t.id)}
                    className={`px-3 py-1.5 rounded-md text-xs border flex items-center gap-1.5 ${
                      panel === t.id
                        ? 'bg-primary text-white border-primary'
                        : 'bg-bg-elevated text-text-secondary border-border-default hover:text-text-primary'
                    }`}>
                    <Ic className="w-3.5 h-3.5" /> {t.label}
                  </button>
                )
              })}
              <button onClick={() => setPanel('')} className="ml-auto text-xs text-text-muted hover:text-text-primary">
                收起
              </button>
            </div>
            {panel === 'template' && <TemplateForm busy={creating} onCreate={createCanvas} />}
            {panel === 'idea' && <IdeaForm busy={creating} onCreate={createCanvas} />}
            {panel === 'continue' && <ContinueForm busy={creating} onCreate={createCanvas} />}
            {panel === 'replicate' && <ReplicateForm busy={creating} onCreate={createCanvas} />}
          </div>
        )}

        {error && <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 mb-4">{error}</div>}
        {notice && <div className="p-3 rounded-lg bg-emerald-500/10 border border-emerald-500/30 text-sm text-emerald-400 mb-4">{notice}</div>}

        {loading && items.length === 0 ? (
          <div className="flex items-center justify-center gap-2 py-16 text-text-secondary">
            <Loader2 className="w-4 h-4 animate-spin" /> 加载画布…
          </div>
        ) : items.length === 0 ? (
          <div className="p-10 rounded-lg bg-bg-surface border border-border-default text-center">
            <Film className="w-8 h-8 text-text-muted mx-auto mb-3" />
            <p className="text-sm text-text-secondary mb-1">还没有画布。</p>
            <p className="text-xs text-text-muted">
              一句话剧情、从已有项目转入，或导入爆款复刻的 structure.json，都能开一个独立画布。
              点右上角「新建画布」选择来源。
            </p>
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
            {items.map((it) => {
              const meta = SOURCE_META[it.source] || SOURCE_META.idea
              const Icon = meta.icon
              return (
                <div key={it.id}
                  className="rounded-lg bg-bg-surface border border-border-default hover:border-border-hover transition-colors overflow-hidden group">
                  <button onClick={() => open(it.id)} className="w-full text-left p-4">
                    <div className="flex items-start justify-between gap-2">
                      <span className="text-sm font-semibold text-text-primary line-clamp-2">{it.title}</span>
                      <ArrowRight className="w-4 h-4 text-text-muted shrink-0 opacity-0 group-hover:opacity-100 transition-opacity" />
                    </div>
                    <div className="flex items-center gap-1.5 mt-2 flex-wrap">
                      <span className={`px-1.5 py-0.5 rounded text-[10px] border flex items-center gap-1 ${meta.cls}`}>
                        <Icon className="w-3 h-3" /> {meta.label}
                      </span>
                      <span className="text-[10px] text-text-muted">{STATUS_LABEL[it.status] || it.status}</span>
                    </div>
                    <div className="flex items-center gap-3 mt-3 text-[11px] text-text-secondary">
                      <span className="flex items-center gap-1"><Film className="w-3.5 h-3.5" />{it.clipCount || 0} 镜</span>
                      <span className="flex items-center gap-1"><Users className="w-3.5 h-3.5" />{it.castCount || 0} 资产</span>
                      <span className="ml-auto text-text-muted">{fmtTime(it.updatedAt)}</span>
                    </div>
                  </button>
                  <div className="px-4 pb-3 flex items-center justify-between">
                    <span className="text-[10px] text-text-muted">
                      {it.linkedProjectId ? `来源项目 #${it.linkedProjectId}（仅溯源）` : '独立画布'}
                    </span>
                    <button onClick={() => remove(it)} title="删除画布"
                      className="p-1 rounded text-text-muted hover:text-red-400 opacity-0 group-hover:opacity-100 transition-opacity">
                      <Trash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                </div>
              )
            })}
          </div>
        )}

        <p className="mt-6 text-[11px] text-text-muted flex items-center gap-1.5">
          <AlertTriangle className="w-3.5 h-3.5" />
          画布数据存在 canvas_projects 表，删除/改名/导入都不会改动 projects 表。
        </p>
      </div>
    </div>
  )
}

function fmtTime(iso) {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return String(iso).slice(0, 16).replace('T', ' ')
  const diff = (Date.now() - d.getTime()) / 1000
  if (diff < 60) return '刚刚'
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`
  return d.toLocaleDateString('zh-CN') + ' ' + d.toTimeString().slice(0, 5)
}

/** 画风下拉：8 种内置风格（后端 style_tokens.json），空值 = 不锁画风 */
function StyleSelect({ value, onChange }) {
  const [styles, setStyles] = useState([])
  useEffect(() => {
    axios.get('/api/canvas-projects/styles', { timeout: 15000 })
      .then((r) => setStyles(r.data?.styles || [])).catch(() => {})
  }, [])
  return (
    <label className="flex items-center gap-1">画风
      <select value={value} onChange={(e) => onChange(e.target.value)}
        className="px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-primary">
        <option value="">不锁画风</option>
        {styles.map((s) => <option key={s.id} value={s.id}>{s.label}</option>)}
      </select>
    </label>
  )
}

/** 入口⓪：标准模板画布（剧情→资产→分镜→帧图→视频→成片），不烧额度 */
function TemplateForm({ busy, onCreate }) {
  const [title, setTitle] = useState('')
  const [styleId, setStyleId] = useState('')
  return (
    <div className="space-y-3">
      <p className="text-xs text-text-secondary leading-relaxed">
        新建一张带<strong className="text-text-primary">标准工作流模板</strong>的画布：
        剧情 → 资产台账 → 分镜 → 帧图 → 视频 → 成片，带位置布局、连线与每步「下一步」提示。
        不调用任何模型，不消耗额度。
      </p>
      <div className="flex items-center gap-3">
        <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="画布标题（留空则「未命名画布」）"
          className="flex-1 px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
        <StyleSelect value={styleId} onChange={setStyleId} />
        <button onClick={() => onCreate({ title: title.trim() || '未命名画布', source: 'idea', styleId })}
          disabled={busy}
          className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
          {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <LayoutTemplate className="w-3.5 h-3.5" />} 创建标准画布
        </button>
      </div>
    </div>
  )
}

/** 入口②：一句话剧情 → 后端老李 director 生成 cast + 分镜 */
function IdeaForm({ busy, onCreate }) {
  const [title, setTitle] = useState('')
  const [story, setStory] = useState('')
  const [duration, setDuration] = useState(20)
  const [minShots, setMinShots] = useState(4)
  // 画风：内置 8 风格 id（后端解析 label/token 并注入分镜）
  const [styleId, setStyleId] = useState('')
  // 视频模型只决定出片引擎；单镜时长固定档，后端统一 clamp ≤10s
  const [videoModel, setVideoModel] = useState('doubao')
  return (
    <div className="space-y-3">
      <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="画布标题（留空则自动取名）"
        className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
      <textarea rows={3} value={story} onChange={(e) => setStory(e.target.value)}
        placeholder="一句话剧情，如：雨夜，陈默在巷口捡到一只会说话的橘猫，猫开口说「别回家」。"
        className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
      <div className="flex items-center gap-3 flex-wrap text-xs text-text-secondary">
        <label className="flex items-center gap-1">总时长
          <input type="number" min={8} max={120} value={duration} onChange={(e) => setDuration(Number(e.target.value) || 20)}
            className="w-16 px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-primary" />s
        </label>
        <label className="flex items-center gap-1">最少镜数
          <input type="number" min={3} max={12} value={minShots} onChange={(e) => setMinShots(Number(e.target.value) || 4)}
            className="w-16 px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-primary" />
        </label>
        <StyleSelect value={styleId} onChange={setStyleId} />
        <label className="flex items-center gap-1">视频模型
          <select value={videoModel} onChange={(e) => setVideoModel(e.target.value)}
            className="px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-text-primary">
            <option value="doubao">豆包 Seedance（单镜固定档 ≤10s）</option>
            <option value="qwen">千问（单镜固定档 ≤10s）</option>
          </select>
        </label>
        <button onClick={() => onCreate(
            { title: title.trim() || story.slice(0, 16) || '未命名画布', source: 'idea' },
            (canvas) => axios.post(`/api/canvas-projects/${canvas.id}/generate-story`,
              { story: story.trim(), duration, minShots, styleId, videoModel }, { timeout: 600000 })
              .then(() => window.location.assign(`#canvas/${canvas.id}`))
              .catch((e) => { throw new Error(e.response?.data?.error || e.message) }))}
          disabled={busy || !story.trim()}
          className="ml-auto px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
          {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Wand2 className="w-3.5 h-3.5" />}
          {busy ? '老李 director 生成中…' : '生成 cast + 分镜'}
        </button>
      </div>
    </div>
  )
}

/** 入口①：从现有项目转入（storyboardData 快照） */
function ContinueForm({ busy, onCreate }) {
  const [projects, setProjects] = useState(null)
  const [pid, setPid] = useState('')
  const [title, setTitle] = useState('')
  useEffect(() => {
    axios.get('/api/projects', { timeout: 30000 })
      .then((r) => setProjects(r.data || []))
      .catch(() => setProjects([]))
  }, [])
  return (
    <div className="space-y-3">
      {projects === null ? (
        <div className="text-xs text-text-secondary flex items-center gap-1.5"><Loader2 className="w-3.5 h-3.5 animate-spin" /> 读取项目列表…</div>
      ) : projects.length === 0 ? (
        <div className="text-xs text-text-muted">还没有项目，先用「一句话剧情」开画布。</div>
      ) : (
        <select value={pid} onChange={(e) => setPid(e.target.value)}
          className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary">
          <option value="">选择要转入的项目…</option>
          {projects.map((p) => (
            <option key={p.id} value={p.id}>#{p.id} {p.name}</option>
          ))}
        </select>
      )}
      <div className="flex items-center gap-3">
        <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="画布标题（留空则用项目名）"
          className="flex-1 px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
        <button onClick={() => {
            const src = projects.find((p) => String(p.id) === pid)
            return onCreate({ title: title.trim() || (src ? `画布-${src.name}` : '转入画布'), source: 'continue', linkedProjectId: Number(pid) })
          }}
          disabled={busy || !pid}
          className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
          {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <FolderInput className="w-3.5 h-3.5" />} 转入并快照
        </button>
      </div>
      <p className="text-[11px] text-text-muted">
        旧 canvasData 兼容入口：把某个项目的分镜快照读进画布（含已有帧图），之后独立演化、不回写项目。
        它与独立画布项目无关，只是把老数据搬进来；新画布请用「标准模板」或「一句话剧情」。
      </p>
    </div>
  )
}

/** 入口③：复刻 structure.json 导入（上传文件或填路径/jobId） */
function ReplicateForm({ busy, onCreate }) {
  const [title, setTitle] = useState('')
  const [mode, setMode] = useState('file') // file | path | job
  const [text, setText] = useState('')
  const [structure, setStructure] = useState(null)
  const [fileName, setFileName] = useState('')
  return (
    <div className="space-y-3">
      <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="画布标题（留空则用 复刻-文件名）"
        className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
      <div className="flex items-center gap-2 text-xs">
        {[{ id: 'file', l: '上传 structure.json' }, { id: 'path', l: '填本地路径' }, { id: 'job', l: '填 jobId' }].map((m) => (
          <button key={m.id} onClick={() => setMode(m.id)}
            className={`px-2 py-1 rounded border ${mode === m.id ? 'bg-primary text-white border-primary' : 'bg-bg-elevated text-text-secondary border-border-default'}`}>
            {m.l}
          </button>
        ))}
      </div>
      {mode === 'file' ? (
        <input type="file" accept=".json,application/json"
          onChange={async (e) => {
            const f = e.target.files?.[0]
            if (!f) return
            setFileName(f.name)
            try {
              const txt = await f.text()
              setStructure(JSON.parse(txt))
              setText('')
            } catch (err) {
              setStructure(null); setText('解析失败：' + err.message)
            }
          }}
          className="w-full text-xs text-text-secondary file:mr-3 file:px-3 file:py-1.5 file:rounded-md file:border-0 file:bg-bg-elevated file:text-text-primary" />
      ) : (
        <input value={text} onChange={(e) => setText(e.target.value)}
          placeholder={mode === 'path' ? 'D:/…/media/replicate/job_xxx/structure.json' : 'job_1796802103447'}
          className="w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary" />
      )}
      {structure && (
        <div className="text-[11px] text-emerald-400">
          已解析 {structure?.shots?.length || 0} 镜（{fileName}）
        </div>
      )}
      <div className="flex items-center justify-between gap-3">
        <p className="text-[11px] text-text-muted">structure.json → 每镜 clips（含首帧图、台词、时长）+ 预建 cast 台账。</p>
        <button onClick={() => {
            const payload = { title: title.trim() || `复刻-${fileName || text || '导入'}`, source: 'replicate' }
            if (mode === 'file') payload.structure = structure
            else if (mode === 'path') payload.structurePath = text.trim()
            else payload.jobId = text.trim()
            return onCreate(payload)
          }}
          disabled={busy || (mode === 'file' ? !structure : !text.trim())}
          className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
          {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Clapperboard className="w-3.5 h-3.5" />} 导入为画布
        </button>
      </div>
    </div>
  )
}
