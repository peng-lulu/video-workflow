/**
 * 页面级 AI 模型切换器
 * 入口：豆包 / Magpie 网关（网关内模型可在下拉里切换）
 * aiModel 取值：'doubao' | 'magpie:<网关模型id>'
 */
import { useEffect, useMemo, useState } from 'react'
import axios from 'axios'

const DEFAULT_MAGPIE_MODEL = 'our-free-model/workbuddy/deepseek-v4.1-flash'

export default function ModelToggle({ aiModel, setAiModel }) {
  const [models, setModels] = useState([])
  const [loadErr, setLoadErr] = useState('')
  const [loading, setLoading] = useState(false)

  const isMagpie = typeof aiModel === 'string' && aiModel.startsWith('magpie:')
  const currentGwModel = isMagpie ? aiModel.slice('magpie:'.length) : ''

  useEffect(() => {
    let alive = true
    setLoading(true)
    axios.get('/api/ai/magpie/models')
      .then(res => {
        if (!alive) return
        const data = res.data?.data || []
        setModels(data.map(m => ({
          id: m.id,
          name: m.display_name || m.id,
          input: (m.modalities && m.modalities.input) || [],
        })))
        setLoadErr('')
      })
      .catch(e => { if (alive) setLoadErr(e?.response?.status === 503 ? '网关未启动' : (e.message || '加载失败')) })
      .finally(() => { if (alive) setLoading(false) })
    return () => { alive = false }
  }, [])

  // 按 provider 前缀分组（trae-cn/、doubao/、teleai-maas/ ...），下拉里用 optgroup
  const groups = useMemo(() => {
    const g = new Map()
    for (const m of models) {
      const prefix = m.id.includes('/') ? m.id.split('/')[0] : '其他'
      if (!g.has(prefix)) g.set(prefix, [])
      g.get(prefix).push(m)
    }
    return [...g.entries()].sort((a, b) => a[0].localeCompare(b[0]))
  }, [models])

  const pickMagpie = () => {
    if (isMagpie) return
    const exists = models.some(m => m.id === DEFAULT_MAGPIE_MODEL)
    setAiModel('magpie:' + (exists ? DEFAULT_MAGPIE_MODEL : (models[0]?.id || DEFAULT_MAGPIE_MODEL)))
  }

  return (
    <div className="inline-flex items-center rounded-lg border border-border-default bg-bg-surface p-0.5 gap-1">
      <button
        onClick={() => setAiModel('doubao')}
        className={`px-2.5 py-1 rounded-md text-[11px] font-medium transition-all duration-150 ${
          aiModel === 'doubao'
            ? 'bg-blue-500/20 text-blue-400 shadow-sm'
            : 'text-text-muted hover:text-text-secondary'
        }`}
      >
        豆包
      </button>
      <button
        onClick={pickMagpie}
        className={`px-2.5 py-1 rounded-md text-[11px] font-medium transition-all duration-150 ${
          isMagpie
            ? 'bg-amber-500/20 text-amber-400 shadow-sm'
            : 'text-text-muted hover:text-text-secondary'
        }`}
        title={loadErr || (loading ? '加载网关模型…' : `${models.length} 个网关模型`)}
      >
        Magpie
      </button>
      {isMagpie && (
        <select
          value={currentGwModel}
          onChange={e => setAiModel('magpie:' + e.target.value)}
          className="max-w-[220px] rounded-md border border-border-default bg-bg-page px-1.5 py-1 text-[11px] text-text-secondary"
          title={loadErr || '切换网关内模型'}
        >
          {loadErr && <option value={currentGwModel}>{loadErr}</option>}
          {!loadErr && groups.length === 0 && <option value={currentGwModel}>{loading ? '加载中…' : '无模型'}</option>}
          {groups.map(([prefix, list]) => (
            <optgroup key={prefix} label={prefix}>
              {list.map(m => (
                <option key={m.id} value={m.id}>{m.name}</option>
              ))}
            </optgroup>
          ))}
          {currentGwModel && !models.some(m => m.id === currentGwModel) && (
            <option value={currentGwModel}>{currentGwModel}</option>
          )}
        </select>
      )}
    </div>
  )
}
