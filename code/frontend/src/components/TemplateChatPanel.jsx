import { useState, useEffect, useRef } from 'react'
import axios from 'axios'
import {
  Send, Loader2, Sparkles, RefreshCw, AlertCircle, CheckCircle2, MessageSquare,
} from 'lucide-react'

const POLL_INTERVAL = 2000
const POLL_MAX_MS = 5 * 60 * 1000

/**
 * 模板详情里的「对话出片」面板。
 *
 * 用法对齐视频里的技能包流程：调用模板 → 说内容 → 参数抽取 → 出片 → 成品。
 * - POST /api/templates/openmotion/{id}/chat 抽参数（只返回模板声明过的字段）
 * - 参数齐全后自动调 POST /api/video/localtemplate/render
 * - 轮询 /api/task/{taskId} 显示进度与成片
 */
export default function TemplateChatPanel({ template, initialTexts, onTextsChange }) {
  const [messages, setMessages] = useState([])
  const [texts, setTexts] = useState(initialTexts || {})
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)
  const [chatError, setChatError] = useState(null)
  const [missing, setMissing] = useState([])
  const [task, setTask] = useState(null)
  const [video, setVideo] = useState(null)
  const [renderError, setRenderError] = useState(null)

  const pollTimer = useRef(null)
  const pollStart = useRef(0)
  const lastRendered = useRef('')
  const listRef = useRef(null)

  // 切换模板时重置对话
  useEffect(() => {
    setMessages([{
      role: 'assistant',
      content: `已打开「${template.name}」。直接说你要什么内容，我来填参数并出片。`,
    }])
    setTexts(initialTexts || {})
    setMissing([])
    setTask(null)
    setVideo(null)
    setChatError(null)
    setRenderError(null)
    lastRendered.current = ''
    return () => { if (pollTimer.current) clearTimeout(pollTimer.current) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [template.id])

  useEffect(() => {
    if (listRef.current) listRef.current.scrollTop = listRef.current.scrollHeight
  }, [messages, sending])

  const updateTexts = (next) => {
    setTexts(next)
    onTextsChange?.(next)
  }

  const pollTask = (taskId) => {
    axios.get(`/api/task/${taskId}`, { timeout: 5000 })
      .then((res) => {
        const d = res.data || {}
        setTask((prev) => ({ ...prev, ...d }))
        if (d.status === 'completed') {
          const r = (d.results || [])[0]
          if (r?.url) setVideo(r)
          return
        }
        if (d.status === 'failed') {
          setRenderError(d.error || '渲染失败')
          return
        }
        if (Date.now() - pollStart.current > POLL_MAX_MS) {
          setRenderError('任务超时（>5 分钟），请重试')
          return
        }
        pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
      })
      .catch((e) => setRenderError(e.response?.data?.error || e.message || '任务查询失败'))
  }

  const renderVideo = (values) => {
    if (pollTimer.current) clearTimeout(pollTimer.current)
    setVideo(null)
    setRenderError(null)
    setTask({ status: 'running', done: 0, total: 0, currentStep: '已提交，渲染中…' })
    const payload = {}
    Object.entries(values || {}).forEach(([k, v]) => {
      if (v != null && String(v).trim() !== '') payload[k] = v
    })
    axios.post('/api/video/localtemplate/render', { templateId: template.id, texts: payload }, { timeout: 15000 })
      .then((res) => {
        const taskId = res.data?.taskId
        if (!taskId) throw new Error('未获取到 taskId')
        setTask({ taskId, status: 'running', done: 0, total: res.data?.total || 0, currentStep: '已提交，渲染中…' })
        pollStart.current = Date.now()
        pollTimer.current = setTimeout(() => pollTask(taskId), POLL_INTERVAL)
      })
      .catch((e) => {
        setTask(null)
        setRenderError(e.response?.data?.error || e.message || '提交失败')
      })
  }

  const maybeAutoRender = (values, ready) => {
    if (!ready) return
    const sig = JSON.stringify(values)
    if (sig === lastRendered.current) return
    lastRendered.current = sig
    renderVideo(values)
  }

  const send = (raw) => {
    const msg = (raw ?? input).trim()
    if (!msg || sending) return
    const history = messages.map((m) => ({ role: m.role, content: m.content }))
    setMessages((prev) => [...prev, { role: 'user', content: msg }])
    setInput('')
    setSending(true)
    setChatError(null)
    axios.post(`/api/templates/openmotion/${template.id}/chat`, { message: msg, history, texts }, { timeout: 180000 })
      .then((res) => {
        const d = res.data || {}
        const next = d.texts || texts
        updateTexts(next)
        setMissing(d.missing || [])
        setMessages((prev) => [...prev, { role: 'assistant', content: d.reply || '参数已更新。' }])
        maybeAutoRender(next, Boolean(d.ready))
      })
      .catch((e) => {
        setChatError(e.response?.data?.message || e.response?.data?.error || e.message || '对话失败')
      })
      .finally(() => setSending(false))
  }

  const fields = template.fields || []
  const busy = Boolean(task && task.status !== 'completed' && task.status !== 'failed' && !renderError)

  return (
    <div className="space-y-3">
      {/* 消息流 */}
      <div ref={listRef} className="max-h-[320px] overflow-y-auto space-y-2 pr-1">
        {messages.map((m, i) => (
          <div key={i} className={`flex ${m.role === 'user' ? 'justify-end' : 'justify-start'}`}>
            <div className={`max-w-[85%] px-3 py-2 rounded-xl text-sm whitespace-pre-wrap leading-relaxed ${
              m.role === 'user'
                ? 'bg-primary text-text-inverse rounded-br-sm'
                : 'bg-bg-surface border border-border-default text-text-primary rounded-bl-sm'
            }`}>
              {m.content}
            </div>
          </div>
        ))}
        {sending && (
          <div className="flex justify-start">
            <div className="px-3 py-2 rounded-xl bg-bg-surface border border-border-default text-sm text-text-secondary flex items-center gap-2">
              <Loader2 className="w-3.5 h-3.5 animate-spin" /> 正在理解并抽参数…
            </div>
          </div>
        )}
      </div>

      {/* 快捷指令 */}
      <div className="flex flex-wrap gap-1.5">
        {['调用这个模板', '帮我补全参数', '换个说法重写文案'].map((q) => (
          <button
            key={q}
            onClick={() => send(q)}
            disabled={sending}
            className="px-2 py-1 rounded-full text-[11px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-border-hover disabled:opacity-50"
          >
            {q}
          </button>
        ))}
      </div>

      {/* 参数 */}
      {fields.length > 0 && (
        <div className="rounded-lg bg-bg-surface border border-border-default p-3 space-y-2">
          <div className="flex items-center justify-between text-xs">
            <span className="font-medium text-text-secondary flex items-center gap-1">
              <MessageSquare className="w-3.5 h-3.5" /> 已提取参数
            </span>
            {missing.length > 0 && (
              <span className="text-[11px] text-amber-400">还差：{missing.join('、')}</span>
            )}
          </div>
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
            {fields.map((f) => (
              <label key={f.name} className="block">
                <span className="flex items-center gap-1 text-[11px] text-text-muted mb-0.5">
                  {f.label || f.name}
                  {f.required && <span className="text-red-400">*</span>}
                  {missing.includes(f.name) && <span className="text-amber-400">缺</span>}
                </span>
                <input
                  value={texts[f.name] ?? ''}
                  onChange={(e) => updateTexts({ ...texts, [f.name]: e.target.value })}
                  placeholder={f.default ? String(f.default) : `输入 ${f.label || f.name}`}
                  className="w-full px-2 py-1.5 rounded-md bg-bg-page border border-border-default text-xs text-text-primary placeholder:text-text-muted focus:outline-none focus:border-primary"
                />
              </label>
            ))}
          </div>
          <button
            onClick={() => renderVideo(texts)}
            disabled={busy}
            className="w-full px-3 py-2 rounded-lg text-xs font-semibold flex items-center justify-center gap-1.5 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-[1.01] disabled:opacity-50 transition-all"
          >
            {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Sparkles className="w-3.5 h-3.5" />}
            {busy ? '出片中…' : '按当前参数出片'}
          </button>
        </div>
      )}

      {/* 进度 / 成片 / 错误 */}
      {task && !video && task.status !== 'failed' && !renderError && (
        <div className="p-3 rounded-lg bg-bg-surface border border-border-default">
          <div className="flex items-center justify-between mb-2 text-xs">
            <span className="text-text-primary flex items-center gap-1.5">
              <Loader2 className="w-3.5 h-3.5 animate-spin text-primary" />
              {task.currentStep || '渲染中…'}
            </span>
            <span className="text-text-muted">{task.done ?? 0}/{task.total ?? 0}</span>
          </div>
          <div className="h-1.5 rounded-full bg-bg-elevated overflow-hidden">
            <div
              className="h-full bg-primary transition-all duration-300"
              style={{ width: `${task.total ? Math.min(100, ((task.done || 0) / task.total) * 100) : 5}%` }}
            />
          </div>
        </div>
      )}

      {video && (
        <div className="rounded-lg bg-bg-surface border border-border-default overflow-hidden">
          <div className="px-3 py-2 flex items-center justify-between border-b border-border-default">
            <span className="flex items-center gap-1.5 text-xs font-medium text-text-primary">
              <CheckCircle2 className="w-3.5 h-3.5 text-[#22c55e]" /> 成片已生成
            </span>
            <div className="flex items-center gap-2">
              <button onClick={() => renderVideo(texts)} className="text-[11px] text-text-secondary hover:text-text-primary flex items-center gap-0.5">
                <RefreshCw className="w-3 h-3" /> 重新出片
              </button>
              <a href={video.url} target="_blank" rel="noreferrer" className="text-[11px] text-primary hover:underline">新窗口打开</a>
            </div>
          </div>
          <video src={video.url} controls autoPlay className="w-full aspect-video bg-black" preload="metadata" />
          <div className="px-3 py-2 text-[11px] text-text-muted font-mono">{video.fileName}</div>
        </div>
      )}

      {renderError && (
        <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-xs text-red-400 flex items-start gap-2">
          <AlertCircle className="w-3.5 h-3.5 mt-0.5 shrink-0" /> <span>{renderError}</span>
        </div>
      )}
      {chatError && (
        <div className="p-3 rounded-lg bg-red-500/10 border border-red-500/30 text-xs text-red-400 flex items-start gap-2">
          <AlertCircle className="w-3.5 h-3.5 mt-0.5 shrink-0" /> <span>{chatError}</span>
        </div>
      )}

      {/* 输入框 */}
      <div className="flex items-end gap-2">
        <textarea
          value={input}
          onChange={(e) => setInput(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send() }
          }}
          rows={2}
          placeholder="说要什么内容… Enter 发送，Shift+Enter 换行"
          className="flex-1 px-3 py-2 rounded-lg bg-bg-surface border border-border-default text-sm text-text-primary placeholder:text-text-muted resize-none focus:outline-none focus:border-primary"
        />
        <button
          onClick={() => send()}
          disabled={sending || !input.trim()}
          className="px-3 py-2.5 rounded-lg bg-primary text-text-inverse disabled:opacity-50"
          aria-label="发送"
        >
          {sending ? <Loader2 className="w-4 h-4 animate-spin" /> : <Send className="w-4 h-4" />}
        </button>
      </div>
    </div>
  )
}
