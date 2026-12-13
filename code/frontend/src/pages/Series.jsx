import { useState, useEffect } from 'react'
import axios from 'axios'
import { Clapperboard, Plus, Film, ChevronRight, Loader2, RefreshCw, FolderOpen, Library, Trash2 } from 'lucide-react'

const STEP_LABEL = ['未开始', '题材', '设定', '框架', '正文', '故事完成', '素材完成', '分镜完成']

function parseLib(s) {
  try {
    const o = typeof s === 'string' ? JSON.parse(s || '{}') : (s || {})
    return {
      characters: Array.isArray(o.characters) ? o.characters : [],
      scenes: Array.isArray(o.scenes) ? o.scenes : [],
      props: Array.isArray(o.props) ? o.props : [],
      costumes: Array.isArray(o.costumes) ? o.costumes : [],
      voices: Array.isArray(o.voices) ? o.voices : [],
    }
  } catch (_) { return { characters: [], scenes: [], props: [], costumes: [], voices: [] } }
}

/** 剧组：一部剧多集管理 + 全剧资产库总控。 */
export default function Series({ onNavigate, onSelectProject }) {
  const [list, setList] = useState([])
  const [loading, setLoading] = useState(false)
  const [selectedId, setSelectedId] = useState(null)
  const [detail, setDetail] = useState(null)
  const [msg, setMsg] = useState('')
  const [newName, setNewName] = useState('')
  const [newDesc, setNewDesc] = useState('')
  const [busy, setBusy] = useState(false)

  const fetchList = async () => {
    setLoading(true)
    try {
      const res = await axios.get('/api/series', { timeout: 15000 })
      setList(res.data || [])
    } catch (e) {
      setMsg('加载剧组失败：' + (e.response?.data?.error || e.message))
    } finally { setLoading(false) }
  }

  const fetchDetail = async (id) => {
    try {
      const res = await axios.get(`/api/series/${id}`, { timeout: 15000 })
      setDetail(res.data)
      setSelectedId(id)
    } catch (e) {
      setMsg('加载剧组详情失败：' + (e.response?.data?.error || e.message))
    }
  }

  useEffect(() => { fetchList() }, [])

  const createSeries = async () => {
    if (!newName.trim()) return
    setBusy(true)
    try {
      const res = await axios.post('/api/series', { name: newName.trim(), description: newDesc.trim() }, { timeout: 15000 })
      setNewName(''); setNewDesc('')
      await fetchList()
      await fetchDetail(res.data.id)
      setMsg('剧组已创建，接着新建第一集')
    } catch (e) {
      setMsg('创建失败：' + (e.response?.data?.error || e.message))
    } finally { setBusy(false) }
  }

  const createEpisode = async () => {
    if (!selectedId) return
    setBusy(true)
    try {
      const res = await axios.post(`/api/series/${selectedId}/episodes`, {}, { timeout: 15000 })
      await fetchDetail(selectedId)
      await fetchList()
      setMsg(`已新建第${res.data.episodeNo}集（继承全剧资产库）`)
    } catch (e) {
      setMsg('新建集失败：' + (e.response?.data?.error || e.message))
    } finally { setBusy(false) }
  }

  const openEpisode = async (ep, page) => {
    try {
      const res = await axios.get(`/api/projects/${ep.id}`, { timeout: 15000 })
      onSelectProject(res.data)
      onNavigate(page)
    } catch (e) {
      setMsg('打开该集失败：' + (e.response?.data?.error || e.message))
    }
  }

  const syncLibrary = async () => {
    if (!selectedId) return
    setBusy(true)
    try {
      const res = await axios.post(`/api/series/${selectedId}/sync`, {}, { timeout: 60000 })
      setMsg(`同步完成：${res.data.synced} 集，更新 ${res.data.changed} 集，全剧资产 ${res.data.assets} 项`)
      await fetchDetail(selectedId)
    } catch (e) {
      setMsg('同步失败：' + (e.response?.data?.error || e.message))
    } finally { setBusy(false) }
  }

  const removeSeries = async (s) => {
    if (!window.confirm(`删除剧组《${s.name}》？各集项目会保留并变为独立项目。`)) return
    try {
      await axios.delete(`/api/series/${s.id}`, { timeout: 15000 })
      if (selectedId === s.id) { setSelectedId(null); setDetail(null) }
      await fetchList()
      setMsg('剧组已删除，各集保留为独立项目')
    } catch (e) {
      setMsg('删除失败：' + (e.response?.data?.error || e.message))
    }
  }

  const lib = parseLib(detail?.globalLibraryData)

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-6xl mx-auto px-4 lg:px-8 py-8">
        <div className="mb-6">
          <h1 className="text-2xl lg:text-3xl font-bold text-text-primary mb-2 flex items-center gap-2">
            <Clapperboard className="w-7 h-7 text-primary" />剧组
            <span className="text-xs text-text-muted font-normal mt-2">（多集管理 · 全剧资产库）</span>
          </h1>
          <p className="text-text-secondary text-sm">一部剧一个剧组，每集仍是普通项目；资产跨集共享，改一处同步全剧。</p>
          {msg && <p className="mt-2 text-xs text-primary">{msg}</p>}
        </div>

        <div className="grid grid-cols-1 lg:grid-cols-3 gap-5">
          {/* 左：剧组列表 + 新建 */}
          <div className="space-y-3">
            <div className="rounded-xl border border-border-default bg-bg-surface p-3 space-y-2">
              <p className="text-sm font-semibold text-text-primary">新建剧组</p>
              <input value={newName} onChange={(e) => setNewName(e.target.value)} placeholder="剧名，如《雨夜便利店》"
                className="w-full px-2 py-1.5 rounded-lg bg-bg-elevated border border-border-default text-sm text-text-primary" />
              <input value={newDesc} onChange={(e) => setNewDesc(e.target.value)} placeholder="一句话简介（可选）"
                className="w-full px-2 py-1.5 rounded-lg bg-bg-elevated border border-border-default text-sm text-text-primary" />
              <button onClick={createSeries} disabled={busy || !newName.trim()}
                className="w-full px-3 py-2 rounded-lg text-sm font-semibold bg-primary text-text-inverse disabled:opacity-50 flex items-center justify-center gap-1.5">
                {busy ? <Loader2 className="w-4 h-4 animate-spin" /> : <Plus className="w-4 h-4" />}创建剧组
              </button>
            </div>

            <div className="rounded-xl border border-border-default bg-bg-surface overflow-hidden">
              <p className="px-3 py-2 text-xs text-text-muted border-b border-border-default">全部剧组（{list.length}）</p>
              {loading && <p className="p-3 text-xs text-text-muted">加载中…</p>}
              {!loading && list.length === 0 && <p className="p-3 text-xs text-text-muted">还没有剧组</p>}
              {list.map((s) => (
                <button key={s.id} onClick={() => fetchDetail(s.id)}
                  className={`w-full text-left px-3 py-2.5 border-b border-border-default last:border-0 hover:bg-bg-elevated ${selectedId === s.id ? 'bg-primary-muted' : ''}`}>
                  <span className="flex items-center gap-2">
                    <Film className={`w-4 h-4 shrink-0 ${selectedId === s.id ? 'text-primary' : 'text-text-muted'}`} />
                    <span className="min-w-0 flex-1">
                      <span className="block text-sm text-text-primary truncate">{s.name}</span>
                      <span className="block text-[10px] text-text-muted">{s.episodeCount} 集 · 资产 {s.assetCount} 项</span>
                    </span>
                    <ChevronRight className="w-3.5 h-3.5 text-text-muted shrink-0" />
                  </span>
                </button>
              ))}
            </div>
          </div>

          {/* 右：剧组详情 / 多集 */}
          <div className="lg:col-span-2 space-y-3">
            {!detail && (
              <div className="rounded-xl border border-border-default bg-bg-surface p-10 text-center text-text-muted text-sm">
                左侧选一个剧组，或先新建。
              </div>
            )}
            {detail && (
              <>
                <div className="rounded-xl border border-border-default bg-bg-surface p-4">
                  <div className="flex items-start gap-2">
                    <div className="min-w-0 flex-1">
                      <h2 className="text-lg font-bold text-text-primary truncate">{detail.name}</h2>
                      <p className="text-xs text-text-secondary mt-0.5">{detail.description || '暂无简介'}</p>
                    </div>
                    <button onClick={() => removeSeries(detail)} title="删除剧组"
                      className="p-1.5 rounded-lg text-text-muted hover:text-red-400 hover:bg-red-500/10">
                      <Trash2 className="w-4 h-4" />
                    </button>
                  </div>
                  <div className="mt-3 flex flex-wrap gap-2">
                    <button onClick={createEpisode} disabled={busy}
                      className="px-3 py-1.5 rounded-lg text-xs font-semibold bg-primary text-text-inverse disabled:opacity-50 flex items-center gap-1">
                      <Plus className="w-3.5 h-3.5" />新建一集
                    </button>
                    <button onClick={syncLibrary} disabled={busy}
                      className="px-3 py-1.5 rounded-lg text-xs font-medium bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
                      <RefreshCw className="w-3.5 h-3.5" />全剧同步资产
                    </button>
                    {detail.episodes?.length > 0 && (
                      <button onClick={() => openEpisode(detail.episodes[0], 'asset-library')}
                        className="px-3 py-1.5 rounded-lg text-xs font-medium bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
                        <Library className="w-3.5 h-3.5" />编辑全剧资产库
                      </button>
                    )}
                  </div>
                  <div className="mt-3 flex flex-wrap gap-1.5 text-[10px]">
                    {[['角色', lib.characters.length], ['场景', lib.scenes.length], ['道具', lib.props.length],
                      ['服装', lib.costumes.length], ['音色', lib.voices.length]].map(([k, n]) => (
                      <span key={k} className="px-2 py-0.5 rounded-full bg-bg-elevated border border-border-default text-text-secondary">
                        {k} {n}
                      </span>
                    ))}
                  </div>
                </div>

                <div className="rounded-xl border border-border-default bg-bg-surface overflow-hidden">
                  <p className="px-3 py-2 text-xs text-text-muted border-b border-border-default">
                    分集（{detail.episodes?.length || 0}）
                  </p>
                  {(detail.episodes || []).length === 0 && (
                    <p className="p-4 text-xs text-text-muted">还没有分集，点「新建一集」开始。</p>
                  )}
                  {(detail.episodes || []).map((ep) => (
                    <div key={ep.id} className="flex items-center gap-2 px-3 py-2.5 border-b border-border-default last:border-0">
                      <span className="w-9 h-9 rounded-lg bg-bg-elevated border border-border-default flex items-center justify-center text-xs font-bold text-primary shrink-0">
                        第{ep.episodeNo ?? '?'}集
                      </span>
                      <span className="min-w-0 flex-1">
                        <span className="block text-sm text-text-primary truncate">{ep.name}</span>
                        <span className="block text-[10px] text-text-muted">
                          {STEP_LABEL[ep.currentStep] || `步骤 ${ep.currentStep}`} · 本集资产 {ep.libraryAssetCount} 项
                        </span>
                      </span>
                      <button onClick={() => openEpisode(ep, 'story')}
                        className="px-2 py-1 rounded text-[11px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
                        <FolderOpen className="w-3 h-3" />打开
                      </button>
                      <button onClick={() => openEpisode(ep, 'asset-library')}
                        className="px-2 py-1 rounded text-[11px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
                        资产
                      </button>
                    </div>
                  ))}
                </div>
              </>
            )}
          </div>
        </div>
      </div>
    </div>
  )
}
