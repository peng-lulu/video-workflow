/**
 * 页面级 AI 模型切换器
 * 每个页面独立控制使用 Agnes 还是豆包
 */
export default function ModelToggle({ aiModel, setAiModel }) {
  return (
    <div className="inline-flex items-center rounded-lg border border-border-default bg-bg-surface p-0.5 gap-0.5">
      <button
        onClick={() => setAiModel('agnes')}
        className={`px-2.5 py-1 rounded-md text-[11px] font-medium transition-all duration-150 ${
          aiModel === 'agnes'
            ? 'bg-emerald-500/20 text-emerald-400 shadow-sm'
            : 'text-text-muted hover:text-text-secondary'
        }`}
      >
        Agnes
      </button>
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
    </div>
  )
}
