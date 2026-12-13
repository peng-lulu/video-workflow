import { useEffect, useMemo, useState } from 'react'
import axios from 'axios'
import {
  Upload, Clapperboard, Loader2, AlertTriangle, Image as ImageIcon,
  Film, Play, Replace, ArrowRight, Check, Layers, Palette, RefreshCw,
  ShieldAlert, User, MapPin, Sparkles, ArrowLeft,
} from 'lucide-react'

const STATUS_LABEL = {
  uploading: '拆解中…（视觉描述较慢，可能数分钟）',
}

// ==================== 复刻路线 ====================
//
// 三条路线的差异只在「保留什么 / 换什么」：
//   C 换皮直出  保留 环境+群像+运镜+切镜节奏，只换 主角/商品/服饰（一镜直出，最长 45s）
//   B 风格·动作迁移 保留 动作编排+剪辑节奏，换 整体画风（或局部改戏）
//   A 借壳重拍  只保留 时长结构+情绪曲线，换 世界观/故事/场景
// A 是重写分镜，先出占位按钮与数据流，不耗生图/视频额度。
const ROUTES = [
  {
    id: 'C', label: '换皮直出', icon: Layers, tone: 'emerald',
    keep: '环境 / 群像 / 运镜 / 切镜节奏',
    swap: '主角 / 商品 / 服饰',
    brief: '最长 45s 一镜直出：镜头语言全部沿用原片，只替换主体。',
    follow: '逐镜换图重生',
    followDesc: '按原片每镜首帧换成目标素材，再逐镜重生画面；切镜节奏与原片一致。',
    next: '逐镜换图 → 重生 → 按原节奏拼接',
  },
  {
    id: 'B', label: '风格·动作迁移', icon: Palette, tone: 'indigo',
    keep: '动作编排 / 剪辑节奏',
    swap: '整体画风（或局部改戏）',
    brief: '动作与节奏照搬原片，画风按风格参考图重绘；可指定某一镜局部改戏。',
    follow: '风格参考 + 动作迁移',
    followDesc: '给一张风格参考图，按原动作编排迁移画风，再按原剪辑节奏重剪。',
    next: '风格参考图 → 动作迁移 → 按原节奏重剪',
  },
  {
    id: 'A', label: '借壳重拍', icon: Sparkles, tone: 'amber',
    keep: '时长结构 / 情绪曲线',
    swap: '世界观 / 故事 / 场景',
    brief: '只借原片的时长结构与情绪曲线，重写分镜、世界观与场景。',
    follow: '重写分镜',
    followDesc: '按原片每镜时长与情绪曲线重出分镜；本阶段只出占位按钮与数据流，不耗额度。',
    next: '时长结构 + 情绪曲线 → 重写分镜 → 新故事',
  },
]
const ROUTE_BY_ID = Object.fromEntries(ROUTES.map((r) => [r.id, r]))

const TONE = {
  emerald: {
    ring: 'border-emerald-500/60', chip: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40',
    dot: 'bg-emerald-400', soft: 'bg-emerald-500/5',
  },
  indigo: {
    ring: 'border-indigo-500/60', chip: 'bg-indigo-500/15 text-indigo-300 border-indigo-500/40',
    dot: 'bg-indigo-400', soft: 'bg-indigo-500/5',
  },
  amber: {
    ring: 'border-amber-500/60', chip: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
    dot: 'bg-amber-400', soft: 'bg-amber-500/5',
  },
}

const MAX_ONE_SHOT_SEC = 45   // C 路线一镜直出上限
const MAX_CLIP_SEC = 15      // 视频模型单镜上限（与画布视频节点一致）

const ROUTE_STORE_PREFIX = 'replicate.route.'
const LAST_JOB_KEY = 'replicate.lastJob'

function readJson(key) {
  try {
    const raw = localStorage.getItem(key)
    return raw ? JSON.parse(raw) : null
  } catch (_) {
    return null
  }
}

function writeJson(key, value) {
  try {
    localStorage.setItem(key, JSON.stringify(value))
  } catch (_) {
    /* 隐私模式 / 配额满：静默降级，不影响主流程 */
  }
}

/** 情绪曲线（只按镜位置推，不调模型）：起 → 承 → 转 → 合 */
function emotionAt(i, n) {
  const t = n <= 1 ? 0 : i / (n - 1)
  if (t < 0.2) return '起'
  if (t < 0.5) return '承'
  if (t < 0.8) return '转'
  return '合'
}

