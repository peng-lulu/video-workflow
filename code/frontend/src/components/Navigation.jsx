import { Clapperboard, Bell, Settings, User, Menu, X } from 'lucide-react'
import { useState } from 'react'
import ModelSettingsPanel from './ModelSettingsPanel'
import ModelToggle from './ModelToggle'
import { useAiModel } from '../hooks/useAiModel'

/**
 * 三条制作线 · 每条线只有一个顶级入口
 *
 *  project  传统流程线：工作台 → 需求 → 故事 → 素材 → 资产库 → 分镜 → 视频（+ 导演画布）
 *  canvas   画布线：画布列表 → 画布详情（节点画布）；复刻是画布的素材输入，挂在线上
 *  code     代码视频线：模板市场（OpenMotion / Remotion 模板渲染）
 *
 * 顶级导航只放「线」，线内步骤收在第二行（目前只有多步骤的项目线需要）。
 */
const LINES = {
  project: {
    label: '项目线',
    entry: 'workspace',
    steps: [
      { id: 'series', label: '剧组' },
      { id: 'requirement', label: '需求' },
      { id: 'story', label: '故事' },
      { id: 'asset', label: '素材' },
      { id: 'asset-library', label: '资产库' },
      { id: 'storyboard', label: '分镜' },
      { id: 'video', label: '视频' },
      { id: 'project-canvas', label: '导演画布' },
    ],
    extra: [],
  },
  canvas: {
    label: '画布线',
    entry: 'canvas',
    steps: [],
    extra: ['replicate'],
  },
  code: {
    label: '代码视频线',
    entry: 'template-market',
    steps: [],
    extra: [],
  },
}

const navItems = [
  { id: 'home', label: '首页', line: null },
  { id: 'workspace', label: '工作台', line: 'project' },
  { id: 'canvas', label: '画布', line: 'canvas' },
  { id: 'template-market', label: '模板市场', line: 'code' },
  // Skill 中心是跨制作线的「能力」入口，不归属任何一条制作线（line: null）
  { id: 'skills', label: 'Skill 中心', line: null },
]

const LINE_OF_PAGE = Object.entries(LINES).reduce((acc, [key, line]) => {
  acc[line.entry] = key
  for (const s of line.steps) acc[s.id] = key
  for (const p of line.extra) acc[p] = key
  return acc
}, {})

export const lineOfPage = (page) => LINE_OF_PAGE[page] || null

// 线内步骤条：只有多步骤的线（项目线）才渲染第二行
export const subNavOfPage = (page) => {
  const line = lineOfPage(page)
  const steps = line ? LINES[line].steps : []
  return steps.length ? { lineLabel: LINES[line].label, steps } : null
}

export default function Navigation({ currentPage, onNavigate, showUser = true }) {
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)
  const [modelsOpen, setModelsOpen] = useState(false)
  const { aiModel, setAiModel } = useAiModel()

  const activeLine = lineOfPage(currentPage)
  const subNav = subNavOfPage(currentPage)

  const go = (id) => {
    onNavigate(id)
    setMobileMenuOpen(false)
  }

  const isActive = (item) => (item.line ? activeLine === item.line : currentPage === item.id)

  return (
    <nav className="fixed top-0 left-0 right-0 z-sticky border-b border-border-default bg-bg-overlay/80 backdrop-blur-md">
      <div className="max-w-6xl mx-auto px-4 lg:px-8 flex items-center justify-between h-16">
        <a
          href="#"
          onClick={(e) => { e.preventDefault(); go('home') }}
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
              onClick={(e) => { e.preventDefault(); go(item.id) }}
              className={`px-3 py-2 rounded-md text-sm font-medium whitespace-nowrap transition-all duration-150 ${
                isActive(item)
                  ? 'text-primary bg-primary-muted'
                  : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
              }`}
            >
              {item.label}
            </a>
          ))}
        </div>

        <div className="flex items-center gap-3 shrink-0">
          <span className="hidden md:inline-flex">
            <ModelToggle aiModel={aiModel} setAiModel={setAiModel} />
          </span>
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

      {/* 线内步骤条：项目线的 6 个流程步骤 + 导演画布 */}
      {subNav && (
        <div className="border-t border-border-default bg-bg-elevated/60">
          <div className="max-w-6xl mx-auto px-4 lg:px-8 h-9 flex items-center gap-1 overflow-x-auto">
            <span className="text-[10px] tracking-wider text-text-muted shrink-0 mr-1">{subNav.lineLabel}</span>
            {subNav.steps.map((step) => (
              <a
                key={step.id}
                href="#"
                onClick={(e) => { e.preventDefault(); go(step.id) }}
                className={`px-2 py-0.5 rounded text-xs whitespace-nowrap transition-colors duration-150 ${
                  currentPage === step.id
                    ? 'bg-primary-muted text-primary font-medium'
                    : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
                }`}
              >
                {step.label}
              </a>
            ))}
          </div>
        </div>
      )}

      {mobileMenuOpen && (
        <div className="md:hidden bg-bg-elevated border-t border-border-default max-h-[70vh] overflow-y-auto">
          <div className="px-4 py-2 space-y-1">
            {navItems.map((item) => (
              <a
                key={item.id}
                href="#"
                onClick={(e) => { e.preventDefault(); go(item.id) }}
                className={`block px-3 py-2 rounded-md text-sm font-medium transition-all duration-150 ${
                  isActive(item)
                    ? 'text-primary bg-primary-muted'
                    : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
                }`}
              >
                {item.label}
              </a>
            ))}
            {subNav && (
              <div className="pt-2 mt-2 border-t border-border-default">
                <p className="px-3 pb-1 text-[10px] tracking-wider text-text-muted">{subNav.lineLabel}</p>
                <div className="flex flex-wrap gap-1 px-2 pb-1">
                  {subNav.steps.map((step) => (
                    <a
                      key={step.id}
                      href="#"
                      onClick={(e) => { e.preventDefault(); go(step.id) }}
                      className={`px-2 py-1 rounded text-xs ${
                        currentPage === step.id
                          ? 'bg-primary-muted text-primary'
                          : 'text-text-secondary hover:text-text-primary hover:bg-bg-surface'
                      }`}
                    >
                      {step.label}
                    </a>
                  ))}
                </div>
              </div>
            )}
            <div className="pt-2 pb-1 px-2 border-t border-border-default">
              <ModelToggle aiModel={aiModel} setAiModel={setAiModel} />
            </div>
          </div>
        </div>
      )}

      {modelsOpen && <ModelSettingsPanel onClose={() => setModelsOpen(false)} />}
    </nav>
  )
}
