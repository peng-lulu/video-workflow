import { useState, useEffect, useMemo, useCallback, useRef } from 'react'
import axios from 'axios'
import {
  ReactFlow, ReactFlowProvider, Background, BackgroundVariant, Controls, MiniMap,
  Handle, Position, MarkerType, useReactFlow, useNodesState, useEdgesState, useViewport,
  addEdge,
} from '@xyflow/react'
import '@xyflow/react/dist/base.css'
import {
  Loader2, AlertTriangle, Save, ArrowLeft, RefreshCw, Wand2, Users, Plus, Trash2,
  User, MapPin, Play, Film, Video as VideoIcon, Type, Clapperboard, Sparkles,
  MessageSquare, Send, X, Check, ZoomIn, ZoomOut, Maximize, PanelRightClose,
  Link2, Image as ImageIcon, Clock, Pencil, Copy,
} from 'lucide-react'

/**
 * 画布 v2 · C1-C3 节点画布（React Flow / @xyflow/react）。
 * 按 01-规划/画布节点交互设计.md 实现五层交互：
 *   1 无限画布：pan（空白拖 / 中键 / 空格+拖）、zoom（滚轮、Ctrl±）、点阵背景随缩放变化、
 *     小地图、fit view、缩放百分比、拖动吸附网格；
 *   2 节点类型：text / storyboard / cast / keyframe / video / render，卡片带标题 +
 *     状态徽标（idle/running/done/failed）+ 内容摘要 + 输出预览，左右按类型着色的手柄；
 *   3 连线：类型约束（text→storyboard→keyframe→video→render，cast→keyframe/video），
 *     非法连接（类型不匹配 / 自环 / 重复 / 成环）拒绝并提示，删节点同步删相关边；
 *   4 节点内快捷动作：按类型出按钮，点击进 running，结果回填节点 data 与预览，失败可重试；
 *   5 右侧对话面板：选中节点才出现，显示节点 + 上游上下文，快捷指令 chips，
 *     模型返回建议 → 「应用到节点」回填。
 *
 * 数据：nodeGraph 存 canvas_projects.clipsData（后端只存图不解释）；执行走
 *   POST /api/canvas-projects/{id}/nodes/{nodeId}/run（storyboard/keyframe/video/render 真跑）。
 * 旧卡片流画布（version 2 的 clips）由 GET /{id}/graph 现场派生成等价节点图，不必重建。
 */

// ==================== 类型元数据（着色 / 图标 / 动作） ====================

const NODE_META = {
  text: {
    label: '剧情', color: '#a78bfa', icon: Type,
    action: '润化剧本', hint: 'Markdown/纯文本剧情，连到分镜节点',
  },
  storyboard: {
    label: '分镜', color: '#6366f1', icon: Clapperboard,
    action: '生成分镜', hint: '老李 director：锁台账 → 出镜列表',
  },
  director: {
    label: '导演', color: '#8b5cf6', icon: Clapperboard,
    action: '生成分镜', hint: '老李 director 流程（与分镜节点同实现）',
  },
  cast: {
    label: '资产', color: '#10b981', icon: Users,
    action: '校验台账', hint: '角色卡 / 场景锚点，全局可被多处连入',
  },
  keyframe: {
    label: '帧图', color: '#f59e0b', icon: ImageIcon,
    action: '补首帧', hint: '注入 cast 参考图 + 接线单后生图',
  },
  video: {
    label: '视频', color: '#ec4899', icon: VideoIcon,
    action: '出视频', hint: '首帧 + 提示词 → 视频（消耗额度）',
  },
  render: {
    label: '成片', color: '#22d3ee', icon: Film,
    action: '拼接成片', hint: '上游视频按连线顺序 ffmpeg 拼接',
  },
}

// 与后端 CanvasGraphService.EDGE_RULES 同表（后端 GET /schema 会覆盖这份兜底）
const EDGE_RULES = [
  { sourceType: 'text', sourceHandle: 'story', targetType: 'storyboard', targetHandle: 'story' },
  { sourceType: 'text', sourceHandle: 'story', targetType: 'director', targetHandle: 'story' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'storyboard', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'director', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'keyframe', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'video', targetHandle: 'cast' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'keyframe', targetHandle: 'shot' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'video', targetHandle: 'shot' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'keyframe', targetHandle: 'shot' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'video', targetHandle: 'shot' },
  { sourceType: 'keyframe', sourceHandle: 'image', targetType: 'video', targetHandle: 'firstFrame' },
  { sourceType: 'keyframe', sourceHandle: 'prompt', targetType: 'video', targetHandle: 'prompt' },
  { sourceType: 'video', sourceHandle: 'video', targetType: 'render', targetHandle: 'clips' },
]

const INPUT_HANDLES = {
  text: [], cast: [],
  storyboard: ['story', 'cast'], director: ['story', 'cast'],
  keyframe: ['shot', 'cast', 'prompt'],
  video: ['firstFrame', 'shot', 'cast', 'prompt'],
  render: ['clips'],
}
const OUTPUT_HANDLES = {
  text: ['story'], cast: ['cast'],
  storyboard: ['shots'], director: ['shots'],
  keyframe: ['image', 'prompt'], video: ['video'], render: ['film'],
}
const HANDLE_LABEL = {
  story: '剧情', cast: '资产', shots: '镜列表', shot: '本镜', prompt: '提示词',
  image: '帧图', firstFrame: '首帧', video: '视频', clips: '片段', film: '成片',
}

