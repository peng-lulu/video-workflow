import { CheckCircle2, AlertCircle, Loader2, X } from 'lucide-react'

/**
 * Sub-step 进度展示组件（参考 Pavo 的 "X steps" 可视化）
 *
 * 展示：
 *   - 大进度条 + "N/M" 数字
 *   - 当前正在执行的步骤（带 spinner）
 *   - 已完成步骤的缩略图列表（如果是图片）
 *   - 失败/完成状态
 *
 * Props:
 *   - progress, done, total, currentStep, status, results, error
 *   - onClose: 用户关闭回调
 *   - title: 顶部标题
 */
export default function BatchProgress({
  progress = 0,
  done = 0,
  total = 0,
  currentStep = '',
  status = 'pending',
  results = [],
  error = null,
  title = '批量生成中',
  onClose,
}) {
  if (status === 'pending') return null
  const isRunning = status === 'running'
  const isCompleted = status === 'completed'
  const isFailed = status === 'failed' || status === 'error'
  const pct = Math.round((progress || 0) * 100)

  return (
    <div className="rounded-xl border border-slate-200 bg-white p-4 shadow-sm">
      <div className="flex items-center justify-between mb-3">
        <div className="flex items-center gap-2">
          {isRunning && <Loader2 className="w-4 h-4 text-indigo-600 animate-spin" />}
          {isCompleted && <CheckCircle2 className="w-4 h-4 text-emerald-600" />}
          {isFailed && <AlertCircle className="w-4 h-4 text-rose-600" />}
          <span className="text-sm font-semibold text-slate-800">
            {title}
          </span>
        </div>
        {onClose && (
          <button onClick={onClose} className="text-slate-400 hover:text-slate-600">
            <X className="w-4 h-4" />
          </button>
        )}
      </div>

      {/* 进度条 + 计数 */}
      <div className="mb-2 flex items-center justify-between text-xs text-slate-600">
        <span>
          {isRunning && '进行中'}
          {isCompleted && '已完成'}
          {isFailed && '失败'}
        </span>
        <span className="tabular-nums">
          {done} / {total} ({pct}%)
        </span>
      </div>
      <div className="h-2 rounded-full bg-slate-100 overflow-hidden mb-3">
        <div
          className={`h-full transition-all duration-500 ${
            isFailed ? 'bg-rose-500' : isCompleted ? 'bg-emerald-500' : 'bg-indigo-500'
          }`}
          style={{ width: `${pct}%` }}
        />
      </div>

      {/* 当前步骤（带 spinner） */}
      {isRunning && currentStep && (
        <div className="text-xs text-slate-600 flex items-center gap-2 mb-3">
          <Loader2 className="w-3 h-3 animate-spin text-indigo-500" />
          <span>正在生成：<b className="text-slate-800">{currentStep}</b></span>
        </div>
      )}

      {/* 错误信息 */}
      {isFailed && error && (
        <div className="text-xs text-rose-600 mb-3">错误：{error}</div>
      )}

      {/* 已完成步骤的缩略图列表 */}
      {results.length > 0 && (
        <div className="mt-3">
          <div className="text-xs text-slate-500 mb-2">已完成：</div>
          <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 gap-2">
            {results.map((r, i) => (
              <div key={i} className="relative aspect-square rounded-md overflow-hidden border border-slate-200 bg-slate-50 group">
                {r.url ? (
                  <img src={r.url} alt={r.label} className="w-full h-full object-contain" />
                ) : (
                  <div className="w-full h-full flex items-center justify-center text-rose-400">
                    <AlertCircle className="w-5 h-5" />
                  </div>
                )}
                <div className="absolute bottom-0 left-0 right-0 bg-black/60 text-white text-[10px] px-1 py-0.5 truncate">
                  {r.label}
                </div>
              </div>
            ))}
          </div>
        </div>
      )}
    </div>
  )
}
