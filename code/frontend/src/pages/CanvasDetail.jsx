import { useState, useEffect, useMemo, useCallback, useRef } from 'react'
import axios from 'axios'
import {
  ReactFlow, ReactFlowProvider, Background, BackgroundVariant, Controls, MiniMap,
  Handle, Position, MarkerType, useReactFlow, useNodesState, useEdgesState, useViewport,
  addEdge,
} from '@xyflow/react'
import '@xyflow/react/dist/base.css'
import {
  PROMPT_PRESETS, PROMPT_PRESET_GROUPS, DEFAULT_POLISH_PRESET_ID, getPresetsByGroup,
} from '../config/promptPresets'
import {
  Loader2, AlertTriangle, Save, ArrowLeft, RefreshCw, Wand2, Users, Plus, Trash2,
  User, MapPin, Play, Film, Video as VideoIcon, Type, Clapperboard, Sparkles,
  MessageSquare, Send, X, Check, ZoomIn, ZoomOut, Maximize, PanelRightClose,
  Link2, Image as ImageIcon, Clock, Pencil, Copy, Info, Package, LayoutTemplate,
  LayoutGrid, Undo2, Redo2, LayoutDashboard, PanelLeftClose, PanelLeftOpen,
  ChevronDown, ChevronUp, PlayCircle, History, List as ListIcon, Grid3x3, RotateCcw,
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

/**
 * 节点语义（第二项的「说明文字」来源）：io = 输入/输出，desc = 干什么，next = 下一步提示。
 * NodeShell 的 ⓘ 按钮把这三段拼成 tooltip，点开还有一块常驻说明。
 */
const NODE_META = {
  text: {
    label: '剧情', color: '#a78bfa', icon: Type,
    action: '润化剧本', hint: 'Markdown/纯文本剧情，连到分镜节点',
    io: { in: ['（无输入，源头节点）'], out: ['剧情文本'] },
    desc: '剧情源：写一句话剧情或贴长文。输出「剧情」给分镜/导演节点。',
    next: '下一步：连到「分镜」节点，点「生成分镜」',
  },
  storyboard: {
    label: '分镜', color: '#6366f1', icon: Clapperboard,
    action: '生成分镜', hint: '老李 director：锁台账 → 出镜列表',
    io: { in: ['剧情', '资产'], out: ['镜列表'] },
    desc: '分镜（老李 director）：吃剧情 + 资产台账，产出每镜的景别/时长/提示词/资产引用。镜列表是帧图、视频、板图的上游。',
    next: '下一步：连「帧图」补首帧，或连「板图」出多格板图',
  },
  director: {
    label: '导演', color: '#8b5cf6', icon: Clapperboard,
    action: '生成分镜', hint: '老李 director 流程（与分镜节点同实现）',
    io: { in: ['剧情', '资产'], out: ['镜列表'] },
    desc: '历史类型名，执行器与「分镜」完全相同（老李 director 方法论）。',
    next: '下一步：同分镜节点',
  },
  cast: {
    label: '资产台账', color: '#10b981', icon: Users,
    action: '跑资产提取', hint: '剧情 → 人物/场景/道具三清单 + 资产提示词',
    io: { in: ['剧情'], out: ['资产引用'] },
    desc: '资产台账：吃上游剧情自动跑资产提取（人物/场景/道具三清单），每项带身份锚点、资产提示词（可编辑）与参考图。连到分镜/帧图/视频/板图后自动注入参考图与【台账锁】。',
    next: '下一步：核对提示词并生成资产图，再连到分镜/帧图/视频',
  },
  preview: {
    label: '预演', color: '#f97316', icon: Clapperboard,
    action: '快速预演', hint: '低清帧图 + 低帧短片段，先验证分镜再出高清',
    io: { in: ['镜列表', '资产'], out: ['预演片段'] },
    desc: '智能预演：吃上游分镜，按每镜低清帧图（512x288）拼出 12fps 预演片段，验证运镜/走位/节奏后再出高清，减少无效高清抽卡。',
    next: '下一步：满意后把同一批镜连到帧图/视频节点出高清',
  },
  board: {
    label: '板图', color: '#14b8a6', icon: LayoutGrid,
    action: '生成板图', hint: '多格板图：分镜 + 资产 → 一张故事板图',
    io: { in: ['镜列表', '资产'], out: ['板图'] },
    desc: '多格板图：把上游分镜的每镜画成一张故事板（每格一镜，统一画风）。用星辰生图（magpie image-model）生成，输出可连到视频节点的「板图」输入作参考图。',
    next: '下一步：把板图连到视频节点的「板图」输入',
  },
  keyframe: {
    label: '帧图', color: '#f59e0b', icon: ImageIcon,
    action: '补首帧', hint: '注入资产参考图 + 接线单后生图',
    io: { in: ['本镜', '资产', '提示词'], out: ['首帧图', '提示词'] },
    desc: '补首帧 = 为该镜生成首帧图：用「本镜提示词 + 资产参考图（人物/场景/道具）+ 接线单」调生图。输出的首帧图是视频节点的前置输入（video.firstFrame）。',
    next: '下一步：首帧连到「视频」节点的「首帧」输入',
  },
  video: {
    label: '视频', color: '#ec4899', icon: VideoIcon,
    action: '出视频', hint: '首帧 + 板图 + 提示词 → 视频（消耗额度）',
    io: { in: ['首帧', '本镜', '资产', '提示词', '板图'], out: ['视频'] },
    desc: '视频生成：首帧图（前置输入）+ 提示词 + 资产参考图 + 板图参考 → 视频片段。消耗额度。',
    next: '下一步：连到「成片」节点拼接',
  },
  render: {
    label: '成片', color: '#22d3ee', icon: Film,
    action: '拼接成片', hint: '拼接 + 字幕 + BGM + 配音，可剪辑片段',
    io: { in: ['片段'], out: ['成片'] },
    desc: '成片输出：上游视频按顺序 ffmpeg 归一化拼接；可开字幕轨（对白→SRT 烧入）、BGM 音轨、配音 TTS。片段列表可删除/重排后重新渲染。',
    next: '最后一步：点「拼接成片」（改过片段顺序会按新顺序出片）',
  },
  skill: {
    label: 'Skill', color: '#38bdf8', icon: Sparkles,
    action: '运行 Skill', hint: '选 Skill → 填参数 → 运行 → 输出连下游',
    io: { in: ['剧情', '提示词', '首帧', '资产'], out: ['剧情/提示词', '首帧图'] },
    desc: 'Skill 节点：调用 Skill 中心的能力（MVP 支持文本/图像执行器）。skillId/params/outputs 都存在节点 data 里，随画布落库。',
    next: '下一步：把「剧情/提示词」连到分镜或视频节点',
  },
  image: {
    label: '图像', color: '#eab308', icon: ImageIcon,
    action: '预览大图', hint: '独立图像节点：任意生图结果拖进来，双击看大图',
    io: { in: ['资产台账', '（也可粘贴图片 URL / 上传本地图）'], out: ['图片'] },
    desc: '独立图像节点：一张资产图 / 帧图 / 板图 = 一个节点，上连资产台账、下连帧图/视频/Skill 作参考图；也可粘贴 URL 或上传本地图。点击图片看大图。',
    next: '下一步：连到帧图/视频节点的「图片」输入，出片时自动加入参考图',
  },
}

// 与后端 CanvasGraphService.EDGE_RULES 同表（后端 GET /schema 会覆盖这份兜底）
const EDGE_RULES = [
  { sourceType: 'text', sourceHandle: 'story', targetType: 'cast', targetHandle: 'story' },
  { sourceType: 'text', sourceHandle: 'story', targetType: 'storyboard', targetHandle: 'story' },
  { sourceType: 'text', sourceHandle: 'story', targetType: 'director', targetHandle: 'story' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'storyboard', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'director', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'board', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'preview', targetHandle: 'cast' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'preview', targetHandle: 'shots' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'preview', targetHandle: 'shots' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'keyframe', targetHandle: 'cast' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'video', targetHandle: 'cast' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'board', targetHandle: 'shots' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'board', targetHandle: 'shots' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'keyframe', targetHandle: 'shot' },
  { sourceType: 'storyboard', sourceHandle: 'shots', targetType: 'video', targetHandle: 'shot' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'keyframe', targetHandle: 'shot' },
  { sourceType: 'director', sourceHandle: 'shots', targetType: 'video', targetHandle: 'shot' },
  { sourceType: 'board', sourceHandle: 'board', targetType: 'video', targetHandle: 'board' },
  { sourceType: 'keyframe', sourceHandle: 'image', targetType: 'video', targetHandle: 'firstFrame' },
  { sourceType: 'keyframe', sourceHandle: 'prompt', targetType: 'video', targetHandle: 'prompt' },
  { sourceType: 'video', sourceHandle: 'video', targetType: 'render', targetHandle: 'clips' },
  // Skill 节点：上游注入 剧情/提示词/首帧/资产，下游可接分镜或视频
  { sourceType: 'text', sourceHandle: 'story', targetType: 'skill', targetHandle: 'story' },
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'skill', targetHandle: 'cast' },
  { sourceType: 'keyframe', sourceHandle: 'image', targetType: 'skill', targetHandle: 'image' },
  { sourceType: 'keyframe', sourceHandle: 'prompt', targetType: 'skill', targetHandle: 'prompt' },
  { sourceType: 'skill', sourceHandle: 'story', targetType: 'storyboard', targetHandle: 'story' },
  { sourceType: 'skill', sourceHandle: 'story', targetType: 'director', targetHandle: 'story' },
  { sourceType: 'skill', sourceHandle: 'prompt', targetType: 'video', targetHandle: 'prompt' },
  { sourceType: 'skill', sourceHandle: 'image', targetType: 'video', targetHandle: 'firstFrame' },
  // 图像节点：资产台账 → 独立图像节点（一张资产图一个节点），图像 → 帧图/视频/Skill 作参考
  { sourceType: 'cast', sourceHandle: 'cast', targetType: 'image', targetHandle: 'cast' },
  { sourceType: 'image', sourceHandle: 'pic', targetType: 'keyframe', targetHandle: 'image' },
  { sourceType: 'image', sourceHandle: 'pic', targetType: 'video', targetHandle: 'image' },
  { sourceType: 'image', sourceHandle: 'pic', targetType: 'skill', targetHandle: 'image' },
]

const INPUT_HANDLES = {
  text: [], cast: ['story'],
  storyboard: ['story', 'cast'], director: ['story', 'cast'],
  board: ['shots', 'cast'],
  preview: ['shots', 'cast'],
  keyframe: ['shot', 'cast', 'prompt', 'image'],
  video: ['firstFrame', 'shot', 'cast', 'prompt', 'board', 'image'],
  render: ['clips'],
  skill: ['story', 'prompt', 'image', 'cast'],
  image: ['cast'],
}
const OUTPUT_HANDLES = {
  text: ['story'], cast: ['cast'],
  storyboard: ['shots'], director: ['shots'], board: ['board'], preview: ['preview'],
  keyframe: ['image', 'prompt'], video: ['video'], render: ['film'],
  skill: ['story', 'prompt', 'image'],
  image: ['pic'],
}
const HANDLE_LABEL = {
  story: '剧情', cast: '资产', shots: '镜列表', shot: '本镜', prompt: '提示词',
  image: '帧图', firstFrame: '首帧', board: '板图', preview: '预演', video: '视频', clips: '片段', film: '成片', pic: '图片',
}

const STATUS_META = {
  idle: { label: '待执行', cls: 'bg-bg-elevated text-text-muted border-border-default' },
  running: { label: '执行中', cls: 'bg-amber-500/15 text-amber-300 border-amber-500/40' },
  done: { label: '完成', cls: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40' },
  failed: { label: '失败', cls: 'bg-red-500/15 text-red-300 border-red-500/40' },
}

/**
 * 复刻路线（与 Replicate 页同一套 C/B/A）：
 * 分镜/导演节点上带 route 参数，节点显示路线徽标 + 三选一按钮；
 * 选完可按路线追加后续节点（右侧自动布局）。
 */
const ROUTE_META = {
  C: {
    id: 'C', label: '换皮直出', color: '#10b981', short: '换皮',
    keep: '环境 / 群像 / 运镜 / 切镜节奏', swap: '主角 / 商品 / 服饰',
    next: '逐镜换图重生：先给每镜补首帧，再出视频（切镜节奏不变）',
    append: '追加「帧图 + 视频」节点', nodes: ['keyframe', 'video'],
  },
  B: {
    id: 'B', label: '风格·动作迁移', color: '#6366f1', short: '迁移',
    keep: '动作编排 / 剪辑节奏', swap: '整体画风 / 局部改戏',
    next: '风格参考 + 动作迁移：先出多格板图定画风，再按原节奏出视频',
    append: '追加「板图 + 视频」节点', nodes: ['board', 'video'],
  },
  A: {
    id: 'A', label: '借壳重拍', color: '#f59e0b', short: '重拍',
    keep: '时长结构 / 情绪曲线', swap: '世界观 / 故事 / 场景',
    next: '重写分镜：先写新剧情，再重出分镜（只复用时长结构与情绪曲线）',
    append: '追加「剧情 + 分镜」节点', nodes: ['text', 'storyboard'],
  },
}
const ROUTE_IDS = ['C', 'B', 'A']

const SOURCE_LABEL = { continue: '从项目转入', idea: '一句话剧情', replicate: '爆款复刻' }
/** 三视图切换的记忆键（画布 / 列表 / 网格） */
const VIEW_MODE_KEY = 'canvas_view_mode'
const VIEW_MODES = [
  { id: 'canvas', label: '画布', icon: LayoutGrid },
  { id: 'list', label: '列表', icon: ListIcon },
  { id: 'grid', label: '网格', icon: Grid3x3 },
]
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
  const defaults = type === 'cast' ? { characters: [], scenes: [], props: [] }
    : type === 'board' ? { panels: 0, size: '1024x576' }
    : type === 'preview' ? { maxShots: 6 }
    : type === 'render' ? { subtitles: false, tts: false, bgm: '', bgmVolume: 0.25 }
    : type === 'skill' ? { skillId: '', params: {}, outputs: null }
    : type === 'image' ? { url: '' }
    : {}
  return {
    id: uid(type.slice(0, 2)),
    type,
    position,
    data: { title: meta.label, status: 'idle', ...defaults, ...extra },
  }
}

/**
 * 资产台账三类条目的字段定义：人物 / 场景 / 道具共用一套渲染。
 * 每项统一 {id, name, identity(身份锚点), prompt(资产提示词), cardUrl(参考图), locked}；
 * 场景额外保留 anchor / lighting，旧数据的 anchorUrl / imageUrl 由 urlOfItem 兜底读取。
 */
const LEDGER_KINDS = [
  {
    kind: 'character', key: 'characters', prefix: 'CH', label: '人物', icon: User,
    tint: 'bg-blue-500/10 text-blue-300 border-blue-500/30',
    empty: { name: '新人物', identity: '', prompt: '', cardUrl: '', locked: true },
    fields: [
      { key: 'name', ph: '人物名' },
      { key: 'identity', ph: '身份锚点：发型/服装/瞳色…' },
    ],
  },
  {
    kind: 'scene', key: 'scenes', prefix: 'SC', label: '场景', icon: MapPin,
    tint: 'bg-emerald-500/10 text-emerald-300 border-emerald-500/30',
    empty: { name: '新场景', anchor: '', lighting: '', prompt: '', cardUrl: '', locked: true },
    fields: [
      { key: 'name', ph: '场景名' },
      { key: 'anchor', ph: '空间锚点：固定物/站位' },
      { key: 'lighting', ph: '光线：暖黄侧光…' },
    ],
  },
  {
    kind: 'prop', key: 'props', prefix: 'PR', label: '道具', icon: Package,
    tint: 'bg-amber-500/10 text-amber-300 border-amber-500/30',
    empty: {
      name: '新道具', identity: '', prompt: '', cardUrl: '', locked: true,
      state: { holder: '', position: '', direction: '', damaged: '' },
    },
    fields: [
      { key: 'name', ph: '道具名' },
      { key: 'identity', ph: '道具锚点：材质/颜色/磨损…' },
    ],
  },
]
const LEDGER_BY_KIND = Object.fromEntries(LEDGER_KINDS.map((k) => [k.kind, k]))
/** 资产参考图：新台账统一 cardUrl，旧数据回落 anchorUrl / imageUrl */
const urlOfItem = (it) => it?.cardUrl || it?.anchorUrl || it?.imageUrl || ''

// ==================== 场景多视角图 ====================

/**
 * 四路机位（与后端 SceneViews.ANGLES 同一张表）：帧图/视频按镜别自动取用。
 * 全景/中远景 → 45°斜俯视；俯拍 → 正顶；平视/近景 → 平视；正反打 → 反向。
 */
const SCENE_VIEW_ANGLES = [
  { id: 'over45', label: '45°斜俯视', prompt: '超广角 45 度斜俯视（半鸟瞰），同时看到地面布置与正立面墙体' },
  { id: 'top', label: '正顶俯视', prompt: '正上方垂直俯视（平面图视角），只看地面布置、家具位置与人物走位' },
  { id: 'eye', label: '平视', prompt: '人眼高度的正面平视，水平线穿过画面中部，与人物视线齐平' },
  { id: 'reverse', label: '正反打', prompt: '与主机位相反方向的反打平视，看到原来背面的墙、门窗与光位' },
]
const defaultSceneViews = () => SCENE_VIEW_ANGLES.map((a) => ({ ...a, url: '' }))

/** 镜别 → 视角 id（后端 SceneViews.keyForShotType 的前端镜像，仅用于展示提示） */
function viewKeyForShotType(shotType) {
  const t = shotType || ''
  if (/正反打|反打|对切|过肩/.test(t)) return 'reverse'
  if (/俯|顶/.test(t)) return 'top'
  if (/大全|全景|远景|中远景/.test(t)) return 'over45'
  return 'eye'
}
const viewLabelOf = (id) => (SCENE_VIEW_ANGLES.find((a) => a.id === id) || SCENE_VIEW_ANGLES[2]).label

/**
 * 单镜视频时长上限：固定档 10s（与后端 AiController.MAX_VIDEO_SECONDS 一致）。
 * 不随模型变化；真正的 clamp 在后端，执行后以 outputs.durationPlan 为准。
 */
const MAX_VIDEO_SECONDS = 10
const videoMaxSeconds = () => MAX_VIDEO_SECONDS

// ==================== 连续性台账（跨镜状态继承） ====================