const STATUS_META = {
  idle: { label: '待执行', cls: 'bg-bg-elevated text-text-muted border-border-default' },
  running: { label: '执行中', cls: 'bg-amber-500/15 text-amber-300 border-amber-500/40' },
  done: { label: '完成', cls: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40' },
  failed: { label: '失败', cls: 'bg-red-500/15 text-red-300 border-red-500/40' },
}

const SOURCE_LABEL = { continue: '从项目转入', idea: '一句话剧情', replicate: '爆款复刻' }
const CHIPS = [
  { id: 'expand', label: '扩写' },
  { id: 'shrink', label: '精简' },
  { id: 'shot', label: '改景别' },
  { id: 'style', label: '换风格' },
  { id: 'wiring', label: '检查接线单' },
]
const QUICK_INSTRUCTION = {
  expand: '扩写这段内容，补主体动作、空间层次与光线细节，长度约翻倍',
  shrink: '精简到 60 字以内，只保留主体、动作、场景、运镜',
  shot: '把景别改成更有张力的选择，并同步调整运镜描述',
  style: '按「写实电影感」重写风格描述',
  wiring: '检查这段提示词的【参考图使用情况】接线单是否完整，缺什么补什么',
}

let seq = 0
const uid = (p) => `${p}${Date.now().toString(36).slice(-4)}${(seq++).toString(36)}`

/** 新建节点的初始 data（按类型给默认标题与参数） */
function newNode(type, position, extra = {}) {
  const meta = NODE_META[type] || NODE_META.text
  return {
    id: uid(type.slice(0, 2)),
    type,
    position,
    data: { title: meta.label, status: 'idle', ...extra },
  }
}

// ==================== 页面入口 ====================

export default function CanvasDetail({ canvasId, onNavigate }) {
  return (
    <ReactFlowProvider>
      <CanvasFlow canvasId={canvasId} onNavigate={onNavigate} />
    </ReactFlowProvider>
  )
}

function CanvasFlow({ canvasId, onNavigate }) {
  const [canvas, setCanvas] = useState(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState(null)
  const [saving, setSaving] = useState(false)
  const [dirty, setDirty] = useState(false)
  const [rules, setRules] = useState(EDGE_RULES)
  const [running, setRunning] = useState({})       // nodeId -> true
  const [selected, setSelected] = useState(null)   // 对话面板目标节点 id
  const [createMenu, setCreateMenu] = useState(null) // {flow:{x,y}, screen:{x,y}}
  const [chatBusy, setChatBusy] = useState(false)
  const [assets, setAssets] = useState(null)
  const [assetPicker, setAssetPicker] = useState(null)

  const [nodes, setNodes, onNodesChange] = useNodesState([])
  const [edges, setEdges, onEdgesChange] = useEdgesState([])
  // cast 上游集合在组件内实时计算，经节点 data 注入（模块级 ACTIONS 不触发重渲染）
  const castUpstream = useMemo(
    () => new Set(edges.filter((e) => nodes.find((n) => n.id === e.source)?.type === 'cast').map((e) => e.target)),
    [nodes, edges]
  )
  const nodesWithCast = useMemo(() => {
    const nodeType = new Map(nodes.map((n) => [n.id, n.type]))
    const counts = {}
    for (const e of edges) {
      const c = counts[e.target] || (counts[e.target] = { upstreamCount: 0, upstreamVideoCount: 0 })
      c.upstreamCount++
      if (nodeType.get(e.source) === 'video') c.upstreamVideoCount++
    }
    return nodes.map((n) => {
      const c = counts[n.id] || { upstreamCount: 0, upstreamVideoCount: 0 }
      const cast = castUpstream.has(n.id)
      if (n.data?.castUpstream === cast && n.data?.upstreamVideoCount === c.upstreamVideoCount) return n
      return { ...n, data: { ...(n.data || {}), castUpstream: cast, ...c } }
    })
  }, [nodes, edges, castUpstream])
  const { screenToFlowPosition, fitView, getNodes } = useReactFlow()

  const remoteApply = useRef(false)   // 正在用后端返回的图覆盖本地 → 不标脏
  const saveTimer = useRef(null)
  const stateRef = useRef({ nodes, edges })
  stateRef.current = { nodes, edges }

  // ---------- 图 ↔ 后端 ----------

  const graphFrom = useCallback((ns, es) => ({
    version: 3,
    kind: 'nodeGraph',
    nodes: ns.map((n) => ({
      id: n.id, type: n.type, position: n.position,
      data: n.data || {},
      ...(n.outputs ? { outputs: n.outputs } : n.data?.outputs ? { outputs: n.data.outputs } : {}),
      ...(n.error ? { error: n.error } : {}),
    })),
    edges: es.map((e) => ({
      id: e.id, source: e.source, target: e.target,
      sourceHandle: e.sourceHandle || null, targetHandle: e.targetHandle || null,
    })),
  }), [])

  /** 后端图 → React Flow 状态（outputs 同步塞进 data，节点卡片直接读 data.outputs 更省事） */
  const applyGraph = useCallback((g) => {
    if (!g) return
    remoteApply.current = true
    const ns = (g.nodes || []).map((n) => ({
      id: n.id,
      type: n.type,
      position: n.position || { x: 0, y: 0 },
      data: { ...(n.data || {}), outputs: n.outputs || (n.data || {}).outputs || undefined },
      outputs: n.outputs || (n.data || {}).outputs || undefined,
      error: n.error,
    }))
    const es = (g.edges || []).map((e) => decorateEdge({
      id: e.id, source: e.source, target: e.target,
      sourceHandle: e.sourceHandle, targetHandle: e.targetHandle,
    }, ns))
    setNodes(ns)
    setEdges(es)
    setTimeout(() => { remoteApply.current = false }, 0)
  }, [setNodes, setEdges])

  const load = useCallback(async (keepViewport) => {
    setLoading(true); setError(null)
    try {
      const res = await axios.get(`/api/canvas-projects/${canvasId}/graph`, { timeout: 30000 })
      setCanvas(res.data.canvas)
      applyGraph(res.data.graph)
      if (res.data.migrated) setNotice('这是旧卡片流画布，已自动转成等价的节点图（保存后落库）')
      if (!keepViewport) setTimeout(() => fitView({ padding: 0.18, duration: 300 }), 60)
    } catch (e) {
      setError('读取画布失败：' + (e.response?.data?.error || e.message))
    } finally {
      setLoading(false)
    }
  }, [canvasId, applyGraph, fitView])

  useEffect(() => { if (canvasId) load() }, [canvasId, load])

  // 连线约束表：后端为准，失败就用内置兜底
  useEffect(() => {
    axios.get('/api/canvas-projects/schema', { timeout: 15000 })
      .then((r) => { if (Array.isArray(r.data?.edgeRules) && r.data.edgeRules.length) setRules(r.data.edgeRules) })
      .catch(() => {})
  }, [])

  const persist = useCallback(async (quiet) => {
    if (!canvasId) return false
    setSaving(true)
    try {
      // 合并式保存：先取后端最新图，把本地缺失的运行产物（outputs）补回来，避免旧页面覆盖新产物
      let nodesToSave = stateRef.current.nodes
      try {
        const latest = await axios.get(`/api/canvas-projects/${canvasId}/graph`, { timeout: 15000 })
        const remote = latest.data?.graph || latest.data
        const remoteNodes = Array.isArray(remote?.nodes) ? remote.nodes : []
        const remoteById = new Map(remoteNodes.map((n) => [n.id, n]))
        nodesToSave = nodesToSave.map((n) => {
          const r = remoteById.get(n.id)
          if (!r) return n
          const rOut = r.outputs || r.data?.outputs
          const lOut = n.outputs || n.data?.outputs
          if (!lOut && rOut) {
            return { ...n, outputs: rOut, data: { ...(n.data || {}), outputs: rOut, status: r.data?.status || n.data?.status } }
          }
          return n
        })
      } catch (e) { /* 后端不可达时退回本地保存 */ }
      const res = await axios.put(`/api/canvas-projects/${canvasId}/graph`,
        { graph: graphFrom(nodesToSave, stateRef.current.edges) }, { timeout: 60000 })
      if (res.data?.canvas) setCanvas(res.data.canvas)
      setDirty(false)
      if (!quiet) setNotice('已保存')
      return true
    } catch (e) {
      setError('保存失败：' + (e.response?.data?.error || e.message))
      return false
    } finally {
      setSaving(false)
    }
  }, [canvasId, graphFrom])

  // 拖动/编辑后 1.6s 自动落库（画布类工具靠手动保存很容易丢）
  useEffect(() => {
    if (!dirty || remoteApply.current) return
    clearTimeout(saveTimer.current)
    saveTimer.current = setTimeout(() => persist(true), 1600)
    return () => clearTimeout(saveTimer.current)
  }, [dirty, persist])

  useEffect(() => () => clearTimeout(saveTimer.current), [])

  // ---------- 变更入口 ----------

  const markDirty = () => { if (!remoteApply.current) setDirty(true) }

  const patchNode = useCallback((id, patch, opts) => {
    setNodes((ns) => ns.map((n) => (n.id === id
      ? {
          ...n,
          data: { ...n.data, ...patch },
          ...(opts?.outputs !== undefined ? { outputs: opts.outputs, data: { ...n.data, ...patch, outputs: opts.outputs } } : {}),
        }
      : n)))
    if (!opts?.quiet) markDirty()
  }, [setNodes])

  const patchNodeData = useCallback((id, data) => {
    setNodes((ns) => ns.map((n) => (n.id === id ? { ...n, data } : n)))
    markDirty()
  }, [setNodes])

  // ---------- 连线校验（类型约束） ----------

  const nodeTypeOf = useCallback((id) => getNodes().find((n) => n.id === id)?.type, [getNodes])

  const connectionError = useCallback((conn) => {
    const st = nodeTypeOf(conn.source)
    const tt = nodeTypeOf(conn.target)
    if (!st || !tt) return '连线端点节点不存在'
    if (conn.source === conn.target) return '不允许自环：节点不能连到自己'
    const sh = conn.sourceHandle || (OUTPUT_HANDLES[st] || ['out'])[0]
    const th = conn.targetHandle || (INPUT_HANDLES[tt] || ['in'])[0]
    const ok = rules.some((r) => r.sourceType === st && r.targetType === tt
      && r.sourceHandle === sh && r.targetHandle === th)
    if (!ok) {
      const allow = rules.filter((r) => r.sourceType === st)
        .map((r) => `${r.targetType}[${r.targetHandle}]`)
      return `类型不匹配：${NODE_META[st]?.label || st}[${sh}] 不能连到 ${NODE_META[tt]?.label || tt}[${th}]`
        + (allow.length ? `（${NODE_META[st]?.label || st} 只能连 ${[...new Set(allow)].join(' / ')}）` : '（该输出没有合法下游）')
    }
    const dup = stateRef.current.edges.some((e) => e.source === conn.source && e.target === conn.target
      && (e.sourceHandle || sh) === sh && (e.targetHandle || th) === th)
    if (dup) return '重复连线：这条已经存在了'
    if (wouldCycle(stateRef.current.edges, conn.source, conn.target)) return '会形成环：画布只接受单向数据流'
    return null
  }, [nodeTypeOf, rules])

  const isValidConnection = useCallback((conn) => !connectionError(conn), [connectionError])

  const onConnect = useCallback((conn) => {
    const err = connectionError(conn)
    if (err) { setError('拒绝连线：' + err); return }
    setError(null)
    const id = uid('e')
    const base = { ...conn, id }
    const st = nodeTypeOf(conn.source)
    setEdges((es) => addEdge(decorateEdge(base, null, st), es))
    markDirty()
    setNotice('已连线：' + (HANDLE_LABEL[conn.sourceHandle] || conn.sourceHandle)
      + ' → ' + (HANDLE_LABEL[conn.targetHandle] || conn.targetHandle))
  }, [connectionError, nodeTypeOf, setEdges])

  const onEdgesDelete = useCallback((del) => {
    if (del?.length) { markDirty(); setNotice(`已删除 ${del.length} 条连线`) }
  }, [])

  const onNodesDelete = useCallback((del) => {
    if (!del?.length) return
    markDirty()
    setNotice(`已删除 ${del.length} 个节点（相关连线同步删除）`)
    setSelected((s) => (del.some((d) => d.id === s) ? null : s))
  }, [])

  // ---------- 节点动作（后端执行） ----------

  const runNode = useCallback(async (node, { chain = false, patch } = {}) => {
    const id = node.id
    setRunning((r) => ({ ...r, [id]: true }))
    setError(null)
    patchNode(id, { status: 'running' }, { quiet: true })
    try {
      const body = patch ? { data: patch } : {}
      const res = await axios.post(
        `/api/canvas-projects/${canvasId}/nodes/${id}/${chain ? 'run-chain' : 'run'}`,
        body, { timeout: 960000 })
      const results = res.data?.results || []
      const mine = results.find((r) => r.nodeId === id) || results[0]
      if (res.data?.graph) applyGraph(res.data.graph)
      if (mine && !mine.ok) {
        setError(`节点执行失败：${mine.error || '未知错误'}`)
        setNotice(null)
      } else {
        const out = mine?.outputs || {}
        setNotice(chain
          ? `链路执行完成（${results.length} 个节点，${Math.round((res.data?.elapsedMs || 0) / 100) / 10}s）`
          : describeOutputs(node.type, out))
        if (res.data?.canvas) setCanvas(res.data.canvas)
        setTimeout(() => persist(true), 200)
      }
      return results
    } catch (e) {
      const msg = e.response?.data?.error || e.message
      setError('执行失败：' + msg)
      patchNode(id, { status: 'failed' }, { quiet: true })
      return null
    } finally {
      setRunning((r) => ({ ...r, [id]: false }))
    }
  }, [canvasId, patchNode, applyGraph, persist])

  // ---------- 右侧对话面板 ----------

  const sendChat = useCallback(async (instruction) => {
    if (!selected || !instruction.trim()) return
    setChatBusy(true); setError(null)
    try {
      const res = await axios.post(`/api/canvas-projects/${canvasId}/chat`,
        { nodeId: selected, instruction: instruction.trim() }, { timeout: 600000 })
      return res.data
    } catch (e) {
      setError('对话失败：' + (e.response?.data?.error || e.message))
      return { ok: false, error: e.response?.data?.error || e.message }
    } finally {
      setChatBusy(false)
    }
  }, [canvasId, selected])

  const applySuggestion = useCallback((nodeId, kind, payload) => {
    const node = getNodes().find((n) => n.id === nodeId)
    if (!node) return
    if (kind === 'shots' && payload?.shots?.length) {
      patchNode(nodeId, { status: 'done', note: payload.shots.length + ' 镜' }, { outputs: { shots: payload.shots } })
      setNotice(`分镜已回填：${payload.shots.length} 镜`)
      return
    }
    if (kind === 'story') { patchNode(nodeId, { story: payload }); setNotice('剧情已应用到节点'); return }
    if (kind === 'prompt') { patchNode(nodeId, { prompt: payload }); setNotice('提示词已应用到节点'); return }
    if (kind === 'brief') { patchNode(nodeId, { brief: payload }); setNotice('补充要求已写入节点，下次「生成分镜」会带上'); return }
    patchNode(nodeId, { content: payload })
    setNotice('已应用到节点')
  }, [getNodes, patchNode])

  // ---------- 新建节点 ----------

  const addNode = useCallback((type, flowPos, extra) => {
    const n = newNode(type, flowPos, extra)
    setNodes((ns) => [...ns, n])
    markDirty()
    setSelected(n.id)
    setCreateMenu(null)
    return n
  }, [setNodes])

  const onPaneDoubleClick = useCallback((evt) => {
    const flow = screenToFlowPosition({ x: evt.clientX, y: evt.clientY })
    setCreateMenu({ flow, screen: { x: evt.clientX, y: evt.clientY } })
  }, [screenToFlowPosition])

  const deleteNode = useCallback((id) => {
    setNodes((ns) => ns.filter((n) => n.id !== id))
    setEdges((es) => es.filter((e) => e.source !== id && e.target !== id))
    setSelected((s) => (s === id ? null : s))
    markDirty()
  }, [setNodes, setEdges])

  const openLightbox = useCallback((url) => {
    if (!url) return
    window.open(url, '_blank')
  }, [])

  // ---------- 派生统计 ----------

  const stats = useMemo(() => {
    const byType = {}
    let shots = 0, duration = 0, videos = 0, film = ''
    for (const n of nodes) {
      byType[n.type] = (byType[n.type] || 0) + 1
      const outs = n.data?.outputs
      if (n.type === 'storyboard' || n.type === 'director') {
        const list = outs?.shots || []
        shots += list.length
        duration += list.reduce((s, x) => s + (Number(x.duration) || 0), 0)
      }
      if (n.type === 'video' && outs?.url) videos++
      if (n.type === 'render' && outs?.url) film = outs.url
    }
    return { byType, shots, duration, videos, film, count: nodes.length }
  }, [nodes])

  const castLedger = useMemo(() => {
    const characters = [], scenes = [], seen = new Set()
    for (const n of nodes) {
      if (n.type !== 'cast') continue
      for (const c of n.data?.characters || []) {
        const k = c.id || c.name
        if (k && !seen.has('ch' + k)) { seen.add('ch' + k); characters.push({ ...c, nodeId: n.id }) }
      }
      for (const s of n.data?.scenes || []) {
        const k = s.id || s.name
        if (k && !seen.has('sc' + k)) { seen.add('sc' + k); scenes.push({ ...s, nodeId: n.id }) }
      }
    }
    return { characters, scenes }
  }, [nodes])

  if (loading) {
    return (
      <div className="h-screen pt-16 bg-bg-page flex items-center justify-center gap-2 text-text-secondary text-sm">
        <Loader2 className="w-4 h-4 animate-spin" /> 加载节点画布…
      </div>
    )
  }

  if (!canvas) {
    return (
      <div className="h-screen pt-16 bg-bg-page flex items-center justify-center">
        <div className="text-center">
          <AlertTriangle className="w-8 h-8 text-amber-400 mx-auto mb-3" />
          <p className="text-sm text-text-secondary mb-4">{error || '画布不存在'}</p>
          <button onClick={() => onNavigate('canvas')}
            className="px-3 py-1.5 rounded-md text-xs bg-bg-surface text-text-secondary border border-border-default flex items-center gap-1.5 mx-auto">
            <ArrowLeft className="w-3.5 h-3.5" /> 返回画布列表
          </button>
        </div>
      </div>
    )
  }

  const selectedNode = nodes.find((n) => n.id === selected) || null

  // 节点卡片上下文（渲染期注入：节点子组件在渲染时读取 ACTIONS）
  setActions({
    runNode,
    patchNode,
    deleteNode,
    running,
    nodes,
    edges,
    openLightbox,
    notice: setNotice,
    openAssets: () => { loadAssets(); setAssetPicker({ kind: 'character', nodeId: selected }) },
    // 预先算好「有 cast 上游」的节点集合（节点子组件渲染时读不到最新 edges 的兜底）
    castUpstream: new Set(edges
      .filter((e) => nodes.find((n) => n.id === e.source)?.type === 'cast')
      .map((e) => e.target)),
  })

  return (
    <div className="h-screen pt-16 bg-bg-page flex flex-col overflow-hidden">
      {/* ============ 顶部条 ============ */}
      <div className="shrink-0 px-4 py-2 border-b border-border-default bg-bg-elevated/70 flex items-center gap-3 flex-wrap">
        <button onClick={() => onNavigate('canvas')}
          className="text-xs text-text-secondary hover:text-text-primary flex items-center gap-1">
          <ArrowLeft className="w-3.5 h-3.5" /> 画布列表
        </button>
        <input value={canvas.title}
          onChange={(e) => { setCanvas({ ...canvas, title: e.target.value }); markDirty() }}
          className="text-sm font-semibold text-text-primary bg-transparent border-b border-transparent focus:border-border-active outline-none min-w-0 w-52" />
        <span className="text-[11px] text-text-secondary flex items-center gap-2 flex-wrap">
          <span className="px-1.5 py-0.5 rounded bg-bg-surface border border-border-default">{SOURCE_LABEL[canvas.source] || canvas.source}</span>
          <span>{stats.count} 节点 · {stats.shots} 镜 · {stats.duration}s</span>
          {stats.film && (
            <a href={stats.film} target="_blank" rel="noreferrer" className="text-cyan-300 flex items-center gap-0.5">
              <Play className="w-3 h-3" /> 成片就绪
            </a>
          )}
          <span className="text-text-muted">#{canvas.id}</span>
          {dirty && <span className="text-amber-400">● 未保存</span>}
          {saving && <span className="text-text-muted">保存中…</span>}
        </span>

        <div className="ml-auto flex items-center gap-1.5">
          <ToolbarButton onClick={() => fitView({ padding: 0.18, duration: 250 })} title="适配视图">
            <Maximize className="w-3.5 h-3.5" /> fit
          </ToolbarButton>
          <ToolbarButton onClick={() => setCreateMenu({ flow: screenToFlowPosition({ x: window.innerWidth / 2, y: window.innerHeight / 2 }), screen: null })} title="新建节点">
            <Plus className="w-3.5 h-3.5" /> 节点
          </ToolbarButton>
          <ToolbarButton onClick={() => load(true)} title="重新读取">
            <RefreshCw className="w-3.5 h-3.5" />
          </ToolbarButton>
          <button onClick={() => persist(false)} disabled={saving}
            className="px-2.5 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5 disabled:opacity-50">
            <Save className="w-3.5 h-3.5" /> 保存
          </button>
        </div>
      </div>

      {(error || notice) && (
        <div className="shrink-0 px-4 py-1.5 space-y-1">
          {error && (
            <div className="px-3 py-1.5 rounded-md bg-red-500/10 border border-red-500/30 text-xs text-red-400 flex items-start gap-1.5">
              <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span className="flex-1">{error}</span>
              <button onClick={() => setError(null)} className="text-red-400/70 hover:text-red-300"><X className="w-3.5 h-3.5" /></button>
            </div>
          )}
          {notice && (
            <div className="px-3 py-1.5 rounded-md bg-emerald-500/10 border border-emerald-500/30 text-xs text-emerald-400 flex items-start gap-1.5">
              <Check className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span className="flex-1">{notice}</span>
              <button onClick={() => setNotice(null)} className="text-emerald-400/70 hover:text-emerald-300"><X className="w-3.5 h-3.5" /></button>
            </div>
          )}
        </div>
      )}

      {/* ============ 画布 + 右侧对话面板 ============ */}
      <div className="flex-1 min-h-0 relative">
        <div className="absolute inset-0"
          onDoubleClick={(e) => {
            // v13 无 onPaneDoubleClick prop：在包装层拦截空白画布双击
            if (e.target.closest && e.target.closest('.react-flow__pane')) onPaneDoubleClick(e)
          }}>
          <ReactFlow
            nodes={nodesWithCast}
            edges={edges}
            onNodesChange={onNodesChange}
            onEdgesChange={onEdgesChange}
            onNodeDragStop={markDirty}
            onConnect={onConnect}
            isValidConnection={isValidConnection}
            onEdgesDelete={onEdgesDelete}
            onNodesDelete={onNodesDelete}
            onNodeClick={(_, n) => setSelected(n.id)}
            onPaneClick={() => { setSelected(null); setCreateMenu(null) }}
            nodeTypes={NODE_COMPONENTS}
            defaultEdgeOptions={{ type: 'smoothstep', animated: false }}
            deleteKeyCode={['Delete', 'Backspace']}
            snapToGrid
            snapGrid={[16, 16]}
            minZoom={0.15}
            maxZoom={2.5}
            zoomOnDoubleClick={false}
            proOptions={{ hideAttribution: true }}
            className="canvas-v2-flow"
          >
            <Background variant={BackgroundVariant.Dots} gap={20} size={1.6} color="rgba(99,102,241,0.22)" />
            <Controls showInteractive={false} position="bottom-left" />
            <MiniMap
              pannable zoomable
              position="bottom-right"
              maskColor="rgba(10,10,15,0.7)"
              nodeColor={(n) => NODE_META[n.type]?.color || '#6366f1'}
              style={{ background: '#111118', border: '1px solid rgba(99,102,241,0.12)', borderRadius: 8 }}
            />
            <ZoomBadge />
          </ReactFlow>
        </div>

        {createMenu && (
          <NodeCreateMenu
            at={createMenu}
            onClose={() => setCreateMenu(null)}
            onPick={(t) => {
              const p = createMenu.flow
              addNode(t, { x: Math.round(p.x / 16) * 16, y: Math.round(p.y / 16) * 16 })
            }} />
        )}

        {/* 空画布引导 */}
        {nodes.length === 0 && (
          <div className="absolute inset-0 flex items-center justify-center pointer-events-none">
            <div className="text-center max-w-sm pointer-events-auto">
              <Clapperboard className="w-9 h-9 text-text-muted mx-auto mb-3" />
              <p className="text-sm text-text-secondary mb-1">空白节点画布</p>
              <p className="text-xs text-text-muted mb-4 leading-relaxed">
                双击画布任意位置新建节点，或从下面起步：<br />剧情(text) → 分镜(storyboard) → 帧图(keyframe) → 视频(video) → 成片(render)，
                资产(cast) 连进帧图/视频自动注入参考图。
              </p>
              <div className="flex items-center justify-center gap-2">
                <button onClick={() => addNode('text', { x: 0, y: 0 }, { story: '' })}
                  className="px-3 py-1.5 rounded-md text-xs bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1.5">
                  <Type className="w-3.5 h-3.5" /> 剧情节点
                </button>
                <button onClick={() => addNode('cast', { x: 340, y: 0 }, { characters: [], scenes: [] })}
                  className="px-3 py-1.5 rounded-md text-xs bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1.5">
                  <Users className="w-3.5 h-3.5" /> 资产节点
                </button>
              </div>
            </div>
          </div>
        )}

        {selectedNode && (
          <ChatPanel
            node={selectedNode}
            nodes={nodes}
            edges={edges}
            busy={chatBusy}
            onClose={() => setSelected(null)}
            onSend={sendChat}
            onApply={applySuggestion}
            onRun={(chain) => runNode(selectedNode, { chain })}
            onPatch={(patch) => patchNode(selectedNode.id, patch)}
            onOpenAssets={() => { loadAssets(); setAssetPicker({ kind: 'character', nodeId: selectedNode.id }) }} />
        )}

        {assetPicker && (
          <AssetPickerModal
            kind={assetPicker.kind}
            assets={assets}
            loading={!assets}
            onClose={() => setAssetPicker(null)}
            onPick={(item) => {
              const nodeId = assetPicker.nodeId || nodes.find((n) => n.type === 'cast')?.id
                || addNode('cast', screenToFlowPosition({ x: window.innerWidth / 2, y: window.innerHeight / 2 }), { characters: [], scenes: [] }).id
              const node = nodes.find((n) => n.id === nodeId)
              const data = node?.data || { characters: [], scenes: [] }
              if (assetPicker.kind === 'character') {
                const id = nextCastId('CH', data.characters || [])
                patchNodeData(nodeId, { ...data, characters: [...(data.characters || []), { id, name: item.name, identity: item.identity || '', cardUrl: item.url || '', locked: false }] })
              } else {
                const id = nextCastId('SC', data.scenes || [])
                patchNodeData(nodeId, { ...data, scenes: [...(data.scenes || []), { id, name: item.name, anchor: item.anchor || '', lighting: item.lighting || '', anchorUrl: item.url || '', locked: false }] })
              }
              setAssetPicker(null)
              setNotice(`已从资产库加入${assetPicker.kind === 'character' ? '角色' : '场景'}：${item.name}`)
            }} />
        )}
      </div>
    </div>
  )

  function loadAssets() {
    if (assets) return
    axios.get('/api/projects', { timeout: 30000 })
      .then((res) => {
        const chars = [], scenes = []
        for (const p of res.data || []) {
          for (const key of ['libraryData', 'assetsData']) {
            if (!p[key]) continue
            let obj
            try { obj = typeof p[key] === 'string' ? JSON.parse(p[key]) : p[key] } catch (_) { continue }
            for (const c of obj.characters || obj.character || []) {
              if (!c?.name) continue
              const feat = c.keyFeatures
              chars.push({
                name: c.name,
                url: c.imageUrl || c.cardUrl || c.url || '',
                identity: c.identity || (Array.isArray(feat) ? feat.join('，') : feat) || '',
                from: p.name,
              })
            }
            for (const s of obj.scenes || obj.scene || []) {
              if (!s?.name) continue
              scenes.push({
                name: s.name,
                url: s.imageUrl || s.anchorUrl || s.url || '',
                anchor: s.anchor || s.description || '',
                lighting: s.lighting || '',
                from: p.name,
              })
            }
          }
        }
        setAssets({ characters: dedupeByName(chars), scenes: dedupeByName(scenes) })
      })
      .catch(() => setAssets({ characters: [], scenes: [] }))
  }
}

// ==================== 工具函数 ====================

function dedupeByName(list) {
  const seen = new Set(), out = []
  for (const x of list) { if (seen.has(x.name)) continue; seen.add(x.name); out.push(x) }
  return out
}

function nextCastId(prefix, list) {
  const have = new Set((list || []).map((x) => x.id))
  let n = 1
  while (have.has(`${prefix}${String(n).padStart(2, '0')}`)) n++
  return `${prefix}${String(n).padStart(2, '0')}`
}

/** 反向可达 = 成环 */
function wouldCycle(edges, source, target) {
  const adj = {}
  for (const e of edges) { (adj[e.source] = adj[e.source] || []).push(e.target) }
  const stack = [target]
  const seen = new Set()
  while (stack.length) {
    const cur = stack.pop()
    if (cur === source) return true
    if (seen.has(cur)) continue
    seen.add(cur)
    for (const nx of adj[cur] || []) stack.push(nx)
  }
  return false
}

/** 连线按 source 节点类型着色 */
function decorateEdge(e, nodes, sourceType) {
  const st = sourceType
    || (nodes || []).find((n) => n.id === e.source)?.type
    || (nodes || []).find((n) => n.id === e.source)?.data?.__type
  const color = NODE_META[st]?.color || '#6366f1'
  return {
    ...e,
    type: 'smoothstep',
    style: { stroke: color, strokeWidth: 1.8 },
    markerEnd: { type: MarkerType.ArrowClosed, width: 16, height: 16, color },
  }
}

function describeOutputs(type, out) {
  if (!out) return '节点执行完成'
  switch (type) {
    case 'storyboard':
    case 'director':
      return `分镜已生成：${(out.shots || []).length} 镜 / ${out.totalDuration || 0}s`
        + (out.issues?.length ? `（质检提示 ${out.issues.length} 条）` : '')
    case 'keyframe':
      return `首帧已生成${out.refImages?.length ? `（注入 ${out.refImages.length} 张 cast 参考图）` : ''}`
    case 'video':
      return `视频已生成：${out.url || ''}`
    case 'render':
      return `拼接完成：${out.clips || 0} 段 / 实际 ${out.actualDuration || '?'}s`
        + (out.durationMatch === false ? '（与预期时长不符，检查上游片段）' : '')
    case 'cast':
      return `台账校验：${(out.characters || []).length} 角色 / ${(out.scenes || []).length} 场景`
        + (out.missingImages?.length ? `，缺图 ${out.missingImages.length} 项` : '')
    default:
      return '节点执行完成'
  }
}

function ToolbarButton({ onClick, title, children }) {
  return (
    <button onClick={onClick} title={title}
      className="px-2 py-1.5 rounded-md text-xs bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
      {children}
    </button>
  )
}

/** 缩放百分比（右下角，小地图上方） */
function ZoomBadge() {
  const { x, y, zoom } = useViewport()
  const { setViewport } = useReactFlow()
  const pct = Math.round(zoom * 100)
  const step = (d) => setViewport({ x, y, zoom: Math.min(2.5, Math.max(0.15, zoom + d)) }, { duration: 160 })
  return (
    <div className="react-flow__panel top-2 left-2 flex items-center gap-1">
      <button onClick={() => step(-0.15)} title="缩小 (Ctrl -)"
        className="w-6 h-6 rounded bg-bg-elevated/90 border border-border-default text-text-secondary hover:text-text-primary flex items-center justify-center">
        <ZoomOut className="w-3.5 h-3.5" />
      </button>
      <span className="px-1.5 text-[11px] font-mono text-text-secondary bg-bg-elevated/90 border border-border-default rounded">{pct}%</span>
      <button onClick={() => step(0.15)} title="放大 (Ctrl +)"
        className="w-6 h-6 rounded bg-bg-elevated/90 border border-border-default text-text-secondary hover:text-text-primary flex items-center justify-center">
        <ZoomIn className="w-3.5 h-3.5" />
      </button>
    </div>
  )
}

/** 双击空白 = 节点新建菜单 */
function NodeCreateMenu({ at, onClose, onPick }) {
  const types = ['text', 'storyboard', 'cast', 'keyframe', 'video', 'render']
  const style = at.screen
    ? { position: 'fixed', left: Math.min(at.screen.x, window.innerWidth - 260), top: Math.min(at.screen.y, window.innerHeight - 300), zIndex: 50 }
    : { position: 'absolute', left: '50%', top: '30%', transform: 'translateX(-50%)', zIndex: 50 }
  return (
    <>
      <div className="fixed inset-0 z-40" onClick={onClose} />
      <div style={style} className="w-60 rounded-lg bg-bg-surface border border-border-default shadow-lg p-2">
        <div className="text-[11px] text-text-muted px-1.5 pb-1.5 flex items-center justify-between">
          <span>在此处新建节点</span>
          <button onClick={onClose} className="hover:text-text-primary"><X className="w-3.5 h-3.5" /></button>
        </div>
        <div className="space-y-1">
          {types.map((t) => {
            const M = NODE_META[t]
            const Icon = M.icon
            return (
              <button key={t} onClick={() => onPick(t)}
                className="w-full text-left px-2 py-1.5 rounded-md hover:bg-bg-surface-hover flex items-start gap-2">
                <span className="w-6 h-6 rounded shrink-0 flex items-center justify-center"
                  style={{ background: M.color + '22', color: M.color }}>
                  <Icon className="w-3.5 h-3.5" />
                </span>
                <span className="min-w-0">
                  <span className="block text-xs text-text-primary">{M.label} <span className="font-mono text-[10px] text-text-muted">{t}</span></span>
                  <span className="block text-[10px] text-text-muted leading-snug">{M.hint}</span>
                </span>
              </button>
            )
          })}
        </div>
      </div>
    </>
  )
}

// ==================== 节点卡片 ====================

/** 通用外壳：标题 + 状态徽标 + 内容摘要 + 输出预览 + 快捷动作 + 按类型着色的手柄 */
function NodeShell({ id, type, data, selected, children, onAction, onRunChain, onDelete, running, handles }) {
  const meta = NODE_META[type] || NODE_META.text
  const Icon = meta.icon
  const status = STATUS_META[data?.status] || STATUS_META.idle
  const ins = handles?.inputs ?? INPUT_HANDLES[type] ?? []
  const outs = handles?.outputs ?? OUTPUT_HANDLES[type] ?? []
  return (
    <div className={`rounded-lg border bg-bg-surface shadow-md transition-shadow w-[268px] ${
      selected ? 'border-border-active shadow-glow' : 'border-border-default'}`}
      style={{ borderLeft: `3px solid ${meta.color}` }}>
      {ins.map((h, i) => (
        <Handle key={h} id={h} type="target" position={Position.Left}
          title={`${meta.label} ← ${HANDLE_LABEL[h] || h}`}
          style={{ background: '#111118', border: `1.5px solid ${meta.color}`, width: 9, height: 9, left: -6, top: 26 + i * 18 }} />
      ))}
      {outs.map((h, i) => (
        <Handle key={h} id={h} type="source" position={Position.Right}
          title={`${HANDLE_LABEL[h] || h} →`}
          style={{ background: meta.color, border: '1.5px solid #111118', width: 9, height: 9, right: -6, top: 26 + i * 18 }} />
      ))}

      <div className="flex items-center gap-1.5 px-2.5 pt-2">
        <span className="w-5 h-5 rounded flex items-center justify-center shrink-0"
          style={{ background: meta.color + '22', color: meta.color }}>
          <Icon className="w-3 h-3" />
        </span>
        <span className="text-xs font-medium text-text-primary truncate flex-1 min-w-0">{data?.title || meta.label}</span>
        <span className={`px-1 py-0.5 rounded text-[9px] border shrink-0 ${status.cls}`}>
          {running && data?.status !== 'running' ? '执行中' : status.label}
        </span>
      </div>

      <div className="px-2.5 py-1.5 space-y-1.5">
        {children}
        {data?.outputs?.wiringSheet?.length > 0 && (
          <p className="text-[9px] text-text-muted leading-snug line-clamp-2" title={data.outputs.wiringSheet.join('；')}>
            接线单 {data.outputs.wiringSheet.length} 条
          </p>
        )}
      </div>

      {data?.error?.message && (
        <div className="mx-2.5 mb-1.5 px-1.5 py-1 rounded bg-red-500/10 border border-red-500/30 text-[10px] text-red-400 leading-snug">
          {data.error.message}
        </div>
      )}

      <div className="flex items-center gap-1 px-2 py-1.5 border-t border-border-default">
        <button onClick={onAction} disabled={running}
          title={meta.action}
          className="flex-1 px-1.5 py-1 rounded text-[10px] bg-primary text-white hover:opacity-90 flex items-center justify-center gap-1 disabled:opacity-50">
          {running ? <Loader2 className="w-3 h-3 animate-spin" /> : <Wand2 className="w-3 h-3" />}
          {meta.action}
        </button>
        {onRunChain && (
          <button onClick={onRunChain} disabled={running} title="从这里执行整条链"
            className="px-1.5 py-1 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-40">
            跑链
          </button>
        )}
        <button onClick={onDelete} title="删除节点（相关连线同步删除）"
          className="px-1.5 py-1 rounded text-[10px] text-text-muted hover:text-red-400">
          <Trash2 className="w-3 h-3" />
        </button>
      </div>
    </div>
  )
}

/** 内容摘要（无编辑器的类型用） */
function Summary({ text, rows = 2, empty = '（空）' }) {
  return (
    <p className={`text-[11px] text-text-secondary leading-snug ${rows ? `line-clamp-${rows}` : ''}`}>
      {text || <span className="text-text-muted">{empty}</span>}
    </p>
  )
}

function Thumb({ url, kind, onOpen }) {
  if (!url) return null
  return (
    <button onClick={onOpen} className="block w-full rounded overflow-hidden border border-border-default bg-bg-elevated">
      {kind === 'video'
        ? <video src={url} className="w-full h-[92px] object-cover" muted preload="metadata" />
        : <img src={url} alt="" className="w-full h-[92px] object-cover" loading="lazy" />}
    </button>
  )
}

// ---- text ----
function TextNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  return (
    <NodeShell id={id} type="text" data={data} selected={selected} {...ctx}>
      <textarea rows={3} value={data.story || ''}
        placeholder="雨夜，少年在巷口看见墙上的钟倒着走…"
        onChange={(e) => ctx.onPatch({ story: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[11px] text-text-primary resize-none leading-snug" />
      {data.brief && <Summary text={'补充要求：' + data.brief} rows={1} />}
    </NodeShell>
  )
}

// ---- storyboard ----
function StoryboardNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = data.outputs?.shots || []
  return (
    <NodeShell id={id} type="storyboard" data={data} selected={selected} {...ctx}>
      <div className="flex items-center gap-1">
        <label className="text-[10px] text-text-muted flex items-center gap-0.5">
          时长
          <input type="number" min={4} max={120} value={data.duration ?? 20}
            onChange={(e) => ctx.onPatch({ duration: Number(e.target.value) || 20 })}
            className="w-11 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
        </label>
        <label className="text-[10px] text-text-muted flex items-center gap-0.5">
          镜数≤
          <input type="number" min={1} max={16} value={data.maxShots ?? 6}
            onChange={(e) => ctx.onPatch({ maxShots: Number(e.target.value) || 6 })}
            className="w-10 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
        </label>
        <input value={data.style || '写实电影感'} placeholder="风格"
          onChange={(e) => ctx.onPatch({ style: e.target.value })}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
      </div>
      {shots.length === 0
        ? <Summary text={data.brief ? '要求：' + data.brief : ''} rows={2} empty="未连接剧情时，在下方「补充要求」里直接写一句话剧情" />
        : (
          <div className="space-y-1 max-h-[168px] overflow-y-auto pr-0.5">
            {shots.map((s, i) => (
              <div key={s.id || i} className="rounded bg-bg-elevated border border-border-default px-1.5 py-1">
                <div className="flex items-center gap-1 text-[10px]">
                  <span className="font-mono text-text-muted">{i + 1}</span>
                  <span className="text-text-primary truncate flex-1">{s.name || s.id}</span>
                  <span className="text-text-muted">{s.shotType}</span>
                  <span className="text-primary">{s.duration}s</span>
                </div>
                <p className="text-[10px] text-text-secondary leading-snug line-clamp-2 mt-0.5">{s.prompt}</p>
                <div className="flex items-center gap-1 mt-0.5 flex-wrap">
                  {(s.castRefs || []).map((r) => (
                    <span key={r} className="px-1 rounded bg-blue-500/10 text-blue-300 text-[9px] flex items-center gap-0.5">
                      <User className="w-2.5 h-2.5" />{r}
                    </span>
                  ))}
                  {s.sceneRef && (
                    <span className="px-1 rounded bg-emerald-500/10 text-emerald-300 text-[9px] flex items-center gap-0.5">
                      <MapPin className="w-2.5 h-2.5" />{s.sceneRef}
                    </span>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      <input value={data.brief || ''} placeholder="补充要求（如：镜2 改成长镜头）"
        onChange={(e) => ctx.onPatch({ brief: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-secondary" />
    </NodeShell>
  )
}

// ---- cast ----
function CastNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const characters = data.characters || []
  const scenes = data.scenes || []
  const [open, setOpen] = useState(false)
  const set = (patch) => ctx.onPatch(patch)
  return (
    <NodeShell id={id} type="cast" data={data} selected={selected} {...ctx}
      handles={{ inputs: [], outputs: ['cast'] }}>
      <div className="flex items-center gap-1.5 flex-wrap">
        {characters.map((c) => (
          <span key={c.id} title={c.identity}
            className="px-1.5 py-0.5 rounded text-[10px] bg-blue-500/10 text-blue-300 border border-blue-500/30 flex items-center gap-1">
            <User className="w-3 h-3" />{c.id} {c.name}{!c.cardUrl && <span className="text-amber-400">无图</span>}
          </span>
        ))}
        {scenes.map((s) => (
          <span key={s.id} title={s.anchor}
            className="px-1.5 py-0.5 rounded text-[10px] bg-emerald-500/10 text-emerald-300 border border-emerald-500/30 flex items-center gap-1">
            <MapPin className="w-3 h-3" />{s.id} {s.name}{!s.anchorUrl && <span className="text-amber-400">无图</span>}
          </span>
        ))}
        {!characters.length && !scenes.length && (
          <p className="text-[10px] text-amber-400">台账为空 — 下游帧图/视频会被禁止裸生成</p>
        )}
      </div>
      <div className="flex items-center gap-1">
        <button onClick={() => setOpen((o) => !o)}
          className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
          <Pencil className="w-3 h-3" /> {open ? '收起编辑' : '编辑台账'}
        </button>
        <button onClick={() => ctx.onOpenAssets?.()}
          className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
          <Sparkles className="w-3 h-3" /> 资产库
        </button>
        <button onClick={() => set({ characters: [...characters, { id: nextCastId('CH', characters), name: '新角色', identity: '', cardUrl: '', locked: true }] })}
          className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
          <Plus className="w-3 h-3" />
        </button>
        <button onClick={() => set({ scenes: [...scenes, { id: nextCastId('SC', scenes), name: '新场景', anchor: '', lighting: '', anchorUrl: '', locked: true }] })}
          className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
          <MapPin className="w-3 h-3" />
        </button>
      </div>
      {open && (
        <div className="space-y-1.5 max-h-[220px] overflow-y-auto pr-0.5">
          {characters.map((c) => (
            <div key={c.id} className="rounded bg-bg-elevated border border-border-default p-1.5 space-y-1">
              <div className="flex items-center gap-1">
                <span className="font-mono text-[9px] text-text-muted">{c.id}</span>
                <input value={c.name || ''} placeholder="角色名"
                  onChange={(e) => set({ characters: characters.map((x) => (x.id === c.id ? { ...x, name: e.target.value } : x)) })}
                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-primary" />
                <button onClick={() => set({ characters: characters.filter((x) => x.id !== c.id) })}
                  className="text-text-muted hover:text-red-400"><Trash2 className="w-3 h-3" /></button>
              </div>
              <input value={c.identity || ''} placeholder="身份特征：黑发碎刘海/黑夹克/红瞳"
                onChange={(e) => set({ characters: characters.map((x) => (x.id === c.id ? { ...x, identity: e.target.value } : x)) })}
                className="w-full px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
              <div className="flex items-center gap-1">
                <Link2 className="w-3 h-3 text-text-muted shrink-0" />
                <input value={c.cardUrl || ''} placeholder="角色卡图 URL"
                  onChange={(e) => set({ characters: characters.map((x) => (x.id === c.id ? { ...x, cardUrl: e.target.value } : x)) })}
                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
              </div>
              {c.cardUrl && <img src={c.cardUrl} alt="" className="w-full h-14 object-cover rounded" loading="lazy" />}
            </div>
          ))}
          {scenes.map((s) => (
            <div key={s.id} className="rounded bg-bg-elevated border border-border-default p-1.5 space-y-1">
              <div className="flex items-center gap-1">
                <span className="font-mono text-[9px] text-text-muted">{s.id}</span>
                <input value={s.name || ''} placeholder="场景名"
                  onChange={(e) => set({ scenes: scenes.map((x) => (x.id === s.id ? { ...x, name: e.target.value } : x)) })}
                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-primary" />
                <button onClick={() => set({ scenes: scenes.filter((x) => x.id !== s.id) })}
                  className="text-text-muted hover:text-red-400"><Trash2 className="w-3 h-3" /></button>
              </div>
              <input value={s.anchor || ''} placeholder="锚点：固定物/光源/站位"
                onChange={(e) => set({ scenes: scenes.map((x) => (x.id === s.id ? { ...x, anchor: e.target.value } : x)) })}
                className="w-full px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
              <div className="flex items-center gap-1">
                <Link2 className="w-3 h-3 text-text-muted shrink-0" />
                <input value={s.anchorUrl || ''} placeholder="场景锚点图 URL"
                  onChange={(e) => set({ scenes: scenes.map((x) => (x.id === s.id ? { ...x, anchorUrl: e.target.value } : x)) })}
                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
              </div>
              {s.anchorUrl && <img src={s.anchorUrl} alt="" className="w-full h-14 object-cover rounded" loading="lazy" />}
            </div>
          ))}
        </div>
      )}
    </NodeShell>
  )
}

// ---- keyframe ----
function KeyframeNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = ctx.upstreamShots || []
  const url = data.outputs?.url
  return (
    <NodeShell id={id} type="keyframe" data={data} selected={selected} {...ctx}>
      <div className="flex items-center gap-1">
        <select value={data.clipId || ''} title="本镜（来自上游分镜节点）"
          onChange={(e) => {
            const shot = shots.find((s) => s.id === e.target.value)
            ctx.onPatch({ clipId: e.target.value, shotIndex: shot ? shots.indexOf(shot) + 1 : 0, ...(shot ? { prompt: shot.prompt || '' } : {}) })
          }}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary">
          <option value="">{shots.length ? '选择镜头…' : '无上游分镜（用下方提示词）'}</option>
          {shots.map((s, i) => <option key={s.id || i} value={s.id}>{i + 1}. {s.name || s.id}</option>)}
        </select>
        <select value={data.model || 'doubao'} title="生图模型"
          onChange={(e) => ctx.onPatch({ model: e.target.value })}
          className="w-[70px] px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-secondary">
          <option value="doubao">豆包</option>
          <option value="qwen">千问</option>
          <option value="magpie">星辰</option>
        </select>
      </div>
      <textarea rows={3} value={data.prompt || ''} placeholder="画面描述：主体/动作/场景/光线/运镜"
        onChange={(e) => ctx.onPatch({ prompt: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary resize-none leading-snug" />
      <Thumb url={url} kind="image" onOpen={ctx.onOpenLightbox} />
      {!ctx.hasCastEdge && <p className="text-[10px] text-amber-400">未连资产(cast) · 会被禁止裸生成</p>}
    </NodeShell>
  )
}

// ---- video ----
function VideoNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = ctx.upstreamShots || []
  const url = data.outputs?.url
  const firstFrame = data.outputs?.firstFrameUrl || data.firstFrameUrl || ctx.upstreamFirstFrame
  return (
    <NodeShell id={id} type="video" data={data} selected={selected} {...ctx}>
      <div className="flex items-center gap-1">
        <select value={data.clipId || ''}
          onChange={(e) => {
            const shot = shots.find((s) => s.id === e.target.value)
            ctx.onPatch({ clipId: e.target.value, shotIndex: shot ? shots.indexOf(shot) + 1 : 0, ...(shot ? { prompt: shot.prompt || '', duration: shot.duration } : {}) })
          }}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary">
          <option value="">{shots.length ? '选择镜头…' : '无上游分镜（用下方提示词）'}</option>
          {shots.map((s, i) => <option key={s.id || i} value={s.id}>{i + 1}. {s.name || s.id}</option>)}
        </select>
        <label className="text-[10px] text-text-muted flex items-center gap-0.5">
          <Clock className="w-3 h-3" />
          <input type="number" min={1} max={15} value={data.duration ?? 5}
            onChange={(e) => ctx.onPatch({ duration: Number(e.target.value) || 5 })}
            className="w-9 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
        </label>
        <select value={data.model || 'doubao'}
          onChange={(e) => ctx.onPatch({ model: e.target.value })}
          className="w-[62px] px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-secondary">
          <option value="doubao">豆包</option>
          <option value="qwen">千问</option>
        </select>
      </div>
      <textarea rows={2} value={data.prompt || ''} placeholder="视频提示词（含动作与运镜）"
        onChange={(e) => ctx.onPatch({ prompt: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary resize-none leading-snug" />
      {firstFrame && !url && (
        <div className="flex items-center gap-1 text-[10px] text-text-muted">
          <img src={firstFrame} alt="" className="w-10 h-7 object-cover rounded border border-border-default" />
          首帧已就绪（来自上游帧图）
        </div>
      )}
      <Thumb url={url} kind="video" onOpen={ctx.onOpenLightbox} />
      {!ctx.hasCastEdge && <p className="text-[10px] text-amber-400">未连资产(cast) · 会被禁止裸生成</p>}
    </NodeShell>
  )
}

// ---- render ----
function RenderNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const out = data.outputs || {}
  return (
    <NodeShell id={id} type="render" data={data} selected={selected} {...ctx}
      handles={{ inputs: ['clips'], outputs: [] }}>
      <Summary text={out.url ? `${out.clips || 0} 段 · 预期 ${out.expectedDuration ?? '?'}s / 实际 ${out.actualDuration ?? '?'}s` : ''}
        rows={2} empty="等待上游视频节点产出片段" />
      {out.url && (
        <div className="space-y-1">
          <Thumb url={out.url} kind="video" onOpen={ctx.onOpenLightbox} />
          <div className="flex items-center gap-1">
            <a href={out.url} target="_blank" rel="noreferrer"
              className="flex-1 px-1.5 py-1 rounded text-[10px] bg-emerald-500/15 text-emerald-300 border border-emerald-500/40 flex items-center justify-center gap-1">
              <Play className="w-3 h-3" /> 播放成片
            </a>
            <button onClick={() => { navigator.clipboard?.writeText(location.origin + out.url); ctx.onNotice?.('地址已复制') }}
              className="px-1.5 py-1 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
              <Copy className="w-3 h-3" />
            </button>
          </div>
          {out.durationMatch === false && (
            <p className="text-[10px] text-amber-400">时长与预期不符，检查上游片段是否齐全</p>
          )}
        </div>
      )}
      <p className="text-[10px] text-text-muted">连线顺序 = 成片顺序（{ctx.upstreamVideoCount} 路输入）</p>
    </NodeShell>
  )
}

const NODE_COMPONENTS = {
  text: TextNode, storyboard: StoryboardNode, director: StoryboardNode,
  cast: CastNode, keyframe: KeyframeNode, video: VideoNode, render: RenderNode,
}

/**
 * 节点卡片需要的上下文（执行动作 / 上游派生数据）。
 * React Flow 通过 `rfInstance.defaultEdgeOptions` 之外的 props 传不进去，
 * 所以用一个模块级 provider：CanvasFlow 渲染前写入，节点组件读取。
 */
let ACTIONS = {
  runNode: async () => {},
  patchNode: () => {},
  deleteNode: () => {},
  running: {},
  nodes: [],
  edges: [],
  openLightbox: () => {},
  notice: () => {},
  openAssets: () => {},
  castUpstream: null,
}
function setActions(next) { ACTIONS = { ...ACTIONS, ...next } }

function useContextActions(_flowProps) {
  const id = _flowProps.id
  const running = !!ACTIONS.running[id]
  const nodes = ACTIONS.nodes
  const edges = ACTIONS.edges
  const upstreamIds = edges.filter((e) => e.target === id).map((e) => e.source)
  const upNodes = nodes.filter((n) => upstreamIds.includes(n.id))
  const sb = upNodes.find((n) => n.type === 'storyboard' || n.type === 'director')
  const upstreamShots = sb?.data?.outputs?.shots || []
  const hasCastEdge = Boolean(_flowProps.data?.castUpstream) || upNodes.some((n) => n.type === 'cast')
  const kf = upNodes.find((n) => n.type === 'keyframe')
  const upstreamFirstFrame = kf?.data?.outputs?.url || ''
  const upstreamVideoCount = _flowProps.data?.upstreamVideoCount ?? upNodes.filter((n) => n.type === 'video').length
  return {
    running,
    onPatch: (patch) => ACTIONS.patchNode(id, patch),
    onAction: () => ACTIONS.runNode(nodes.find((n) => n.id === id) || { id }),
    onRunChain: () => ACTIONS.runNode(nodes.find((n) => n.id === id) || { id }, { chain: true }),
    onDelete: () => ACTIONS.deleteNode(id),
    onOpenLightbox: () => ACTIONS.openLightbox(_flowProps.data?.outputs?.url),
    onNotice: ACTIONS.notice,
    onOpenAssets: ACTIONS.openAssets,
    upstreamShots, hasCastEdge, upstreamFirstFrame, upstreamVideoCount,
  }
}

// ==================== 右侧对话面板 ====================

function ChatPanel({ node, nodes, edges, busy, onClose, onSend, onApply, onRun, onPatch, onOpenAssets }) {
  const [messages, setMessages] = useState([])
  const [input, setInput] = useState('')
  const meta = NODE_META[node.type] || NODE_META.text
  const Icon = meta.icon
  const upstreamIds = edges.filter((e) => e.target === node.id).map((e) => e.source)
  const upNodes = nodes.filter((n) => upstreamIds.includes(n.id))
  const scrollRef = useRef(null)

  useEffect(() => { setMessages([]) }, [node.id])
  useEffect(() => {
    if (scrollRef.current) scrollRef.current.scrollTop = scrollRef.current.scrollHeight
  }, [messages, busy])

  const summary = useMemo(() => {
    const d = node.data || {}
    switch (node.type) {
      case 'text': return d.story || '（还没有剧情文本）'
      case 'storyboard':
      case 'director': {
        const shots = d.outputs?.shots || []
        return shots.length
          ? `${shots.length} 镜 / ${d.outputs?.totalDuration || 0}s：` + shots.slice(0, 3).map((s) => `${s.name || s.id}(${s.shotType})`).join('、')
          : (d.brief ? '要求：' + d.brief : '还没有分镜')
      }
      case 'cast': {
        const ch = d.characters || [], sc = d.scenes || []
        return ch.length + sc.length
          ? `角色 ${ch.map((x) => x.name).join('、')}；场景 ${sc.map((x) => x.name).join('、')}`
          : '台账为空'
      }
      case 'keyframe': return (d.prompt || '（无提示词）') + (d.outputs?.url ? ' → 帧图已出' : '')
      case 'video': return (d.prompt || '（无提示词）') + (d.outputs?.url ? ' → 视频已出' : '')
      case 'render': return d.outputs?.url ? `成片 ${d.outputs.clips || 0} 段` : '还没有成片'
      default: return d.content || '（空）'
    }
  }, [node])

  const applyTarget = node.type === 'text' ? 'story'
    : (node.type === 'keyframe' || node.type === 'video') ? 'prompt'
    : (node.type === 'storyboard' || node.type === 'director') ? 'shots' : null

  const send = async (instruction) => {
    const text = (instruction ?? input).trim()
    if (!text) return
    setMessages((m) => [...m, { role: 'user', text }])
    setInput('')
    const res = await onSend(text)
    if (!res) return
    if (res.ok === false) {
      setMessages((m) => [...m, { role: 'err', text: res.error || '模型没有返回可用结果' }])
      return
    }
    setMessages((m) => [...m, {
      role: 'assistant',
      text: res.suggestion || '',
      shots: res.shots,
      parseError: res.parseError,
      applyKind: res.type === 'storyboard' || res.type === 'director' ? (res.shots?.length ? 'shots' : 'brief') : applyTarget,
      original: res.original,
    }])
  }

  const onKeyDown = (e) => {
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send() }
  }

  return (
    <aside className="absolute top-0 right-0 bottom-0 w-[360px] max-w-[86vw] z-20 bg-bg-elevated/95 backdrop-blur border-l border-border-default flex flex-col">
      <div className="shrink-0 px-3 py-2 border-b border-border-default flex items-center gap-2">
        <span className="w-6 h-6 rounded flex items-center justify-center shrink-0"
          style={{ background: meta.color + '22', color: meta.color }}>
          <Icon className="w-3.5 h-3.5" />
        </span>
        <div className="min-w-0 flex-1">
          <div className="text-xs font-medium text-text-primary truncate flex items-center gap-1.5">
            {node.data?.title || meta.label}
            <span className="font-mono text-[10px] text-text-muted">{node.id}</span>
          </div>
          <div className="text-[10px] text-text-muted">{meta.label}节点 · 对话式编辑</div>
        </div>
        <button onClick={onClose} title="收起面板"
          className="p-1 rounded text-text-muted hover:text-text-primary">
          <PanelRightClose className="w-4 h-4" />
        </button>
      </div>

      {/* 节点上下文 */}
      <div className="shrink-0 px-3 py-2 border-b border-border-default space-y-1.5">
        <p className="text-[11px] text-text-secondary leading-snug line-clamp-3" title={summary}>
          <span className="text-text-muted">当前：</span>{summary}
        </p>
        {upNodes.length > 0 && (
          <div className="flex items-center gap-1 flex-wrap text-[10px]">
            <span className="text-text-muted">上游：</span>
            {upNodes.map((u) => (
              <span key={u.id} className="px-1.5 py-0.5 rounded border"
                style={{ borderColor: (NODE_META[u.type]?.color || '#6366f1') + '55', color: NODE_META[u.type]?.color }}>
                {NODE_META[u.type]?.label || u.type}
              </span>
            ))}
          </div>
        )}
        <div className="flex items-center gap-1.5">
          <button onClick={() => onRun(false)} disabled={busy}
            className="flex-1 px-2 py-1 rounded text-[11px] bg-primary text-white hover:opacity-90 flex items-center justify-center gap-1 disabled:opacity-50">
            <Wand2 className="w-3.5 h-3.5" /> {meta.action}
          </button>
          <button onClick={() => onRun(true)} disabled={busy}
            title="从该节点起按拓扑序执行整条链"
            className="px-2 py-1 rounded text-[11px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50">
            跑整链
          </button>
          {node.type === 'cast' && (
            <button onClick={onOpenAssets}
              className="px-2 py-1 rounded text-[11px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary">
              <Sparkles className="w-3.5 h-3.5" />
            </button>
          )}
        </div>
      </div>

      {/* 对话 */}
      <div ref={scrollRef} className="flex-1 min-h-0 overflow-y-auto px-3 py-2 space-y-2">
        {messages.length === 0 && (
          <div className="text-[11px] text-text-muted leading-relaxed">
            <MessageSquare className="w-4 h-4 mb-1" />
            用一句话描述要怎么改，例如「把镜2改成长镜头」「尾帧改成空镜」。
            模型返回建议后点「应用到节点」才写回。
          </div>
        )}
        {messages.map((m, i) => (
          <div key={i} className={`text-[11px] leading-snug ${m.role === 'user' ? 'text-text-secondary' : ''}`}>
            {m.role === 'user' && <div className="rounded-md bg-primary-muted px-2 py-1.5 text-text-primary ml-8">{m.text}</div>}
            {m.role === 'err' && (
              <div className="rounded-md bg-red-500/10 border border-red-500/30 px-2 py-1.5 text-red-400 mr-8 flex items-start gap-1.5">
                <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />{m.text}
              </div>
            )}
            {m.role === 'assistant' && (
              <div className="mr-2 space-y-1.5">
                {m.original && (
                  <div className="rounded-md bg-bg-surface border border-border-default px-2 py-1.5">
                    <div className="text-[9px] text-text-muted mb-0.5">原文</div>
                    <div className="text-[10px] text-text-muted line-clamp-3">{m.original}</div>
                  </div>
                )}
                <div className="rounded-md bg-bg-surface border border-border-default px-2 py-1.5 text-text-primary whitespace-pre-wrap">
                  {m.shots?.length
                    ? `${m.shots.length} 镜：` + m.shots.map((s, k) => `${k + 1}.${s.name || s.id}(${s.shotType || '-'}/${s.duration}s)`).join(' ')
                    : m.text}
                </div>
                {m.parseError && <p className="text-[10px] text-amber-400">{m.parseError}</p>}
                <div className="flex items-center gap-1.5">
                  {m.applyKind && (
                    <button onClick={() => onApply(node.id, m.applyKind, m.shots?.length ? { shots: m.shots } : m.text)}
                      className="px-2 py-1 rounded text-[10px] bg-emerald-500/15 text-emerald-300 border border-emerald-500/40 flex items-center gap-1">
                      <Check className="w-3 h-3" /> 应用到节点
                    </button>
                  )}
                  <button onClick={() => navigator.clipboard?.writeText(m.shots?.length ? JSON.stringify(m.shots, null, 2) : m.text)}
                    className="px-2 py-1 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary">
                    <Copy className="w-3 h-3" />
                  </button>
                </div>
              </div>
            )}
          </div>
        ))}
        {busy && (
          <div className="text-[11px] text-text-secondary flex items-center gap-1.5">
            <Loader2 className="w-3.5 h-3.5 animate-spin" /> 模型思考中…
          </div>
        )}
      </div>

      {/* 快捷指令 + 输入 */}
      <div className="shrink-0 border-t border-border-default p-2 space-y-1.5">
        <div className="flex items-center gap-1 flex-wrap">
          {CHIPS.map((c) => (
            <button key={c.id} onClick={() => send(QUICK_INSTRUCTION[c.id])} disabled={busy}
              className="px-1.5 py-0.5 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-border-active disabled:opacity-40">
              {c.label}
            </button>
          ))}
        </div>
        <div className="flex items-end gap-1.5">
          <textarea rows={2} value={input} onChange={(e) => setInput(e.target.value)} onKeyDown={onKeyDown}
            placeholder={node.type === 'cast' ? '例：给陈默补一句「黑夹克左胸有破洞」' : '例：把镜2改成长镜头'}
            className="flex-1 min-w-0 px-2 py-1.5 rounded-md bg-bg-surface border border-border-default text-[11px] text-text-primary resize-none leading-snug" />
          <button onClick={() => send()} disabled={busy || !input.trim()}
            className="px-2 py-1.5 rounded-md bg-primary text-white hover:opacity-90 disabled:opacity-40">
            <Send className="w-3.5 h-3.5" />
          </button>
        </div>
        <p className="text-[9px] text-text-muted">Enter 发送 · Shift+Enter 换行</p>
      </div>
    </aside>
  )
}

// ==================== 资产库选择 ====================

function AssetPickerModal({ kind, assets, loading, onClose, onPick }) {
  const [q, setQ] = useState('')
  const list = (kind === 'character' ? assets?.characters : assets?.scenes) || []
  const filtered = list.filter((x) => !q || x.name.includes(q) || (x.identity || x.anchor || '').includes(q))
  return (
    <div className="fixed inset-0 z-[60] bg-black/70 flex items-center justify-center p-4" onClick={onClose}>
      <div className="w-full max-w-lg max-h-[70vh] overflow-hidden rounded-lg bg-bg-surface border border-border-default flex flex-col"
        onClick={(e) => e.stopPropagation()}>
        <div className="p-3 border-b border-border-default flex items-center gap-2">
          <span className="text-sm font-medium text-text-primary">从资产库选{kind === 'character' ? '角色' : '场景'}</span>
          <input value={q} onChange={(e) => setQ(e.target.value)} placeholder="搜索…"
            className="ml-auto w-40 px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-xs text-text-primary" />
          <button onClick={onClose} className="text-xs text-text-muted hover:text-text-primary">关闭</button>
        </div>
        <div className="flex-1 overflow-y-auto p-3">
          {loading && (
            <div className="text-xs text-text-secondary flex items-center gap-1.5">
              <Loader2 className="w-3.5 h-3.5 animate-spin" /> 扫描各项目资产…
            </div>
          )}
          {!loading && filtered.length === 0 && (
            <p className="text-xs text-text-muted">没有可用资产。直接在节点里填 URL 也可以。</p>
          )}
          <div className="grid grid-cols-2 md:grid-cols-3 gap-2">
            {filtered.map((it) => (
              <button key={it.name} onClick={() => onPick(it)}
                className="rounded-md bg-bg-elevated border border-border-default hover:border-border-active overflow-hidden text-left">
                <div className="aspect-video bg-bg-page flex items-center justify-center">
                  {it.url ? <img src={it.url} alt={it.name} className="w-full h-full object-cover" loading="lazy" />
                    : <ImageIcon className="w-5 h-5 text-text-muted" />}
                </div>
                <div className="p-2">
                  <div className="text-xs text-text-primary truncate">{it.name}</div>
                  <div className="text-[10px] text-text-muted truncate">{it.identity || it.anchor || it.from}</div>
                </div>
              </button>
            ))}
          </div>
        </div>
      </div>
    </div>
  )
}