/**
 * 爆款复刻页（方向3 MVP）：
 * 上传短片 → POST /api/replicate/teardown（scene 切镜+抽帧+视觉描述）
 * → 确认卡（路线三选一 / 目标替换素材 / 关键限制）→ 路线专属面板
 * → 卡片流（首帧/shotType/prompt/换图）→ 装配（建项目+写 canvasData+canvas render）→ 成品播放器
 */
export default function Replicate({ currentProject, onNavigate }) {
  const [jobId, setJobId] = useState(null)
  const [structure, setStructure] = useState(null)
  const [busy, setBusy] = useState('')          // '' | 'teardown' | 'assemble'
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState(null)
  const [replacing, setReplacing] = useState({}) // shotIndex -> bool
  const [result, setResult] = useState(null)     // { url, durationMatch, expectedDuration, actualDuration }
  const [route, setRoute] = useState('')         // '' | 'C' | 'B' | 'A'
  const [stage, setStage] = useState('confirm')  // 'confirm' | 'route'
  const [targets, setTargets] = useState({ character: null, scene: null })
  const [styleRef, setStyleRef] = useState(null)
  const [localChange, setLocalChange] = useState('')
  const [rewrite, setRewrite] = useState(null)   // A：占位分镜数据流
  const [lastJob, setLastJob] = useState(null)

  const shots = structure?.shots || []
  const withPrompt = shots.filter((s) => s.prompt).length
  const totalDur = shots.reduce((s, x) => s + Math.max(1, Math.round(x.durationSec)), 0)
  const maxShot = shots.reduce((m, x) => Math.max(m, Math.round(x.durationSec)), 0)
  const targetCount = (targets.character ? 1 : 0) + (targets.scene ? 1 : 0)
  const meta = ROUTE_BY_ID[route] || null
  const tone = TONE[meta?.tone] || TONE.indigo
  const savedRoute = jobId ? readJson(ROUTE_STORE_PREFIX + jobId) : null

  // 上次复刻的路线选择（localStorage 回显）
  useEffect(() => { setLastJob(readJson(LAST_JOB_KEY)) }, [])

  const handleTeardown = async (file) => {
    if (!file) return
    setBusy('teardown'); setError(null); setNotice(null); setResult(null); setStructure(null); setJobId(null)
    setRoute(''); setStage('confirm'); setTargets({ character: null, scene: null })
    setStyleRef(null); setLocalChange(''); setRewrite(null)
    try {
      const fd = new FormData()
      fd.append('file', file)
      fd.append('vision', 'true')
      const res = await axios.post('/api/replicate/teardown', fd, { timeout: 1500000 })
      const jid = res.data.jobId
      setJobId(jid)
      setStructure(res.data.structure)
      // 同一 jobId 之前选过路线 → 回显
      const saved = jid ? readJson(ROUTE_STORE_PREFIX + jid) : null
      if (saved?.route) {
        setRoute(saved.route)
        setNotice(`拆解完成：${res.data.structure?.shots?.length || 0} 镜 · 已回显上次路线 ${saved.route}`)
      } else {
        setNotice(`拆解完成：${res.data.structure?.shots?.length || 0} 镜`)
      }
    } catch (e) {
      setError('拆解失败：' + (e.response?.data?.error || e.message))
    } finally {
      setBusy('')
    }
  }

  const chooseRoute = (id) => {
    setRoute(id)
    setStage('confirm')
    setRewrite(null)
    if (jobId) {
      const payload = { jobId, route: id, at: Date.now() }
      writeJson(ROUTE_STORE_PREFIX + jobId, payload)
      writeJson(LAST_JOB_KEY, payload)
      setLastJob(payload)
    }
  }

  const handleReplace = async (shotIndex, file) => {
    if (!file || !jobId) return
    setReplacing((s) => ({ ...s, [shotIndex]: true }))
    try {
      const fd = new FormData()
      fd.append('jobId', jobId)
      fd.append('shotIndex', String(shotIndex))
      fd.append('file', file)
      const res = await axios.post('/api/replicate/replace', fd, { timeout: 120000 })
      setStructure(res.data.structure)
      setNotice(`镜 ${shotIndex} 首帧已替换`)
    } catch (e) {
      setError('换图失败：' + (e.response?.data?.error || e.message))
    } finally {
      setReplacing((s) => ({ ...s, [shotIndex]: false }))
    }
  }

  /** 占位动作：只出提示与数据流，不调生图/视频接口（不耗额度） */
  const runPlaceholder = (kind) => {
    if (kind === 'rewrite') {
      setRewrite(shots.map((s, i) => ({
        index: s.index,
        duration: Math.max(1, Math.round(s.durationSec)),
        original: s.shotType || '未描述',
        emotion: emotionAt(i, shots.length),
        newScene: `新场景 ${i + 1}（占位）`,
      })))
      setNotice('已按「时长结构 + 情绪曲线」生成重写分镜占位数据流（未调用模型，不耗额度）')
      return
    }
    if (kind === 'reborn') {
      setNotice('逐镜重生是占位动作：接上生图模型后会消耗额度，本次只出数据流')
      return
    }
    if (kind === 'transfer') {
      setNotice('动作迁移是占位动作：接上视频模型后会消耗额度，本次只出数据流')
    }
  }

  const pickTarget = (kind, file) => {
    if (!file) return
    setTargets((t) => ({ ...t, [kind]: { name: file.name, url: URL.createObjectURL(file) } }))
  }

  const handleAssemble = async () => {
    if (!shots.length) return
    setBusy('assemble'); setError(null); setNotice(null); setResult(null)
    try {
      const proj = await axios.post('/api/projects', { name: `复刻-${jobId || 'canvas'}` })
      const pid = proj.data.id
      const clips = shots.map((s, i) => ({
        id: `S01_C${String(s.index).padStart(2, '0')}`,
        shotId: s.index,
        name: `镜${s.index}-复刻`,
        order: i + 1,
        mode: 'omniref',
        frameRefs: [{ role: 'start', url: s.keyframeUrl }],
        startFrameUrl: s.keyframeUrl,
        endFrameUrl: null,
        prompt: s.prompt || '',
        duration: Math.max(1, Math.round(s.durationSec)),
        transitionMs: 500,
        status: 'done',
        videoUrl: s.segmentUrl,
        model: 'doubao',
      }))
      const canvas = {
        version: 1,
        clips,
        timeline: { totalDuration: clips.reduce((a, c) => a + c.duration, 0) },
        ...(route ? { replicate: { route, jobId, targets: { character: targets.character?.name || '', scene: targets.scene?.name || '' } } } : {}),
      }
      await axios.put(`/api/projects/${pid}`, { canvasData: JSON.stringify(canvas) }, { timeout: 30000 })
      const r = await axios.post(`/api/projects/${pid}/canvas/render`, {}, { timeout: 600000 })
      setResult({ ...r.data, projectId: pid })
      setNotice('成片完成')
    } catch (e) {
      setError('装配失败：' + (e.response?.data?.error || e.message))
    } finally {
      setBusy('')
    }
  }

  // 关键限制（时长 / 镜数 / 模型能力）
  const limits = useMemo(() => ([
    {
      icon: Film, label: '时长',
      value: `${totalDur}s${route === 'C' ? ` / 一镜直出上限 ${MAX_ONE_SHOT_SEC}s` : ''}`,
      ok: route !== 'C' || totalDur <= MAX_ONE_SHOT_SEC,
      hint: route === 'C' && totalDur > MAX_ONE_SHOT_SEC
        ? `超过 ${MAX_ONE_SHOT_SEC}s：会拆成 ${Math.ceil(totalDur / MAX_ONE_SHOT_SEC)} 段直出再拼接`
        : '原片时长结构会被沿用',
    },
    {
      icon: Clapperboard, label: '镜数',
      value: `${shots.length} 镜`,
      ok: shots.length <= 8,
      hint: shots.length > 5 ? '镜数偏多：建议路线确定后转到画布逐镜跟进' : '可直接在本页复刻',
    },
    {
      icon: ShieldAlert, label: '模型能力',
      value: `单镜 ≤ ${MAX_CLIP_SEC}s · 首帧 + 角色卡多图参考`,
      ok: maxShot <= MAX_CLIP_SEC,
      hint: maxShot > MAX_CLIP_SEC
        ? `最长镜 ${maxShot}s 超过单镜上限，会被拆镜`
        : route === 'C' ? '换皮直出需要目标替换素材（角色卡/商品图）' : '支持首帧 + 多图参考',
    },
  ]), [route, totalDur, shots.length, maxShot])

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        <div className="flex flex-wrap items-center justify-between gap-3 mb-6">
          <div>
            <h1 className="text-xl font-semibold text-text-primary flex items-center gap-2">
              <Clapperboard className="w-5 h-5 text-primary" /> 爆款复刻
            </h1>
            <p className="text-sm text-text-secondary mt-1">
              上传短片 → 自动拆镜 → 选复刻路线 → 逐镜核对/换图 → 一键重制成片
            </p>
          </div>
          <div className="flex items-center gap-2">
            <label className="px-3 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 flex items-center gap-1.5 cursor-pointer">
              {busy === 'teardown' ? <Loader2 className="w-4 h-4 animate-spin" /> : <Upload className="w-4 h-4" />}
              {busy === 'teardown' ? '拆解中…' : '上传短片'}
              <input type="file" accept="video/*" className="hidden" disabled={busy === 'teardown'}
                onChange={(e) => { handleTeardown(e.target.files?.[0]); e.target.value = '' }} />
            </label>
            <button onClick={handleAssemble} disabled={busy !== '' || !shots.length}
              className="px-3 py-2 rounded-md text-sm bg-emerald-600 text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
              {busy === 'assemble' ? <Loader2 className="w-4 h-4 animate-spin" /> : <Film className="w-4 h-4" />}
              {busy === 'assemble' ? '成片中…' : '装配成片'}
            </button>
          </div>
        </div>

        {error && <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-sm text-red-400 mb-4">{error}</div>}
        {notice && <div className="p-3 rounded-lg bg-emerald-500/10 border border-emerald-500/30 text-sm text-emerald-400 mb-4">{notice}</div>}
        {busy === 'teardown' && (
          <div className="p-3 rounded-lg bg-amber-500/10 border border-amber-500/30 text-sm text-amber-300 mb-4 flex items-center gap-2">
            <Loader2 className="w-4 h-4 animate-spin" /> {STATUS_LABEL.uploading}
          </div>
        )}

        {shots.length === 0 && lastJob?.route && (
          <p className="text-xs text-text-muted mb-4">
            上次复刻：job {lastJob.jobId} → 路线 {lastJob.route}（{ROUTE_BY_ID[lastJob.route]?.label || lastJob.route}）
            · 已存在 localStorage
          </p>
        )}

        {shots.length > 0 && (
          <p className="text-xs text-text-muted mb-3">
            {shots.length} 镜 · 已描述 {withPrompt}/{shots.length} · 计划总时长 {totalDur}s
            {jobId ? ` · job ${jobId}` : ''}
            {route ? ` · 路线 ${route}（${meta?.label}）` : ''}
          </p>
        )}

        {/* ============ 拆解完成确认卡 ============ */}
        {shots.length > 0 && (
          <div className="rounded-xl bg-bg-surface border border-border-default mb-6 overflow-hidden">
            <div className="px-4 py-3 border-b border-border-default flex items-center gap-2 flex-wrap">
              <Check className="w-4 h-4 text-emerald-400" />
              <span className="text-sm font-medium text-text-primary">拆解完成 · 复刻确认卡</span>
              <span className="text-xs text-text-secondary">{shots.length} 镜 · {totalDur}s</span>
              {jobId && <span className="ml-auto text-[10px] text-text-muted font-mono">job {jobId}</span>}
            </div>

            <div className="p-4 space-y-5">
              {/* ① 路线三选一 */}
              <section>
                <h3 className="text-xs font-medium text-text-primary mb-2 flex items-center gap-1.5">
                  <span className="w-4 h-4 rounded-full bg-primary/20 text-primary text-[10px] flex items-center justify-center">1</span>
                  复刻路线（三选一）
                </h3>
                <div className="grid gap-2 md:grid-cols-3">
                  {ROUTES.map((r) => {
                    const T = TONE[r.tone]
                    const Icon = r.icon
                    const active = route === r.id
                    return (
                      <button key={r.id} onClick={() => chooseRoute(r.id)}
                        className={`text-left rounded-lg border p-3 transition-colors ${
                          active ? `${T.ring} ${T.soft}` : 'border-border-default hover:border-border-active bg-bg-elevated/40'}`}>
                        <div className="flex items-center gap-1.5 mb-1">
                          <span className={`w-5 h-5 rounded flex items-center justify-center ${T.chip} border`}>
                            <Icon className="w-3 h-3" />
                          </span>
                          <span className="text-sm font-medium text-text-primary">{r.id} · {r.label}</span>
                          {active && <Check className={`w-3.5 h-3.5 ml-auto ${r.tone === 'emerald' ? 'text-emerald-400' : r.tone === 'indigo' ? 'text-indigo-400' : 'text-amber-400'}`} />}
                        </div>
                        <p className="text-[11px] text-text-secondary leading-snug">{r.brief}</p>
                        <div className="mt-2 space-y-0.5 text-[10px] leading-snug">
                          <p className="text-text-muted"><span className="text-emerald-400/90">保留</span> {r.keep}</p>
                          <p className="text-text-muted"><span className="text-amber-400/90">只换</span> {r.swap}</p>
                        </div>
                      </button>
                    )
                  })}
                </div>
              </section>

              {/* ② 目标替换素材 */}
              <section>
                <h3 className="text-xs font-medium text-text-primary mb-2 flex items-center gap-1.5">
                  <span className="w-4 h-4 rounded-full bg-primary/20 text-primary text-[10px] flex items-center justify-center">2</span>
                  目标替换素材
                  <span className="text-[10px] text-text-muted font-normal">角色卡 / 场景图</span>
                </h3>
                {targetCount === 0 ? (
                  <p className="text-[11px] text-amber-300 flex items-center gap-1.5">
                    <AlertTriangle className="w-3.5 h-3.5" />
                    只有原片：先补目标替换素材（至少一张角色卡；换场景再加场景图），否则只能做风格/结构类复刻。
                  </p>
                ) : (
                  <p className="text-[11px] text-emerald-300">已补 {targetCount} 项目标素材。素材只用于构建提示词与参考图，不会上传原片以外的内容。</p>
                )}
                <div className="grid gap-2 sm:grid-cols-2 mt-2">
                  {[
                    { kind: 'character', label: '角色卡', icon: User, hint: '主角 / 群像定妆图' },
                    { kind: 'scene', label: '场景图', icon: MapPin, hint: '目标场景 / 商品环境' },
                  ].map((t) => {
                    const item = targets[t.kind]
                    const Icon = t.icon
                    return (
                      <label key={t.kind}
                        className="flex items-center gap-2 rounded-lg border border-dashed border-border-default hover:border-border-active bg-bg-elevated/40 p-2 cursor-pointer">
                        {item
                          ? <img src={item.url} alt={t.label} className="w-12 h-12 rounded object-cover border border-border-default" />
                          : <span className="w-12 h-12 rounded bg-bg-elevated border border-border-default flex items-center justify-center text-text-muted"><Icon className="w-4 h-4" /></span>}
                        <span className="min-w-0">
                          <span className="block text-xs text-text-primary">{t.label}{item ? ` · ${item.name}` : ''}</span>
                          <span className="block text-[10px] text-text-muted truncate">{item ? '点击替换' : t.hint + '（点击上传）'}</span>
                        </span>
                        <input type="file" accept="image/*" className="hidden"
                          onChange={(e) => { pickTarget(t.kind, e.target.files?.[0]); e.target.value = '' }} />
                      </label>
                    )
                  })}
                </div>
              </section>

              {/* ③ 关键限制声明 */}
              <section>
                <h3 className="text-xs font-medium text-text-primary mb-2 flex items-center gap-1.5">
                  <span className="w-4 h-4 rounded-full bg-primary/20 text-primary text-[10px] flex items-center justify-center">3</span>
                  关键限制声明
                </h3>
                <div className="grid gap-1.5 md:grid-cols-3">
                  {limits.map((L) => {
                    const Icon = L.icon
                    return (
                      <div key={L.label} className={`rounded-md border px-2 py-1.5 ${
                        L.ok ? 'border-border-default bg-bg-elevated/40' : 'border-amber-500/40 bg-amber-500/10'}`}>
                        <div className="flex items-center gap-1 text-[11px] text-text-primary">
                          <Icon className={`w-3 h-3 ${L.ok ? 'text-text-muted' : 'text-amber-400'}`} />
                          {L.label}
                          <span className={`ml-auto text-[10px] ${L.ok ? 'text-text-secondary' : 'text-amber-300'}`}>{L.value}</span>
                        </div>
                        <p className={`text-[10px] leading-snug mt-0.5 ${L.ok ? 'text-text-muted' : 'text-amber-300'}`}>{L.hint}</p>
                      </div>
                    )
                  })}
                </div>
              </section>

              {/* 继续 */}
              <div className="flex items-center gap-2 flex-wrap pt-1 border-t border-border-default">
                <button onClick={() => setStage('route')} disabled={!route}
                  className="mt-3 px-4 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-40 disabled:cursor-not-allowed">
                  继续 <ArrowRight className="w-4 h-4" />
                </button>
                {!route
                  ? <span className="mt-3 text-xs text-text-muted">先选一条复刻路线</span>
                  : <span className="mt-3 text-xs text-text-secondary">
                      已选 {route} · {meta?.label}
                      {savedRoute?.route === route && jobId ? '（已写入 localStorage）' : ''}
                    </span>}
              </div>
            </div>
          </div>
        )}

        {/* ============ 路线专属面板（选完才继续） ============ */}
        {shots.length > 0 && stage === 'route' && meta && (
          <div className={`rounded-xl border bg-bg-surface mb-6 overflow-hidden ${tone.ring}`}>
            <div className="px-4 py-3 border-b border-border-default flex items-center gap-2 flex-wrap">
              <span className={`w-6 h-6 rounded flex items-center justify-center border ${tone.chip}`}>
                <meta.icon className="w-3.5 h-3.5" />
              </span>
              <span className="text-sm font-medium text-text-primary">路线 {meta.id} · {meta.label}</span>
              <span className="text-xs text-text-secondary">{meta.follow}</span>
              <button onClick={() => setStage('confirm')}
                className="ml-auto text-xs text-text-secondary hover:text-text-primary flex items-center gap-1">
                <ArrowLeft className="w-3.5 h-3.5" /> 改路线
              </button>
            </div>
            <div className="p-4 space-y-3">
              <p className="text-[11px] text-text-secondary leading-snug">{meta.followDesc}</p>

              {/* C：逐镜换图重生 */}
              {route === 'C' && (
                <>
                  <div className="flex items-center gap-2 text-[11px] text-text-muted flex-wrap">
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">逐镜</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">换目标素材</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">重生</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">按原切镜节奏拼接</span>
                    <span className="ml-auto">{shots.length} 镜 · {totalDur}s
                      {totalDur > MAX_ONE_SHOT_SEC ? ` · 拆 ${Math.ceil(totalDur / MAX_ONE_SHOT_SEC)} 段直出` : ' · 一镜直出'}</span>
                  </div>
                  {targetCount === 0 && (
                    <p className="text-[11px] text-amber-300 flex items-center gap-1.5">
                      <AlertTriangle className="w-3.5 h-3.5" /> 还没补目标素材：换皮直出会退化成「原片重拼」。回到确认卡上传角色卡/场景图。
                    </p>
                  )}
                  <div className="space-y-1.5 max-h-[380px] overflow-y-auto pr-1">
                    {shots.map((s) => (
                      <div key={s.index} className="flex items-center gap-2 rounded-md bg-bg-elevated border border-border-default p-1.5">
                        <div className="w-20 h-12 rounded bg-bg-page overflow-hidden shrink-0">
                          {s.keyframeUrl
                            ? <img src={s.keyframeUrl} alt="" className="w-full h-full object-cover" loading="lazy" />
                            : <div className="w-full h-full flex items-center justify-center text-text-muted"><ImageIcon className="w-4 h-4" /></div>}
                        </div>
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5 text-[11px]">
                            <span className="text-text-primary font-medium">镜{s.index}</span>
                            <span className="text-text-muted">{s.shotType || '未描述'}</span>
                            <span className="text-text-muted">{s.durationSec}s</span>
                            {s.replaced && <span className="px-1 rounded bg-amber-500/20 text-amber-300 text-[9px]">已换</span>}
                          </div>
                          <p className="text-[10px] text-text-secondary truncate">{s.prompt || '（无画面描述）'}</p>
                        </div>
                        <label className="px-2 py-1 rounded text-[10px] text-text-secondary hover:text-text-primary border border-border-default cursor-pointer flex items-center gap-1">
                          {replacing[s.index] ? <Loader2 className="w-3 h-3 animate-spin" /> : <Replace className="w-3 h-3" />}
                          换图
                          <input type="file" accept="image/*" className="hidden" disabled={!!replacing[s.index]}
                            onChange={(e) => { handleReplace(s.index, e.target.files?.[0]); e.target.value = '' }} />
                        </label>
                        <button onClick={() => runPlaceholder('reborn')}
                          title="占位：接上生图模型后会消耗额度"
                          className="px-2 py-1 rounded text-[10px] border border-border-default text-text-muted hover:text-text-primary flex items-center gap-1">
                          <RefreshCw className="w-3 h-3" /> 重生
                        </button>
                      </div>
                    ))}
                  </div>
                </>
              )}

              {/* B：风格参考 + 动作迁移 */}
              {route === 'B' && (
                <>
                  <div className="grid gap-2 md:grid-cols-2">
                    <label className="flex items-center gap-2 rounded-lg border border-dashed border-border-default hover:border-border-active bg-bg-elevated/40 p-2 cursor-pointer">
                      {styleRef
                        ? <img src={styleRef.url} alt="风格参考" className="w-14 h-14 rounded object-cover border border-border-default" />
                        : <span className="w-14 h-14 rounded bg-bg-elevated border border-border-default flex items-center justify-center text-text-muted"><Palette className="w-5 h-5" /></span>}
                      <span className="min-w-0">
                        <span className="block text-xs text-text-primary">风格参考图{styleRef ? ` · ${styleRef.name}` : ''}</span>
                        <span className="block text-[10px] text-text-muted">{styleRef ? '点击替换' : '上传一张画风参考（点击上传）'}</span>
                      </span>
                      <input type="file" accept="image/*" className="hidden"
                        onChange={(e) => {
                          const f = e.target.files?.[0]
                          if (f) setStyleRef({ name: f.name, url: URL.createObjectURL(f) })
                          e.target.value = ''
                        }} />
                    </label>
                    <div className="rounded-lg border border-border-default bg-bg-elevated/40 p-2">
                      <p className="text-xs text-text-primary mb-1">局部改戏（可选）</p>
                      <textarea rows={2} value={localChange} onChange={(e) => setLocalChange(e.target.value)}
                        placeholder="例：镜3 把雨夜改成黄昏；镜5 加一个回头特写"
                        className="w-full px-1.5 py-1 rounded bg-bg-surface border border-border-default text-[11px] text-text-primary resize-none leading-snug" />
                    </div>
                  </div>
                  <div className="flex items-center gap-2 text-[11px] text-text-muted flex-wrap">
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">原动作编排</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">风格参考</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">动作迁移</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">按原剪辑节奏重剪</span>
                  </div>
                  <button onClick={() => runPlaceholder('transfer')}
                    className="px-3 py-1.5 rounded-md text-xs bg-indigo-600 text-white hover:opacity-90 flex items-center gap-1.5">
                    <Palette className="w-3.5 h-3.5" /> 开始动作迁移（占位）
                  </button>
                  {localChange && <p className="text-[10px] text-text-muted">局部改戏已记录：{localChange}</p>}
                </>
              )}

              {/* A：重写分镜（占位 + 数据流，不耗额度） */}
              {route === 'A' && (
                <>
                  <div className="flex items-center gap-2 text-[11px] text-text-muted flex-wrap">
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">原时长结构</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">情绪曲线</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">重写分镜</span>
                    <ArrowRight className="w-3 h-3" />
                    <span className="px-1.5 py-0.5 rounded bg-bg-elevated border border-border-default">新世界观 / 场景</span>
                  </div>
                  <button onClick={() => runPlaceholder('rewrite')}
                    className="px-3 py-1.5 rounded-md text-xs bg-amber-600 text-white hover:opacity-90 flex items-center gap-1.5">
                    <Sparkles className="w-3.5 h-3.5" /> 重写分镜（占位，不耗额度）
                  </button>
                  <div className="rounded-md border border-border-default overflow-hidden">
                    <div className="grid grid-cols-12 gap-1 px-2 py-1 bg-bg-elevated text-[10px] text-text-muted">
                      <span className="col-span-1">镜</span>
                      <span className="col-span-2">时长</span>
                      <span className="col-span-2">原景别</span>
                      <span className="col-span-2">情绪</span>
                      <span className="col-span-5">重写（占位）</span>
                    </div>
                    {(rewrite || shots.map((s, i) => ({
                      index: s.index,
                      duration: Math.max(1, Math.round(s.durationSec)),
                      original: s.shotType || '未描述',
                      emotion: emotionAt(i, shots.length),
                      newScene: '—',
                    }))).map((r) => (
                      <div key={r.index} className="grid grid-cols-12 gap-1 px-2 py-1 border-t border-border-default text-[10px]">
                        <span className="col-span-1 text-text-muted font-mono">{r.index}</span>
                        <span className="col-span-2 text-text-secondary">{r.duration}s</span>
                        <span className="col-span-2 text-text-secondary truncate">{r.original}</span>
                        <span className="col-span-2 text-primary">{r.emotion}</span>
                        <span className={`col-span-5 truncate ${r.newScene === '—' ? 'text-text-muted' : 'text-amber-300'}`}>{r.newScene}</span>
                      </div>
                    ))}
                  </div>
                  {!rewrite && <p className="text-[10px] text-text-muted">点「重写分镜」生成占位数据流：只读原片时长与镜位置，不调用模型。</p>}
                </>
              )}
            </div>
          </div>
        )}

        {/* 镜头卡片流 */}
        <div className="space-y-3 mb-8">
          {shots.map((s) => (
            <div key={s.index} className="rounded-lg bg-bg-surface border border-border-default overflow-hidden flex">
              <div className="w-32 h-20 bg-bg-elevated relative shrink-0">
                {s.keyframeUrl
                  ? <img src={s.keyframeUrl} alt="start" className="w-full h-full object-cover" loading="lazy" />
                  : <div className="w-full h-full flex items-center justify-center text-text-muted"><ImageIcon className="w-5 h-5" /></div>}
                <span className="absolute bottom-0.5 left-0.5 px-1 rounded bg-black/60 text-[9px] text-white">镜{s.index}</span>
                {s.replaced && <span className="absolute top-0.5 right-0.5 px-1 rounded bg-amber-500/80 text-[9px] text-white">已换</span>}
              </div>
              <div className="flex-1 min-w-0 p-3">
                <div className="flex items-center gap-2 flex-wrap">
                  <span className="font-semibold text-sm text-text-primary">镜{s.index}</span>
                  <span className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated text-text-secondary">{s.shotType || '未描述'}</span>
                  <span className="text-[10px] text-text-muted">{s.durationSec}s</span>
                  {s.visionModel && <span className="text-[10px] text-text-muted">via {s.visionModel}</span>}
                </div>
                <p className="text-xs text-text-secondary mt-1 truncate">{s.prompt || '（无画面描述）'}</p>
                {s.characterRefs?.length > 0 && (
                  <p className="text-[10px] text-text-muted mt-0.5">角色：{s.characterRefs.join('、')}</p>
                )}
              </div>
              <div className="flex items-center px-2 border-l border-border-default">
                <label className="px-2 py-1 rounded text-xs text-text-secondary hover:text-text-primary border border-border-default cursor-pointer flex items-center gap-1">
                  {replacing[s.index] ? <Loader2 className="w-3 h-3 animate-spin" /> : <Replace className="w-3 h-3" />}
                  换图
                  <input type="file" accept="image/*" className="hidden" disabled={!!replacing[s.index]}
                    onChange={(e) => { handleReplace(s.index, e.target.files?.[0]); e.target.value = '' }} />
                </label>
              </div>
            </div>
          ))}
        </div>

        {/* 路线引导：镜少可直接复刻，镜多转画布规划 */}
        {shots.length > 0 && (
          <div className="flex items-center gap-2 mb-6">
            {shots.length <= 5 ? (
              <p className="text-xs text-text-secondary flex items-center gap-1.5">
                <Film className="w-3.5 h-3.5 text-emerald-400" />
                {shots.length} 镜，规模不大：直接用右上角「装配成片」即可。
              </p>
            ) : (
              <button onClick={() => onNavigate?.('canvas')}
                className="px-3 py-2 rounded-md text-sm bg-primary text-white hover:opacity-90 flex items-center gap-1.5">
                <ArrowRight className="w-4 h-4" /> 转到画布规划（{shots.length} 镜，建议先规划）
              </button>
            )}
          </div>
        )}

        {/* 成品播放器 */}
        {result?.url && (
          <div className="p-4 rounded-lg bg-bg-surface border border-border-default">
            <div className="flex flex-wrap items-center justify-between gap-2 mb-3">
              <span className="text-sm font-medium text-text-primary flex items-center gap-1.5">
                <Play className="w-4 h-4 text-emerald-400" /> 复刻成片
              </span>
              <span className="text-xs text-text-secondary">
                计划 {result.expectedDuration}s · 实际 {result.actualDuration}s
                <span className={`ml-2 px-1.5 py-0.5 rounded ${result.durationMatch ? 'bg-emerald-500/15 text-emerald-400' : 'bg-red-500/15 text-red-400'}`}>
                  {result.durationMatch ? '时长匹配' : '时长不匹配'}
                </span>
              </span>
            </div>
            <video controls className="w-full max-h-[420px] rounded-md bg-black" src={result.url} />
          </div>
        )}

        {shots.length === 0 && busy !== 'teardown' && (
          <div className="p-8 rounded-lg bg-bg-surface border border-border-default text-center">
            <Clapperboard className="w-8 h-8 text-text-muted mx-auto mb-3" />
            <p className="text-sm text-text-secondary mb-1">上传一条短片开始复刻。</p>
            <p className="text-xs text-text-muted">会自动切镜、抽首帧、生成画面描述；之后选路线、逐镜换图并一键重制。</p>
          </div>
        )}
      </div>
    </div>
  )
}