/** 连续性八项（人物账 7 项 + 场景账）：起始 → 结束两列共用这一张字段表 */
const CONTINUITY_FIELDS = [
  { key: 'charPos', label: '站位', ph: '画面左侧，距门两步' },
  { key: 'pose', label: '姿态', ph: '半蹲，肩前倾' },
  { key: 'facing', label: '朝向', ph: '面朝镜头右前方' },
  { key: 'gaze', label: '视线', ph: '盯着墙上的钟' },
  { key: 'hands.left', label: '左手', ph: '空 / 提灯' },
  { key: 'hands.right', label: '右手', ph: '持伞' },
  { key: 'propPos', label: '道具位置', ph: '伞:右手/身前; 怀表:腰间' },
  { key: 'sceneState', label: '场景状态', ph: '柜台木屑散落，门半掩' },
  { key: 'lighting', label: '光线', ph: '暖黄侧光从右后方打入' },
]
const EMPTY_CONTINUITY_STATE = {
  charPos: '', pose: '', facing: '', gaze: '',
  hands: { left: '', right: '' }, propPos: {}, sceneState: '', lighting: '',
}

/** 宽容归一：JSON 字符串 / 只给一个状态 / 缺字段，都补成 {startState, endState} 八项齐全 */
function normalizeContinuity(raw) {
  let v = raw
  if (typeof v === 'string') {
    try { v = JSON.parse(v) } catch { v = { sceneState: v } }
  }
  if (!v || typeof v !== 'object') v = {}
  const structured = v.startState || v.endState
  const state = (s) => {
    const o = s && typeof s === 'object' ? s : {}
    const propPos = o.propPos && typeof o.propPos === 'object' ? o.propPos : {}
    return {
      ...EMPTY_CONTINUITY_STATE,
      ...o,
      hands: { ...EMPTY_CONTINUITY_STATE.hands, ...(o.hands && typeof o.hands === 'object' ? o.hands : {}) },
      propPos,
    }
  }
  return {
    startState: state(structured ? v.startState : {}),
    endState: state(structured ? v.endState : v),
  }
}

/** propPos 对象 → 可编辑文本：伞:右手/身前; 怀表:腰间 */
function propPosToText(propPos) {
  return Object.entries(propPos || {}).map(([name, st]) => {
    if (typeof st === 'string') return `${name}:${st}`
    const parts = [st?.holder, st?.position, st?.direction, st?.damaged].filter(Boolean)
    return `${name}:${parts.join('/')}`
  }).join('; ')
}

/** 可编辑文本 → propPos 对象（与后端 ContinuityService.parsePropPos 同一套写法） */
function textToPropPos(text) {
  const out = {}
  for (const seg of String(text || '').split(/[;；\n]/)) {
    const s = seg.trim()
    if (!s) continue
    const i = s.search(/[:：]/)
    const name = (i < 0 ? s : s.slice(0, i)).trim()
    if (!name) continue
    const desc = i < 0 ? '' : s.slice(i + 1).trim()
    const [holder = '', position = '', direction = '', damaged = ''] = desc.split(/[/｜|]/).map((x) => x.trim())
    out[name] = { holder, position, direction, damaged }
  }
  return out
}

/** 道具位置输入：本地草稿，失焦/回车才提交，避免边打字边解析丢字符 */
function PropPosInput({ value, onCommit, className }) {
  const committed = propPosToText(value)
  const [text, setText] = useState(committed)
  useEffect(() => { setText(propPosToText(value)) }, [committed])
  const commit = () => onCommit(textToPropPos(text))
  return (
    <input value={text} placeholder={CONTINUITY_FIELDS.find((f) => f.key === 'propPos')?.ph}
      onChange={(e) => setText(e.target.value)} onBlur={commit}
      onKeyDown={(e) => { if (e.key === 'Enter') { commit(); e.currentTarget.blur() } }}
      className={className} />
  )
}

/**
 * 连续性台账编辑器：起始状态 → 结束状态两列，逐项可编辑。
 * onChange 回传 {startState, endState}（八项齐全），由调用方写回节点 data / 镜数据。
 */
