import { useState, useEffect, useRef } from 'react'
import { Sparkles, ChevronRight, ChevronLeft, Save, RotateCcw, FileText, BookOpen, Settings, Layout, PenTool, Check, Upload, MessageSquare, Stethoscope, AlertTriangle } from 'lucide-react'
import axios from 'axios'
import { useAiModel } from '../hooks/useAiModel'

const DOCTOR_VERDICT = {
  PASS: 'bg-emerald-500/15 text-emerald-400',
  WARN: 'bg-[#f59e0b]/15 text-[#f59e0b]',
  FAIL: 'bg-[#ef4444]/15 text-[#ef4444]',
}
const DOCTOR_LEVEL = {
  FAIL: 'bg-[#ef4444]/15 text-[#ef4444]',
  WARN: 'bg-[#f59e0b]/15 text-[#f59e0b]',
  INFO: 'bg-primary/10 text-primary',
}

export default function StoryCreation({ currentProject, onNavigate, onSave }) {
  const { aiModel } = useAiModel()
  const [currentStep, setCurrentStep] = useState(1)
  const [storyContent, setStoryContent] = useState('')
  const [genreList, setGenreList] = useState('')
  const [framework, setFramework] = useState('')
  const [revisionNotes, setRevisionNotes] = useState('')
  const [revisionHistory, setRevisionHistory] = useState([])  // [{notes, content, at}]
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [genStage, setGenStage] = useState('')  // 自动串联生成的进度提示
  const [savedStep, setSavedStep] = useState(1)
  // 剧本医生：剧本生成后自动体检，FAIL 时拦在素材提取/分镜之前
  const [doctor, setDoctor] = useState(null)
  const [doctorBusy, setDoctorBusy] = useState(false)
  const [doctorDuration, setDoctorDuration] = useState('')
  const storyRef = useRef(null)
  const pipelineRef = useRef(false)  // 防止自动生成重复触发

  // 需求卡（来自需求确认页）。存在则跳过"题材选择/配置设定"两步，由需求卡驱动剧本
  const [requirement, setRequirement] = useState(null)

  const [config, setConfig] = useState({
    genre: '',
    entryMode: '重生回溯',
    cheatType: '血脉系',
    hook: '解谜探秘',
    tone: '热血燃向',
    gender: '无CP',
    length: '短篇30章内',
    custom: '',
  })

  // 从项目数据恢复进度 + 解析需求卡
  useEffect(() => {
    if (currentProject) {
      if (currentProject.storyContent) {
        setStoryContent(currentProject.storyContent)
      }
      // 解析需求卡（需求确认页写入的 requirementData）
      let req = null
      if (currentProject.requirementData) {
        try { req = JSON.parse(currentProject.requirementData) } catch (e) { req = null }
      }
      setRequirement(req)

      // currentStep 表示"已完成的最后一个步骤"
      const cs = currentProject.currentStep
      if (cs !== undefined && cs !== null) {
        setSavedStep(cs)
        if (cs >= 0 && cs <= 3) {
          // 有需求卡时，题材选择/配置设定已被需求卡覆盖，直接从全案框架(step3)开始
          setCurrentStep(req ? 3 : cs + 1)
        } else if (cs === 4) {
          setCurrentStep(5)
        } else if (cs === 5) {
          setCurrentStep(5)
        }
      } else {
        // 无保存进度：有需求卡 → 直接进框架；无需求卡 → 走原网文流程进题材选择
        setCurrentStep(req ? 3 : 1)
      }

      // 自动串联：需求卡驱动且后端还没存正文时，进入页面即自动跑 框架→正文→多轮修改
      if (req && !currentProject.storyContent && !pipelineRef.current) {
        pipelineRef.current = true
        autoGeneratePipeline(req)
      }
    }
  }, [currentProject])

  // 需求卡格式化为剧本生成上下文（替代纯 description）
  const buildProjectDesc = (req) => req
    ? `【需求卡】\n标题：${req.title || ''}\n梗概：${req.synopsis || ''}\n时长：${req.duration || ''}秒\n画幅：${req.aspectRatio || ''}\n视觉风格：${req.visualStyle || ''}${req.supplementary ? '\n补充说明：' + req.supplementary : ''}`
    : (currentProject?.description || '')
  const projectDesc = buildProjectDesc(requirement)

  const entryModes = ['重生回溯', '异界穿越', '媒介传送', '土著原住', '全球异变', '召唤降临', '意识上传']
  const cheatTypes = ['空间系', '系统系', '血脉系', '传承系', '信息系', '时间系', '召唤系', '经营系', '纯靠自身']
  const hooks = ['打脸逆袭', '复仇清算', '囤货暴富', '经营养成', '解谜探秘', '甜宠护短', '热血守护', '智谋碾压']
  const tones = ['热血燃向', '暗黑复仇', '沙雕解压', '悬疑烧脑', '甜虐交织', '治愈成长']
  const genders = ['男频向', '女频向', '男频带情感线', '女频带情感线', '无CP']
  const lengths = ['短篇30章内', '长篇50章+']

  const steps = requirement
    ? [
        { id: 3, label: '全案框架', icon: Layout },
        { id: 4, label: '剧本创作', icon: PenTool },
        { id: 5, label: '多轮修改', icon: MessageSquare },
      ]
    : [
        { id: 1, label: '题材选择', icon: BookOpen },
        { id: 2, label: '配置设定', icon: Settings },
        { id: 3, label: '全案框架', icon: Layout },
        { id: 4, label: '剧本创作', icon: PenTool },
        { id: 5, label: '多轮修改', icon: MessageSquare },
      ]

  // 自动保存进度到后端
  const autoSave = async (step, extraData = {}) => {
    if (!currentProject) return
    try {
      const payload = {
        ...currentProject,
        currentStep: step,
        ...extraData,
      }
      await axios.put(`/api/projects/${currentProject.id}`, payload, { timeout: 10000 })
      setSavedStep(step)
      if (onSave) onSave({ ...currentProject, ...extraData, currentStep: step })
    } catch (err) {
      console.error('Auto save failed:', err)
    }
  }

  const fetchGenreList = async () => {
    setLoading(true)
    setError('')
    try {
      const response = await axios.post('/api/ai/story/step1/genres', { model: aiModel }, { timeout: 180000 })
      setGenreList(response.data.content)
    } catch (err) {
      const msg = err.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试'
        : err.response?.data?.error || err.response?.data?.detail || err.message || '获取题材列表失败'
      setError(msg)
      console.error('Failed to fetch genre list:', err)
    }
    setLoading(false)
  }

  const generateFramework = async () => {
    setLoading(true)
    setError('')
    try {
      const payload = {
        ...config,
        projectDesc: projectDesc,
        model: aiModel
      }
      const response = await axios.post('/api/ai/story/step3/framework', payload, { timeout: 300000 })
      setFramework(response.data.content)
      // 框架生成后保存 currentStep=3 (表示步骤3完成，下次进入步骤4)
      autoSave(3)
    } catch (err) {
      const msg = err.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试'
        : err.response?.data?.error || err.response?.data?.detail || err.message || '生成框架失败'
      setError(msg)
      console.error('Failed to generate framework:', err)
    }
    setLoading(false)
  }

  // 需求卡驱动：自动串联 全案框架 → 剧本正文 → 多轮修改（进入页面即触发，无需手动点击）
  const autoGeneratePipeline = async (req) => {
    if (loading) return
    setLoading(true)
    setError('')
    try {
      // 1. 生成全案框架
      setGenStage('正在生成全案框架…')
      const fwResp = await axios.post('/api/ai/story/step3/framework', {
        ...config,
        projectDesc: buildProjectDesc(req),
        model: aiModel
      }, { timeout: 300000 })
      const fw = fwResp.data.content
      setFramework(fw)
      autoSave(3)

      // 2. 创作剧本正文
      setGenStage('正在创作剧本正文…')
      const draftResp = await axios.post('/api/ai/story/step4/draft', {
        framework: fw,
        projectDesc: buildProjectDesc(req),
        model: aiModel
      }, { timeout: 180000 })
      const draft = draftResp.data.content
      setStoryContent(draft)
      autoSave(5, { storyContent: draft })
      runDoctorCheck(draft)

      // 3. 直接进入多轮修改
      setCurrentStep(5)
      setGenStage('')
    } catch (err) {
      const msg = err.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试'
        : err.response?.data?.error || err.response?.data?.detail || err.message || '自动生成失败'
      setError(msg)
      setGenStage('')
      console.error('Auto pipeline failed:', err)
    }
    setLoading(false)
  }

  const generateDraft = async () => {
    setLoading(true)
    setError('')
    try {
      const response = await axios.post('/api/ai/story/step4/draft', {
        framework,
        projectDesc: projectDesc,
        model: aiModel
      }, { timeout: 180000 })
      setStoryContent(response.data.content)
      // 草稿生成后保存 currentStep=5 (表示故事创作整体完成，下次进入素材提取)
      autoSave(5, { storyContent: response.data.content })
      runDoctorCheck(response.data.content)
    } catch (err) {
      const msg = err.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试'
        : err.response?.data?.error || err.response?.data?.detail || err.message || '生成草稿失败'
      setError(msg)
      console.error('Failed to generate draft:', err)
    }
    setLoading(false)
  }

  // 剧本医生：POST /api/script-doctor（无状态，不写库）
  const runDoctorCheck = async (text = storyContent) => {
    if (!text?.trim()) return null
    setDoctorBusy(true)
    try {
      const res = await axios.post('/api/script-doctor', {
        script: text,
        duration: Number(doctorDuration) || 0,
      }, { timeout: 60000 })
      setDoctor(res.data)
      return res.data
    } catch (e) {
      setDoctor(null)
      return null
    } finally {
      setDoctorBusy(false)
    }
  }

  const reviseDraft = async () => {
    if (!revisionNotes.trim()) {
      alert('请输入修改意见')
      return
    }
    setLoading(true)
    setError('')
    const currentNotes = revisionNotes
    try {
      const response = await axios.post('/api/ai/story/step4/revise', {
        currentDraft: storyContent,
        revisionNotes: currentNotes,
        framework,
        model: aiModel
      }, { timeout: 300000 })
      const newContent = response.data.content
      setStoryContent(newContent)
      // 记录修改历史
      setRevisionHistory(prev => [...prev, {
        notes: currentNotes,
        content: newContent,
        at: new Date().toLocaleTimeString('zh-CN', { hour12: false })
      }])
      autoSave(5, { storyContent: newContent })
      runDoctorCheck(newContent)
      setRevisionNotes('')
    } catch (err) {
      const msg = err.code === 'ECONNABORTED'
        ? '请求超时，AI生成内容需要较长时间，请重试'
        : err.response?.data?.error || err.response?.data?.detail || err.message || '修改失败'
      setError(msg)
      console.error('Failed to revise draft:', err)
    }
    setLoading(false)
  }

  const saveStory = async () => {
    if (!storyContent.trim()) return
    await autoSave(5, { storyContent })
    alert('保存成功')
  }

  const handleNextStep = () => {
    if (currentStep === 1) {
      if (!config.genre.trim()) {
        setError('请输入或选择一个题材')
        return
      }
      setError('')
      setCurrentStep(2)
      // 第1步完成，保存 currentStep=1（表示步骤1完成，下次进入步骤2）
      autoSave(1)
      return
    }
    if (currentStep === 2) {
      generateFramework()
      setCurrentStep(3)
      // 第2步完成，保存 currentStep=2（表示步骤2完成，下次进入步骤3）
      autoSave(2)
      return
    }
    if (currentStep === 3) {
      generateDraft()
      setCurrentStep(4)
      // 第3步完成 - generateDraft会保存5
      return
    }
  }

  const handlePrevStep = () => {
    if (currentStep > 1) {
      setCurrentStep(currentStep - 1)
    }
  }

  const renderStep1 = () => (
    <div className="space-y-5">
      <div className="flex items-center justify-between">
        <div>
          <h2 className="text-base font-semibold text-text-primary mb-1">选择爆款题材</h2>
          <p className="text-xs text-text-secondary">基于市场数据推荐，也可直接输入自定义题材</p>
        </div>
        <button
          onClick={fetchGenreList}
          disabled={loading}
          className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 transition-colors"
        >
          <Sparkles className="w-3.5 h-3.5" />
          {loading ? '获取中...' : '刷新题材'}
        </button>
      </div>

      {error && (
        <div className="p-4 rounded-lg bg-[#ef4444]/10 border border-[#ef4444]/20 text-sm text-[#ef4444]">
          {error}
        </div>
      )}

      {genreList ? (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default max-h-80 overflow-y-auto">
          <pre className="whitespace-pre-wrap text-text-primary text-sm leading-relaxed font-sans">{genreList}</pre>
        </div>
      ) : (
        <div className="p-12 rounded-lg bg-bg-elevated border border-border-default flex flex-col items-center justify-center text-center">
          <BookOpen className="w-12 h-12 text-text-muted mb-4" />
          <h3 className="text-base font-medium text-text-primary mb-2">点击上方按钮获取题材列表</h3>
          <p className="text-xs text-text-secondary">也可跳过此步，直接在下方输入题材</p>
        </div>
      )}

      <div>
        <label className="block text-xs font-medium text-text-secondary mb-2">选定题材</label>
        <input
          type="text"
          value={config.genre}
          onChange={(e) => setConfig({ ...config, genre: e.target.value })}
          placeholder="从上方列表中选择或输入您想要的题材..."
          className="w-full px-4 py-3 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm placeholder-text-muted focus:outline-none focus:border-primary transition-colors"
        />
      </div>
    </div>
  )

  const renderDatalistField = (label, fieldKey, list, placeholder) => (
    <div>
      <label className="block text-xs font-medium text-text-secondary mb-1.5">{label}</label>
      <input
        type="text"
        list={`${fieldKey}-list`}
        value={config[fieldKey]}
        onChange={(e) => setConfig({ ...config, [fieldKey]: e.target.value })}
        placeholder={placeholder || '可输入或选择下拉建议'}
        className="w-full px-4 py-2.5 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm placeholder-text-muted focus:outline-none focus:border-primary transition-colors"
      />
      <datalist id={`${fieldKey}-list`}>
        {list.map((opt) => (
          <option key={opt} value={opt} />
        ))}
      </datalist>
    </div>
  )

  const renderStep2 = () => (
    <div className="space-y-3">
      <h2 className="text-base font-semibold text-text-primary mb-1">7大核心设定维度</h2>
      <p className="text-xs text-text-secondary mb-4">根据选定题材，配置故事核心参数（可输入自定义值）</p>

      {error && (
        <div className="p-4 rounded-lg bg-[#ef4444]/10 border border-[#ef4444]/20 text-sm text-[#ef4444] mb-4">
          {error}
        </div>
      )}

      {renderDatalistField('主角进入方式', 'entryMode', entryModes)}
      {renderDatalistField('金手指类型', 'cheatType', cheatTypes)}
      {renderDatalistField('核心爽点方向', 'hook', hooks)}
      {renderDatalistField('故事基调', 'tone', tones)}

      <div className="grid grid-cols-2 gap-3">
        {renderDatalistField('主角性别与情感线', 'gender', genders)}
        {renderDatalistField('篇幅类型', 'length', lengths)}
      </div>

      <div>
        <label className="block text-xs font-medium text-text-secondary mb-1.5">用户自由补充（可选）</label>
        <textarea
          value={config.custom}
          onChange={(e) => setConfig({ ...config, custom: e.target.value })}
          placeholder="世界观设定、反派类型、剧情走向、风格参考、角色设定等..."
          rows={3}
          className="w-full px-4 py-2.5 rounded-lg bg-bg-elevated border border-border-default text-text-primary text-sm placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none"
        />
      </div>

      {currentProject?.description && (
        <div className="p-4 rounded-lg bg-primary/5 border border-primary/20">
          <label className="block text-xs font-medium text-primary mb-1">项目背景</label>
          <p className="text-sm text-text-primary">{currentProject.description}</p>
        </div>
      )}
    </div>
  )

  const renderStep3 = () => (
    <div className="space-y-5">
      <div className="flex items-center justify-between">
        <div>
          <h2 className="text-base font-semibold text-text-primary mb-1">全案框架</h2>
          <p className="text-xs text-text-secondary">根据您的配置，AI生成完整的八大模块框架</p>
        </div>
        <button
          onClick={generateFramework}
          disabled={loading}
          className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 transition-colors"
        >
          <Sparkles className="w-3.5 h-3.5" />
          {loading ? '生成中...' : '重新生成'}
        </button>
      </div>

      {error && (
        <div className="p-4 rounded-lg bg-[#ef4444]/10 border border-[#ef4444]/20 text-sm text-[#ef4444]">
          {error}
        </div>
      )}

      {genStage ? (
        <div className="p-12 rounded-lg bg-bg-elevated border border-border-default flex flex-col items-center justify-center text-center">
          <div className="w-10 h-10 border-2 border-primary border-t-transparent rounded-full animate-spin mb-4"></div>
          <h3 className="text-base font-medium text-text-primary mb-2">{genStage}</h3>
          <p className="text-xs text-text-secondary">AI 正在根据需求卡自动生成，请稍候…</p>
        </div>
      ) : framework ? (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default max-h-[500px] overflow-y-auto">
          <pre className="whitespace-pre-wrap text-text-primary text-sm leading-relaxed font-sans">{framework}</pre>
        </div>
      ) : (
        <div className="p-12 rounded-lg bg-bg-elevated border border-border-default flex flex-col items-center justify-center text-center">
          <Layout className="w-12 h-12 text-text-muted mb-4" />
          <h3 className="text-base font-medium text-text-primary mb-2">点击上方按钮生成全案框架</h3>
          <p className="text-xs text-text-secondary">AI将根据您的配置生成八大模块框架</p>
        </div>
      )}

      {framework && (
        <div className="flex items-center justify-between pt-4 border-t border-border-default">
          <p className="text-xs text-text-secondary">请仔细查看框架，确认无误后进入下一步</p>
          <button
            onClick={() => {
              generateDraft()
              setCurrentStep(4)
            }}
            disabled={loading}
            className="px-5 py-2.5 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 transition-colors"
          >
            确认框架并创作正文
            <ChevronRight className="w-4 h-4" />
          </button>
        </div>
      )}
    </div>
  )

  const renderStep4 = () => (
    <div className="space-y-5">
      <div className="flex items-center justify-between">
        <div>
          <h2 className="text-base font-semibold text-text-primary mb-1">剧本创作</h2>
          <p className="text-xs text-text-secondary">根据框架创作800-1000字炸裂开篇</p>
        </div>
        <button
          onClick={generateDraft}
          disabled={loading}
          className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 transition-colors"
        >
          <Sparkles className="w-3.5 h-3.5" />
          {loading ? '创作中...' : '重新创作'}
        </button>
      </div>

      {error && (
        <div className="p-4 rounded-lg bg-[#ef4444]/10 border border-[#ef4444]/20 text-sm text-[#ef4444]">
          {error}
        </div>
      )}

      {storyContent ? (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default">
          <div className="flex items-center justify-between mb-2">
            <span className="text-xs text-text-muted">正文（可手动编辑）· {storyContent.length} 字</span>
          </div>
          <textarea
            value={storyContent}
            onChange={(e) => setStoryContent(e.target.value)}
            rows={18}
            className="w-full px-4 py-3 rounded-lg bg-transparent text-text-primary text-sm leading-relaxed resize-none focus:outline-none"
          />
        </div>
      ) : (
        <div className="p-12 rounded-lg bg-bg-elevated border border-border-default flex flex-col items-center justify-center text-center">
          <PenTool className="w-12 h-12 text-text-muted mb-4" />
          <h3 className="text-base font-medium text-text-primary mb-2">点击上方按钮开始创作</h3>
          <p className="text-xs text-text-secondary">AI将根据全案框架创作800-1000字炸裂开篇</p>
        </div>
      )}

      {storyContent && (
        <div className="flex items-center justify-between pt-4 border-t border-border-default">
          <button
            onClick={saveStory}
            className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1 bg-primary-muted text-primary hover:bg-primary/20 transition-colors"
          >
            <Save className="w-3.5 h-3.5" />
            保存草稿
          </button>
          <button
            onClick={() => {
              autoSave(4, { storyContent })
              setCurrentStep(5)
            }}
            className="px-5 py-2.5 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover transition-colors"
          >
            下一步：多轮修改
            <ChevronRight className="w-4 h-4" />
          </button>
        </div>
      )}
    </div>
  )

  const renderStep5 = () => (
    <div className="space-y-5">
      <div className="flex items-center justify-between">
        <div>
          <h2 className="text-base font-semibold text-text-primary mb-1">多轮修改</h2>
          <p className="text-xs text-text-secondary">基于正文持续对话修改，AI 将保留全案框架进行定向优化</p>
        </div>
        {revisionHistory.length > 0 && (
          <span className="text-xs text-text-muted">已修改 {revisionHistory.length} 轮</span>
        )}
      </div>

      {error && (
        <div className="p-4 rounded-lg bg-[#ef4444]/10 border border-[#ef4444]/20 text-sm text-[#ef4444]">
          {error}
        </div>
      )}

      {storyContent ? (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default">
          <div className="flex items-center justify-between mb-2">
            <span className="text-xs text-text-muted">当前正文（可手动编辑）· {storyContent.length} 字</span>
          </div>
          <textarea
            value={storyContent}
            onChange={(e) => setStoryContent(e.target.value)}
            rows={14}
            className="w-full px-4 py-3 rounded-lg bg-transparent text-text-primary text-sm leading-relaxed resize-none focus:outline-none"
          />
        </div>
      ) : (
        <div className="p-12 rounded-lg bg-bg-elevated border border-border-default flex flex-col items-center justify-center text-center">
          <MessageSquare className="w-12 h-12 text-text-muted mb-4" />
          <h3 className="text-base font-medium text-text-primary mb-2">还没有正文</h3>
          <p className="text-xs text-text-secondary">请先回上一步生成剧本</p>
        </div>
      )}

      {storyContent && (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default">
          <label className="block text-xs font-medium text-text-secondary mb-2">修改意见（支持多轮对话）</label>
          <textarea
            value={revisionNotes}
            onChange={(e) => setRevisionNotes(e.target.value)}
            placeholder="例：开头再炸裂一点 / 第3段节奏太快 / 加强反派压迫感 / 给女主加一句狠话…"
            rows={3}
            className="w-full px-4 py-2.5 rounded-lg bg-bg-page border border-border-default text-text-primary text-sm placeholder-text-muted focus:outline-none focus:border-primary transition-colors resize-none"
          />
          <button
            onClick={reviseDraft}
            disabled={loading || !revisionNotes.trim()}
            className="mt-3 px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1.5 bg-[#f59e0b]/20 text-[#f59e0b] hover:bg-[#f59e0b]/30 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
          >
            <RotateCcw className="w-3.5 h-3.5" />
            {loading ? '修改中...' : '提交修改意见'}
          </button>
        </div>
      )}

      {revisionHistory.length > 0 && (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default">
          <label className="block text-xs font-medium text-text-secondary mb-2">修改历史</label>
          <div className="space-y-2 max-h-48 overflow-y-auto">
            {revisionHistory.map((h, i) => (
              <div key={i} className="p-3 rounded-lg bg-bg-page border border-border-default">
                <div className="flex items-center justify-between mb-1">
                  <span className="text-xs font-medium text-text-primary">第 {i + 1} 轮 · {h.at}</span>
                </div>
                <p className="text-xs text-text-secondary">意见：{h.notes}</p>
              </div>
            ))}
          </div>
        </div>
      )}

      {storyContent && (
        <div className="p-4 rounded-lg bg-bg-elevated border border-border-default space-y-3">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <div className="flex items-center gap-2">
              <Stethoscope className="w-4 h-4 text-primary" />
              <span className="text-sm font-medium text-text-primary">剧本医生</span>
              {doctor && (
                <span className={`px-2 py-0.5 rounded text-[10px] font-bold ${DOCTOR_VERDICT[doctor.verdict] || DOCTOR_VERDICT.WARN}`}>
                  {doctor.verdict}
                </span>
              )}
            </div>
            <div className="flex items-center gap-2">
              <input
                type="number"
                min="0"
                value={doctorDuration}
                onChange={(e) => setDoctorDuration(e.target.value)}
                placeholder="目标时长(秒)"
                className="w-28 px-2.5 py-1.5 rounded-lg bg-bg-page border border-border-default text-text-primary text-xs placeholder-text-muted focus:outline-none focus:border-primary"
              />
              <button
                onClick={() => runDoctorCheck()}
                disabled={doctorBusy}
                className="px-3 py-1.5 rounded-lg text-xs font-medium bg-primary-muted text-primary hover:bg-primary/20 disabled:opacity-50 transition-colors"
              >
                {doctorBusy ? '体检中…' : '重新体检'}
              </button>
            </div>
          </div>

          {doctor ? (
            <>
              <p className="text-xs text-text-secondary">{doctor.summary}</p>
              {doctor.issues?.length > 0 && (
                <div className="space-y-1.5 max-h-72 overflow-y-auto pr-1">
                  {doctor.issues.map((it, i) => (
                    <div key={i} className="p-2.5 rounded-lg bg-bg-page border border-border-default">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span className={`px-1.5 py-0.5 rounded text-[10px] font-bold ${DOCTOR_LEVEL[it.level] || DOCTOR_LEVEL.INFO}`}>
                          {it.level}
                        </span>
                        <span className="text-xs font-medium text-text-primary">{it.title}</span>
                        {it.line ? <span className="text-[10px] text-text-muted">第 {it.line} 行</span> : null}
                      </div>
                      <p className="text-xs text-text-secondary mt-1 leading-relaxed">{it.detail}</p>
                      {it.suggestion && <p className="text-xs text-primary mt-1 leading-relaxed">建议：{it.suggestion}</p>}
                    </div>
                  ))}
                </div>
              )}
              {doctor.suggestions?.length > 0 && (
                <div className="text-xs text-text-secondary">
                  <span className="font-medium text-text-primary">修改优先级：</span>
                  {doctor.suggestions.slice(0, 5).join(' / ')}
                </div>
              )}
            </>
          ) : (
            <p className="text-xs text-text-muted">生成剧本后自动体检；也可手动点「重新体检」。</p>
          )}
        </div>
      )}

      {storyContent && (
        <div className="flex items-center justify-between pt-4 border-t border-border-default">
          <button
            onClick={() => setCurrentStep(4)}
            className="px-5 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 text-text-secondary hover:text-text-primary transition-colors"
          >
            <ChevronLeft className="w-4 h-4" />
            返回上一步
          </button>
          <div className="flex items-center gap-3">
            <button
              onClick={saveStory}
              className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1 bg-primary-muted text-primary hover:bg-primary/20 transition-colors"
            >
              <Save className="w-3.5 h-3.5" />
              保存
            </button>
            {doctor?.verdict === 'FAIL' && (
              <button
                onClick={() => {
                  autoSave(5, { storyContent })
                  onNavigate('asset')
                }}
                className="px-4 py-2 rounded-lg text-xs font-medium flex items-center gap-1 bg-[#ef4444]/15 text-[#ef4444] hover:bg-[#ef4444]/25 transition-colors"
              >
                <AlertTriangle className="w-3.5 h-3.5" />
                仍然进入素材提取
              </button>
            )}
            <button
              onClick={async () => {
                autoSave(5, { storyContent })
                const report = await runDoctorCheck(storyContent)
                if (report?.verdict === 'FAIL') {
                  setError('剧本体检未通过：先按清单修改；确认要继续请点「仍然进入素材提取」。')
                  return
                }
                onNavigate('asset')
              }}
              disabled={doctorBusy}
              className="px-5 py-2.5 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-60 transition-colors"
            >
              {doctorBusy ? '体检中…' : '完成创作，进入素材提取'}
              <ChevronRight className="w-4 h-4" />
            </button>
          </div>
        </div>
      )}
    </div>
  )

  return (
    <div className="min-h-screen pt-20 bg-bg-page">
      <div className="max-w-7xl mx-auto px-6 lg:px-10 py-10">
        <div className="flex flex-col lg:flex-row gap-10">
          <div className="lg:w-1/3">
            <div className="sticky top-24">
              <h1 className="text-xl font-bold text-text-primary mb-1.5">故事创作</h1>
              <div className="flex items-center gap-3 mb-1.5">
                <p className="text-sm text-text-secondary">
                  {requirement ? '基于需求卡生成可拍摄的剧本正文' : '按照五步流程，创作出爆款漫剧小说'}
                </p>
              </div>

              <div className="flex items-center justify-between mb-6 pb-4 border-b border-border-default">
                {steps.map((step, index) => {
                  const Icon = step.icon
                  const isActive = currentStep === step.id
                  const isCompleted = currentStep > step.id
                  return (
                    <div key={step.id} className="flex flex-col items-center relative">
                      <div className={`w-10 h-10 rounded-full flex items-center justify-center mb-1 transition-colors ${
                        isActive ? 'bg-primary text-text-inverse' :
                        isCompleted ? 'bg-[#22c55e]/20 text-[#22c55e]' :
                        'bg-bg-elevated text-text-muted'
                      }`}>
                        {isCompleted ? <Check className="w-5 h-5" /> : <Icon className="w-5 h-5" />}
                      </div>
                      <span className={`text-xs ${isActive ? 'text-primary font-medium' : 'text-text-secondary'}`}>
                        {step.label}
                      </span>
                      {index < steps.length - 1 && (
                        <div className={`absolute w-8 h-0.5 mt-5 ml-5 ${
                          isCompleted ? 'bg-[#22c55e]' : 'bg-border-default'
                        }`} />
                      )}
                    </div>
                  )
                })}
              </div>

              <div className="p-5 rounded-xl bg-bg-surface border border-border-default">
                {currentStep === 1 && renderStep1()}
                {currentStep === 2 && renderStep2()}
                {currentStep === 3 && renderStep3()}
                {currentStep === 4 && renderStep4()}
                {currentStep === 5 && renderStep5()}

                {currentStep < 3 && (
                  <div className="flex items-center justify-between mt-5 pt-4 border-t border-border-default">
                    <button
                      onClick={handlePrevStep}
                      disabled={currentStep === 1}
                      className="px-5 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 text-text-secondary hover:text-text-primary disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                    >
                      <ChevronLeft className="w-4 h-4" />
                      上一步
                    </button>
                    <button
                      onClick={handleNextStep}
                      disabled={loading || (currentStep === 2 && !config.genre.trim())}
                      className="px-5 py-2 rounded-lg text-sm font-medium flex items-center gap-1.5 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                    >
                      下一步
                      <ChevronRight className="w-4 h-4" />
                    </button>
                  </div>
                )}
              </div>
            </div>
          </div>

          <div className="lg:w-2/3">
            <div className="p-5 rounded-xl bg-bg-surface border border-border-default">
              <div className="flex items-center gap-2 mb-4">
                <FileText className="w-4 h-4 text-primary" />
                <h2 className="text-base font-semibold text-text-primary">当前项目信息</h2>
              </div>

              <div className="space-y-3">
                <div className="p-3 rounded-lg bg-bg-elevated">
                  <label className="block text-xs text-text-muted mb-1">项目名称</label>
                  <p className="text-sm font-medium text-text-primary">{currentProject?.name || '未选择项目'}</p>
                </div>
                {requirement ? (
                  <>
                    <div className="p-3 rounded-lg bg-bg-elevated">
                      <label className="block text-xs text-text-muted mb-1">需求卡 · 标题</label>
                      <p className="text-sm text-text-primary">{requirement.title || '—'}</p>
                    </div>
                    <div className="p-3 rounded-lg bg-primary/5 border border-primary/20">
                      <label className="block text-xs text-primary mb-1">需求卡 · 梗概（剧本创作依据）</label>
                      <p className="text-sm text-text-primary whitespace-pre-wrap">{requirement.synopsis || '—'}</p>
                    </div>
                    <div className="grid grid-cols-2 gap-3">
                      <div className="p-3 rounded-lg bg-bg-elevated">
                        <label className="block text-xs text-text-muted mb-1">时长</label>
                        <p className="text-sm text-text-primary">{requirement.duration || '—'} 秒</p>
                      </div>
                      <div className="p-3 rounded-lg bg-bg-elevated">
                        <label className="block text-xs text-text-muted mb-1">画幅</label>
                        <p className="text-sm text-text-primary">{requirement.aspectRatio || '—'}</p>
                      </div>
                    </div>
                    <div className="p-3 rounded-lg bg-bg-elevated">
                      <label className="block text-xs text-text-muted mb-1">视觉风格（全局锚点）</label>
                      <p className="text-sm text-text-primary whitespace-pre-wrap">{requirement.visualStyle || '—'}</p>
                    </div>
                  </>
                ) : (
                  <div className="p-3 rounded-lg bg-bg-elevated">
                    <label className="block text-xs text-text-muted mb-1">项目描述</label>
                    <p className="text-sm text-text-primary">{currentProject?.description || '暂无描述'}</p>
                  </div>
                )}
                {framework && (
                  <div className="p-3 rounded-lg bg-bg-elevated">
                    <label className="block text-xs text-text-muted mb-2">全案框架预览</label>
                    <div className="max-h-96 overflow-y-auto">
                      <pre className="whitespace-pre-wrap text-text-primary text-sm leading-relaxed font-sans">{framework}</pre>
                    </div>
                  </div>
                )}
                {storyContent && (
                  <div className="p-3 rounded-lg bg-bg-elevated">
                    <label className="block text-xs text-text-muted mb-2">故事正文（{storyContent.length}字）</label>
                    <div className="max-h-60 overflow-y-auto">
                      <pre className="whitespace-pre-wrap text-text-primary text-sm leading-relaxed font-sans">{storyContent}</pre>
                    </div>
                  </div>
                )}
              </div>

              <div className="mt-4 pt-4 border-t border-border-default">
                <button
                  onClick={() => onNavigate('workspace')}
                  className="px-5 py-2 rounded-lg text-sm font-medium text-text-secondary hover:text-text-primary transition-colors"
                >
                  返回工作台
                </button>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  )
}
