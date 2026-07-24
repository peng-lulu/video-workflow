import { X, ZoomIn, ZoomOut, RotateCcw } from 'lucide-react'
import { useState } from 'react'

export default function Lightbox({ src, alt, isOpen, onClose }) {
  const [scale, setScale] = useState(1)

  if (!isOpen || !src) return null

  const handleZoomIn = () => setScale(s => Math.min(s + 0.25, 4))
  const handleZoomOut = () => setScale(s => Math.max(s - 0.25, 0.25))
  const handleReset = () => setScale(1)
  const handleKeyDown = (e) => {
    if (e.key === 'Escape') onClose()
    if (e.key === '+') handleZoomIn()
    if (e.key === '-') handleZoomOut()
    if (e.key === '0') handleReset()
  }

  return (
    <div 
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/90 backdrop-blur-sm"
      onClick={onClose}
      onKeyDown={handleKeyDown}
      tabIndex={0}
      autoFocus
    >
      <button
        onClick={onClose}
        className="absolute top-4 right-4 p-2 rounded-full bg-white/10 text-white hover:bg-white/20 transition-colors"
      >
        <X className="w-6 h-6" />
      </button>
      <div className="absolute top-4 left-4 flex gap-2">
        <button
          onClick={(e) => { e.stopPropagation(); handleZoomOut() }}
          className="p-2 rounded-full bg-white/10 text-white hover:bg-white/20 transition-colors"
          title="缩小 (-)"
        >
          <ZoomOut className="w-5 h-5" />
        </button>
        <button
          onClick={(e) => { e.stopPropagation(); handleReset() }}
          className="p-2 rounded-full bg-white/10 text-white hover:bg-white/20 transition-colors"
          title="重置 (0)"
        >
          <RotateCcw className="w-5 h-5" />
        </button>
        <button
          onClick={(e) => { e.stopPropagation(); handleZoomIn() }}
          className="p-2 rounded-full bg-white/10 text-white hover:bg-white/20 transition-colors"
          title="放大 (+)"
        >
          <ZoomIn className="w-5 h-5" />
        </button>
      </div>
      <div 
        className="max-w-[95vw] max-h-[95vh] overflow-auto"
        onClick={(e) => e.stopPropagation()}
      >
        <img
          src={src}
          alt={alt || ''}
          referrerPolicy="no-referrer"
          style={{ transform: `scale(${scale})`, transformOrigin: 'center center' }}
          className="max-w-full max-h-[90vh] object-contain transition-transform duration-200"
        />
      </div>
      <div className="absolute bottom-4 left-1/2 -translate-x-1/2 text-white/60 text-sm">
        点击图片关闭 | +/- 缩放 | 0 重置
      </div>
    </div>
  )
}