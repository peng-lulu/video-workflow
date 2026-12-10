import { useEffect, useState } from 'react'
import axios from 'axios'
import { X, Settings, Loader2, Check } from 'lucide-react'

/**
 * 模型配置齿轮面板：文本 / 视觉链 / 生图 / 视频四类下拉。
 * 数据：GET /api/ai/magpie/models（网关清单）+ GET /api/settings/models（当前值）
 * 保存：PUT /api/settings/models（运行时生效）
 */
export default function ModelSettingsPanel({ onClose }) {
  const [models, setModels] = useState([])
  const [values, setValues] = useState(null)
  const [saving, setSaving] = useState(false)
  const [saved, setSaved] = useState(false)
  const [error, setError] = useState(null)
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    (async () => {
      try {
        const [m, s] = await Promise.all([
          axios.get('/api/ai/magpie/models', { timeout: 30000 }),
          axios.get('/api/settings/models', { timeout: 15000 }),
        ])
        const list = (m.data?.data || m.data || []).map((x) => x.id || x).filter(Boolean)
        setModels(list)
        setValues(s.data)
      } catch (e) {
        setError('加载模型配置失败：' + (e.response?.data?.error || e.message))
      } finally {
        setLoading(false)
      }
    })()
  }, [])

  const set = (k, v) => setValues((s) => ({ ...s, [k]: v }))

  const save = async () => {
    setSaving(true); setError(null); setSaved(false)
    try {
      const res = await axios.put('/api/settings/models', values, { timeout: 15000 })
      setValues(res.data)
      setSaved(true)
      setTimeout(() => setSaved(false), 2000)
    } catch (e) {
      setError('保存失败：' + (e.response?.data?.error || e.message))
    } finally {
      setSaving(false)
    }
  }

  const visionFirst = (values?.visionChain || '').split(',')[0]?.trim() || ''

  const rows = [
    ['文本模型 textModel', 'textModel', values?.textModel || ''],
    ['视觉链首位 visionChain', 'visionChain', visionFirst],
    ['生图模型 imageModel', 'imageModel', values?.imageModel || ''],
    ['视频模型 videoModel', 'videoModel', values?.videoModel || ''],
  ]

  return (
    <div className="fixed inset-0 z-modal flex items-start justify-center pt-24 bg-black/50" onClick={onClose}>
      <div className="w-full max-w-xl rounded-xl bg-bg-surface border border-border-default p-5 shadow-xl"
        onClick={(e) => e.stopPropagation()}>
        <div className="flex items-center justify-between mb-4">
          <h2 className="text-sm font-semibold text-text-primary flex items-center gap-1.5">
            <Settings className="w-4 h-4 text-primary" /> 模型配置
          </h2>
          <button onClick={onClose} className="p-1 rounded text-text-secondary hover:text-text-primary">
            <X className="w-4 h-4" />
          </button>
        </div>

        {loading ? (
          <div className="flex items-center gap-2 text-sm text-text-secondary py-6 justify-center">
            <Loader2 className="w-4 h-4 animate-spin" /> 加载中…
          </div>
        ) : (
          <div className="space-y-3">
            {rows.map(([label, key, val]) => (
              <label key={key} className="block text-xs text-text-secondary">
                {label}
                <select
                  value={val}
                  onChange={(e) => set(key, e.target.value)}
                  className="mt-1 w-full px-2 py-1.5 rounded-md bg-bg-elevated border border-border-default text-sm text-text-primary"
                >
                  {val && !models.includes(val) && <option value={val}>{val}（当前）</option>}
                  {models.map((m) => <option key={m} value={m}>{m}</option>)}
                </select>
              </label>
            ))}
            <div className="flex items-center gap-2 pt-1">
              <button onClick={save} disabled={saving}
                className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1 disabled:opacity-50">
                {saving ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Check className="w-3.5 h-3.5" />}
                {saving ? '保存中…' : '保存'}
              </button>
              {saved && <span className="text-xs text-emerald-400">已保存并生效</span>}
              <span className="text-[10px] text-text-muted ml-auto">运行时生效，重启恢复 yml 默认</span>
            </div>
            {error && <div className="text-xs text-red-400">{error}</div>}
          </div>
        )}
      </div>
    </div>
  )
}