function ContinuityEditor({ value, onChange, title = '连续性台账', compact = false }) {
  const [open, setOpen] = useState(!compact)
  const c = normalizeContinuity(value)
  const setField = (side, key, v) => {
    const next = { startState: { ...c.startState }, endState: { ...c.endState } }
    const st = { ...next[side] }
    if (key === 'propPos') st.propPos = textToPropPos(v)
    else if (key.includes('.')) {
      const [k, sub] = key.split('.')
      st[k] = { ...(st[k] || {}), [sub]: v }
    } else st[key] = v
    next[side] = st
    onChange(next)
  }
  const filled = (s) => CONTINUITY_FIELDS.filter((f) => {
    const v = f.key.includes('.')
      ? (s[f.key.split('.')[0]] || {})[f.key.split('.')[1]]
      : f.key === 'propPos' ? Object.keys(s.propPos || {}).length : s[f.key]
    return f.key === 'propPos' ? v > 0 : Boolean(v)
  }).length
  const inputCls = 'w-full min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[9px] text-text-secondary'
  return (
    <div className="rounded bg-bg-elevated/60 border border-border-default">
      <button onClick={() => setOpen((o) => !o)}
        className="w-full flex items-center gap-1 px-1.5 py-1 text-[9px] text-text-muted hover:text-text-primary">
        <RefreshCw className="w-2.5 h-2.5" />
        <span>{title}</span>
        <span className="ml-auto font-mono">{filled(c.startState)}→{filled(c.endState)}</span>
        {open ? <ChevronUp className="w-2.5 h-2.5" /> : <ChevronDown className="w-2.5 h-2.5" />}
      </button>
      {open && (
        <div className="px-1.5 pb-1.5 space-y-1">
          <div className="flex items-center gap-1 text-[8px] text-text-muted">
            <span className="flex-1">起始状态（默认继承上一镜结束状态）</span>
            <span className="flex-1">结束状态（下一镜继承它）</span>
          </div>
          {CONTINUITY_FIELDS.map((f) => (
            <div key={f.key} className="flex items-center gap-1">
              <span className="w-[42px] shrink-0 text-[8px] text-text-muted truncate" title={f.label}>{f.label}</span>
              {['startState', 'endState'].map((side) => {
                const v = f.key === 'propPos'
                  ? c[side].propPos
                  : f.key.includes('.') ? (c[side][f.key.split('.')[0]] || {})[f.key.split('.')[1]] || ''
                    : c[side][f.key] || ''
                return f.key === 'propPos' ? (
                  <div key={side} className="flex-1 min-w-0">
                    <PropPosInput value={v} onCommit={(nv) => setField(side, f.key, nv)} className={inputCls} />
                  </div>
                ) : (
                  <input key={side} value={v} placeholder={f.ph}
                    onChange={(e) => setField(side, f.key, e.target.value)} className={inputCls + ' flex-1'} />
                )
              })}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

/** 连续性冲突提示（后端 outputs.continuityWarnings） */
function ContinuityWarnings({ warnings, inheritedFrom }) {
  const list = warnings || []
  if (!list.length && !inheritedFrom) return null
  return (
    <div className="space-y-0.5">
      {inheritedFrom && (
        <p className="text-[9px] text-cyan-300 leading-snug">↳ 起始状态承接上一镜 {inheritedFrom}</p>
      )}
      {list.map((w, i) => (
        <p key={i} className="text-[9px] text-amber-300 leading-snug">⚠ {w}</p>
      ))}
    </div>
  )
}

/** 道具状态四项：持有人 / 位置 / 朝向 / 损坏（cast 台账 props[].state） */
const PROP_STATE_FIELDS = [
  { key: 'holder', ph: '持有人：右手' },
  { key: 'position', ph: '位置：身前' },
  { key: 'direction', ph: '朝向：朝下' },
  { key: 'damaged', ph: '损坏：无' },
]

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
  // 图是否已经落到本地状态：false 时头部不渲染统计（否则首帧会显示「0 镜」这种假数字）
  const [graphReady, setGraphReady] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState(null)
  const [saving, setSaving] = useState(false)
  const [dirty, setDirty] = useState(false)
  const [rules, setRules] = useState(EDGE_RULES)
  const [running, setRunning] = useState({})       // nodeId -> true
  const [reviewing, setReviewing] = useState({})   // nodeId -> true（审片评估进行中）
  const [selected, setSelected] = useState(null)   // 对话面板目标节点 id
  const [createMenu, setCreateMenu] = useState(null) // {flow:{x,y}, screen:{x,y}}
  const [chatBusy, setChatBusy] = useState(false)
  const [assets, setAssets] = useState(null)
  const [assetPicker, setAssetPicker] = useState(null)
  const [paletteOpen, setPaletteOpen] = useState(true)
  const [timelineOpen, setTimelineOpen] = useState(true)
  const [previewOpen, setPreviewOpen] = useState(true)
  // 三视图（画布 / 列表 / 网格）：状态存 localStorage，刷新后保持
  const [viewMode, setViewMode] = useState(() => {
    try {
      const saved = localStorage.getItem(VIEW_MODE_KEY)
      return VIEW_MODES.some((v) => v.id === saved) ? saved : 'canvas'
    } catch (e) { return 'canvas' }
  })
  // 版本历史抽屉
  const [historyOpen, setHistoryOpen] = useState(false)
  const [lightbox, setLightbox] = useState(null)   // 画布内大图预览 URL
  const [versions, setVersions] = useState([])
  const [versionsLoading, setVersionsLoading] = useState(false)
  const [restoringId, setRestoringId] = useState(null)
  // 409 防覆盖提示（保存被拒时不静默覆盖，给出「查看历史版本」与「强制覆盖」）
  const [conflict, setConflict] = useState(null)
  // 撤销/重做：结构变更前快照 {nodes, edges}（最多 50 步）
  const historyRef = useRef({ past: [], future: [] })
  const [histVer, setHistVer] = useState(0)
  const [styleBusy, setStyleBusy] = useState(false)

  // 画布级画风：{id,label,token,refImage}，存图根 style（保存时随图落库）
  const [canvasStyle, setCanvasStyle] = useState(null)
  const styleRef = useRef(null)
  styleRef.current = canvasStyle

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
  const { screenToFlowPosition, fitView, getNodes, setCenter } = useReactFlow()

  const remoteApply = useRef(false)   // 正在用后端返回的图覆盖本地 → 不标脏
  const saveTimer = useRef(null)
  const stateRef = useRef({ nodes, edges })
  stateRef.current = { nodes, edges }

  // ---------- 图 ↔ 后端 ----------

  const graphFrom = useCallback((ns, es) => ({
    version: 3,
    kind: 'nodeGraph',
    // 画风锁：图根 style 随图保存（后端也把它同步进分镜/资产节点）
    ...(styleRef.current ? { style: styleRef.current } : {}),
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
    setGraphReady(true)
    setTimeout(() => { remoteApply.current = false }, 0)
  }, [setNodes, setEdges])

  const load = useCallback(async (keepViewport) => {
    setLoading(true); setGraphReady(false); setError(null)
    try {
      const res = await axios.get(`/api/canvas-projects/${canvasId}/graph`, { timeout: 30000 })
      setCanvas(res.data.canvas)
      applyGraph(res.data.graph)
      setCanvasStyle(res.data.graph?.style || null)
      if (res.data.migrated) setNotice('这是旧 canvasData 画布（旧卡片流兼容入口），已自动转成标准节点图；保存后落库。'
        + '它只用于把老数据读进来，与独立画布项目无关。')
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

  // 三视图切换记忆（画布 / 列表 / 网格）
  useEffect(() => {
    try { localStorage.setItem(VIEW_MODE_KEY, viewMode) } catch (e) { /* 隐私模式等场景忽略 */ }
  }, [viewMode])

  const persist = useCallback(async (quiet, force = false) => {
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
        { graph: graphFrom(nodesToSave, stateRef.current.edges), ...(force ? { force: true } : {}) },
        { timeout: 60000 })
      if (res.data?.canvas) setCanvas(res.data.canvas)
      setDirty(false)
      setConflict(null)
      if (!quiet) setNotice(force ? '已强制覆盖保存' : '已保存')
      return true
    } catch (e) {
      if (e.response?.status === 409) {
        // 空图覆盖非空画布被后端拒绝：不静默覆盖，提示去历史版本或显式强制
        setConflict(e.response.data?.error || '检测到空图覆盖非空画布，已拒绝保存')
        setError(null)
      } else {
        setError('保存失败：' + (e.response?.data?.error || e.message))
      }
      return false
    } finally {
      setSaving(false)
    }
  }, [canvasId, graphFrom])

  // ---------- 版本历史 ----------

  const loadVersions = useCallback(async () => {
    if (!canvasId) return
    setVersionsLoading(true)
    try {
      const res = await axios.get(`/api/canvas-projects/${canvasId}/versions`, { timeout: 30000 })
      setVersions(res.data?.versions || [])
    } catch (e) {
      setError('读取历史版本失败：' + (e.response?.data?.error || e.message))
    } finally {
      setVersionsLoading(false)
    }
  }, [canvasId])

  const openHistory = useCallback(() => {
    setHistoryOpen(true)
    loadVersions()
  }, [loadVersions])

  const restoreVersion = useCallback(async (v) => {
    if (!v) return
    const when = v.createdAt ? new Date(v.createdAt).toLocaleString() : ''
    if (!window.confirm(`恢复到版本 #${v.id}（${when}，${v.nodeCount} 节点）？当前图会先存入历史，可再恢复回来。`)) return
    setRestoringId(v.id)
    try {
      const res = await axios.post(`/api/canvas-projects/${canvasId}/restore/${v.id}`, {}, { timeout: 60000 })
      if (res.data?.graph) applyGraph(res.data.graph)
      else await load(true)
      if (res.data?.canvas) setCanvas(res.data.canvas)
      setDirty(false)
      setConflict(null)
      setNotice(`已恢复版本 #${v.id}（${v.nodeCount} 节点）`)
      await loadVersions()
    } catch (e) {
      setError('恢复失败：' + (e.response?.data?.error || e.message))
    } finally {
      setRestoringId(null)
    }
  }, [canvasId, applyGraph, load, loadVersions])

  // 拖动/编辑后 1.6s 自动落库（画布类工具靠手动保存很容易丢）
  useEffect(() => {
    if (!dirty || remoteApply.current) return
    clearTimeout(saveTimer.current)
    saveTimer.current = setTimeout(() => persist(true), 1600)
    return () => clearTimeout(saveTimer.current)
  }, [dirty, persist])

  useEffect(() => () => clearTimeout(saveTimer.current), [])

  /** 载入标准工作流模板（剧情→资产→分镜→帧图→视频→成片）：后端重建后整图覆盖本地。
   *  守卫：画布已有内容时后端返回 409，须用户确认（force=true）才真正重置，防误触覆盖丢数据。 */
  const loadTemplate = useCallback(async () => {
    const doInit = async (force) => {
      const res = await axios.post(`/api/canvas-projects/${canvasId}/graph/init${force ? '?force=true' : ''}`, {}, { timeout: 30000 })
      applyGraph(res.data.graph)
      if (res.data.canvas) setCanvas(res.data.canvas)
      setError(null)
      setNotice('已载入标准工作流模板：剧情 → 资产 → 分镜 → 帧图 → 视频 → 成片')
      setTimeout(() => fitView({ padding: 0.18, duration: 300 }), 60)
    }
    try {
      await doInit(false)
    } catch (e) {
      const msg = e.response?.data?.error || e.message
      if (e.response?.status === 409) {
        if (window.confirm('画布已有内容，载入模板将整体覆盖并丢失现状。\n确定要重置为模板吗？（不可撤销，会先留一个快照）')) {
          try { await doInit(true) } catch (e2) { setError('载入模板失败：' + (e2.response?.data?.error || e2.message)) }
        } else {
          setNotice('已取消载入模板（画布现状未改动）')
        }
      } else {
        setError('载入模板失败：' + msg)
      }
    }
  }, [canvasId, applyGraph, fitView])

  // ---------- 变更入口 ----------

  const markDirty = () => { if (!remoteApply.current) setDirty(true) }

  // ---------- 撤销 / 重做 ----------

  const snapshot = useCallback(() => {
    const h = historyRef.current
    h.past.push({ nodes: stateRef.current.nodes, edges: stateRef.current.edges })
    if (h.past.length > 50) h.past.shift()
    h.future = []
    setHistVer((v) => v + 1)
  }, [])

  const restore = useCallback((entry) => {
    setNodes(entry.nodes)
    setEdges(entry.edges)
    setSelected(null)
    markDirty()
    setHistVer((v) => v + 1)
  }, [setNodes, setEdges])

  const undo = useCallback(() => {
    const h = historyRef.current
    if (!h.past.length) return
    h.future.push({ nodes: stateRef.current.nodes, edges: stateRef.current.edges })
    restore(h.past.pop())
    setNotice('已撤销')
  }, [restore])

  const redo = useCallback(() => {
    const h = historyRef.current
    if (!h.future.length) return
    h.past.push({ nodes: stateRef.current.nodes, edges: stateRef.current.edges })
    restore(h.future.pop())
    setNotice('已重做')
  }, [restore])

  useEffect(() => {
    const onKey = (e) => {
      const tag = (e.target?.tagName || '').toLowerCase()
      if (e.key === 'Escape') { setLightbox(null); return }
      if (tag === 'input' || tag === 'textarea' || e.target?.isContentEditable) return
      if (!(e.ctrlKey || e.metaKey)) return
      const k = e.key.toLowerCase()
      if (k === 'z') { e.preventDefault(); if (e.shiftKey) redo(); else undo() }
      else if (k === 'y') { e.preventDefault(); redo() }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [undo, redo])

  const canUndo = historyRef.current.past.length > 0
  const canRedo = historyRef.current.future.length > 0
  void histVer // 历史栈在 ref 里，histVer 只用来触发按钮可用态重渲染

  /** 自动布局：按拓扑分层重排，再 fit view */
  const autoLayout = useCallback(() => {
    snapshot()
    setNodes((ns) => layoutNodes(ns, stateRef.current.edges))
    markDirty()
    setNotice('已自动布局（按上游 → 下游分层）')
    setTimeout(() => fitView({ padding: 0.18, duration: 300 }), 60)
  }, [snapshot, setNodes, fitView])

  // 删除是 React Flow 内部先改再回调：在 change 进状态前快照，撤销才能还原
  const onNodesChangeGuarded = useCallback((changes) => {
    if (changes.some((c) => c.type === 'remove')) snapshot()
    onNodesChange(changes)
  }, [onNodesChange, snapshot])
  const onEdgesChangeGuarded = useCallback((changes) => {
    if (changes.some((c) => c.type === 'remove')) snapshot()
    onEdgesChange(changes)
  }, [onEdgesChange, snapshot])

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
    snapshot()
    setError(null)
    const id = uid('e')
    const base = { ...conn, id }
    const st = nodeTypeOf(conn.source)
    setEdges((es) => addEdge(decorateEdge(base, null, st), es))
    markDirty()
    setNotice('已连线：' + (HANDLE_LABEL[conn.sourceHandle] || conn.sourceHandle)
      + ' → ' + (HANDLE_LABEL[conn.targetHandle] || conn.targetHandle))
  }, [connectionError, nodeTypeOf, setEdges, snapshot])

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

  /**
   * 审片评估：对 render 节点的成片调后端（技术检测 + 视觉评分），结果写回节点 outputs.review。
   * 与 runNode 分开：不执行节点、不生图/生视频，只读成片 + 调视觉理解。
   */
  const reviewNode = useCallback(async (node) => {
    const id = node.id
    const film = node.data?.outputs?.url || node.outputs?.url
    if (!film) { setError('还没有成片：先点「拼接成片」再审片'); return }
    setReviewing((r) => ({ ...r, [id]: true }))
    setError(null)
    try {
      const res = await axios.post(`/api/canvas-projects/${canvasId}/review`,
        { nodeId: id }, { timeout: 600000 })
      const review = res.data?.review
      if (res.data?.graph) applyGraph(res.data.graph)
      if (review) {
        patchNode(id, {}, {
          quiet: true,
          outputs: { ...(node.data?.outputs || {}), review },
        })
        setNotice(`审片完成：${review.total} 分 · ${review.grade} · ${review.verdict}`)
      }
      if (res.data?.canvas) setCanvas(res.data.canvas)
      return review
    } catch (e) {
      setError('审片失败：' + (e.response?.data?.error || e.message))
      return null
    } finally {
      setReviewing((r) => ({ ...r, [id]: false }))
    }
  }, [canvasId, applyGraph, patchNode])

  // ---------- 画风 ----------

  /**
   * 选画风：内置风格传 {styleId}，参考图传 {refImage}（后端用 magpie 视觉模型看图出风格 token）。
   * 后端把 style 写进图根并同步到分镜/资产节点，这里是整图刷新。
   */
  const applyStyle = useCallback(async (payload) => {
    if (!canvasId || !payload) return null
    setStyleBusy(true)
    setError(null)
    try {
      const res = await axios.post(`/api/canvas-projects/${canvasId}/style`, payload, { timeout: 300000 })
      if (res.data?.style) {
        setCanvasStyle(res.data.style)
        styleRef.current = res.data.style
      }
      if (res.data?.graph) applyGraph(res.data.graph)
      if (res.data?.canvas) setCanvas(res.data.canvas)
      setNotice(`画风已设置：${res.data?.style?.label || ''}${res.data?.style?.token ? '（token 已注入分镜与帧图提示词）' : ''}`)
      return res.data?.style || null
    } catch (e) {
      setError('设置画风失败：' + (e.response?.data?.error || e.message))
      return null
    } finally {
      setStyleBusy(false)
    }
  }, [canvasId, applyGraph])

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

  /** 单镜应用：只替换第 index 镜，其余镜头原样保留（评论式局部重生成） */
  const applyShotSuggestion = useCallback((nodeId, index, incoming) => {
    const node = getNodes().find((n) => n.id === nodeId)
    if (!node) return
    const existing = node.data?.outputs?.shots || []
    const target = existing[index]
    if (!target) return
    const list = Array.isArray(incoming) ? incoming : []
    // 模型可能只回一镜，也可能回整套：优先按 id 匹配，其次长度一致时按下标，最后取第一条
    const picked = list.find((s) => s?.id && s.id === target.id)
      || (list.length === existing.length ? list[index] : list[0])
    if (!picked) return
    const next = existing.map((s, i) => i === index
      ? { ...s, ...picked, id: target.id || picked.id, shotIndex: s.shotIndex ?? picked.shotIndex }
      : s)
    patchNode(nodeId, { status: 'done', note: next.length + ' 镜' }, { outputs: { shots: next } })
    setNotice(`第 ${index + 1} 镜已重生成，其余 ${next.length - 1} 镜未改动`)
  }, [getNodes, patchNode])

  // ---------- 新建节点 ----------

  const addNode = useCallback((type, flowPos, extra) => {
    snapshot()
    const n = newNode(type, flowPos, extra)
    setNodes((ns) => [...ns, n])
    markDirty()
    setSelected(n.id)
    setCreateMenu(null)
    return n
  }, [setNodes, snapshot])

  const onPaneDoubleClick = useCallback((evt) => {
    const flow = screenToFlowPosition({ x: evt.clientX, y: evt.clientY })
    setCreateMenu({ flow, screen: { x: evt.clientX, y: evt.clientY } })
  }, [screenToFlowPosition])

  const deleteNode = useCallback((id) => {
    snapshot()
    setNodes((ns) => ns.filter((n) => n.id !== id))
    setEdges((es) => es.filter((e) => e.source !== id && e.target !== id))
    setSelected((s) => (s === id ? null : s))
    markDirty()
  }, [setNodes, setEdges, snapshot])

  // 画布内大图预览（不再开新标签）：点任意缩略图/资产图弹出，Esc 或点遮罩关闭。
  const openLightbox = useCallback((url) => {
    if (!url || typeof url !== 'string') return
    setLightbox(url)
  }, [])

  /** 资产图 → 独立图像节点：放在源节点右侧并自动连线（cast → image） */
  const spawnImageNode = useCallback((url, fromNodeId) => {
    if (!url) { setNotice('这条资产还没有图：先在节点里点「生成」'); return }
    snapshot()
    const src = getNodes().find((n) => n.id === fromNodeId)
    const pos = src
      ? { x: Math.round(((src.position?.x || 0) + 340) / 16) * 16, y: Math.round((src.position?.y || 0) / 16) * 16 }
      : { x: 0, y: 0 }
    const n = newNode('image', pos, { url })
    const nextNodes = [...stateRef.current.nodes, n]
    setNodes(nextNodes)
    if (src) {
      setEdges((es) => [...es, decorateEdge(
        { id: uid('e'), source: src.id, sourceHandle: 'cast', target: n.id, targetHandle: 'cast' }, nextNodes)])
    }
    setSelected(n.id)
    markDirty()
  }, [getNodes, setNodes, setEdges, snapshot, markDirty])

  // ---------- 复刻路线（分镜 / 导演节点上的 C/B/A） ----------

  /** 选中路线：写进节点 data.route（随图落库），并提示该路线的后续动作 */
  const pickRoute = useCallback((nodeId, route) => {
    const meta = ROUTE_META[route]
    if (!meta) return
    snapshot()
    patchNode(nodeId, { route }, { quiet: true })
    markDirty()
    setNotice(`已选路线 ${route} · ${meta.label}：${meta.next}`)
  }, [patchNode, snapshot])

  /**
   * 按路线追加后续节点：位置自动布局在当前图最右侧一列，
   * 连线按 EDGE_RULES 合法接（shots→shot / image→firstFrame / board→board / story→story）。
   */
  const appendRouteNodes = useCallback((nodeId, route) => {
    const src = getNodes().find((n) => n.id === nodeId)
    const meta = ROUTE_META[route]
    if (!src || !meta) return
    snapshot()
    const maxX = stateRef.current.nodes.reduce((m, n) => Math.max(m, n.position?.x || 0), src.position?.x || 0)
    const baseX = maxX + 360
    const baseY = src.position?.y || 0
    const created = []
    const newEdges = []
    const add = (type, dy, extra) => {
      const n = newNode(type, { x: baseX, y: baseY + dy }, extra)
      created.push(n)
      return n
    }
    const link = (s, sh, t, th) => {
      newEdges.push(decorateEdge({ id: uid('e'), source: s.id, target: t.id, sourceHandle: sh, targetHandle: th },
        [...stateRef.current.nodes, ...created]))
    }
    if (route === 'C') {
      // 逐镜换图重生：分镜 → 帧图 → 视频
      const kf = add('keyframe', 0, { shotIndex: 1 })
      const vd = add('video', 260, { duration: 5 })
      link(src, 'shots', kf, 'shot')
      link(kf, 'image', vd, 'firstFrame')
      link(src, 'shots', vd, 'shot')
    } else if (route === 'B') {
      // 风格参考 + 动作迁移：分镜 → 板图（定画风）→ 视频
      const bd = add('board', 0, { note: '风格参考：动作编排沿用上游分镜' })
      const vd = add('video', 260, { duration: 5 })
      link(src, 'shots', bd, 'shots')
      link(bd, 'board', vd, 'board')
      link(src, 'shots', vd, 'shot')
    } else {
      // 借壳重拍：新剧情 → 重写分镜
      const tx = add('text', 0, { story: '' })
      const sb = add('storyboard', 260, { style: src.data?.style || '写实电影感' })
      link(tx, 'story', sb, 'story')
    }
    setNodes((ns) => [...ns, ...created])
    setEdges((es) => [...es, ...newEdges])
    setSelected(created[0]?.id || nodeId)
    markDirty()
    setNotice(`已按路线 ${route} 追加 ${created.length} 个节点：${meta.append}`)
    setTimeout(() => fitView({ padding: 0.18, duration: 300 }), 60)
  }, [getNodes, setNodes, setEdges, snapshot, fitView])

  /** 拖入画布：左侧节点面板给节点类型；任意图像（资产图/帧图/板图）给图片 URL → 建独立「图像」节点 */
  const onDrop = useCallback((evt) => {
    evt.preventDefault()
    const p = screenToFlowPosition({ x: evt.clientX, y: evt.clientY })
    const pos = { x: Math.round(p.x / 16) * 16, y: Math.round(p.y / 16) * 16 }
    const img = evt.dataTransfer.getData('application/canvas-image')
    if (img) {
      snapshot()
      const n = newNode('image', pos, { url: img })
      setNodes((ns) => [...ns, n])
      setSelected(n.id)
      markDirty()
      setNotice('已从图片创建「图像」节点')
      return
    }
    const type = evt.dataTransfer.getData('application/reactflow')
    if (!type || !NODE_META[type]) return
    addNode(type, pos)
  }, [screenToFlowPosition, addNode, snapshot, setNodes, markDirty])

  /** 时间线点击：选中节点并居中 */
  const focusNode = useCallback((id) => {
    const n = getNodes().find((x) => x.id === id)
    setSelected(id)
    if (n) setCenter((n.position?.x || 0) + 140, (n.position?.y || 0) + 70, { zoom: 1, duration: 400 })
  }, [getNodes, setCenter])

  // ---------- 派生统计 ----------

  const stats = useMemo(() => {
    const byType = {}
    let shots = 0, duration = 0, videos = 0, film = '', pendingShots = false
    for (const n of nodes) {
      byType[n.type] = (byType[n.type] || 0) + 1
      const outs = n.data?.outputs
      if (n.type === 'storyboard' || n.type === 'director') {
        const list = outs?.shots || []
        // 分镜节点还没产出镜列表：显示「分镜待生成」而不是误导性的「0 镜」
        if (!list.length && n.data?.status !== 'done') pendingShots = true
        shots += list.length
        duration += list.reduce((s, x) => s + (Number(x.duration) || 0), 0)
      }
      if (n.type === 'video' && outs?.url) videos++
      if (n.type === 'render' && outs?.url) film = outs.url
    }
    return { byType, shots, duration, videos, film, count: nodes.length, pendingShots }
  }, [nodes])

  // 成片产出后自动展开画布内预览（同一地址只自动展开一次）
  const lastFilmRef = useRef('')
  useEffect(() => {
    if (stats.film && stats.film !== lastFilmRef.current) {
      lastFilmRef.current = stats.film
      setPreviewOpen(true)
    }
  }, [stats.film])

  const castLedger = useMemo(() => {
    const characters = [], scenes = [], props = [], seen = new Set()
    for (const n of nodes) {
      if (n.type !== 'cast') continue
      for (const [list, prefix] of [[n.data?.characters || [], 'ch'], [n.data?.scenes || [], 'sc'], [n.data?.props || [], 'pr']]) {
        const bucket = prefix === 'ch' ? characters : prefix === 'sc' ? scenes : props
        for (const it of list) {
          const k = it.id || it.name
          if (k && !seen.has(prefix + k)) { seen.add(prefix + k); bucket.push({ ...it, nodeId: n.id }) }
        }
      }
    }
    return { characters, scenes, props }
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
    reviewNode,
    patchNode,
    deleteNode,
    pickRoute,
    appendRouteNodes,
    spawnImageNode,
    applyStyle,
    canvasStyle,
    styleBusy,
    running,
    reviewing,
    nodes,
    edges,
    openLightbox,
    notice: setNotice,
    openAssets: () => { loadAssets(); setAssetPicker({ nodeId: selected }) },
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
          {graphReady ? (
            <span>{stats.count} 节点 · {stats.pendingShots ? '分镜待生成' : `${stats.shots} 镜`} · {stats.duration}s · {castLedger.characters.length + castLedger.scenes.length + castLedger.props.length} 资产</span>
          ) : (
            <span className="flex items-center gap-1.5 text-text-muted" aria-busy="true">
              <span className="h-3 w-20 rounded bg-bg-elevated animate-pulse" />
              <span className="h-3 w-10 rounded bg-bg-elevated animate-pulse" />
              加载中…
            </span>
          )}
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
          <div className="flex items-center rounded-md border border-border-default overflow-hidden">
            {VIEW_MODES.map((v) => {
              const Icon = v.icon
              const active = viewMode === v.id
              return (
                <button key={v.id} onClick={() => setViewMode(v.id)} title={`${v.label}视图`}
                  className={`px-2 py-1.5 text-xs flex items-center gap-1 ${active
                    ? 'bg-primary/20 text-primary' : 'text-text-secondary hover:text-text-primary'}`}>
                  <Icon className="w-3.5 h-3.5" /> {v.label}
                </button>
              )
            })}
          </div>
          <ToolbarButton onClick={openHistory} title="历史版本（每次保存前自动快照，可一键恢复）">
            <History className="w-3.5 h-3.5" /> 历史
          </ToolbarButton>
          <ToolbarButton onClick={undo} title="撤销 (Ctrl+Z)" disabled={!canUndo}>
            <Undo2 className="w-3.5 h-3.5" />
          </ToolbarButton>
          <ToolbarButton onClick={redo} title="重做 (Ctrl+Shift+Z)" disabled={!canRedo}>
            <Redo2 className="w-3.5 h-3.5" />
          </ToolbarButton>
          <ToolbarButton onClick={autoLayout} title="自动布局（按上游 → 下游分层）">
            <LayoutDashboard className="w-3.5 h-3.5" /> 布局
          </ToolbarButton>
          <ToolbarButton onClick={() => fitView({ padding: 0.18, duration: 250 })} title="缩放适配（fit view）">
            <Maximize className="w-3.5 h-3.5" /> fit
          </ToolbarButton>
          <ToolbarButton onClick={() => setPaletteOpen((v) => !v)} title={paletteOpen ? '收起节点面板' : '展开节点面板'}>
            {paletteOpen ? <PanelLeftClose className="w-3.5 h-3.5" /> : <PanelLeftOpen className="w-3.5 h-3.5" />}
          </ToolbarButton>
          {stats.film && (
            <ToolbarButton onClick={() => setPreviewOpen((v) => !v)} title="成片预览（画布内播放）">
              <PlayCircle className="w-3.5 h-3.5" /> 预览
            </ToolbarButton>
          )}
          <ToolbarButton onClick={loadTemplate} title="载入标准工作流模板（剧情→资产→分镜→帧图→视频→成片）">
            <LayoutTemplate className="w-3.5 h-3.5" /> 模板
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

      {(error || notice || conflict) && (
        <div className="shrink-0 px-4 py-1.5 space-y-1">
          {conflict && (
            <div className="px-3 py-1.5 rounded-md bg-amber-500/10 border border-amber-500/30 text-xs text-amber-300 flex items-start gap-1.5 flex-wrap">
              <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span className="flex-1 min-w-[200px]">{conflict}</span>
              <button onClick={openHistory}
                className="px-2 py-0.5 rounded bg-amber-500/20 border border-amber-500/40 text-amber-200 hover:bg-amber-500/30 flex items-center gap-1">
                <History className="w-3 h-3" /> 查看历史版本
              </button>
              <button onClick={() => persist(false, true)} disabled={saving}
                className="px-2 py-0.5 rounded bg-red-500/15 border border-red-500/40 text-red-300 hover:bg-red-500/25 disabled:opacity-50">
                强制覆盖
              </button>
              <button onClick={() => setConflict(null)} className="text-amber-400/70 hover:text-amber-200">
                <X className="w-3.5 h-3.5" />
              </button>
            </div>
          )}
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
          onDragOver={(e) => { e.preventDefault(); e.dataTransfer.dropEffect = 'move' }}
          onDrop={onDrop}
          onDoubleClick={(e) => {
            // v13 无 onPaneDoubleClick prop：在包装层拦截空白画布双击
            if (e.target.closest && e.target.closest('.react-flow__pane')) onPaneDoubleClick(e)
          }}>
          <ReactFlow
            nodes={nodesWithCast}
            edges={edges}
            onNodesChange={onNodesChangeGuarded}
            onEdgesChange={onEdgesChangeGuarded}
            onNodeDragStart={snapshot}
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

        {/* 列表视图：节点表格（id / 类型 / 状态 / 产物 / 时长） */}
        {viewMode === 'list' && (
          <NodeTableView nodes={nodes}
            onFocus={(id) => { setViewMode('canvas'); setTimeout(() => focusNode(id), 60) }} />
        )}

        {/* 网格视图：产物缩略图墙（图 / 视频） */}
        {viewMode === 'grid' && (
          <OutputGallery nodes={nodes}
            onFocus={(id) => { setViewMode('canvas'); setTimeout(() => focusNode(id), 60) }} />
        )}

        {/* 左侧节点面板：拖入画布 / 点击新建 */}
        <NodePalette
          open={paletteOpen}
          onToggle={() => setPaletteOpen(false)}
          onAdd={(t) => addNode(t, { x: 40 + nodes.length * 12, y: 40 + nodes.length * 12 })} />

        {/* 画布内成片播放器：成片产出后直接播放 */}
        <PreviewPlayer url={stats.film} open={previewOpen} onToggle={() => setPreviewOpen((v) => !v)} />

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
                双击画布任意位置新建节点，或直接载入标准工作流模板：<br />
                剧情(text) → 资产台账(cast) → 分镜(storyboard) → 帧图(keyframe) → 视频(video) → 成片(render)。
              </p>
              <div className="flex items-center justify-center gap-2">
                <button onClick={loadTemplate}
                  className="px-3 py-1.5 rounded-md text-xs bg-primary text-white hover:opacity-90 flex items-center gap-1.5">
                  <LayoutTemplate className="w-3.5 h-3.5" /> 载入标准工作流模板
                </button>
                <button onClick={() => addNode('text', { x: 0, y: 0 }, { story: '' })}
                  className="px-3 py-1.5 rounded-md text-xs bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1.5">
                  <Type className="w-3.5 h-3.5" /> 只建剧情节点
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
            onApplyShot={applyShotSuggestion}
            onRun={(chain) => runNode(selectedNode, { chain })}
            onPatch={(patch) => patchNode(selectedNode.id, patch)}
            onOpenAssets={() => { loadAssets(); setAssetPicker({ nodeId: selectedNode.id }) }} />
        )}

        {assetPicker && (
          <AssetPickerModal
            assets={assets}
            loading={!assets}
            onClose={() => setAssetPicker(null)}
            onPick={(kind, item) => {
              const meta = LEDGER_BY_KIND[kind]
              let nodeId = assetPicker.nodeId || nodes.find((n) => n.type === 'cast')?.id
              let data = nodes.find((n) => n.id === nodeId)?.data
              if (!nodeId) {
                const created = addNode('cast', screenToFlowPosition({ x: window.innerWidth / 2, y: window.innerHeight / 2 }))
                nodeId = created.id
                data = created.data
              }
              data = data || { characters: [], scenes: [], props: [] }
              const id = nextCastId(meta.prefix, data[meta.key] || [])
              const entry = kind === 'character'
                ? { id, name: item.name, identity: item.identity || '', prompt: '', cardUrl: item.url || '', locked: false }
                : kind === 'scene'
                  ? { id, name: item.name, anchor: item.anchor || '', lighting: item.lighting || '', prompt: '', cardUrl: item.url || '', locked: false }
                  : { id, name: item.name, identity: item.identity || '', prompt: '', cardUrl: item.url || '', locked: false }
              patchNodeData(nodeId, { ...data, [meta.key]: [...(data[meta.key] || []), entry] })
              setAssetPicker(null)
              setNotice(`已从资产库加入${meta.label}：${item.name}`)
            }} />
        )}
      </div>

      {/* 底部时间线：clips 顺序 + 时长，点击跳对应节点 */}
      <Timeline
        nodes={nodes}
        edges={edges}
        selected={selected}
        open={timelineOpen}
        onToggle={() => setTimelineOpen((v) => !v)}
        onSelect={focusNode} />

      <VersionHistoryDrawer
        open={historyOpen}
        versions={versions}
        loading={versionsLoading}
        restoringId={restoringId}
        onClose={() => setHistoryOpen(false)}
        onRestore={restoreVersion} />

      {/* 画布内大图预览：任意缩略图/资产图点击弹出，Esc / 点遮罩 / 点关闭按钮退出 */}
      {lightbox && (
        <div className="fixed inset-0 z-[100] bg-black/80 flex items-center justify-center p-8"
          onClick={() => setLightbox(null)}>
          <img src={lightbox} alt="" onClick={(e) => e.stopPropagation()}
            onError={(e) => { e.target.style.opacity = 0 }}
            onLoad={(e) => { e.target.style.opacity = 1; e.target.nextElementSibling?.classList.add('hidden') }}
            className="max-w-full max-h-full object-contain rounded-md shadow-2xl" />
          <div className="hidden absolute text-white/70 text-sm">
            图片加载失败：{lightbox}
            <br />（可能是相对路径在外部地址 / 文件已被清理）
          </div>
          <div className="absolute top-4 right-4 flex items-center gap-2">
            <a href={lightbox} target="_blank" rel="noreferrer"
              className="px-2 py-1 rounded bg-white/10 text-white/80 text-xs hover:bg-white/20">原始文件</a>
            <button onClick={() => setLightbox(null)}
              className="px-2 py-1 rounded bg-white/10 text-white/80 text-xs hover:bg-white/20">关闭 (Esc)</button>
          </div>
        </div>
      )}
    </div>
  )

  function loadAssets() {
    if (assets) return
    axios.get('/api/projects', { timeout: 30000 })
      .then((res) => {
        const chars = [], scenes = [], props = []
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
            for (const pr of obj.props || obj.prop || obj.items || []) {
              if (!pr?.name) continue
              props.push({
                name: pr.name,
                url: pr.imageUrl || pr.propUrl || pr.url || '',
                identity: pr.identity || pr.description || '',
                from: p.name,
              })
            }
          }
        }
        setAssets({
          characters: dedupeByName(chars),
          scenes: dedupeByName(scenes),
          props: dedupeByName(props),
        })
      })
      .catch(() => setAssets({ characters: [], scenes: [], props: [] }))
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

/**
 * 自动布局：按最长路径分层（上游在左、下游在右），同层按当前 y 排序。
 * 不用外部布局库：节点图是 DAG（连线校验已禁环），拓扑最长路径足够稳。
 */
function layoutNodes(ns, es) {
  if (!ns.length) return ns
  const ids = new Set(ns.map((n) => n.id))
  const indeg = new Map(ns.map((n) => [n.id, 0]))
  const out = new Map(ns.map((n) => [n.id, []]))
  for (const e of es) {
    if (!ids.has(e.source) || !ids.has(e.target) || e.source === e.target) continue
    out.get(e.source).push(e.target)
    indeg.set(e.target, (indeg.get(e.target) || 0) + 1)
  }
  const depth = new Map(ns.map((n) => [n.id, 0]))
  const queue = ns.filter((n) => !indeg.get(n.id)).map((n) => n.id)
  if (!queue.length) queue.push(ns[0].id)
  const queued = new Set(queue)
  while (queue.length) {
    const id = queue.shift()
    for (const t of out.get(id) || []) {
      depth.set(t, Math.max(depth.get(t) || 0, (depth.get(id) || 0) + 1))
      indeg.set(t, (indeg.get(t) || 1) - 1)
      if (indeg.get(t) <= 0 && !queued.has(t)) { queued.add(t); queue.push(t) }
    }
  }
  const COL = 340, ROW = 240
  const cols = new Map()
  for (const n of ns) {
    const d = depth.get(n.id) || 0
    if (!cols.has(d)) cols.set(d, [])
    cols.get(d).push(n)
  }
  const pos = new Map()
  for (const [d, list] of [...cols.entries()].sort((a, b) => a[0] - b[0])) {
    list.sort((a, b) => (a.position?.y || 0) - (b.position?.y || 0))
    list.forEach((n, i) => pos.set(n.id, { x: d * COL, y: i * ROW }))
  }
  return ns.map((n) => ({ ...n, position: pos.get(n.id) || n.position }))
}

/**
 * 时间线数据：优先按成片节点的连线顺序取视频片段，没有成片时按视频节点位置排。
 * 没有视频节点时退化成上游分镜的镜列表（点击跳到对应帧图/分镜节点）。
 */
function timelineClips(nodes, edges) {
  const videos = nodes.filter((n) => n.type === 'video')
  const render = nodes.find((n) => n.type === 'render')
  const ordered = []
  if (render) {
    for (const e of edges.filter((e) => e.target === render.id)) {
      const v = videos.find((n) => n.id === e.source)
      if (v && !ordered.includes(v)) ordered.push(v)
    }
  }
  for (const v of [...videos].sort((a, b) => (a.position?.y || 0) - (b.position?.y || 0) || (a.position?.x || 0) - (b.position?.x || 0))) {
    if (!ordered.includes(v)) ordered.push(v)
  }
  if (ordered.length) {
    return ordered.map((v) => ({
      id: v.id,
      label: v.data?.clipId || v.data?.title || '视频',
      duration: Number(v.data?.duration) || Number(v.data?.outputs?.duration) || 5,
      url: v.data?.outputs?.url || '',
      status: v.data?.status || 'idle',
    }))
  }
  const sb = nodes.find((n) => (n.type === 'storyboard' || n.type === 'director') && (n.data?.outputs?.shots || []).length)
  const shots = sb?.data?.outputs?.shots || []
  return shots.map((s, i) => {
    const kf = nodes.find((n) => n.type === 'keyframe' && (n.data?.clipId === s.id || n.data?.shotIndex === i + 1))
    return {
      id: kf?.id || sb.id,
      label: s.name || s.id || `镜${i + 1}`,
      duration: Number(s.duration) || 5,
      url: kf?.data?.outputs?.url || '',
      status: kf?.data?.status || 'idle',
    }
  })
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
      return `首帧已生成${out.refImages?.length ? `（注入 ${out.refImages.length} 张资产参考图）` : ''}`
    case 'board':
      return `板图已生成：${out.panels || 0} 格`
    case 'preview':
      return `预演已生成：${out.shotCount || 0} 镜 / ${out.totalDuration || 0}s（12fps 低清）`
        + (out.missing?.length ? `，缺帧图 ${out.missing.length} 镜` : '')
        + (out.url ? '' : '，暂无可拼镜头')
    case 'video':
      return `视频已生成：${out.url || ''}`
    case 'render':
      return `拼接完成：${out.clips || 0} 段 / 实际 ${out.actualDuration || '?'}s`
        + (out.durationMatch === false ? '（与预期时长不符，检查上游片段）' : '')
    case 'cast':
      return `台账校验：${(out.characters || []).length} 人物 / ${(out.scenes || []).length} 场景 / ${(out.props || []).length} 道具`
        + (out.missingImages?.length ? `，缺图 ${out.missingImages.length} 项` : '')
    case 'skill': {
      const text = out.prompt || out.text || out.polished || out.story || ''
      return `Skill 完成${out.runId ? `：${out.runId}` : ''}${text ? ` · ${String(text).slice(0, 60)}` : ''}`
    }
    default:
      return '节点执行完成'
  }
}

function ToolbarButton({ onClick, title, children, disabled }) {
  return (
    <button onClick={onClick} title={title} disabled={disabled}
      className="px-2 py-1.5 rounded-md text-xs bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1 disabled:opacity-40 disabled:cursor-not-allowed">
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
  const types = ['text', 'storyboard', 'cast', 'board', 'keyframe', 'video', 'render', 'skill']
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

// ==================== 节点面板 / 时间线 / 预览 ====================

/** 左侧节点面板：可拖入画布（HTML5 drag），也可点击在画布左上角新建 */
function NodePalette({ open, onToggle, onAdd }) {
  if (!open) return null
  const types = ['text', 'cast', 'storyboard', 'board', 'preview', 'keyframe', 'video', 'render', 'skill', 'image']
  return (
    <aside className="absolute top-12 left-2 bottom-2 z-10 w-[134px] rounded-lg border border-border-default bg-bg-elevated/95 backdrop-blur flex flex-col overflow-hidden">
      <div className="px-2 py-1.5 border-b border-border-default flex items-center gap-1">
        <span className="text-[10px] text-text-secondary flex-1">节点面板</span>
        <button onClick={onToggle} title="收起" className="text-text-muted hover:text-text-primary">
          <PanelLeftClose className="w-3 h-3" />
        </button>
      </div>
      <div className="flex-1 overflow-y-auto p-1.5 space-y-1">
        {types.map((t) => {
          const M = NODE_META[t]
          const Icon = M.icon
          return (
            <button key={t} draggable
              onDragStart={(e) => {
                e.dataTransfer.setData('application/reactflow', t)
                e.dataTransfer.effectAllowed = 'move'
              }}
              onClick={() => onAdd(t)}
              title={`${M.label}：${M.hint}\n拖入画布，或点击新建`}
              className="w-full text-left px-1.5 py-1 rounded-md bg-bg-surface border border-border-default hover:border-border-active flex items-center gap-1.5 cursor-grab active:cursor-grabbing">
              <span className="w-5 h-5 rounded shrink-0 flex items-center justify-center"
                style={{ background: M.color + '22', color: M.color }}>
                <Icon className="w-3 h-3" />
              </span>
              <span className="min-w-0">
                <span className="block text-[11px] text-text-primary truncate">{M.label}</span>
                <span className="block text-[8px] text-text-muted font-mono">{t}</span>
              </span>
            </button>
          )
        })}
      </div>
      <p className="px-2 py-1.5 border-t border-border-default text-[9px] text-text-muted leading-snug">
        拖入画布 · 或点击新建
      </p>
    </aside>
  )
}

/** 底部时间线：按 clips 顺序 + 时长排布（宽度随时长），点击跳到对应节点 */
function Timeline({ nodes, edges, selected, open, onToggle, onSelect }) {
  const clips = useMemo(() => timelineClips(nodes, edges), [nodes, edges])
  const total = clips.reduce((s, c) => s + c.duration, 0)
  const PX = 13
  return (
    <div className="shrink-0 border-t border-border-default bg-bg-elevated/80">
      <div className="px-3 py-1 flex items-center gap-2">
        <Clock className="w-3 h-3 text-text-muted" />
        <span className="text-[11px] text-text-secondary">时间线</span>
        <span className="text-[10px] text-text-muted">{clips.length} 段 · {total}s</span>
        <button onClick={onToggle} title={open ? '收起时间线' : '展开时间线'}
          className="ml-auto text-text-muted hover:text-text-primary flex items-center gap-0.5 text-[10px]">
          {open ? <ChevronDown className="w-3 h-3" /> : <ChevronUp className="w-3 h-3" />}
        </button>
      </div>
      {open && (
        <div className="px-3 pb-2">
          {clips.length === 0 ? (
            <p className="text-[10px] text-text-muted py-1">还没有片段：先出分镜或视频，时间线会自动按镜排布。</p>
          ) : (
            <>
              <div className="flex items-stretch gap-0.5 overflow-x-auto pb-1">
                {clips.map((c, i) => (
                  <button key={`${c.id}-${i}`} onClick={() => onSelect(c.id)}
                    style={{ width: Math.max(58, Math.round(c.duration * PX)) }}
                    title={`${c.label} · ${c.duration}s${c.url ? ' · 已有产物' : ''}\n点击跳到对应节点`}
                    className={`shrink-0 rounded border px-1 py-0.5 text-left flex flex-col justify-between gap-0.5 ${
                      selected === c.id ? 'border-primary bg-primary/15' : 'border-border-default bg-bg-surface hover:border-border-active'}`}>
                    <span className="flex items-center gap-1 text-[9px] text-text-primary truncate">
                      <span className={`w-1.5 h-1.5 rounded-full shrink-0 ${
                        c.url ? 'bg-emerald-400' : c.status === 'running' ? 'bg-amber-400' : 'bg-gray-500'}`} />
                      {c.label}
                    </span>
                    <span className="h-2.5 rounded-sm bg-primary/25" style={{ width: `${Math.min(100, 30 + c.duration * 5)}%` }} />
                    <span className="text-[8px] text-text-muted">{c.duration}s</span>
                  </button>
                ))}
              </div>
              <div className="flex items-center justify-between text-[8px] text-text-muted font-mono">
                <span>0s</span><span>{Math.round(total / 2)}s</span><span>{total}s</span>
              </div>
            </>
          )}
        </div>
      )}
    </div>
  )
}

/** 画布内成片播放器（video 元素）：成片产出后自动展开，可折叠 */
function PreviewPlayer({ url, open, onToggle }) {
  if (!url || !open) return null
  return (
    <div className="absolute bottom-3 left-1/2 -translate-x-1/2 z-20 w-[360px] max-w-[80vw] rounded-lg border border-border-default bg-bg-surface shadow-lg overflow-hidden">
      <div className="px-2 py-1 flex items-center gap-1.5 border-b border-border-default">
        <PlayCircle className="w-3.5 h-3.5 text-cyan-300" />
        <span className="text-[10px] text-text-primary flex-1">成片预览</span>
        <button onClick={onToggle} title="收起预览" className="text-text-muted hover:text-text-primary">
          <ChevronDown className="w-3 h-3" />
        </button>
      </div>
      <video controls src={url} className="w-full max-h-[200px] bg-black" />
    </div>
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
  const [help, setHelp] = useState(false)
  const io = meta.io || { in: [], out: [] }
  const helpText = `${meta.label}｜输入：${io.in.join(' / ')}｜输出：${io.out.join(' / ')}\n${meta.desc || ''}`
  // 有产物 = 状态徽标之外还能「重跑」；缩略图由各节点类型自己渲染（产物 URL 不同）
  const hasOutput = Boolean(data?.outputs?.url || data?.outputs?.shots?.length || data?.outputs?.film)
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
        <button onClick={() => setHelp((h) => !h)} title={helpText}
          className={`shrink-0 ${help ? 'text-primary' : 'text-text-muted hover:text-text-secondary'}`}>
          <Info className="w-3 h-3" />
        </button>
        <span className={`px-1 py-0.5 rounded text-[9px] border shrink-0 ${status.cls}`}>
          {running && data?.status !== 'running' ? '执行中' : status.label}
        </span>
      </div>

      {help && (
        <div className="mx-2.5 mt-1 rounded bg-bg-elevated border border-border-default px-1.5 py-1 space-y-0.5">
          <p className="text-[9px] text-text-secondary leading-snug">{meta.desc}</p>
          <p className="text-[9px] text-text-muted leading-snug">
            输入：{io.in.join(' / ')}<br />输出：{io.out.join(' / ')}
          </p>
          {meta.next && <p className="text-[9px] text-primary/90 leading-snug">{meta.next}</p>}
        </div>
      )}

      {/* 来源追溯：这个节点吃的是哪几个上游节点的哪个输出（板图/视频/帧图都看得见） */}
      {(() => {
        const ups = (ACTIONS.edges || []).filter((e) => e.target === id)
        if (!ups.length) return null
        const byId = new Map((ACTIONS.nodes || []).map((n) => [n.id, n]))
        return (
          <div className="mx-2.5 mt-1 flex flex-wrap items-center gap-0.5">
            <span className="text-[8px] text-text-muted">← 上游</span>
            {ups.slice(0, 6).map((e) => {
              const s = byId.get(e.source)
              if (!s) return null
              const label = `${s.data?.title || NODE_META[s.type]?.label || s.type}·${HANDLE_LABEL[e.sourceHandle] || e.sourceHandle || ''}`
              return (
                <span key={e.id} title={`${s.id} ${label} → ${HANDLE_LABEL[e.targetHandle] || e.targetHandle || ''}`}
                  className="px-1 rounded text-[8px] border border-border-default bg-bg-elevated text-text-secondary truncate max-w-[110px]">
                  {label}
                </span>
              )
            })}
            {ups.length > 6 && <span className="text-[8px] text-text-muted">+{ups.length - 6}</span>}
          </div>
        )
      })()}

      <div className="px-2.5 py-1.5 space-y-1.5">
        {children}
        {data?.next && (
          <p className="text-[9px] text-primary/90 leading-snug line-clamp-2" title={data.next}>→ {data.next}</p>
        )}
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
          title={hasOutput ? '重跑：覆盖上一次产物' : meta.action}
          className="flex-1 px-1.5 py-1 rounded text-[10px] bg-primary text-white hover:opacity-90 flex items-center justify-center gap-1 disabled:opacity-50">
          {running ? <Loader2 className="w-3 h-3 animate-spin" /> : <Wand2 className="w-3 h-3" />}
          {running ? '执行中…' : hasOutput ? '重跑' : meta.action}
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
  // 图像缩略图可拖进画布（落点自动建独立「图像」节点），点击弹画布内大图。
  const drag = kind !== 'video' ? {
    draggable: true,
    onDragStart: (e) => {
      e.dataTransfer.setData('application/canvas-image', url)
      e.dataTransfer.effectAllowed = 'copy'
    },
  } : {}
  return (
    <button onClick={() => onOpen?.(url)} {...drag}
      title="点击看大图，可拖到画布"
      className="block w-full rounded overflow-hidden border border-border-default bg-bg-elevated">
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

// ---- 画风选择器（内置 8 风格 + 参考图提取） ----
let STYLE_CACHE = null
let STYLE_PROMISE = null

/** 内置画风库（后端 style_tokens.json）；模块级缓存，多个节点共享一次请求。 */
function loadStyleCatalog() {
  if (STYLE_CACHE) return Promise.resolve(STYLE_CACHE)
  if (!STYLE_PROMISE) {
    STYLE_PROMISE = axios.get('/api/canvas-projects/styles', { timeout: 15000 })
      .then((r) => { STYLE_CACHE = r.data?.styles || []; return STYLE_CACHE })
      .catch(() => { STYLE_PROMISE = null; return [] })
  }
  return STYLE_PROMISE
}

/**
 * 画风选择器：下拉选内置 8 风格，或上传参考图交给 magpie 视觉模型提取风格 token。
 * 画风是画布级（存图根 style），后端会同步到分镜/资产节点并注入提示词。
 */
function StylePicker({ style, busy, onPick }) {
  const [styles, setStyles] = useState(STYLE_CACHE || [])
  const [uploading, setUploading] = useState(false)
  const fileRef = useRef(null)
  useEffect(() => {
    let alive = true
    if (!STYLE_CACHE) loadStyleCatalog().then((l) => { if (alive) setStyles(l) })
    return () => { alive = false }
  }, [])
  const currentId = styles.find((s) => s.id === style?.id || s.label === style?.label)?.id || ''
  const pickFile = async (file) => {
    if (!file) return
    setUploading(true)
    try {
      const fd = new FormData()
      fd.append('file', file)
      const up = await axios.post('/api/image/upload', fd, { timeout: 120000 })
      const url = up.data?.url
      if (!url) throw new Error('上传未返回 url')
      await onPick({ refImage: url })
    } catch (e) {
      ACTIONS.notice?.('参考图上传失败：' + (e.response?.data?.error || e.message))
    } finally {
      setUploading(false)
    }
  }
  return (
    <div className="rounded bg-bg-elevated/60 border border-border-default px-1.5 py-1 space-y-1">
      <div className="flex items-center gap-1">
        <span className="text-[9px] text-text-muted shrink-0">画风</span>
        <select value={currentId} disabled={busy} title="内置画风库（style_tokens.json）"
          onChange={(e) => { if (e.target.value) onPick({ styleId: e.target.value }) }}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-primary">
          <option value="">{styles.length ? '选择内置画风…' : '加载画风库…'}</option>
          {styles.map((s) => <option key={s.id} value={s.id}>{s.label}</option>)}
        </select>
        <button onClick={() => fileRef.current?.click()} disabled={busy || uploading}
          title="上传参考图：视觉模型看图 → 提取风格 token"
          className="px-1 py-0.5 rounded text-[9px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50 flex items-center gap-0.5">
          {uploading || busy ? <Loader2 className="w-2.5 h-2.5 animate-spin" /> : <ImageIcon className="w-2.5 h-2.5" />}
          参考图
        </button>
        <input ref={fileRef} type="file" accept="image/*" className="hidden"
          onChange={(e) => { pickFile(e.target.files?.[0]); e.target.value = '' }} />
      </div>
      {style?.token
        ? <p className="text-[9px] text-text-secondary leading-snug line-clamp-2" title={style.token}>{style.label}：{style.token}</p>
        : <p className="text-[9px] text-text-muted leading-snug">未选画风：分镜与帧图提示词不加风格 token</p>}
      {style?.refImage && (
        <img src={style.refImage} alt="" loading="lazy"
          className="w-full h-[42px] object-cover rounded border border-border-default" />
      )}
    </div>
  )
}

// ---- storyboard ----
function StoryboardNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = data.outputs?.shots || []
  // 单镜回写：continuity 嵌在 outputs.shots[i] 里，patch 时要整体替换 shots 数组；
  // opts.outputs 让 node.outputs 同步（保存时后端读 node.outputs，只改 data.outputs 会丢）
  const patchShot = (i, patch) => {
    const next = { ...(data.outputs || {}), shots: shots.map((s, j) => (j === i ? { ...s, ...patch } : s)) }
    ctx.onPatch({ outputs: next }, { outputs: next })
  }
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
          镜数
          <input type="number" min={1} max={24} value={data.maxShots ?? 6}
            onChange={(e) => ctx.onPatch({ maxShots: Number(e.target.value) || 6 })}
            className="w-9 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
          ~
          <input type="number" min={1} max={24} value={data.minShots ?? 4}
            onChange={(e) => ctx.onPatch({ minShots: Number(e.target.value) || 4 })}
            className="w-9 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
          镜
        </label>
      </div>

      {/* 画风：画布级 style 锁（内置 8 风格 / 参考图提取 token） */}
      <StylePicker style={ctx.canvasStyle || (data.style ? { label: data.style, token: data.styleToken } : null)}
        busy={ctx.styleBusy} onPick={ctx.onPickStyle} />

      {/* 复刻路线：C 换皮直出 / B 风格·动作迁移 / A 借壳重拍（写入 data.route，随图落库） */}
      <div className="rounded bg-bg-elevated/60 border border-border-default px-1.5 py-1 space-y-1">
        <div className="flex items-center gap-1 flex-wrap">
          <span className="text-[9px] text-text-muted">复刻路线</span>
          {ROUTE_IDS.map((id) => {
            const R = ROUTE_META[id]
            const active = data.route === id
            return (
              <button key={id} onClick={() => ctx.onPickRoute(id)}
                title={`${R.label}：保留 ${R.keep}；只换 ${R.swap}`}
                className={`px-1 py-0.5 rounded text-[9px] border transition-colors ${
                  active ? '' : 'bg-bg-surface text-text-secondary border-border-default hover:text-text-primary'}`}
                style={active ? { background: R.color + '22', borderColor: R.color, color: R.color } : undefined}>
                {id} {R.short}
              </button>
            )
          })}
          {data.route && (
            <span className="ml-auto px-1 py-0.5 rounded text-[9px] border"
              style={{
                background: ROUTE_META[data.route].color + '22',
                borderColor: ROUTE_META[data.route].color + '66',
                color: ROUTE_META[data.route].color,
              }}>
              路线 {data.route} · {ROUTE_META[data.route].label}
            </span>
          )}
        </div>
        {data.route && (
          <>
            <p className="text-[9px] text-text-secondary leading-snug">
              保留 {ROUTE_META[data.route].keep} · 只换 {ROUTE_META[data.route].swap}
            </p>
            <p className="text-[9px] text-primary/90 leading-snug">{ROUTE_META[data.route].next}</p>
            <button onClick={() => ctx.onAppendRouteNodes()}
              className="w-full px-1 py-0.5 rounded text-[9px] bg-primary/90 text-white hover:opacity-90 flex items-center justify-center gap-1">
              <Plus className="w-2.5 h-2.5" /> {ROUTE_META[data.route].append}
            </button>
          </>
        )}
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
                {s.startFrameUrl && (
                  <img src={s.startFrameUrl} alt="" loading="lazy"
                    className="mt-1 w-full h-[52px] object-cover rounded border border-border-default" />
                )}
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
                <div className="mt-0.5">
                  <ContinuityEditor compact title="连续性" value={s.continuity}
                    onChange={(next) => patchShot(i, { continuity: next })} />
                  <ContinuityWarnings warnings={s.continuityWarnings} />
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

// ---- board：多格板图 ----
function BoardNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = ctx.upstreamShots || []
  const url = data.outputs?.url
  return (
    <NodeShell id={id} type="board" data={data} selected={selected} {...ctx}>
      <div className="flex items-center gap-1 text-[10px] text-text-muted">
        <LayoutGrid className="w-3 h-3" />
        <span>{shots.length ? `上游 ${shots.length} 镜 → ${shots.length} 格` : '上游无镜列表（先连分镜节点）'}</span>
        <span className="ml-auto px-1 rounded bg-teal-500/10 text-teal-300 border border-teal-500/30">magpie 生图</span>
      </div>
      <textarea rows={2} value={data.note || ''} placeholder="板图补充要求（如：黑白分镜稿、8 格、每格标注镜号）"
        onChange={(e) => ctx.onPatch({ note: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary resize-none leading-snug" />
      <Thumb url={url} kind="image" onOpen={ctx.onOpenLightbox} />
      {(data.outputs?.frameRefs || []).length > 0 && (
        <div className="flex flex-wrap gap-0.5">
          {(data.outputs.frameRefs || []).map((f) => (
            <span key={f.index}
              title={`格${f.index} ${f.shotId}｜${f.shotType || ''}｜角色：${(f.characters || []).join('、') || '无'}｜对白：${f.dialogue || '无'}${f.bubble ? `（气泡 ${f.bubble.anchor}）` : ''}`}
              className={`px-1 rounded text-[9px] border ${f.bubble
                ? 'bg-amber-500/10 text-amber-300 border-amber-500/30'
                : 'bg-bg-elevated text-text-muted border-border-default'}`}>
              格{f.index}{f.bubble ? ' 💬' : ''}
            </span>
          ))}
        </div>
      )}
      <p className="text-[10px] text-text-muted leading-snug">
        输出「板图」→ 连到视频节点的「板图」输入，出视频时自动加入参考图；frameRefs 记录每格镜号/构图/角色/对白气泡位。
      </p>
    </NodeShell>
  )
}

// ---- preview：智能预演（分镜 → 低清帧图 + 12fps 短片段，先验证再高清） ----
function PreviewNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const shots = ctx.upstreamShots || []
  const out = data.outputs || {}
  const plan = out.plan || {}
  const maxShots = Number(data.maxShots) || 6
  return (
    <NodeShell id={id} type="preview" data={data} selected={selected} {...ctx}>
      <div className="flex items-center gap-1 text-[10px] text-text-muted">
        <Clapperboard className="w-3 h-3" />
        <span>{shots.length ? `上游 ${shots.length} 镜 → 最多预演 ${Math.min(shots.length, maxShots)} 镜` : '上游无镜列表（先连分镜节点）'}</span>
        <span className="ml-auto px-1 rounded bg-orange-500/10 text-orange-300 border border-orange-500/30">低清快出</span>
      </div>
      <label className="flex items-center gap-1 text-[10px] text-text-muted">
        最多镜头
        <input type="number" min={1} max={12} value={maxShots}
          onChange={(e) => ctx.onPatch({ maxShots: Math.max(1, Math.min(12, Number(e.target.value) || 1)) })}
          className="w-12 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
        <span className="ml-auto">512x288 · 12fps · 每镜 ≤4s</span>
      </label>
      {out.url && <Thumb url={out.url} kind="video" onOpen={ctx.onOpenLightbox} />}
      {(plan.shots || []).length > 0 && (
        <div className="flex flex-wrap gap-0.5">
          {plan.shots.map((s) => (
            <span key={s.id || s.index}
              title={`镜${s.index} ${s.name || ''}｜${s.duration}s｜${s.imageUrl ? '帧图就绪' : '缺帧图'}`}
              className={`px-1 rounded text-[9px] border ${s.imageUrl
                ? 'bg-bg-elevated text-text-muted border-border-default'
                : 'bg-amber-500/10 text-amber-300 border-amber-500/30'}`}>
              镜{s.index} {s.duration}s{s.imageUrl ? '' : ' 缺图'}
            </span>
          ))}
        </div>
      )}
      {(plan.missing || []).length > 0 && (
        <p className="text-[9px] text-amber-300 leading-snug">缺帧图：{plan.missing.join('、')}（上游帧图节点先出图）</p>
      )}
      <p className="text-[10px] text-text-muted leading-snug">
        输出「预演片段」→ 满意后再把同一批镜连到帧图/视频节点出高清，减少无效高清抽卡。
      </p>
    </NodeShell>
  )
}

// ---- cast：资产台账（人物 / 场景 / 道具：名称 / 提示词 / 参考图 / 生成资产图） ----
function CastNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const [open, setOpen] = useState(false)
  const [genBusy, setGenBusy] = useState({})   // `${kind}:${itemId}` -> true
  const [peek, setPeek] = useState('')          // 无图资产点开的详情卡 `${kind}:${itemId}`
  const set = (patch) => ctx.onPatch(patch)
  const listOf = (k) => data[k.key] || []
  const total = LEDGER_KINDS.reduce((n, k) => n + listOf(k).length, 0)
  const add = (k) => set({
    [k.key]: [...listOf(k), {
      id: nextCastId(k.prefix, listOf(k)), ...k.empty,
      ...(k.kind === 'scene' ? { views: defaultSceneViews() } : {}),
    }],
  })
  const patchItem = (k, itemId, patch) => set({ [k.key]: listOf(k).map((x) => (x.id === itemId ? { ...x, ...patch } : x)) })
  const patchAgeVariant = (k, it, vi, patch) => patchItem(k, it.id, {
    ageVariants: (it.ageVariants || []).map((v, j) => (j === vi ? { ...v, ...patch } : v)),
  })
  const removeItem = (k, itemId) => set({ [k.key]: listOf(k).filter((x) => x.id !== itemId) })

  /**
   * 生成资产图：POST /api/ai/image/generate
   * body {prompt: 资产提示词, size:'1024x1024', model:'doubao'}，返回 url 写回该项 cardUrl。
   */
  const generateCard = async (k, it) => {
    const prompt = (it.prompt || '').trim()
    if (!prompt) {
      ctx.onNotice?.('这条资产还没有提示词：先点「跑资产提取」，或手写提示词')
      return
    }
    const key = `${k.kind}:${it.id}`
    setGenBusy((s) => ({ ...s, [key]: true }))
    try {
      const res = await axios.post('/api/ai/image/generate',
        { prompt, size: '1024x1024', model: 'doubao' }, { timeout: 600000 })
      const url = res.data?.url
      if (!url) throw new Error('生图接口没有返回 url')
      set({ [k.key]: (data[k.key] || []).map((x) => (x.id === it.id ? { ...x, cardUrl: url } : x)) })
      ctx.onNotice?.(`${it.name} 资产图已生成`)
    } catch (e) {
      ctx.onNotice?.('生成资产图失败：' + (e.response?.data?.error || e.message))
    } finally {
      setGenBusy((s) => ({ ...s, [key]: false }))
    }
  }

  /**
   * 生成场景某一视角的图：资产提示词 + 机位描述 → POST /api/ai/image/generate，
   * 结果写回该场景 views[].url（帧图/视频节点按镜别自动取用）。
   */
  const generateView = async (k, it, view) => {
    const base = (it.prompt || it.identity || it.anchor || '').trim()
    if (!base) {
      ctx.onNotice?.('场景还没有提示词：先填资产提示词再生成多视角')
      return
    }
    const key = `${k.kind}:${it.id}:${view.id}`
    setGenBusy((s) => ({ ...s, [key]: true }))
    try {
      const res = await axios.post('/api/ai/image/generate',
        { prompt: `${base}。机位：${view.prompt}`, size: '1024x576', model: 'doubao' },
        { timeout: 600000 })
      const url = res.data?.url
      if (!url) throw new Error('生图接口没有返回 url')
      set({
        [k.key]: (data[k.key] || []).map((x) => (x.id === it.id
          ? { ...x, views: (x.views || []).map((v) => (v.id === view.id ? { ...v, url } : v)) }
          : x)),
      })
      ctx.onNotice?.(`${it.name} · ${view.label} 视角已生成`)
    } catch (e) {
      ctx.onNotice?.('生成视角图失败：' + (e.response?.data?.error || e.message))
    } finally {
      setGenBusy((s) => ({ ...s, [key]: false }))
    }
  }

  return (
    <NodeShell id={id} type="cast" data={data} selected={selected} {...ctx}
      handles={{ inputs: ['story'], outputs: ['cast'] }}>
      <div className="space-y-1">
        {LEDGER_KINDS.map((k) => {
          const items = listOf(k)
          const Icon = k.icon
          return (
            <div key={k.kind} className="flex items-start gap-1">
              <span className={`px-1 py-0.5 rounded text-[9px] border flex items-center gap-0.5 shrink-0 ${k.tint}`}>
                <Icon className="w-2.5 h-2.5" />{k.label}{items.length ? ` ${items.length}` : ''}
              </span>
              <div className="flex-1 min-w-0 flex flex-wrap gap-0.5">
                {items.length === 0 && <span className="text-[9px] text-text-muted">（空）</span>}
                {items.map((it) => (
                  <span key={it.id}
                    draggable
                    onDragStart={(e) => {
                      const u = urlOfItem(it)
                      if (!u) { e.preventDefault(); return }
                      e.stopPropagation()
                      e.dataTransfer.setData('application/canvas-image', u)
                      e.dataTransfer.effectAllowed = 'copy'
                    }}
                    onClick={(e) => {
                      e.stopPropagation()
                      const u = urlOfItem(it)
                      if (u) ctx.onOpenLightbox?.(u)
                      else setPeek((p) => (p === `${k.kind}:${it.id}` ? '' : `${k.kind}:${it.id}`))
                    }}
                    title={`${it.id} ${it.name}\n${it.identity || it.anchor || ''}\n参考图：${urlOfItem(it) || '缺失（点「生成」出图）'}${
                      it.state ? `\n状态：${[it.state.holder, it.state.position, it.state.direction, it.state.damaged].filter(Boolean).join('·') || '无'}` : ''}\n点击看原图 · 拖到画布建独立节点`}
                    className={`px-1 rounded text-[9px] border flex items-center gap-0.5 cursor-grab ${k.tint}`}>
                    {urlOfItem(it)
                      ? <img src={urlOfItem(it)} alt="" loading="lazy" draggable
                          onDragStart={(e) => {
                            e.stopPropagation()
                            e.dataTransfer.setData('application/canvas-image', urlOfItem(it))
                            e.dataTransfer.effectAllowed = 'copy'
                          }}
                          onClick={(e) => { e.stopPropagation(); ctx.onOpenLightbox?.(urlOfItem(it)) }}
                          title="点击看大图，拖到画布可建独立图像节点"
                          className="w-4 h-4 rounded object-cover border border-border-default cursor-grab" />
                      : <button
                          onClick={(e) => { e.stopPropagation(); generateCard(k, it) }}
                          disabled={!!genBusy[`${k.kind}:${it.id}`]}
                          title="无参考图：点击按资产提示词生成资产图"
                          className="px-0.5 rounded text-[8px] bg-amber-500/20 text-amber-300 border border-amber-500/40 hover:bg-amber-500/30 disabled:opacity-50">
                          {genBusy[`${k.kind}:${it.id}`] ? '…' : '生成'}
                        </button>}
                    <span className="font-mono opacity-70">{it.id}</span>{it.name}
                    {urlOfItem(it) && (
                      <button onClick={(e) => { e.stopPropagation(); ctx.onSpawnImage?.(urlOfItem(it)) }}
                        title="建独立图像节点（自动连到本台账）"
                        className="px-0.5 rounded text-[8px] bg-black/20 hover:bg-black/40 border border-white/10">⧉</button>
                    )}
                  </span>
                ))}
              </div>
            </div>
          )
        })}
        {(() => {
          const [kind, iid] = (peek || '').split(':')
          const k = LEDGER_KINDS.find((x) => x.kind === kind)
          const it = k && listOf(k).find((x) => x.id === iid)
          if (!k || !it) return null
          return (
            <div className="rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-1 space-y-0.5">
              <div className="flex items-center gap-1">
                <span className="text-[10px] text-amber-200 font-medium truncate">{it.id} {it.name}</span>
                <button onClick={() => setPeek('')}
                  className="ml-auto text-[9px] text-amber-300/80 hover:text-amber-200">关闭</button>
              </div>
              <p className="text-[9px] text-text-secondary leading-snug line-clamp-3">{it.identity || it.anchor || '（无身份描述）'}</p>
              <p className="text-[9px] text-text-muted leading-snug line-clamp-3">提示词：{it.prompt || '（空，先跑资产提取或手填）'}</p>
              <button onClick={() => generateCard(k, it)} disabled={!!genBusy[`${k.kind}:${it.id}`]}
                className="px-1.5 py-0.5 rounded text-[10px] bg-amber-500/20 text-amber-200 border border-amber-500/40 hover:bg-amber-500/30 disabled:opacity-50">
                {genBusy[`${k.kind}:${it.id}`] ? '生成中…' : '生成资产图'}
              </button>
            </div>
          )
        })()}
        {total === 0 && <p className="text-[10px] text-amber-400">台账为空 — 下游帧图/视频会被禁止裸生成</p>}
      </div>

      <div className="flex items-center gap-1 flex-wrap">
        {LEDGER_KINDS.map((k) => (
          <button key={k.kind} onClick={() => add(k)} title={`新建${k.label}`}
            className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-0.5">
            <Plus className="w-3 h-3" />{k.label}
          </button>
        ))}
        <button onClick={() => ctx.onOpenAssets?.()}
          className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
          <Sparkles className="w-3 h-3" /> 资产库
        </button>
        <button onClick={() => setOpen((o) => !o)}
          className="ml-auto px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
          <Pencil className="w-3 h-3" /> {open ? '收起' : '编辑'}
        </button>
      </div>

      {open && (
        <div className="space-y-1.5 max-h-[420px] overflow-y-auto pr-0.5">
          {LEDGER_KINDS.map((k) => {
            const items = listOf(k)
            if (!items.length) return null
            const Icon = k.icon
            return (
              <div key={k.kind} className="space-y-1">
                <p className={`text-[9px] px-1 py-0.5 rounded border inline-flex items-center gap-1 ${k.tint}`}>
                  <Icon className="w-2.5 h-2.5" />{k.label}
                </p>
                {items.map((it) => {
                  const busyKey = `${k.kind}:${it.id}`
                  const busy = !!genBusy[busyKey]
                  const card = urlOfItem(it)
                  return (
                    <div key={it.id} className="rounded bg-bg-elevated border border-border-default p-1.5 space-y-1">
                      <div className="flex items-center gap-1">
                        <span className="font-mono text-[9px] text-text-muted">{it.id}</span>
                        <span className="text-[10px] text-text-primary truncate flex-1 min-w-0">{it.name}</span>
                        {it.locked && <span title="已锁定：身份锚点不被覆盖" className="text-[8px] px-1 rounded bg-emerald-500/10 text-emerald-300 border border-emerald-500/30">锁</span>}
                        <button onClick={() => removeItem(k, it.id)} title="删除该项"
                          className="text-text-muted hover:text-red-400"><Trash2 className="w-3 h-3" /></button>
                      </div>
                      {k.fields.map((f) => (
                        <input key={f.key} value={it[f.key] || ''} placeholder={f.ph}
                          onChange={(e) => patchItem(k, it.id, { [f.key]: e.target.value })}
                          className={`w-full min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] ${
                            f.key === 'name' ? 'text-text-primary' : 'text-text-secondary'}`} />
                      ))}
                      {k.kind === 'character' && (
                        <div className="space-y-1">
                          <div>
                            <p className="text-[9px] text-text-muted mb-0.5">音色参考 voiceRef（视频 / TTS 环节带上）</p>
                            <input value={it.voiceRef || ''} placeholder="音频 URL 或音色 id"
                              onChange={(e) => patchItem(k, it.id, { voiceRef: e.target.value })}
                              className="w-full min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
                          </div>
                          <div>
                            <div className="flex items-center gap-1 mb-0.5">
                              <p className="text-[9px] text-text-muted flex-1">
                                年龄段变体（分镜提示词写到变体名时自动换参考图）
                              </p>
                              <button
                                onClick={() => patchItem(k, it.id, {
                                  ageVariants: [...(it.ageVariants || []), { label: '童年版', refUrl: '', prompt: '' }],
                                })}
                                className="px-1 rounded text-[8px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
                                + 变体
                              </button>
                            </div>
                            {(it.ageVariants || []).map((v, vi) => (
                              <div key={vi} className="flex items-center gap-1 mb-1">
                                <input value={v.label || ''} placeholder="标签：童年版"
                                  onChange={(e) => patchAgeVariant(k, it, vi, { label: e.target.value })}
                                  className="w-[62px] px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[9px] text-text-secondary" />
                                <input value={v.refUrl || ''} placeholder="参考图 URL"
                                  onChange={(e) => patchAgeVariant(k, it, vi, { refUrl: e.target.value })}
                                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[9px] text-text-secondary" />
                                <input value={v.prompt || ''} placeholder="补充描述"
                                  onChange={(e) => patchAgeVariant(k, it, vi, { prompt: e.target.value })}
                                  className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[9px] text-text-secondary" />
                                <button
                                  onClick={() => patchItem(k, it.id, {
                                    ageVariants: (it.ageVariants || []).filter((_, j) => j !== vi),
                                  })}
                                  className="text-text-muted hover:text-red-400"><X className="w-3 h-3" /></button>
                              </div>
                            ))}
                          </div>
                        </div>
                      )}
                      {k.kind === 'prop' && (
                        <div>
                          <p className="text-[9px] text-text-muted mb-0.5">道具状态（连续性 endState 会自动回写）</p>
                          <div className="grid grid-cols-2 gap-1">
                            {PROP_STATE_FIELDS.map((f) => (
                              <input key={f.key} value={(it.state || {})[f.key] || ''} placeholder={f.ph}
                                onChange={(e) => patchItem(k, it.id, {
                                  state: { ...(it.state || {}), [f.key]: e.target.value },
                                })}
                                className="w-full min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
                            ))}
                          </div>
                        </div>
                      )}
                      <div>
                        <p className="text-[9px] text-text-muted mb-0.5">资产提示词（可编辑）</p>
                        <textarea rows={4} value={it.prompt || ''} placeholder="资产提示词：身份锚点 + 外观 + 风格 token"
                          onChange={(e) => patchItem(k, it.id, { prompt: e.target.value })}
                          className="w-full px-1 py-1 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary resize-y leading-snug" />
                      </div>
                      <div className="flex items-center gap-1.5">
                        {card
                          ? <img src={card} alt="" className="w-12 h-12 object-cover rounded border border-border-default" loading="lazy" />
                          : <div className="w-12 h-12 rounded border border-dashed border-border-default flex items-center justify-center text-[8px] text-text-muted">无图</div>}
                        <button onClick={() => generateCard(k, it)} disabled={busy}
                          title="按资产提示词生成参考图（1024x1024 · 豆包）"
                          className="flex-1 px-1.5 py-1 rounded text-[10px] bg-primary/90 text-white hover:opacity-90 disabled:opacity-50 flex items-center justify-center gap-1">
                          {busy ? <Loader2 className="w-3 h-3 animate-spin" /> : <Wand2 className="w-3 h-3" />}
                          {busy ? '生成中…' : '生成资产图'}
                        </button>
                      </div>
                      {k.kind === 'scene' && (
                        <div>
                          <p className="text-[9px] text-text-muted mb-0.5">
                            多视角图（帧图/视频按镜别自动选用：全景→45°斜俯视，俯拍→正顶，平视/近景→平视，正反打→反向）
                          </p>
                          <div className="grid grid-cols-2 gap-1">
                            {(it.views && it.views.length ? it.views : defaultSceneViews()).map((v) => {
                              const vKey = `${k.kind}:${it.id}:${v.id}`
                              const vBusy = !!genBusy[vKey]
                              return (
                                <div key={v.id} className="rounded border border-border-default p-1 space-y-0.5">
                                  <div className="flex items-center gap-1 min-w-0">
                                    <span className="text-[9px] text-text-secondary truncate flex-1" title={v.prompt}>{v.label}</span>
                                    {v.url
                                      ? <img src={v.url} alt="" loading="lazy" className="w-8 h-6 object-cover rounded border border-border-default" />
                                      : <span className="text-[8px] text-text-muted shrink-0">无图</span>}
                                  </div>
                                  <button onClick={() => generateView(k, it, v)} disabled={vBusy}
                                    className="w-full px-1 py-0.5 rounded text-[8px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50">
                                    {vBusy ? '生成中…' : v.url ? '重生成' : '生成'}
                                  </button>
                                </div>
                              )
                            })}
                          </div>
                        </div>
                      )}
                    </div>
                  )
                })}
              </div>
            )
          })}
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
      <ContinuityEditor value={data.continuity || data.outputs?.continuity} compact
        onChange={(next) => ctx.onPatch({ continuity: next })} />
      <ContinuityWarnings warnings={data.outputs?.continuityWarnings}
        inheritedFrom={data.outputs?.continuityInheritedFrom} />
      <div className="flex items-center gap-1">
        <input value={data.ageVariant || ''} placeholder="年龄变体（如 童年版，留空=默认）"
          onChange={(e) => ctx.onPatch({ ageVariant: e.target.value })}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[9px] text-text-secondary" />
        <label className="flex items-center gap-1 text-[9px] text-text-muted shrink-0">
          <input type="checkbox" checked={Boolean(data.dryRun)}
            onChange={(e) => ctx.onPatch({ dryRun: e.target.checked })} />
          干跑
        </label>
        <label className="flex items-center gap-1 text-[9px] text-text-muted shrink-0" title="低清低帧快速出图/短片，先验证分镜再关掉出高清">
          <input type="checkbox" checked={Boolean(data.preview)}
            onChange={(e) => ctx.onPatch({ preview: e.target.checked })} />
          预演
        </label>
      </div>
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
        <label className="text-[10px] text-text-muted flex items-center gap-0.5"
          title={`时长（该模型单次上限 ${videoMaxSeconds(data.model)}s，超出会被后端收敛）`}>
          <Clock className="w-3 h-3" />
          <input type="number" min={1} max={videoMaxSeconds(data.model)} value={data.duration ?? 5}
            onChange={(e) => ctx.onPatch({ duration: Number(e.target.value) || 5 })}
            className="w-9 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary" />
          <span className="text-[8px] opacity-70">/{videoMaxSeconds(data.model)}s</span>
        </label>
        <select value={data.model || 'doubao'}
          onChange={(e) => ctx.onPatch({ model: e.target.value })}
          className="w-[62px] px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[10px] text-text-secondary">
          <option value="doubao">豆包</option>
          <option value="qwen">千问</option>
          <option value="magpie">星辰</option>
        </select>
      </div>
      <textarea rows={2} value={data.prompt || ''} placeholder="视频提示词（含动作与运镜）"
        onChange={(e) => ctx.onPatch({ prompt: e.target.value })}
        className="w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary resize-none leading-snug" />
      <ContinuityEditor value={data.continuity || data.outputs?.continuity} compact
        onChange={(next) => ctx.onPatch({ continuity: next })} />
      <ContinuityWarnings warnings={data.outputs?.continuityWarnings}
        inheritedFrom={data.outputs?.continuityInheritedFrom} />
      <div className="flex items-center gap-1">
        <input value={data.ageVariant || ''} placeholder="年龄变体（如 童年版，留空=默认）"
          onChange={(e) => ctx.onPatch({ ageVariant: e.target.value })}
          className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-elevated border border-border-default text-[9px] text-text-secondary" />
        <label className="flex items-center gap-1 text-[9px] text-text-muted shrink-0">
          <input type="checkbox" checked={Boolean(data.dryRun)}
            onChange={(e) => ctx.onPatch({ dryRun: e.target.checked })} />
          干跑
        </label>
        <label className="flex items-center gap-1 text-[9px] text-text-muted shrink-0" title="低清低帧快速出图/短片，先验证分镜再关掉出高清">
          <input type="checkbox" checked={Boolean(data.preview)}
            onChange={(e) => ctx.onPatch({ preview: e.target.checked })} />
          预演
        </label>
      </div>
      {firstFrame && !url && (
        <div className="flex items-center gap-1 text-[10px] text-text-muted">
          <img src={firstFrame} alt="" className="w-10 h-7 object-cover rounded border border-border-default" />
          首帧已就绪（来自上游帧图）
        </div>
      )}
      {ctx.upstreamBoard && (
        <div className="flex items-center gap-1 text-[10px] text-teal-300">
          <img src={ctx.upstreamBoard} alt="" className="w-10 h-7 object-cover rounded border border-teal-500/40" />
          板图参考已接入（出视频时加入参考图）
        </div>
      )}
      {data.outputs?.sceneView && (
        <p className="text-[9px] text-emerald-300 leading-snug">
          场景视角：{data.outputs.sceneView.label}
          {data.outputs.sceneView.selected ? '（已用该视角图作参考）' : '（该视角无图，回落场景锚点图）'}
        </p>
      )}
      {data.outputs?.durationPlan?.clamped && (
        <p className="text-[9px] text-amber-300 leading-snug">时长已收敛：{data.outputs.durationPlan.note}</p>
      )}
      <Thumb url={url} kind="video" onOpen={ctx.onOpenLightbox} />
      {!ctx.hasCastEdge && <p className="text-[10px] text-amber-400">未连资产(cast) · 会被禁止裸生成</p>}
    </NodeShell>
  )
}

// ---- render：成片（拼接 + 字幕 + BGM + 配音 + 剪辑视角） ----
function RenderNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const out = data.outputs || {}
  const overrides = Array.isArray(data.segments) && data.segments.length ? data.segments : null
  const segments = (overrides || out.segments || []).slice().sort((a, b) => (a.order || 0) - (b.order || 0))
  const edited = Boolean(overrides)
  const [uploading, setUploading] = useState(false)
  const bgmRef = useRef(null)
  const setData = (patch) => ctx.onPatch(patch)
  // 片段改动写进 data.segments（order 重排 / 删除），下次「拼接成片」按它出片
  const setSegments = (list) => setData({
    segments: list.map((s, i) => ({ order: i + 1, nodeId: s.nodeId || '', clipId: s.clipId || '', url: s.url, duration: s.duration || 0 })),
  })
  const move = (i, dir) => {
    const j = i + dir
    if (j < 0 || j >= segments.length) return
    const list = segments.map((s) => ({ ...s }))
    const t = list[i]; list[i] = list[j]; list[j] = t
    setSegments(list)
  }
  const remove = (i) => setSegments(segments.filter((_, j) => j !== i))
  const uploadBgm = async (file) => {
    if (!file) return
    setUploading(true)
    try {
      const fd = new FormData()
      fd.append('file', file)
      const r = await axios.post('/api/image/upload', fd, { timeout: 120000 })
      if (!r.data?.url) throw new Error('上传未返回 url')
      setData({ bgm: r.data.url })
      ctx.onNotice?.('BGM 已上传：' + r.data.url)
    } catch (e) {
      ctx.onNotice?.('BGM 上传失败：' + (e.response?.data?.error || e.message))
    } finally {
      setUploading(false)
    }
  }
  return (
    <NodeShell id={id} type="render" data={data} selected={selected} {...ctx}
      onAction={() => ctx.onRunWith({ ...data })}
      handles={{ inputs: ['clips'], outputs: [] }}>
      <Summary text={out.url ? `${out.clips || 0} 段 · 预期 ${out.expectedDuration ?? '?'}s / 实际 ${out.actualDuration ?? '?'}s` : ''}
        rows={2} empty="等待上游视频节点产出片段" />

      {/* 成片选项：字幕 / 配音 / BGM（随节点 data 落库，拼接时生效） */}
      <div className="rounded bg-bg-elevated/60 border border-border-default px-1.5 py-1 space-y-1">
        <label className="flex items-center gap-1 text-[10px] text-text-secondary">
          <input type="checkbox" checked={Boolean(data.subtitles)}
            onChange={(e) => setData({ subtitles: e.target.checked })} />
          字幕轨（各段对白 → SRT 并烧入成片）
        </label>
        <label className="flex items-center gap-1 text-[10px] text-text-secondary">
          <input type="checkbox" checked={Boolean(data.tts)}
            onChange={(e) => setData({ tts: e.target.checked })} />
          配音（TTS 合成对白，magpie /v1/audio/speech）
        </label>
        {data.tts && (
          <input value={data.ttsVoice || ''} placeholder="音色 id（留空 = 角色 voiceRef / 默认）"
            onChange={(e) => setData({ ttsVoice: e.target.value })}
            className="w-full px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[10px] text-text-secondary" />
        )}
        <div className="flex items-center gap-1">
          <button onClick={() => bgmRef.current?.click()} disabled={uploading}
            title="选本地音频文件作 BGM（上传到 /media/uploads）"
            className="px-1 py-0.5 rounded text-[9px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50 flex items-center gap-0.5">
            {uploading ? <Loader2 className="w-2.5 h-2.5 animate-spin" /> : <Play className="w-2.5 h-2.5" />} 选 BGM
          </button>
          <input value={data.bgm || ''} placeholder="BGM 地址 / 本地路径"
            onChange={(e) => setData({ bgm: e.target.value })}
            className="flex-1 min-w-0 px-1 py-0.5 rounded bg-bg-surface border border-border-default text-[9px] text-text-secondary" />
          {data.bgm && (
            <button onClick={() => setData({ bgm: '' })} title="清除 BGM"
              className="text-text-muted hover:text-red-400"><X className="w-3 h-3" /></button>
          )}
        </div>
        {data.bgm && (
          <label className="flex items-center gap-1 text-[9px] text-text-muted">
            音量
            <input type="range" min={0} max={1} step={0.05} value={data.bgmVolume ?? 0.25}
              onChange={(e) => setData({ bgmVolume: Number(e.target.value) })}
              className="flex-1" />
            {Math.round((data.bgmVolume ?? 0.25) * 100)}%
          </label>
        )}
        <input ref={bgmRef} type="file" accept="audio/*" className="hidden"
          onChange={(e) => { uploadBgm(e.target.files?.[0]); e.target.value = '' }} />
      </div>

      {/* 剪辑视角（最小版）：各段时长 / 首帧缩略图，可上移下移删除 */}
      {segments.length > 0 && (
        <div className="space-y-1">
          <div className="flex items-center gap-1">
            <p className="text-[9px] text-text-muted flex-1">
              片段 {segments.length} 段{edited ? '（已剪辑：按新顺序重跑生效）' : ''}
            </p>
            {edited && (
              <button onClick={() => setData({ segments: [] })} title="清掉剪辑覆盖，回到连线顺序"
                className="px-1 rounded text-[8px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
                重置
              </button>
            )}
          </div>
          <div className="space-y-1 max-h-[190px] overflow-y-auto pr-0.5">
            {segments.map((s, i) => (
              <div key={(s.clipId || s.nodeId || 'seg') + i}
                className="flex items-center gap-1 rounded bg-bg-elevated border border-border-default p-1">
                {s.thumb
                  ? <img src={s.thumb} alt="" loading="lazy" className="w-12 h-7 object-cover rounded border border-border-default" />
                  : <div className="w-12 h-7 rounded bg-bg-surface border border-dashed border-border-default flex items-center justify-center text-[8px] text-text-muted">无图</div>}
                <div className="flex-1 min-w-0">
                  <p className="text-[9px] text-text-primary truncate" title={s.url}>
                    {i + 1}. {s.clipId || s.nodeId || '片段'}
                  </p>
                  <p className="text-[9px] text-text-muted truncate">
                    {Number(s.duration || 0).toFixed(1)}s{s.dialogue ? ' · ' + s.dialogue : ''}
                  </p>
                </div>
                <button onClick={() => move(i, -1)} disabled={i === 0} title="上移"
                  className="px-0.5 text-[10px] text-text-muted hover:text-text-primary disabled:opacity-30">↑</button>
                <button onClick={() => move(i, 1)} disabled={i === segments.length - 1} title="下移"
                  className="px-0.5 text-[10px] text-text-muted hover:text-text-primary disabled:opacity-30">↓</button>
                <button onClick={() => remove(i)} title="删除该段（重新渲染后生效）"
                  className="px-0.5 text-[10px] text-text-muted hover:text-red-400">✕</button>
              </div>
            ))}
          </div>
        </div>
      )}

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
          {(out.subtitles?.enabled || out.bgm?.applied || (out.tts?.segments || []).length > 0) && (
            <div className="text-[9px] text-text-secondary leading-snug space-y-0.5">
              {out.subtitles?.enabled && (
                <p>字幕 {out.subtitles.cues} 条 · <a href={out.subtitles.url} target="_blank" rel="noreferrer" className="text-cyan-300">SRT</a></p>
              )}
              {out.bgm?.applied && <p>BGM 已混入（音量 {Math.round((out.bgm.volume || 0) * 100)}%）</p>}
              {(out.tts?.segments || []).length > 0 && (
                <p>配音 {(out.tts.segments || []).length} 段{out.tts.voice ? `（音色 ${out.tts.voice}）` : '（默认音色）'}</p>
              )}
              {(out.tts?.notes || []).map((n, i) => <p key={i} className="text-amber-300">⚠ {n}</p>)}
            </div>
          )}
          <button onClick={() => ctx.onReview?.()} disabled={ctx.reviewing || ctx.running}
            title="技术检测 + 视觉评分：只读成片，不生图/生视频"
            className="w-full px-1.5 py-1 rounded text-[10px] bg-cyan-500/15 text-cyan-300 border border-cyan-500/40 flex items-center justify-center gap-1 disabled:opacity-50">
            {ctx.reviewing ? <Loader2 className="w-3 h-3 animate-spin" /> : <Sparkles className="w-3 h-3" />}
            {ctx.reviewing ? '审片中…' : out.review ? '重新审片' : '审片评估'}
          </button>
          {out.review && <ReviewCard review={out.review} />}
          {out.durationMatch === false && (
            <p className="text-[10px] text-amber-400">时长与预期不符，检查上游片段是否齐全</p>
          )}
        </div>
      )}
      <p className="text-[10px] text-text-muted">连线顺序 = 成片顺序（{ctx.upstreamVideoCount} 路输入）</p>
    </NodeShell>
  )
}

/** 审片评分卡：总分 + 五维条形 + 问题清单（折叠），数据来自后端 outputs.review */
function ReviewCard({ review }) {
  const [open, setOpen] = useState(false)
  const total = Number(review?.total) || 0
  const tone = total >= 85 ? 'emerald' : total >= 70 ? 'amber' : 'red'
  const toneText = { emerald: 'text-emerald-300', amber: 'text-amber-300', red: 'text-red-300' }[tone]
  const scores = review?.scores || []
  const issues = review?.issues || []
  return (
    <div className="rounded border border-border-default bg-bg-elevated/70 p-1.5 space-y-1">
      <div className="flex items-center gap-1 min-w-0">
        <span className={`text-base font-semibold leading-none ${toneText}`}>{total}</span>
        <span className="text-[9px] text-text-muted leading-none">/100</span>
        <span className={`px-1 rounded text-[9px] border border-current ${toneText}`}>{review?.grade || '-'}</span>
        <span className="text-[9px] text-text-secondary truncate" title={review?.verdict}>{review?.verdict}</span>
      </div>
      {scores.map((d) => (
        <div key={d.id} className="flex items-center gap-1" title={d.comment || d.label}>
          <span className="text-[9px] text-text-muted w-[52px] shrink-0 truncate">{d.label}</span>
          <div className="flex-1 h-1 rounded bg-bg-surface overflow-hidden">
            <div className={`h-full ${d.score == null ? 'bg-border-default' : d.score >= 80 ? 'bg-emerald-400' : d.score >= 60 ? 'bg-amber-400' : 'bg-red-400'}`}
              style={{ width: `${d.score ?? 0}%` }} />
          </div>
          <span className="text-[9px] text-text-secondary w-5 text-right">{d.score ?? '–'}</span>
        </div>
      ))}
      <div className="flex items-center gap-1 text-[9px] text-text-muted">
        <span>技术 {review?.technical?.score ?? '–'}</span>
        <span>·</span>
        <span>内容 {review?.contentScore ?? '–'}</span>
        <span>·</span>
        <span>{review?.sampledFrames ?? 0} 帧</span>
      </div>
      {review?.summary && (
        <p className="text-[9px] text-text-secondary leading-snug line-clamp-2" title={review.summary}>{review.summary}</p>
      )}
      {issues.length > 0 && (
        <button onClick={() => setOpen((o) => !o)} className="text-[9px] text-primary flex items-center gap-0.5">
          {open ? <ChevronUp className="w-2.5 h-2.5" /> : <ChevronDown className="w-2.5 h-2.5" />}
          问题 {issues.length} 条
        </button>
      )}
      {open && (
        <div className="space-y-1">
          {issues.map((it, i) => (
            <div key={i} className="rounded bg-bg-surface p-1">
              <p className={`text-[9px] leading-snug ${it.severity === 'high' ? 'text-red-300' : it.severity === 'medium' ? 'text-amber-300' : 'text-text-secondary'}`}>
                [{it.severity}] {it.title}
              </p>
              {it.detail && <p className="text-[9px] text-text-muted leading-snug">{it.detail}</p>}
              {it.suggestion && <p className="text-[9px] text-primary/90 leading-snug">→ {it.suggestion}</p>}
            </div>
          ))}
        </div>
      )}
      {review?.aiError && <p className="text-[9px] text-amber-400 leading-snug">AI 评估不可用：{review.aiError}</p>}
    </div>
  )
}

// ---- skill：Skill 中心能力节点（MVP 文本/图像） ----
const SKILL_FIELD_TYPES = ['text', 'textarea', 'number', 'select', 'color', 'switch']
let SKILLS_CACHE = null
let SKILLS_PROMISE = null

/** 画布可用的 Skill（MVP 只收文本/图像执行器）；模块级缓存，多个节点共享一次请求。 */
function loadSkills() {
  if (SKILLS_CACHE) return Promise.resolve(SKILLS_CACHE)
  if (!SKILLS_PROMISE) {
    SKILLS_PROMISE = axios.get('/api/skills', { timeout: 15000 })
      .then((r) => {
        SKILLS_CACHE = (r.data || []).filter((s) => ['text', 'image'].includes(s.executor?.type))
        return SKILLS_CACHE
      })
      .catch(() => { SKILLS_PROMISE = null; return [] })
  }
  return SKILLS_PROMISE
}

function SkillNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const [skills, setSkills] = useState(SKILLS_CACHE || [])
  useEffect(() => {
    let alive = true
    if (!SKILLS_CACHE) loadSkills().then((list) => { if (alive) setSkills(list) })
    return () => { alive = false }
  }, [])
  const current = skills.find((s) => s.id === data.skillId)
  const params = data.params || {}
  const out = data.outputs || {}
  const textOut = out.prompt || out.text || out.polished || out.story || ''
  const imageOut = out.image || out.url || ''
  const fieldCls = 'w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary'

  const pick = (skillId) => {
    const s = skills.find((x) => x.id === skillId)
    const defaults = {}
    for (const f of s?.inputs || []) {
      if (f.default != null && f.source !== 'upstream') defaults[f.name] = f.default
    }
    ctx.onPatch({ skillId, params: defaults })
  }
  const setParam = (name, v) => ctx.onPatch({ params: { ...params, [name]: v } })

  return (
    <NodeShell id={id} type="skill" data={data} selected={selected} {...ctx}
      handles={{ inputs: ['story', 'prompt', 'image', 'cast'], outputs: ['story', 'prompt', 'image'] }}>
      <select value={data.skillId || ''} onChange={(e) => pick(e.target.value)} className={fieldCls}>
        <option value="">{skills.length ? '选择 Skill…' : '加载 Skill 清单…'}</option>
        {skills.map((s) => (
          <option key={s.id} value={s.id}>{s.name} · {s.executor?.type}</option>
        ))}
      </select>

      {current && (current.inputs || [])
        .filter((f) => f.source !== 'upstream' && SKILL_FIELD_TYPES.includes(f.type))
        .map((f) => {
          const v = params[f.name] ?? f.default ?? ''
          if (f.type === 'select') {
            return (
              <label key={f.name} className="block space-y-0.5">
                <span className="text-[9px] text-text-muted">{f.label || f.name}</span>
                <select value={v} onChange={(e) => setParam(f.name, e.target.value)} className={fieldCls}>
                  {(f.options || []).map((o) => <option key={o} value={o}>{o}</option>)}
                </select>
              </label>
            )
          }
          if (f.type === 'switch') {
            return (
              <label key={f.name} className="flex items-center gap-1 text-[10px] text-text-secondary">
                <input type="checkbox" checked={Boolean(v)}
                  onChange={(e) => setParam(f.name, e.target.checked)} />
                {f.label || f.name}
              </label>
            )
          }
          if (f.type === 'textarea') {
            return (
              <textarea key={f.name} rows={2} value={v} placeholder={f.placeholder || f.label || f.name}
                onChange={(e) => setParam(f.name, e.target.value)}
                className={fieldCls + ' resize-none leading-snug'} />
            )
          }
          return (
            <input key={f.name} type={f.type === 'number' ? 'number' : 'text'} value={v}
              placeholder={f.placeholder || f.label || f.name}
              onChange={(e) => setParam(f.name, f.type === 'number' ? Number(e.target.value) : e.target.value)}
              className={fieldCls} />
          )
        })}

      {textOut && (
        <p className="text-[10px] text-text-secondary leading-snug line-clamp-4 whitespace-pre-wrap">{String(textOut)}</p>
      )}
      {imageOut && <Thumb url={imageOut} kind="image" onOpen={ctx.onOpenLightbox} />}
      <p className="text-[9px] text-text-muted leading-snug">
        {out.runId ? `产物 ${out.runId}` : '未运行'} · 上游剧情/提示词自动注入空参数
      </p>
    </NodeShell>
  )
}

// ---- image：独立图像节点（任意生图结果可拖入 / 粘贴 URL / 上传，点击看大图） ----
function ImageNode({ id, data, selected, ...p }) {
  const ctx = useContextActions({ ...p, id, data })
  const fileRef = useRef(null)
  const [busy, setBusy] = useState(false)
  const url = data.url || ''
  const fieldCls = 'w-full px-1.5 py-1 rounded bg-bg-elevated border border-border-default text-[10px] text-text-primary'
  const upload = async (file) => {
    if (!file) return
    setBusy(true)
    try {
      const fd = new FormData()
      fd.append('file', file)
      const r = await axios.post('/api/image/upload', fd, { timeout: 120000 })
      const u = r.data?.url
      if (!u) throw new Error('上传接口没有返回 url')
      ctx.onPatch({ url: u })
    } catch (e) {
      ctx.onNotice?.('上传失败：' + (e.response?.data?.error || e.message))
    } finally { setBusy(false) }
  }
  return (
    <NodeShell id={id} type="image" data={data} selected={selected} {...ctx}
      handles={{ inputs: ['cast'], outputs: ['pic'] }}>
      {url ? (
        <div className="space-y-1">
          <img src={url} alt="" draggable
            onDragStart={(e) => { e.dataTransfer.setData('application/canvas-image', url); e.dataTransfer.effectAllowed = 'copy' }}
            onClick={() => ctx.onOpenLightbox?.(url)}
            title="点击看大图；也可再拖到画布别处"
            className="w-full max-h-[220px] object-contain rounded border border-border-default bg-black/30 cursor-zoom-in" />
          <div className="flex items-center gap-1">
            <button onClick={() => ctx.onOpenLightbox?.(url)}
              className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary flex items-center gap-1">
              <ZoomIn className="w-3 h-3" /> 看大图
            </button>
            <button onClick={() => ctx.onPatch({ url: '' })}
              className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
              换图
            </button>
            <a href={url} target="_blank" rel="noreferrer" className="ml-auto text-[10px] text-text-muted hover:text-text-secondary">
              原始文件
            </a>
          </div>
        </div>
      ) : (
        <div className="space-y-1">
          <input value={data.pendingUrl || ''} placeholder="粘贴图片 URL…"
            onChange={(e) => ctx.onPatch({ pendingUrl: e.target.value })}
            onKeyDown={(e) => { if (e.key === 'Enter' && data.pendingUrl) ctx.onPatch({ url: data.pendingUrl }) }}
            className={fieldCls} />
          <div className="flex items-center gap-1">
            <button onClick={() => data.pendingUrl && ctx.onPatch({ url: data.pendingUrl })}
              className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary">
              用这个 URL
            </button>
            <button onClick={() => fileRef.current?.click()} disabled={busy}
              className="px-1.5 py-0.5 rounded text-[10px] bg-bg-elevated border border-border-default text-text-secondary hover:text-text-primary disabled:opacity-50">
              {busy ? '上传中…' : '上传本地图'}
            </button>
            <input ref={fileRef} type="file" accept="image/*" className="hidden"
              onChange={(e) => { upload(e.target.files?.[0]); e.target.value = '' }} />
          </div>
          <p className="text-[9px] text-text-muted">提示：把任意节点生成的图（资产图 / 帧图 / 板图）直接拖到画布，会自动建这个节点。</p>
        </div>
      )}
    </NodeShell>
  )
}

const NODE_COMPONENTS = {
  text: TextNode, storyboard: StoryboardNode, director: StoryboardNode,
  cast: CastNode, board: BoardNode, preview: PreviewNode, keyframe: KeyframeNode, video: VideoNode, render: RenderNode,
  skill: SkillNode, image: ImageNode,
}

/**
 * 节点卡片需要的上下文（执行动作 / 上游派生数据）。
 * React Flow 通过 `rfInstance.defaultEdgeOptions` 之外的 props 传不进去，
 * 所以用一个模块级 provider：CanvasFlow 渲染前写入，节点组件读取。
 */
let ACTIONS = {
  runNode: async () => {},
  reviewNode: async () => {},
  patchNode: () => {},
  deleteNode: () => {},
  running: {},
  reviewing: {},
  nodes: [],
  edges: [],
  openLightbox: () => {},
  notice: () => {},
  openAssets: () => {},
  pickRoute: () => {},
  appendRouteNodes: () => {},
  spawnImageNode: () => {},
  applyStyle: async () => null,
  canvasStyle: null,
  styleBusy: false,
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
  const bd = upNodes.find((n) => n.type === 'board')
  const upstreamBoard = bd?.data?.outputs?.url || ''
  const upstreamVideoCount = _flowProps.data?.upstreamVideoCount ?? upNodes.filter((n) => n.type === 'video').length
  return {
    running,
    reviewing: !!ACTIONS.reviewing[id],
    onReview: () => ACTIONS.reviewNode(nodes.find((n) => n.id === id) || { id, data: _flowProps.data }),
    // opts.outputs：同时写 node.outputs 与 data.outputs（保存时 graphFrom 优先读 node.outputs）
    onPatch: (patch, opts) => ACTIONS.patchNode(id, patch, opts),
    onAction: () => ACTIONS.runNode(nodes.find((n) => n.id === id) || { id }),
    onRunChain: () => ACTIONS.runNode(nodes.find((n) => n.id === id) || { id }, { chain: true }),
    // 带上当前 data 一起执行：刚改的选项不必等 1.6s 自动保存就生效
    onRunWith: (patch) => ACTIONS.runNode(nodes.find((n) => n.id === id) || { id }, { patch }),
    onPickStyle: (payload) => ACTIONS.applyStyle(payload),
    canvasStyle: ACTIONS.canvasStyle,
    styleBusy: ACTIONS.styleBusy,
    onDelete: () => ACTIONS.deleteNode(id),
    // 只接受字符串 URL：Thumb/组件可能把事件对象当参数传进来，一律忽略落到节点自身产物
    onOpenLightbox: (url) => ACTIONS.openLightbox(
      typeof url === 'string' && url ? url : _flowProps.data?.outputs?.url),
    onNotice: ACTIONS.notice,
    onOpenAssets: ACTIONS.openAssets,
    onPickRoute: (route) => ACTIONS.pickRoute?.(id, route),
    onAppendRouteNodes: () => ACTIONS.appendRouteNodes?.(id, _flowProps.data?.route),
    onSpawnImage: (url) => ACTIONS.spawnImageNode?.(url, id),
    upstreamShots, hasCastEdge, upstreamFirstFrame, upstreamBoard, upstreamVideoCount,
  }
}

// ==================== 右侧对话面板 ====================

function ChatPanel({ node, nodes, edges, busy, onClose, onSend, onApply, onApplyShot, onRun, onPatch, onOpenAssets }) {
  const [messages, setMessages] = useState([])
  const [input, setInput] = useState('')
  // 单镜评论：选中某一镜后，发送的指令只作用于该镜，应用时也只回写该镜
  const [shotTarget, setShotTarget] = useState(null)
  // 预设分组：默认「通用」，切换只影响 chip 列表，不影响发送 / 应用链路。
  const [presetGroup, setPresetGroup] = useState('core')
  const meta = NODE_META[node.type] || NODE_META.text
  const Icon = meta.icon
  const upstreamIds = edges.filter((e) => e.target === node.id).map((e) => e.source)
  const upNodes = nodes.filter((n) => upstreamIds.includes(n.id))
  const scrollRef = useRef(null)
  const inputRef = useRef(null)

  // 内置标准提示词：只挂在视频节点上，点 chip / 润化只是填入输入框（可再编辑），
  // 发送后仍走现有对话式编辑（Send → 模型改 → 应用到节点）。
  const showPromptPresets = node.type === 'video'
  const polishPreset = PROMPT_PRESETS.find((p) => p.id === DEFAULT_POLISH_PRESET_ID) || PROMPT_PRESETS[0]
  const groupPresets = useMemo(() => getPresetsByGroup(presetGroup), [presetGroup])
  const fillPreset = (preset) => {
    if (!preset) return
    setInput(preset.text)
    requestAnimationFrame(() => inputRef.current?.focus())
  }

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
        const ch = d.characters || [], sc = d.scenes || [], pr = d.props || []
        return ch.length + sc.length + pr.length
          ? `人物 ${ch.map((x) => x.name).join('、') || '无'}；场景 ${sc.map((x) => x.name).join('、') || '无'}；道具 ${pr.map((x) => x.name).join('、') || '无'}`
          : '台账为空'
      }
      case 'board': return d.outputs?.url
        ? `板图 ${d.outputs.panels || 0} 格：${d.outputs.url}`
        : (d.note ? '要求：' + d.note : '还没有板图')
      case 'keyframe': return (d.prompt || '（无提示词）') + (d.outputs?.url ? ' → 帧图已出' : '')
      case 'video': return (d.prompt || '（无提示词）') + (d.outputs?.url ? ' → 视频已出' : '')
      case 'render': return d.outputs?.url ? `成片 ${d.outputs.clips || 0} 段` : '还没有成片'
      default: return d.content || '（空）'
    }
  }, [node])

  const applyTarget = node.type === 'text' ? 'story'
    : (node.type === 'keyframe' || node.type === 'video') ? 'prompt'
    : (node.type === 'storyboard' || node.type === 'director') ? 'shots' : null

  // 分镜节点才有「镜」的概念：单镜评论 / 单镜重生成都挂在这个列表上
  const shots = (node.type === 'storyboard' || node.type === 'director')
    ? (node.data?.outputs?.shots || [])
    : []
  const shotLabel = (s, i) => `镜${i + 1}${s?.shotType ? '·' + s.shotType : ''}${s?.duration ? '·' + s.duration + 's' : ''}`

  /**
   * @param shotIndex 传了就是单镜作用域：指令里显式限定只改这一镜，应用时也只回写这一镜
   */
  const send = async (instruction, shotIndex = null) => {
    const raw = (instruction ?? input).trim()
    if (!raw) return
    const scoped = shotIndex != null && shots[shotIndex]
      ? `【只改第 ${shotIndex + 1} 镜（id=${shots[shotIndex].id || '-'}，${shots[shotIndex].shotType || '-'}/${shots[shotIndex].duration || '-'}s），其余镜头保持原样不要输出】${raw}`
      : raw
    setMessages((m) => [...m, { role: 'user', text: scoped, shotIndex }])
    setInput('')
    const res = await onSend(scoped)
    if (!res) return
    if (res.ok === false) {
      setMessages((m) => [...m, { role: 'err', text: res.error || '模型没有返回可用结果' }])
      return
    }
    setMessages((m) => [...m, {
      role: 'assistant',
      text: res.suggestion || '',
      shots: res.shots,
      shotIndex,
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
        {/* 评论式局部重生成：只重跑当前节点（该类型的执行端点），其余节点保持不动 */}
        <div className="flex items-center gap-1.5">
          <button onClick={() => onRun(false)} disabled={busy}
            title={`只重跑节点 ${node.id}（${meta.label}），其余节点不动`}
            className="flex-1 px-2 py-1 rounded text-[11px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary flex items-center justify-center gap-1 disabled:opacity-50">
            <RefreshCw className="w-3 h-3" /> 针对该镜重生成
          </button>
          <span className="px-1.5 py-0.5 rounded bg-bg-surface border border-border-default font-mono text-[10px] text-text-muted shrink-0"
            title="当前局部重生成的节点 id / 类型">
            {node.id} · {meta.label}
          </span>
        </div>
        {/* 单镜按钮：点镜体=选中该镜（之后的评论只改它），点 ⟳=立刻按默认要求重生成该镜 */}
        {shots.length > 0 && (
          <div className="flex items-center gap-1 flex-wrap max-h-24 overflow-y-auto">
            <span className="text-[10px] text-text-muted">单镜：</span>
            {shots.map((s, i) => (
              <span key={s.id || i}
                className={`flex items-center rounded border text-[10px] ${shotTarget === i
                  ? 'border-primary text-primary bg-primary-muted'
                  : 'border-border-default text-text-secondary bg-bg-surface'}`}>
                <button onClick={() => setShotTarget(shotTarget === i ? null : i)} disabled={busy}
                  title={shotTarget === i ? '取消单镜评论（恢复整节点）' : `选中该镜后再发评论，只改这一镜：${s.prompt || ''}`}
                  className="px-1.5 py-0.5 hover:text-text-primary disabled:opacity-50">
                  {shotLabel(s, i)}
                </button>
                <button onClick={() => send('保持与相邻镜头连贯，优化画面描述、运镜与光线。', i)} disabled={busy}
                  title={`重生成第 ${i + 1} 镜（其余镜头不动）`}
                  className="px-1 py-0.5 border-l border-current/20 hover:text-text-primary disabled:opacity-50">
                  <RefreshCw className="w-2.5 h-2.5" />
                </button>
              </span>
            ))}
          </div>
        )}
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
                    <button onClick={() => (m.shotIndex != null && m.shots?.length
                      ? onApplyShot(node.id, m.shotIndex, m.shots)
                      : onApply(node.id, m.applyKind, m.shots?.length ? { shots: m.shots } : m.text))}
                      className="px-2 py-1 rounded text-[10px] bg-emerald-500/15 text-emerald-300 border border-emerald-500/40 flex items-center gap-1">
                      <Check className="w-3 h-3" /> {m.shotIndex != null && m.shots?.length ? `只应用第 ${m.shotIndex + 1} 镜` : '应用到节点'}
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

      {/* 快捷指令 / 内置标准提示词 + 输入 */}
      <div className="shrink-0 border-t border-border-default p-2 space-y-1.5">
        {showPromptPresets ? (
          <div className="flex items-center gap-1 flex-wrap">
            <button onClick={() => fillPreset(polishPreset)} disabled={busy}
              title={polishPreset ? `填入「${polishPreset.label}」预设（可再编辑后发送）` : '润化提示词'}
              className="px-2 py-0.5 rounded text-[10px] bg-primary text-white hover:opacity-90 flex items-center gap-1 disabled:opacity-40">
              <Wand2 className="w-3 h-3" /> 润化
            </button>
            <select value={presetGroup} onChange={(e) => setPresetGroup(e.target.value)} disabled={busy}
              title="按场景切换提示词预设"
              className="px-1 py-0.5 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary disabled:opacity-40">
              {PROMPT_PRESET_GROUPS.map((g) => (
                <option key={g.id} value={g.id} title={g.hint}>{g.label}</option>
              ))}
            </select>
            {groupPresets.map((p) => (
              <button key={p.id} onClick={() => fillPreset(p)} disabled={busy} title={p.text}
                className="px-1.5 py-0.5 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-border-active disabled:opacity-40">
                {p.label}
              </button>
            ))}
          </div>
        ) : (
          <div className="flex items-center gap-1 flex-wrap">
            {CHIPS.map((c) => (
              <button key={c.id} onClick={() => send(QUICK_INSTRUCTION[c.id])} disabled={busy}
                className="px-1.5 py-0.5 rounded text-[10px] bg-bg-surface border border-border-default text-text-secondary hover:text-text-primary hover:border-border-active disabled:opacity-40">
                {c.label}
              </button>
            ))}
          </div>
        )}
        <div className="flex items-end gap-1.5">
          <textarea ref={inputRef} rows={2} value={input} onChange={(e) => setInput(e.target.value)} onKeyDown={onKeyDown}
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

function AssetPickerModal({ assets, loading, onClose, onPick }) {
  const [kind, setKind] = useState('character')
  const [q, setQ] = useState('')
  const meta = LEDGER_BY_KIND[kind]
  const list = (kind === 'character' ? assets?.characters : kind === 'scene' ? assets?.scenes : assets?.props) || []
  const filtered = list.filter((x) => !q || x.name.includes(q) || (x.identity || x.anchor || '').includes(q))
  return (
    <div className="fixed inset-0 z-[60] bg-black/70 flex items-center justify-center p-4" onClick={onClose}>
      <div className="w-full max-w-lg max-h-[70vh] overflow-hidden rounded-lg bg-bg-surface border border-border-default flex flex-col"
        onClick={(e) => e.stopPropagation()}>
        <div className="p-3 border-b border-border-default flex items-center gap-2 flex-wrap">
          <span className="text-sm font-medium text-text-primary">从资产库选</span>
          <div className="flex items-center gap-1">
            {LEDGER_KINDS.map((k) => {
              const Ic = k.icon
              return (
                <button key={k.kind} onClick={() => setKind(k.kind)}
                  className={`px-1.5 py-0.5 rounded text-[10px] border flex items-center gap-1 ${
                    kind === k.kind ? k.tint : 'bg-bg-elevated text-text-muted border-border-default'}`}>
                  <Ic className="w-3 h-3" />{k.label}
                </button>
              )
            })}
          </div>
          <input value={q} onChange={(e) => setQ(e.target.value)} placeholder="搜索…"
            className="ml-auto w-32 px-2 py-1 rounded-md bg-bg-elevated border border-border-default text-xs text-text-primary" />
          <button onClick={onClose} className="text-xs text-text-muted hover:text-text-primary">关闭</button>
        </div>
        <div className="flex-1 overflow-y-auto p-3">
          {loading && (
            <div className="text-xs text-text-secondary flex items-center gap-1.5">
              <Loader2 className="w-3.5 h-3.5 animate-spin" /> 扫描各项目资产…
            </div>
          )}
          {!loading && filtered.length === 0 && (
            <p className="text-xs text-text-muted">资产库里没有{meta.label}。直接在节点里手填名称 + 参考图 URL 也可以。</p>
          )}
          <div className="grid grid-cols-2 md:grid-cols-3 gap-2">
            {filtered.map((it) => (
              <button key={it.name} onClick={() => onPick(kind, it)}
                className="rounded-md bg-bg-elevated border border-border-default hover:border-border-active overflow-hidden text-left">
                <div className="aspect-video bg-bg-page flex items-center justify-center">
                  {it.url ? <img src={it.url} alt={it.name} className="w-full h-full object-cover" loading="lazy" draggable
                      onDragStart={(e) => {
                        e.stopPropagation()
                        e.dataTransfer.setData('application/canvas-image', it.url)
                        e.dataTransfer.effectAllowed = 'copy'
                      }} />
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

// ==================== 三视图：列表 / 网格 ====================

/** 列表视图：节点表格（id / 类型 / 状态 / 产物 / 时长），点行回到画布并定位该节点 */
function NodeTableView({ nodes, onFocus }) {
  const rows = nodes.map((n) => {
    const d = n.data || {}
    const o = n.outputs || d.outputs || {}
    const outputs = o.url || o.image || o.video || o.film
      || (o.shots?.length ? `${o.shots.length} 镜` : '')
      || (o.clips?.length ? `${o.clips.length} 段` : '')
      || (o.prompt ? String(o.prompt).slice(0, 40) : '')
      || '—'
    const duration = d.duration ?? o.totalDuration ?? null
    return { id: n.id, type: n.type, status: d.status || 'idle', outputs, duration }
  })
  return (
    <div className="absolute inset-0 z-30 bg-bg-page overflow-auto p-4">
      <div className="mb-2 text-xs text-text-secondary flex items-center gap-2">
        <ListIcon className="w-4 h-4" /> 节点列表
        <span className="text-text-muted">{rows.length} 个节点 · 点击行回到画布定位</span>
      </div>
      <table className="w-full text-xs border border-border-default rounded-md overflow-hidden">
        <thead className="bg-bg-elevated text-text-muted">
          <tr>
            <th className="text-left px-2 py-1.5 font-medium">id</th>
            <th className="text-left px-2 py-1.5 font-medium">类型</th>
            <th className="text-left px-2 py-1.5 font-medium">状态</th>
            <th className="text-left px-2 py-1.5 font-medium">产物</th>
            <th className="text-right px-2 py-1.5 font-medium">时长</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => {
            const st = STATUS_META[r.status] || STATUS_META.idle
            return (
              <tr key={r.id} onClick={() => onFocus(r.id)}
                className="border-t border-border-default hover:bg-bg-elevated cursor-pointer">
                <td className="px-2 py-1.5 font-mono text-text-secondary">{r.id}</td>
                <td className="px-2 py-1.5 text-text-primary">{NODE_META[r.type]?.label || r.type}</td>
                <td className="px-2 py-1.5">
                  <span className={`px-1.5 py-0.5 rounded border text-[10px] ${st.cls}`}>{st.label}</span>
                </td>
                <td className="px-2 py-1.5 text-text-secondary max-w-[380px] truncate" title={r.outputs}>{r.outputs}</td>
                <td className="px-2 py-1.5 text-right text-text-secondary">{r.duration != null ? `${r.duration}s` : '—'}</td>
              </tr>
            )
          })}
          {rows.length === 0 && (
            <tr><td colSpan={5} className="px-2 py-6 text-center text-text-muted">画布还没有节点</td></tr>
          )}
        </tbody>
      </table>
    </div>
  )
}

/** 网格视图：产物缩略图墙（帧图 / 板图 / 视频 / 成片），点卡片回到画布定位来源节点 */
function OutputGallery({ nodes, onFocus }) {
  const items = []
  const add = (url, label, n, isVideo) => {
    if (!url || items.some((it) => it.url === url)) return
    items.push({ url, label, nodeId: n.id, type: n.type, isVideo })
  }
  for (const n of nodes) {
    const o = n.outputs || n.data?.outputs || {}
    const videoNode = n.type === 'video' || n.type === 'render'
    if (videoNode) {
      add(o.video, '视频', n, true)
      add(o.film, '成片', n, true)
      add(o.url, n.type === 'render' ? '成片' : '视频', n, true)
    } else {
      add(o.image, n.type === 'keyframe' ? '帧图' : '产物', n, false)
      add(o.url, n.type === 'board' ? '板图' : '产物', n, false)
    }
    for (const s of o.shots || []) add(s.startFrameUrl, '分镜首帧', n, false)
  }
  return (
    <div className="absolute inset-0 z-30 bg-bg-page overflow-auto p-4">
      <div className="mb-2 text-xs text-text-secondary flex items-center gap-2">
        <Grid3x3 className="w-4 h-4" /> 产物网格
        <span className="text-text-muted">{items.length} 个产物 · 点击卡片回到画布定位来源节点</span>
      </div>
      {items.length === 0 ? (
        <div className="h-[50vh] flex items-center justify-center text-center">
          <div>
            <ImageIcon className="w-8 h-8 text-text-muted mx-auto mb-2" />
            <p className="text-xs text-text-muted">还没有产物：跑出帧图 / 板图 / 视频 / 成片后会出现在这里。</p>
          </div>
        </div>
      ) : (
        <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5 gap-3">
          {items.map((it) => (
            <button key={it.url + it.nodeId} onClick={() => onFocus(it.nodeId)}
              className="group rounded-md bg-bg-elevated border border-border-default hover:border-border-active overflow-hidden text-left">
              <div className="aspect-video bg-bg-page flex items-center justify-center overflow-hidden">
                {it.isVideo ? (
                  <video src={it.url} muted preload="metadata"
                    className="w-full h-full object-cover group-hover:opacity-80" />
                ) : (
                  <img src={it.url} alt={it.label} loading="lazy"
                    className="w-full h-full object-cover group-hover:opacity-80" />
                )}
              </div>
              <div className="p-2 flex items-center gap-1.5">
                <span className="text-[10px] px-1 py-0.5 rounded border"
                  style={{ borderColor: (NODE_META[it.type]?.color || '#6366f1') + '55', color: NODE_META[it.type]?.color }}>
                  {it.label}
                </span>
                <span className="font-mono text-[10px] text-text-muted truncate">{it.nodeId}</span>
              </div>
            </button>
          ))}
        </div>
      )}
    </div>
  )
}

// ==================== 版本历史抽屉 ====================

/** 历史版本抽屉：版本列表（时间 / 类型 / 节点数 / 是否有内容）+ 一键恢复 */
function VersionHistoryDrawer({ open, versions, loading, restoringId, onClose, onRestore }) {
  if (!open) return null
  return (
    <div className="fixed inset-0 z-50" onClick={onClose}>
      <div className="absolute inset-0 bg-black/50" />
      <aside className="absolute top-0 right-0 bottom-0 w-[380px] max-w-[92vw] bg-bg-elevated border-l border-border-default flex flex-col"
        onClick={(e) => e.stopPropagation()}>
        <div className="shrink-0 px-3 py-2 border-b border-border-default flex items-center gap-2">
          <History className="w-4 h-4 text-primary" />
          <div className="min-w-0 flex-1">
            <div className="text-xs font-medium text-text-primary">历史版本</div>
            <div className="text-[10px] text-text-muted">每次保存前自动快照 · 每画布保留最近 20 版</div>
          </div>
          <button onClick={onClose} className="p-1 rounded text-text-muted hover:text-text-primary">
            <X className="w-4 h-4" />
          </button>
        </div>
        <div className="flex-1 min-h-0 overflow-y-auto p-3 space-y-2">
          {loading && (
            <div className="text-xs text-text-secondary flex items-center gap-1.5">
              <Loader2 className="w-3.5 h-3.5 animate-spin" /> 读取版本…
            </div>
          )}
          {!loading && versions.length === 0 && (
            <p className="text-[11px] text-text-muted leading-relaxed">
              还没有历史版本。之后每次保存前都会把旧图存一版，最多保留 20 版。
            </p>
          )}
          {versions.map((v) => (
            <div key={v.id} className="rounded-md border border-border-default bg-bg-surface p-2 space-y-1.5">
              <div className="flex items-center gap-1.5 text-[11px]">
                <span className="font-mono text-text-primary">#{v.id}</span>
                <span className="text-text-muted">{v.createdAt ? new Date(v.createdAt).toLocaleString() : ''}</span>
                {v.hasContent ? (
                  <span className="ml-auto px-1.5 py-0.5 rounded bg-emerald-500/15 text-emerald-300 border border-emerald-500/30 text-[10px]">有内容</span>
                ) : (
                  <span className="ml-auto px-1.5 py-0.5 rounded bg-bg-elevated text-text-muted border border-border-default text-[10px]">空图</span>
                )}
              </div>
              <div className="text-[10px] text-text-secondary flex items-center gap-2">
                <span>{v.kind === 'nodeGraph' ? '节点图' : v.kind === 'legacyClips' ? '旧卡片流' : '未知'}</span>
                <span>{v.nodeCount} 节点</span>
                <span>{Math.max(1, Math.round((v.bytes || 0) / 1024))} KB</span>
              </div>
              <button onClick={() => onRestore(v)} disabled={restoringId === v.id}
                className="w-full px-2 py-1 rounded text-[11px] bg-primary/15 text-primary border border-primary/40 hover:bg-primary/25 flex items-center justify-center gap-1 disabled:opacity-50">
                {restoringId === v.id
                  ? <Loader2 className="w-3 h-3 animate-spin" />
                  : <RotateCcw className="w-3 h-3" />}
                {restoringId === v.id ? '恢复中…' : '恢复此版本'}
              </button>
            </div>
          ))}
        </div>
      </aside>
    </div>
  )
}
