import { useState, useEffect, useRef } from 'react'
import { Plus, Folder, Play, Clock, Trash2, Edit3, ChevronRight, Sparkles, Upload, FileText, Wand2, X, Package, Loader2, Rocket, ImageIcon } from 'lucide-react'
import axios from 'axios'
import { useTaskProgress } from '../hooks/useTaskProgress'
import BatchProgress from '../components/BatchProgress'
import { fixMojibake, fixMojibakeDeep } from '../utils/mojibake'

// 创作类型预设（Agent 一句话创作用）
const CREATION_PRESETS = [
  { type: 'auto',     label: '🤖 AI 自动判断', desc: '由 Agent 根据创意自行匹配' },
  { type: '3d',       label: '🎬 3D国漫',     desc: '次世代3D动漫风格' },
  { type: '2d',       label: '🎨 2D日漫',     desc: '传统日式动漫风格' },
  { type: 'live',     label: '📷 真人写实',   desc: '电影感真人短剧' },
]

// 剥掉 ```json ... ``` 包裹
function cleanJsonString(s) {
  if (!s || typeof s !== 'string') return ''
  let t = s.trim()
  t = t.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '')
  return t.trim()
}

export default function Workspace({ onNavigate, onSelectProject }) {
  const [projects, setProjects] = useState([])
  const [loading, setLoading] = useState(false)
  const [showCreateModal, setShowCreateModal] = useState(false)
  const [newProjectName, setNewProjectName] = useState('')
  const [newProjectDesc, setNewProjectDesc] = useState('')
  const [newProjectScript, setNewProjectScript] = useState('')
  const [showAgentModal, setShowAgentModal] = useState(false)  // Agent 一句话创作
  const [agentIdea, setAgentIdea] = useState('')
  const [agentStyle, setAgentStyle] = useState('auto')
  const [showBatchModal, setShowBatchModal] = useState(false)   // 批量生成 Demo
  const [batchPrompts, setBatchPrompts] = useState('')          // 一行一条
  const [batchTaskId, setBatchTaskId] = useState(null)          // 批量任务 taskId
  const [agentLoading, setAgentLoading] = useState(false)
  const [agentResult, setAgentResult] = useState(null)  // Agent 返回的 JSON
  const fileInputRef = useRef(null)

  // 批量生成进度（参考 Pavo 的 "X steps" 可视化）
  const batchProgress = useTaskProgress(batchTaskId, {
    interval: 1500,
  })

  async function runBatch() {
    const lines = batchPrompts.split('\n').map(s => s.trim()).filter(Boolean)
    if (lines.length === 0) return
    const jobs = lines.map((prompt, i) => ({
      label: `图 ${i + 1}`,
      prompt,
      size: '1024x1024',
      mode: 't2i',
    }))
    setBatchTaskId(null)  // 重置以触发 hook 重启
    setTimeout(async () => {
      const res = await axios.post('/api/ai/image/batch', { jobs }, { timeout: 10000 })
      setBatchTaskId(res.data.taskId)
    }, 50)
  }

  function closeBatchModal() {
    setShowBatchModal(false)
    setBatchPrompts('')
    setBatchTaskId(null)
  }

  useEffect(() => {
    fetchProjects()
  }, [])

  const fetchProjects = async () => {
    setLoading(true)
    try {
      const response = await axios.get('/api/projects')
      // 修复数据库 mojibake 字符串（项目 name/description/storyContent 等字段）
      setProjects(response.data.map(p => fixMojibakeDeep(p)))
    } catch (error) {
      console.error('Failed to fetch projects:', error)
      setProjects([])
    }
    setLoading(false)
  }

  const createProject = async () => {
    if (!newProjectName.trim()) return
    try {
      const hasScript = newProjectScript.trim().length > 0
      // currentStep 表示"已完成的最后一个步骤"
      // 0=未开始, 1-4=故事创作步骤, 5=故事创作完成, 6=素材提取完成, 7=分镜完成
      const response = await axios.post('/api/projects', {
        name: newProjectName,
        description: newProjectDesc,
        storyContent: hasScript ? newProjectScript : null,
        currentStep: hasScript ? 5 : 0,
      })
      setProjects([response.data, ...projects])
      setShowCreateModal(false)
      setNewProjectName('')
      setNewProjectDesc('')
      setNewProjectScript('')
      if (hasScript) {
        onSelectProject(response.data)
        onNavigate('asset')
      }
    } catch (error) {
      console.error('Failed to create project:', error)
    }
  }

  const handleFileUpload = (e) => {
    const file = e.target.files[0]
    if (!file) return
    const reader = new FileReader()
    reader.onload = (event) => {
      setNewProjectScript(event.target.result)
    }
    reader.readAsText(file)
  }

  const deleteProject = async (id) => {
    if (!window.confirm('确定要删除这个项目吗？')) return
    try {
      await axios.delete(`/api/projects/${id}`)
      setProjects(projects.filter(p => p.id !== id))
    } catch (error) {
      console.error('Failed to delete project:', error)
    }
  }

  // Agent 一句话创作
  const runAgent = async () => {
    if (!agentIdea.trim()) {
      alert('请输入创意描述')
      return
    }
    setAgentLoading(true)
    try {
      const r = await axios.post('/api/ai/agent/create', {
        idea: agentIdea,
        style: agentStyle,
      }, { timeout: 300000 })
      const text = cleanJsonString(r.data?.content || '')
      const data = JSON.parse(text)
      setAgentResult(data)
    } catch (e) {
      console.error('agent failed:', e)
      const msg = e.code === 'ECONNABORTED' ? 'Agent 思考超时（>5 分钟），请重试' : (e.message || 'Agent 创作失败')
      alert(msg)
    }
    setAgentLoading(false)
  }

  // 确认 Agent 结果 → 创建项目
  const confirmAgentProject = async () => {
    if (!agentResult?.storyContent) return
    try {
      const desc = [
        agentResult.framework?.setting,
        agentResult.framework?.conflict,
      ].filter(Boolean).join(' / ').slice(0, 200)
      const r = await axios.post('/api/projects', {
        name: agentResult.title || 'Agent 创作',
        description: desc,
        storyContent: agentResult.storyContent,
        // 存 agent 元数据到 description 旁的字段（用 existing 字段）
        // 这里放到 description 后段
        currentStep: 5,
      })
      // 把 agent 元数据塞到 description 里方便后续访问
      const enriched = {
        ...r.data,
        description: (r.data.description || '') + '\n\n[AgentMeta] ' + JSON.stringify({
          type: agentResult.type,
          genre: agentResult.genre,
          framework: agentResult.framework,
        }),
      }
      setProjects([r.data, ...projects])
      onSelectProject(r.data)
      setShowAgentModal(false)
      setAgentIdea('')
      setAgentStyle('auto')
      setAgentResult(null)
      onNavigate('story')
    } catch (e) {
      console.error('create project from agent failed:', e)
      alert('创建项目失败')
    }
  }

  // 根据 currentStep(已完成的最后一个步骤) 获取下一节点标签
  const getNextStepLabel = (step) => {
    if (step === 0) return '故事创作'
    if (step >= 1 && step <= 4) return `故事创作（继续）`
    if (step === 5) return '素材提取'
    if (step === 6) return '分镜制作'
    if (step >= 7) return '视频生成（查看/重做）'
    return '已完成'
  }

  // 根据 currentStep 获取应进入的页面
  const getNextStepPage = (step) => {
    if (step === 0 || (step >= 1 && step <= 4)) return 'story'
    if (step === 5) return 'asset'
    if (step === 6) return 'storyboard'
    if (step >= 7) return 'video' // 已完成的项目也能进视频页查看/重做，避免「继续」按钮原地踏步
    return 'workspace'
  }

  // 总进度（0-7），用于进度条
  const getProgress = (step) => {
    return Math.min(step, 7)
  }

  const getStatusColor = (status) => {
    switch (status) {
      case 'IN_PROGRESS': return 'bg-[#22c55e]/20 text-[#22c55e]'
      case 'COMPLETED': return 'bg-primary/20 text-primary'
      case 'PAUSED': return 'bg-[#f59e0b]/20 text-[#f59e0b]'
      default: return 'bg-text-muted/20 text-text-muted'
    }
  }

  const getStatusLabel = (status) => {
    switch (status) {
      case 'IN_PROGRESS': return '进行中'
      case 'COMPLETED': return '已完成'
      case 'PAUSED': return '已暂停'
      default: return status
    }
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">
      <div className="max-w-6xl mx-auto px-4 lg:px-8 py-8">
        <div className="flex flex-col sm:flex-row items-start sm:items-center justify-between gap-3 mb-6">
          <div>
            <h1 className="text-xl lg:text-2xl font-bold text-text-primary mb-1">我的工作台</h1>
            <p className="text-xs text-text-secondary">管理你的所有漫剧项目</p>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={() => onNavigate('requirement')}
              className="px-4 h-9 rounded-lg text-sm font-semibold flex items-center gap-1.5 transition-all duration-200 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-105"
              title="输入一句话创意，生成结构化需求卡"
            >
              <Wand2 className="w-4 h-4" />
              AI 一句话创作
            </button>
            <button
              onClick={() => setShowBatchModal(true)}
              className="px-4 h-9 rounded-lg text-sm font-semibold flex items-center gap-1.5 transition-all duration-200 bg-gradient-to-r from-amber-500 to-orange-500 text-text-inverse hover:scale-105"
              title="Sub-step 进度演示（参考 Pavo X steps）"
            >
              <Rocket className="w-4 h-4" />
              批量生成 Demo
            </button>
            <button
              onClick={() => setShowCreateModal(true)}
              className="px-4 h-9 rounded-lg text-sm font-medium flex items-center gap-1.5 transition-all duration-200 bg-primary-muted text-primary hover:bg-primary/20"
            >
              <Plus className="w-4 h-4" />
              新建项目
            </button>
          </div>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
          <div
            onClick={() => setShowCreateModal(true)}
            className="p-6 rounded-xl border-2 border-dashed border-border-default bg-bg-surface/50 cursor-pointer transition-all duration-200 hover:border-primary hover:bg-primary/5 min-h-[160px] flex items-center justify-center"
          >
            <div className="flex flex-col items-center justify-center text-center">
              <div className="w-12 h-12 rounded-full bg-primary-muted flex items-center justify-center mb-2">
                <Plus className="w-6 h-6 text-primary" />
              </div>
              <h3 className="text-sm font-semibold text-text-primary mb-1">创建新项目</h3>
              <p className="text-xs text-text-secondary">开始你的漫剧创作之旅</p>
            </div>
          </div>

          {loading ? (
            <div className="col-span-full flex items-center justify-center py-16">
              <div className="w-8 h-8 border-4 border-primary border-t-transparent rounded-full animate-spin" />
            </div>
          ) : projects.length === 0 ? (
            <div className="col-span-full flex flex-col items-center justify-center py-16">
              <Folder className="w-16 h-16 text-text-muted mb-4" />
              <h3 className="text-lg font-semibold text-text-primary mb-2">暂无项目</h3>
              <p className="text-sm text-text-secondary mb-4">点击上方按钮创建你的第一个项目</p>
              <button 
                onClick={() => setShowCreateModal(true)}
                className="px-6 py-3 rounded-lg font-medium flex items-center gap-2 bg-primary text-text-inverse"
              >
                <Sparkles className="w-4 h-4" />
                立即创建
              </button>
            </div>
          ) : (
            projects.map((project) => (
              <div key={project.id} className="p-4 rounded-xl bg-bg-surface border border-border-default transition-all duration-200 hover:border-border-hover hover:shadow-lg">
                <div className="flex items-start justify-between gap-3 mb-3">
                  <div className="flex-1 min-w-0">
                    <h3 className="text-base font-semibold text-text-primary mb-1 truncate">{fixMojibake(project.name)}</h3>
                    <p className="text-xs text-text-secondary line-clamp-2 leading-relaxed">{fixMojibake(project.description) || '暂无描述'}</p>
                  </div>
                  <div className={`px-2.5 py-0.5 rounded-full text-xs font-medium whitespace-nowrap ${getStatusColor(project.status)}`}>
                    {getStatusLabel(project.status)}
                  </div>
                </div>

                <div className="flex items-center gap-2 mb-3">
                  <div className="flex-1 h-1.5 bg-bg-elevated rounded-full overflow-hidden">
                    <div
                      className="h-full bg-gradient-to-r from-primary to-[#8b5cf6] transition-all duration-500"
                      style={{ width: `${(getProgress(project.currentStep) / 7) * 100}%` }}
                    />
                  </div>
                  <span className="text-xs text-text-muted whitespace-nowrap">{getProgress(project.currentStep)}/7</span>
                </div>

                <div className="flex items-center justify-between gap-2 pt-3 border-t border-border-default">
                  <div className="flex items-center gap-2 text-xs text-text-muted min-w-0">
                    <Clock className="w-3 h-3 flex-shrink-0" />
                    <span className="whitespace-nowrap">{new Date(project.createdAt).toLocaleDateString('zh-CN')}</span>
                    <span className="text-text-muted">·</span>
                    <span className="text-primary truncate">{getNextStepLabel(project.currentStep)}</span>
                  </div>
                  <div className="flex items-center gap-1.5 flex-shrink-0">
                    <button
                      onClick={() => {
                        onSelectProject(project)
                        onNavigate('asset-library')
                      }}
                      className="w-7 h-7 rounded-md flex items-center justify-center text-text-secondary hover:text-primary hover:bg-primary/10 transition-all"
                      title="资产库"
                    >
                      <Package className="w-3.5 h-3.5" />
                    </button>
                    <button
                      onClick={() => onSelectProject(project)}
                      className="w-7 h-7 rounded-md flex items-center justify-center text-text-secondary hover:text-text-primary hover:bg-bg-elevated transition-all"
                      title="编辑"
                    >
                      <Edit3 className="w-3.5 h-3.5" />
                    </button>
                    <button
                      onClick={() => {
                        onSelectProject(project)
                        onNavigate(getNextStepPage(project.currentStep))
                      }}
                      className="px-2.5 h-7 rounded-md text-xs font-medium flex items-center gap-1 bg-primary text-text-inverse hover:bg-primary-hover transition-all whitespace-nowrap"
                    >
                      <Play className="w-3 h-3" />
                      继续
                    </button>
                    <button
                      onClick={() => deleteProject(project.id)}
                      className="w-7 h-7 rounded-md flex items-center justify-center text-text-muted hover:text-[#ef4444] hover:bg-[#ef4444]/10 transition-all"
                      title="删除"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                </div>
              </div>
            ))
          )}
        </div>
      </div>

      {/* Agent 一句话创作 modal */}
      {showAgentModal && (
        <div className="fixed inset-0 z-modal flex items-center justify-center p-4">
          <div className="absolute inset-0 bg-black/60 backdrop-blur-sm" onClick={() => !agentLoading && setShowAgentModal(false)} />
          <div className="relative w-full max-w-2xl p-6 rounded-2xl bg-bg-surface border border-border-default shadow-xl max-h-[90vh] overflow-y-auto">
            <button
              onClick={() => !agentLoading && setShowAgentModal(false)}
              className="absolute top-4 right-4 text-text-muted hover:text-text-primary"
            >
              <X className="w-5 h-5" />
            </button>
            <div className="flex items-center gap-2 mb-1">
              <Wand2 className="w-6 h-6 text-primary" />
              <h2 className="text-xl font-semibold text-text-primary">AI 一句话创作</h2>
            </div>
            <p className="text-xs text-text-muted mb-5">
              输入一句创意描述，Agent 自动拆解创作类型 + 题材 + 完整短剧剧本，省去 5 步分步操作
            </p>

            {!agentResult ? (
              <div className="space-y-4">
                <div>
                  <label className="block text-sm font-medium text-text-secondary mb-2">
                    创意描述 <span className="text-text-muted text-xs">（例：高中女生机甲变身并召唤宠物站在头上）</span>
                  </label>
                  <textarea
                    value={agentIdea}
                    onChange={(e) => setAgentIdea(e.target.value)}
                    placeholder="用一句话描述你想拍的短剧..."
                    rows={4}
                    disabled={agentLoading}
                    className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none text-sm leading-relaxed"
                  />
                </div>
                <div>
                  <label className="block text-sm font-medium text-text-secondary mb-2">视觉风格</label>
                  <div className="grid grid-cols-2 md:grid-cols-4 gap-2">
                    {CREATION_PRESETS.map((p) => (
                      <button
                        key={p.type}
                        onClick={() => setAgentStyle(p.type)}
                        disabled={agentLoading}
                        className={`px-3 py-2.5 rounded-lg text-left transition-all ${
                          agentStyle === p.type
                            ? 'bg-primary text-text-inverse'
                            : 'bg-bg-elevated border border-border-default text-text-secondary hover:border-primary'
                        }`}
                      >
                        <div className="text-sm font-medium">{p.label}</div>
                        <div className="text-[10px] opacity-70 mt-0.5">{p.desc}</div>
                      </button>
                    ))}
                  </div>
                </div>
                <button
                  onClick={runAgent}
                  disabled={agentLoading || !agentIdea.trim()}
                  className="w-full px-6 py-3 rounded-xl font-semibold text-base flex items-center justify-center gap-2 transition-all duration-200 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse hover:scale-105 disabled:opacity-50 disabled:cursor-not-allowed"
                >
                  {agentLoading ? (
                    <><Loader2 className="w-5 h-5 animate-spin" />Agent 正在拆解创意并创作剧本...</>
                  ) : (
                    <><Sparkles className="w-5 h-5" />开始创作</>
                  )}
                </button>
                {agentLoading && (
                  <p className="text-xs text-text-muted text-center">
                    AI 正在分析类型、构建世界观、撰写剧本（耗时 1-3 分钟）
                  </p>
                )}
              </div>
            ) : (
              <div className="space-y-4">
                {/* Agent 解析结果预览 */}
                <div className="p-4 rounded-lg bg-gradient-to-r from-primary/10 to-[#8b5cf6]/10 border border-primary/30">
                  <div className="flex items-center gap-2 mb-2">
                    <span className="text-[10px] px-2 py-0.5 rounded-full bg-primary text-text-inverse font-medium">
                      {agentResult.type || '未分类'}
                    </span>
                    <span className="text-[10px] px-2 py-0.5 rounded-full bg-bg-elevated text-text-secondary">
                      {agentResult.genre}
                    </span>
                  </div>
                  <h3 className="text-lg font-bold text-text-primary mb-2">{agentResult.title}</h3>
                  {agentResult.framework && (
                    <div className="space-y-1 text-xs text-text-secondary">
                      {agentResult.framework.setting && <div><span className="text-text-muted">世界观：</span>{agentResult.framework.setting}</div>}
                      {agentResult.framework.characters && <div><span className="text-text-muted">角色：</span>{agentResult.framework.characters}</div>}
                      {agentResult.framework.conflict && <div><span className="text-text-muted">冲突：</span>{agentResult.framework.conflict}</div>}
                      {agentResult.framework.hook && <div><span className="text-text-muted">钩子：</span>{agentResult.framework.hook}</div>}
                    </div>
                  )}
                </div>
                <div>
                  <label className="block text-sm font-medium text-text-secondary mb-2">完整剧本预览</label>
                  <div className="max-h-64 overflow-y-auto p-3 rounded-lg bg-bg-elevated border border-border-default text-sm leading-relaxed text-text-primary whitespace-pre-wrap">
                    {agentResult.storyContent}
                  </div>
                </div>
                <div className="flex items-center justify-end gap-2">
                  <button
                    onClick={() => { setAgentResult(null); }}
                    className="px-4 py-2 rounded-lg text-sm text-text-secondary hover:text-text-primary"
                  >
                    重新生成
                  </button>
                  <button
                    onClick={confirmAgentProject}
                    className="px-5 py-2.5 rounded-lg text-sm font-semibold flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover"
                  >
                    <Sparkles className="w-4 h-4" />
                    创建项目并开始
                  </button>
                </div>
              </div>
            )}
          </div>
        </div>
      )}

      {showCreateModal && (
        <div className="fixed inset-0 z-modal flex items-center justify-center p-4">
          <div className="absolute inset-0 bg-black/60 backdrop-blur-sm" onClick={() => setShowCreateModal(false)} />
          <div className="relative w-full max-w-lg p-6 rounded-2xl bg-bg-surface border border-border-default shadow-xl max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-semibold text-text-primary mb-6">创建新项目</h2>

            <div className="space-y-4">
              <div>
                <label className="block text-sm font-medium text-text-secondary mb-2">项目名称</label>
                <input
                  type="text"
                  value={newProjectName}
                  onChange={(e) => setNewProjectName(e.target.value)}
                  placeholder="输入项目名称..."
                  className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary placeholder-text-muted focus:outline-none focus:border-primary transition-colors"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-text-secondary mb-2">项目描述（可选）</label>
                <textarea
                  value={newProjectDesc}
                  onChange={(e) => setNewProjectDesc(e.target.value)}
                  placeholder="输入项目描述..."
                  rows={2}
                  className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-text-secondary mb-2">
                  剧本内容（可选，填了则跳过故事创作直接进入素材提取）
                </label>
                <div className="flex items-center gap-2 mb-2">
                  <button
                    onClick={() => fileInputRef.current?.click()}
                    className="px-3 py-1.5 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary hover:border-primary transition-colors"
                  >
                    <Upload className="w-3.5 h-3.5" />
                    上传剧本文件
                  </button>
                  <input
                    ref={fileInputRef}
                    type="file"
                    accept=".txt,.md"
                    onChange={handleFileUpload}
                    className="hidden"
                  />
                  {newProjectScript && (
                    <button
                      onClick={() => setNewProjectScript('')}
                      className="px-3 py-1.5 rounded-lg text-xs font-medium text-[#ef4444] hover:bg-[#ef4444]/10 transition-colors"
                    >
                      清空剧本
                    </button>
                  )}
                </div>
                <textarea
                  value={newProjectScript}
                  onChange={(e) => setNewProjectScript(e.target.value)}
                  placeholder="直接粘贴剧本内容，或上传.txt/.md文件..."
                  rows={6}
                  className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none text-sm leading-relaxed"
                />
                {newProjectScript && (
                  <p className="text-xs text-[#22c55e] mt-1 flex items-center gap-1">
                    <FileText className="w-3 h-3" />
                    已填写剧本（{newProjectScript.length}字），创建后将跳过故事创作
                  </p>
                )}
              </div>
            </div>

            <div className="flex items-center justify-end gap-3 mt-6">
              <button
                onClick={() => setShowCreateModal(false)}
                className="px-6 py-2 rounded-lg text-sm font-medium text-text-secondary hover:text-text-primary transition-colors"
              >
                取消
              </button>
              <button
                onClick={createProject}
                disabled={!newProjectName.trim()}
                className="px-6 py-2 rounded-lg text-sm font-medium bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
              >
                创建
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 批量生成 Demo 弹窗（Sub-step 进度演示，参考 Pavo X steps） */}
      {showBatchModal && (
        <div className="fixed inset-0 bg-black/60 z-50 flex items-center justify-center p-4">
          <div className="bg-white rounded-2xl shadow-2xl max-w-3xl w-full max-h-[90vh] overflow-hidden flex flex-col">
            <div className="flex items-center justify-between px-6 py-4 border-b border-slate-200">
              <div className="flex items-center gap-2">
                <Rocket className="w-5 h-5 text-orange-500" />
                <h3 className="text-lg font-bold text-slate-800">批量生成 Demo（Pavo 风格 X steps）</h3>
              </div>
              <button onClick={closeBatchModal} className="text-slate-400 hover:text-slate-600">
                <X className="w-5 h-5" />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto px-6 py-4 space-y-4">
              <p className="text-sm text-slate-600">
                一行一条 prompt，后端并行调用 Agnes 图像 API。进度和当前正在生成的图片会实时更新，参考 Pavo "X steps" 进度可视化。
              </p>

              {!batchTaskId ? (
                <>
                  <textarea
                    value={batchPrompts}
                    onChange={(e) => setBatchPrompts(e.target.value)}
                    placeholder="a cute cyberpunk girl, white background, anime style, full body
a cute cyberpunk boy, white background, anime style, full body
a magic cat wizard, white background, fantasy style, full body"
                    rows={6}
                    className="w-full px-3 py-2 rounded-lg border border-slate-300 focus:outline-none focus:ring-2 focus:ring-orange-400 text-sm font-mono"
                  />
                  <div className="flex items-center justify-between text-xs text-slate-500">
                    <span>已输入 <b className="text-slate-800">{batchPrompts.split('\n').filter(s => s.trim()).length}</b> 条</span>
                    <span>预计耗时：~30-60s/张（并行）</span>
                  </div>
                </>
              ) : (
                <BatchProgress
                  progress={batchProgress.progress}
                  done={batchProgress.done}
                  total={batchProgress.total}
                  currentStep={batchProgress.currentStep}
                  status={batchProgress.status}
                  results={batchProgress.results}
                  error={batchProgress.error}
                  title="批量生成中（Sub-step 进度）"
                  onClose={() => setBatchTaskId(null)}
                />
              )}
            </div>
            <div className="flex items-center justify-end gap-3 px-6 py-4 border-t border-slate-200">
              <button
                onClick={closeBatchModal}
                className="px-5 py-2 rounded-lg text-sm font-medium text-text-secondary hover:text-text-primary"
              >
                关闭
              </button>
              {!batchTaskId && (
                <button
                  onClick={runBatch}
                  disabled={!batchPrompts.split('\n').some(s => s.trim())}
                  className="px-5 py-2 rounded-lg text-sm font-medium bg-gradient-to-r from-amber-500 to-orange-500 text-white hover:scale-105 disabled:opacity-50 disabled:cursor-not-allowed flex items-center gap-1.5"
                >
                  <Rocket className="w-4 h-4" />
                  开始批量生成
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
