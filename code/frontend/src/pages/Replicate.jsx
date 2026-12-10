import { useState } from 'react'
import axios from 'axios'
import {
  Upload, Clapperboard, Loader2, AlertTriangle, Image as ImageIcon,
  Film, Play, Replace, ArrowRight,
} from 'lucide-react'

const STATUS_LABEL = {
  uploading: '拆解中…（视觉描述较慢，可能数分钟）',
}

/**
 * 爆款复刻页（方向3 MVP）：
 * 上传短片 → POST /api/replicate/teardown（scene 切镜+抽帧+视觉描述）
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

  const shots = structure?.shots || []
  const withPrompt = shots.filter((s) => s.prompt).length
  const totalDur = shots.reduce((s, x) => s + Math.max(1, Math.round(x.durationSec)), 0)

  const handleTeardown = async (file) => {
    if (!file) return
    setBusy('teardown'); setError(null); setNotice(null); setResult(null); setStructure(null); setJobId(null)
    try {
      const fd = new FormData()
      fd.append('file', file)
      fd.append('vision', 'true')
      const res = await axios.post('/api/replicate/teardown', fd, { timeout: 1500000 })
      setJobId(res.data.jobId)
      setStructure(res.data.structure)
      setNotice(`拆解完成：${res.data.structure?.shots?.length || 0} 镜`)
    } catch (e) {
      setError('拆解失败：' + (e.response?.data?.error || e.message))
    } finally {
      setBusy('')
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
      const canvas = { version: 1, clips, timeline: { totalDuration: clips.reduce((a, c) => a + c.duration, 0) } }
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

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-7xl mx-auto px-4 lg:px-8 py-8">
        <div className="flex flex-wrap items-center justify-between gap-3 mb-6">
          <div>
            <h1 className="text-xl font-semibold text-text-primary flex items-center gap-2">
              <Clapperboard className="w-5 h-5 text-primary" /> 爆款复刻
            </h1>
            <p className="text-sm text-text-secondary mt-1">
              上传短片 → 自动拆镜 → 逐镜核对/换图 → 一键重制成片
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

        {shots.length > 0 && (
          <p className="text-xs text-text-muted mb-3">
            {shots.length} 镜 · 已描述 {withPrompt}/{shots.length} · 计划总时长 {totalDur}s
            {jobId ? ` · job ${jobId}` : ''}
          </p>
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
              <button onClick={handleAssemble} disabled={busy !== ''}
                className="px-3 py-2 rounded-md text-sm bg-emerald-600 text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
                <Film className="w-4 h-4" /> 可直接复刻（{shots.length} 镜）
              </button>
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
            <p className="text-xs text-text-muted">会自动切镜、抽首帧、生成画面描述；之后可逐镜换图并一键重制。</p>
          </div>
        )}
      </div>
    </div>
  )
}
