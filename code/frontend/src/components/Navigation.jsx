import { Clapperboard, Bell, Settings, User, Menu, X } from 'lucide-react'
import { useState } from 'react'
import ModelSettingsPanel from './ModelSettingsPanel'

const navItems = [
  { id: 'home', label: '首页' },
  { id: 'workspace', label: '工作台' },
  { id: 'requirement', label: '需求确认' },
  { id: 'story', label: '故事创作' },
  { id: 'asset', label: '素材提取' },
  { id: 'asset-library', label: '资产库' },
  { id: 'storyboard', label: '分镜制作' },
  { id: 'canvas', label: '画布' },
  { id: 'replicate', label: '复刻' },
  { id: 'video', label: '视频生成' },
  { id: 'template-market', label: '模板市场' },
]

export default function Navigation({ currentPage, onNavigate, showUser = true }) {
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)
  const [modelsOpen, setModelsOpen] = useState(false)

  return (
    <nav className="fixed top-0 left-0 right-0 z-sticky border-b border-border-default bg-bg-overlay/80 backdrop-blur-md">
      <div className="max-w-6xl mx-auto px-4 lg:px-8 flex items-center justify-between h-16">
        <a 
          href="#" 
          onClick={(e) => { e.preventDefault(); onNavigate('home'); }} 
          className="flex items-center gap-2 shrink-0"
        >
          <Clapperboard className="w-5 h-5 text-primary" />
          <span className="text-base font-semibold tracking-tight text-text-primary">漫剧工厂</span>
        </a>

        <div className="hidden md:flex items-center gap-1">
          {navItems.map((item) => (
            <a
              key={item.id}
              href="#"
              onClick={(e) => { e.preventDefault(); onNavigate(item.id); }}
              className={`px-3 py-2 rounded-md text-sm font-medium whitespace-nowrap transition-all duration-150 ${
                currentPage === item.id
                  ? 'text-primary bg-primary-muted'
                  : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
              }`}
            >
              {item.label}
            </a>
          ))}
        </div>

        <div className="flex items-center gap-3 shrink-0">
          {showUser && (
            <>
              <button className="w-8 h-8 rounded-full flex items-center justify-center transition-colors duration-150 bg-bg-surface text-text-secondary hover:text-text-primary" aria-label="通知">
                <Bell className="w-4 h-4" />
              </button>
              <button onClick={() => setModelsOpen(true)} className="w-8 h-8 rounded-full flex items-center justify-center transition-colors duration-150 bg-bg-surface text-text-secondary hover:text-text-primary" aria-label="设置">
                <Settings className="w-4 h-4" />
              </button>
              <button className="w-8 h-8 rounded-full flex items-center justify-center text-xs font-medium transition-colors duration-150 bg-primary-muted text-primary" aria-label="用户头像">
                <User className="w-4 h-4" />
              </button>
            </>
          )}
          
          <button 
            className="md:hidden w-8 h-8 rounded-full flex items-center justify-center text-text-secondary"
            onClick={() => setMobileMenuOpen(!mobileMenuOpen)}
          >
            {mobileMenuOpen ? <X className="w-5 h-5" /> : <Menu className="w-5 h-5" />}
          </button>
        </div>
      </div>

      {mobileMenuOpen && (
        <div className="md:hidden bg-bg-elevated border-t border-border-default">
          <div className="px-4 py-2 space-y-1">
            {navItems.map((item) => (
              <a
                key={item.id}
                href="#"
                onClick={(e) => { e.preventDefault(); onNavigate(item.id); setMobileMenuOpen(false); }}
                className={`block px-3 py-2 rounded-md text-sm font-medium transition-all duration-150 ${
                  currentPage === item.id
                    ? 'text-primary bg-primary-muted'
                    : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
                }`}
              >
                {item.label}
              </a>
            ))}
          </div>
        </div>
      )}

      {modelsOpen && <ModelSettingsPanel onClose={() => setModelsOpen(false)} />}
    </nav>
  )
}
