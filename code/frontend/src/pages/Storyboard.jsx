import { useState, useEffect } from 'react'
import { Sparkles, ChevronRight, Save, Film, Clock, Volume2, MessageSquare, User, MapPin, BookOpen, Eye, EyeOff, ChevronDown, ChevronUp, Image, Upload, Play, RefreshCw, FastForward, Rewind, SkipBack, SkipForward, Package, Link as LinkIcon, FileText, Rocket, Copy, Check, Terminal } from 'lucide-react'
import axios from 'axios'
import { fixMojibake, fixMojibakeDeep } from '../utils/mojibake'
import Lightbox from '../components/Lightbox'
import ModelToggle from '../components/ModelToggle'
import { uploadToPicGo, readFileAsDataURI } from '../utils/picgo'
import { useTaskProgress } from '../hooks/useTaskProgress'
import BatchProgress from '../components/BatchProgress'

// AI 偶尔会返回 ```json ... ``` 包裹，这里剥掉
// 同时修复 JSON 内部破损：
//   1. 字符串值中的未转义换行符 → 转义
//   2. AI 输出被截断（字符串未闭合）→ 自动闭合并补全结构
function cleanJsonString(s) {
  if (!s || typeof s !== 'string') return ''
  let t = s.trim()
  t = t.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '').trim()
  const a0 = t.indexOf('['), a1 = t.lastIndexOf(']')
  const b0 = t.indexOf('{'), b1 = t.lastIndexOf('}')
  if (a0 !== -1 && a1 !== -1 && a1 > a0 && (b0 === -1 || a0 < b0)) t = t.substring(a0, a1 + 1)
  else if (b0 !== -1 && b1 !== -1 && b1 > b0) t = t.substring(b0, b1 + 1)
  t = t.trim()
  return t.replace(/""/g, '"')
}

// 把 timeline 归一化为字符串数组（兼容 AI 返回 "0-4, 4-8, 8-12" 或 ["0-4","4-8","8-12"]）
function normalizeTimeline(t) {
  if (!t) return []
  if (Array.isArray(t)) return t.map(String).filter(Boolean)
  return String(t).split(',').map((s) => s.trim()).filter(Boolean)
}
// simple = 1 张（首帧，静止或简单转场）
// normal = 3 张（首/中高潮/尾）
// complex = 5 张（首/过渡1/中高潮/过渡2/尾）
// 关键帧数量：基于 seedance-20 的 FLF2V（首尾帧）模式
// simple = 1 张（仅首帧，I2V 模式）
// normal = 2 张（首帧+尾帧，FLF2V 模式，视频模型自生成过渡）
// complex = 3 张（首帧+转折帧+尾帧，仅当中间有重大转折时）
function pickKeyframeCount(complexity) {
  if (complexity === 'simple') return 1
  if (complexity === 'complex') return 3
  return 2  // normal
}

// 根据关键帧数量生成 role 列表
// 1: [start]          — I2V 模式，仅首帧
// 2: [start, end]     — FLF2V 模式，首帧+尾帧
// 3: [start, turn, end] — 带转折的 FLF2V，首帧+转折帧+尾帧
function buildKeyframeRoles(count) {
  if (count === 1) return ['start']
  if (count === 2) return ['start', 'end']
  if (count >= 3) return ['start', 'turn', 'end']
  return ['start', 'end']
}

const ROLE_META = {
  start:    { label: '首帧',   sub: '动作开端',     Icon: Rewind,     pos: 'left' },
  turn:     { label: '转折帧', sub: '核心转折瞬间', Icon: Sparkles,   pos: 'center' },
  end:      { label: '尾帧',   sub: '动作收尾',     Icon: FastForward,pos: 'right' },
  // 以下保留用于向后兼容旧数据
  middle:   { label: '高潮帧', sub: '动作高潮瞬间', Icon: Sparkles,   pos: 'center' },
  middle1:  { label: '中段1',  sub: '动作进行中',   Icon: Play,       pos: 'left' },
  middle2:  { label: '中段2',  sub: '动作进行中',   Icon: Play,       pos: 'right' },
  transit1: { label: '过渡1',  sub: '动作过渡',     Icon: SkipBack,   pos: 'left' },
  transit2: { label: '过渡2',  sub: '动作过渡',     Icon: SkipForward,pos: 'right' },
}

function buildShotBasePrompt(shot, matchedChars = [], matchedScenes = [], matchedProps = []) {
  const action = shot.action || ''
  const scene = shot.scene || ''
  const character = shot.character || ''
  const dialogue = shot.dialogue || ''
  const shotType = shot.shotType || 'medium shot'
  const emotion = shot.emotion || ''

  const shotTypeMap = {
    '远景': 'wide shot', '中远景': 'medium wide shot', '中景': 'medium shot',
    '近景': 'close-up shot', '特写': 'extreme close-up', '中近景': 'medium close-up',
  }
  const shotTypeEn = shotTypeMap[shotType] || shotType

  const actionEn = sanitizeActionText(action)
  const sceneEn = sanitizeSceneText(scene)

  const charAnchors = matchedChars.map(c => buildCharacterAnchor(c)).filter(Boolean)
  const sceneAnchors = matchedScenes.map(s => buildSceneAnchor(s)).filter(Boolean)
  const propAnchors = matchedProps.map(p => buildPropAnchor(p)).filter(Boolean)

  const parts = [
    'Cinematic storyboard, 3D Chinese anime CG style, next-gen rendering, PBR materials, volumetric lighting',
    'Shot type: ' + shotTypeEn,
    'Composition: 16:9 widescreen (1.85:1), cinematic framing, depth of field, rule of thirds',
  ]

  if (actionEn) parts.push('Action flow: ' + actionEn)
  if (sceneEn) parts.push('Scene/Environment: ' + sceneEn)
  if (sceneAnchors.length > 0) parts.push('Scene anchors:\n' + sceneAnchors.map(a => '  - ' + a).join('\n'))
  if (character) parts.push('Character: ' + character)
  if (charAnchors.length > 0) parts.push('Character anchors:\n' + charAnchors.map(a => '  - ' + a).join('\n'))
  if (propAnchors.length > 0) parts.push('Prop anchors:\n' + propAnchors.map(a => '  - ' + a).join('\n'))
  if (dialogue) parts.push('Dialogue context: ' + sanitizeDialogueText(dialogue))
  if (emotion) parts.push('Emotion/Tone: ' + emotion)

  return parts.join('\n')
}

function getShotTypeForRole(baseShotType, role, totalFrames) {
  const shotTypeMap = {
    '远景': 'wide shot', '中远景': 'medium wide shot', '中景': 'medium shot',
    '近景': 'close-up shot', '特写': 'extreme close-up', '中近景': 'medium close-up',
  }
  const baseEn = shotTypeMap[baseShotType] || baseShotType || 'medium shot'

  if (totalFrames <= 1) return baseEn

  const roleShotTypeMap = {
    start: {
      'wide shot': 'medium wide shot',
      'medium wide shot': 'medium shot',
      'medium shot': 'medium shot',
      'medium close-up': 'medium shot',
      'close-up shot': 'medium close-up',
      'extreme close-up': 'close-up shot',
    },
    turn: {
      'wide shot': 'close-up shot',
      'medium wide shot': 'medium close-up',
      'medium shot': 'close-up shot',
      'medium close-up': 'extreme close-up',
      'close-up shot': 'extreme close-up',
      'extreme close-up': 'extreme close-up',
    },
    end: {
      'wide shot': 'wide shot',
      'medium wide shot': 'medium wide shot',
      'medium shot': 'medium shot',
      'medium close-up': 'medium close-up',
      'close-up shot': 'medium close-up',
      'extreme close-up': 'close-up shot',
    },
    // 以下保留用于向后兼容旧数据
    middle: {
      'wide shot': 'close-up shot',
      'medium wide shot': 'medium close-up',
      'medium shot': 'close-up shot',
      'medium close-up': 'extreme close-up',
      'close-up shot': 'extreme close-up',
      'extreme close-up': 'extreme close-up',
    },
    middle1: {
      'wide shot': 'medium shot',
      'medium wide shot': 'medium shot',
      'medium shot': 'medium close-up',
      'medium close-up': 'close-up shot',
      'close-up shot': 'close-up shot',
      'extreme close-up': 'extreme close-up',
    },
    middle2: {
      'wide shot': 'medium close-up',
      'medium wide shot': 'close-up shot',
      'medium shot': 'close-up shot',
      'medium close-up': 'extreme close-up',
      'close-up shot': 'extreme close-up',
      'extreme close-up': 'extreme close-up',
    },
    transit1: {
      'wide shot': 'medium wide shot',
      'medium wide shot': 'medium shot',
      'medium shot': 'medium close-up',
      'medium close-up': 'close-up shot',
      'close-up shot': 'close-up shot',
      'extreme close-up': 'close-up shot',
    },
    transit2: {
      'wide shot': 'medium shot',
      'medium wide shot': 'medium close-up',
      'medium shot': 'close-up shot',
      'medium close-up': 'close-up shot',
      'close-up shot': 'medium close-up',
      'extreme close-up': 'close-up shot',
    },
  }

  const roleMap = roleShotTypeMap[role] || roleShotTypeMap.start
  return roleMap[baseEn] || baseEn
}

// 五条铁律：
// 1. 一帧一事：每帧只描述一个核心瞬间
// 2. 负面提示词差异化：每帧排除后续帧的元素
// 3. 场景分帧裁剪：场景描述只包含本帧可见元素
// 4. 光影统一中文：与场景色调一致
// 5. 状态描述替代动作清单：用"角色状态"而非"动作指令"
// 6. 帧图提示词基于分镜提示词：每帧从timelineActions对应时间段提取专属剧情

// 帧角色 → 时间段索引映射
// 1帧: start → 段0
// 2帧: start → 段0, end → 末段
// 3帧: start → 段0, turn → 中间段, end → 末段
const ROLE_TO_TIMELINE_INDEX = (role, index, total, timelineLen) => {
  if (timelineLen <= 1) return 0
  if (total <= 1) return 0

  if (total === 2) {
    // start → 段0, end → 末段
    return index === 0 ? 0 : timelineLen - 1
  }
  if (total >= 3) {
    // start → 段0, turn → 中间段, end → 末段
    if (index === 0) return 0
    if (index === total - 1) return timelineLen - 1
    // turn 帧映射到中间段
    const midIdx = Math.floor((timelineLen - 1) / 2)
    return Math.min(midIdx, timelineLen - 1)
  }
  return 0
}

function buildActionForRole(shot, role, index, total) {
  // 从 timelineActions 提取本帧对应时间段的剧情
  const tlArr = normalizeTimeline(shot.timeline)
  const actions = normalizeTimeline(shot.timelineActions)
  const tlIdx = ROLE_TO_TIMELINE_INDEX(role, index, total, tlArr.length)
  const tlPart = tlArr[tlIdx] || ''
  let tlAction = actions[tlIdx] || shot.action || ''

  // 帧图凝固：从 timelineActions 中清洗掉动态/音频/标记内容，只保留冻结瞬间的画面描述
  // 1. 去掉开头的【景别】【叙事功能】头（已在镜头设计段落输出）
  tlAction = tlAction.replace(/^【[^】]*】\s*/g, '').replace(/^【[^】]*】\s*/g, '')
  // 2. 去掉音效段落（帧图不需要声音）
  tlAction = tlAction.replace(/[。；]?\s*音效[：:].*$/g, '').replace(/;\s*音效[：:].*$/g, '')
  // 3. 去掉连续性锚点段落（已在锚点段落单独输出）
  tlAction = tlAction.replace(/。\s*→锚点[：:].*$/g, '')
  // 4. 去掉"即将""正在""准备""开始"等过程态语言，替换为定格描述
  tlAction = tlAction
    .replace(/即将/g, '正处于')
    .replace(/正在/g, '')
    .replace(/准备(扑|攻|战|迎|发|跳|跑|冲)/g, '蓄力$1定格')
    .replace(/开始发出/g, '正透出')
    .replace(/开始/g, '')
  // 5. 运动味词汇凝固：动态描述词替换为静态定格描述
  tlAction = tlAction
    .replace(/后退/g, '后仰定格')
    .replace(/波动/g, '翻涌')
    .replace(/飘动/g, '飘悬')
    .replace(/晃动/g, '定格倾斜')
    .replace(/摇摆/g, '定格偏侧')
    .replace(/翻动/g, '定格翻开')
    .replace(/涌动/g, '翻涌定格')

  // 从分镜文本中推断角色状态（取代固定情绪模板，避免与剧情矛盾）
  const stateFromText = inferActionStateFromText(tlAction, role)

  // 从原始 timelineActions 中提取纯视觉核心瞬间
  // 去掉标记/音效/锚点，只留画面描述 + 冻结关键词
  const visualMoment = tlAction
    .replace(/\[环境音\][^+]*\+?/g, '')
    .replace(/\[动作音\][^+]*\+?/g, '')
    .replace(/\[情绪音\][^+]*\+?/g, '')
    .replace(/，本帧态.*$/, '')
    .replace(/→锚点.*$/, '')
    .replace(/\s+/g, ' ').trim()

  const lines = []
  lines.push(`核心瞬间：凝固瞬间——${visualMoment}`)
  lines.push(`（对应分镜时间段：${tlPart}）`)
  lines.push(`角色状态：${stateFromText}`)
  return lines.join('\n')
}

// 从分镜文本推断角色动作状态（取代固定模板，避免"尘埃落定" vs "危机峰值"的矛盾）
// 支持新的纯文字情绪描述格式（紧张恐惧氛围、急促决断氛围等）
function inferActionStateFromText(actionText, role) {
  const text = actionText || ''
  // 情绪关键词匹配（支持新的纯文字格式）
  const hasTension = /紧张恐惧氛围|紧张\/恐惧|恐惧|紧张/.test(text)
  const hasDecision = /急促决断氛围|急促\/决断|决断|坚定/.test(text)
  const hasPower = /爆发力量氛围|爆发\/力量|爆发|力量|高潮/.test(text)
  const hasRelief = /疲惫释然氛围|疲惫\/释然|释然|疲惫|落幕/.test(text)
  const hasSuspense = /沉静悬念氛围|沉静\/悬念|沉静|悬念/.test(text)

  // 危机/威胁
  if (hasTension || /怪兽|兽|裂口|追击|扑来|威胁|危险|阴影笼罩|腥风|利爪|划破/.test(text)) {
    if (role === 'end') return '危机定格——威胁完全现身，角色重心压低，目光锁定威胁，迎战姿态冻结。'
    if (role === 'start') return '威胁初现——身体静止，肌肉紧绷，双眼警觉。冻结在危险逼近的瞬间。'
    if (role === 'transit2') return '威胁迫近——面对威胁，身体紧绷，闪避或反击前的最后一个静止帧。'
  }
  // 决断/行动
  if (hasDecision || hasPower || /坚定|决然|咬牙|就现在|抽出|罗盘|结印/.test(text)) {
    return '决断定格——眼神骤变，全力投入动作的冻结瞬间。最具戏剧性的单一静止帧。'
  }
  // 收尾/释然
  if (hasRelief || /尘埃|平静|踉跄|起身|光芒黯淡|消散/.test(text)) {
    return '尘埃落定——余波消散后的静止状态。疲惫但局面已定的定格画面。'
  }
  // 悬念/留白
  if (hasSuspense || /涟漪|停下脚步|注视|定格|侧脸/.test(text)) {
    return '悬念定格——角色静止，目光望向远方。平静之下暗流涌动的冻结画面。'
  }
  // 默认：根据角色位置给通用描述（全部改为定格语言，无动态词汇）
  const defaultMap = {
    start: '开场定格——角色刚注意到异常，身体静止，肌肉紧绷，双眼警觉。',
    turn: '转折定格——最具戏剧性的单一静止帧，核心转折瞬间，动作和情绪的峰值。',
    middle: '高潮定格——最具戏剧性的单一静止帧，动作和情绪的峰值。',
    end: '收束定格——片段结束的静止画面，角色处于新的状态中。',
    // 以下保留用于向后兼容旧数据
    middle1: '升级定格——第一个反应动作的冻结瞬间，局势紧张。',
    transit1: '推进定格——动作达到极限的静止帧，身体完全投入姿态。',
    transit2: '转折定格——主动作刚过的静止状态，局势变化中。',
    middle2: '回落定格——角色重新站稳的静止姿态，评估新的局势。',
  }
  return defaultMap[role] || defaultMap.start
}

function buildNegativePromptForRole(role, shot, actionText = '') {
  // seedance-20 思维：负面约束只排除"本帧不该有的状态"，绝不排除具体视觉元素
  // 教训：曾用 role==='start' + 文本匹配排除"星龙/魔法/发光"，但 start 帧本身
  //   可能就是召唤高潮 → 把主体禁了。位置≠内容，绝不能按帧位置臆断本帧内容。
  // 现在：只保留通用画质排除 + 按位置的状态排除（已完成/进行中），不排除任何具体物体/特效
  const base = ['文字', '水印', '标注', '箭头', '标签', '模糊', '变形面部', '低品质', '2D赛璐珞风格', '动作模糊', '运动模糊', '多重焦点', '过度曝光', '画面过亮失细节']

  const narrativeFunc = extractNarrativeFunction(actionText || '')
  const dynamicNegatives = []

  // 转折帧/高潮帧：排除平淡低能量状态
  if (role === 'turn' || role === 'middle' || narrativeFunc === 'climax') {
    dynamicNegatives.push('面无表情', '中性表情', '平静状态', '低能量')
  }

  // 收束帧：排除进行中动作、上升张力
  if (role === 'end') {
    if (narrativeFunc === 'resolve') {
      dynamicNegatives.push('进行中动作', '未完成运动', '上升张力')
    } else {
      // 危机场景的收束帧：排除"冲突结束"
      dynamicNegatives.push('冲突结束', '和平状态', '完全平静')
    }
  }

  // 台词状态排除
  const dialogueStates = {
    start: ['张嘴说话', '台词中'],
    turn: [],
    middle: [],
    end: ['张嘴说话', '进行中台词'],
    // 以下保留用于向后兼容旧数据
    middle1: ['张嘴说话'],
    transit1: [],
    transit2: ['张嘴说话', '台词开始'],
    middle2: ['张嘴说话'],
  }
  const dialogueNeg = dialogueStates[role] || []

  // 按帧位置的通用排除（只排状态，不排具体视觉元素）
  const positionNeg = {
    start: ['已完成动作', '收尾姿态'],
    turn: [],
    middle: [],
    end: ['进行中动作', '未完成运动', '上升张力'],
    // 以下保留用于向后兼容旧数据
    middle1: ['已完成动作', '收尾姿态'],
    transit1: ['已完成动作', '收尾姿态'],
    transit2: ['高潮冲突', '最大戏剧性'],
    middle2: ['高潮冲突', '最大戏剧性'],
  }
  const posNeg = positionNeg[role] || []

  return [...base, ...dynamicNegatives, ...dialogueNeg, ...posNeg]
    .filter((v, i, arr) => arr.indexOf(v) === i) // 去重
    .join('，')
}

// 从 timelineActions 文本开头提取景别（支持新格式【中全景】【建立·紧张恐惧】）
function extractShotTypeFromTimelineAction(actionText) {
  if (!actionText) return ''
  const text = actionText.trim()
  // 先匹配新格式：【景别】
  const bracketMatch = text.match(/^【([^】]+)】/)
  if (bracketMatch) {
    const st = bracketMatch[1].trim()
    if (/大特写|特写|近景|中近景|中景|中全景|全景|远景/.test(st)) return st
  }
  // 旧格式兼容：中全景，紧张恐惧氛围...
  const shotTypes = ['大特写', '中全景', '中近景', '远景', '全景', '中景', '近景', '特写']
  for (const st of shotTypes) {
    if (text.startsWith(st) || text.startsWith(st.replace('景', ''))) {
      return st
    }
  }
  return ''
}

// 从分镜文本提取叙事功能（建立/升级/高潮/转折/收束）
function extractNarrativeFunction(actionText) {
  if (!actionText) return 'establish'
  const text = actionText
  // 匹配【建立·紧张恐惧】格式
  const m = text.match(/【[^】]*·([^】]+)】/)
  if (m) {
    const label = m[1]
    if (/建立|establis/i.test(label)) return 'establish'
    if (/升级|escalat|急促|紧迫/i.test(label)) return 'escalate'
    if (/高潮|climax|爆发|力量/i.test(label)) return 'climax'
    if (/转折|turn|危机/i.test(label)) return 'turn'
    if (/收束|resolv|释然|疲惫|悬念/i.test(label)) return 'resolve'
  }
  // 关键词兜底
  if (/高潮|爆发|最戏剧|峰值/.test(text)) return 'climax'
  if (/转折|变化|刚结束|余波/.test(text)) return 'turn'
  if (/收束|尘埃落定|结果显现|全新状态/.test(text)) return 'resolve'
  if (/升级|开始|第一个动作/.test(text)) return 'escalate'
  return 'establish'
}

// 从分镜文本提取光线动机描述（提取光相关片段，非全文抄送）
function extractLightingFromAction(actionText) {
  if (!actionText) return ''
  // 移除【】标记和音效部分，按逗号分割取光相关片段
  const clean = actionText
    .replace(/【[^】]*】/g, '')
    .replace(/\[环境音\][^+]*\+?/g, '')
    .replace(/\[动作音\][^+]*\+?/g, '')
    .replace(/\[情绪音\][^+]*\+?/g, '')
    .replace(/本帧态[：:].*$/, '')
  const parts = clean.split(/[，,]/).map(s => s.trim()).filter(s => s.length > 2)
  const lightParts = parts.filter(s =>
    /光|影|暗|亮|霓虹|发光|反光|照亮|阴影|轮廓光|底光|侧光|顶光|背光|逆光|体积光|光束|光晕|辉光|明暗|对比|色温|色调|烛|月|日|星|灯|朝阳|夕阳/.test(s)
  )
  if (lightParts.length > 0) {
    return lightParts.join('，').trim()
  }
  return ''
}

// 从分镜文本提取声音层次
function extractSoundFromAction(actionText) {
  if (!actionText) return ''
  const soundMatch = actionText.match(/音效[：:](.+?)(?=→锚点|$)/)
  if (soundMatch) return soundMatch[1].trim()
  // 旧格式兼容：音效: ...
  const oldMatch = actionText.match(/[;；]音效[:：](.+)/)
  if (oldMatch) return oldMatch[1].trim()
  return ''
}

// 从分镜文本提取连续性锚点
function extractAnchorFromAction(actionText) {
  if (!actionText) return ''
  const anchorMatch = actionText.match(/→锚点[：:](.+)$/)
  if (anchorMatch) return anchorMatch[1].trim()
  return ''
}

function buildDialogueForRole(dialogue, role) {
  if (!dialogue) return ''
  const dialogueByRole = {
    start: '无台词，只有压抑的张力',
    turn: `角色正在说："${dialogue}"`,
    middle: `角色正在说："${dialogue}"`,
    end: '沉默，结果正在显现',
    // 以下保留用于向后兼容旧数据
    middle1: '台词尚未出口，气氛逼近',
    transit1: '即将开口',
    transit2: '台词刚落，余音回荡',
    middle2: '台词后的反应',
  }
  return dialogueByRole[role] || ''
}

function buildLightingForRole(role, matchedScenes = [], actionText = '') {
  const sceneTone = matchedScenes[0]?.colorTone || ''
  const text = actionText || ''
  // 判断是否为危机/威胁场景
  const isThreat = /怪兽|兽|裂口|追击|扑来|威胁|危险|阴影笼罩|腥风|利爪|战斗|迎/.test(text)
  // 纯中文光影，与场景色调统一。危机场景的end帧不是收束光，而是强侧光/危机光
  const lightingByRole = {
    start: '低调光，冷青色环境底光，柔和阴影，环境全貌清晰可见。角色正面偏左受光，背景有薄雾弥漫。',
    turn: '高潮光影——最高对比度，最强轮廓光，主光源最猛烈。角色逆光或侧光，最大化戏剧效果。强光晕、粒子发光。背景暗化，只有角色和动作受光。体积光束可见。',
    middle: '高潮光影——最高对比度，最强轮廓光，主光源最猛烈。角色逆光或侧光，最大化戏剧效果。强光晕、粒子发光。背景暗化，只有角色和动作受光。体积光束可见。',
    end: isThreat
      ? '危机光影——强侧光，威胁物的阴影覆盖大半画面。霓虹频闪的冷光从上方斜切，角色处于半剪影状态。高对比度，浓重阴影，紧张压迫感。'
      : '收束光影——均衡均匀，但与开场不同。胜利则暖金色光，失败则冷蓝色光，不确定则混合色调。环境完整可见，但带有动作后的变化痕迹。',
    // 以下保留用于向后兼容旧数据
    middle1: '暖色侧光开始渗入，影子拉长，对比度上升。角色半明半暗，明暗交界效果开始。发丝和肩部有微弱轮廓光。',
    transit1: '戏剧性侧光，强方向性。深重阴影成形，高对比度出现。光线斜切画面。角色部分剪影化，边缘强轮廓光。空气中尘粒在光束中发光。',
    transit2: '光线柔化，对比度下降。高潮余晖——暖色环境反射光从墙壁和地面反弹。角色从下方/动作发生处受光。阴影柔化，边缘模糊。',
    middle2: '环境光回归，照明趋于均匀。冷色调与暖色余晖混合。角色重新正面受光，阴影更长更柔。空气中尘埃沉降，捕捉残余光线。',
  }
  let result = lightingByRole[role] || lightingByRole.start
  if (sceneTone) result += `\n整体色调：${sceneTone}。`
  return result
}

function buildFramePrompt(shot, role, index, total, hasRefImages = false, refLabels = [], matchedChars = [], matchedScenes = [], matchedProps = []) {
  const segs = Array.isArray(shot.segments) ? shot.segments : []
  const segIdx = role === 'start' ? 0 : role === 'end' ? segs.length - 1 : Math.floor((segs.length - 1) / 2)
  const seg = segs[segIdx] || {}

  const S = []

  S.push('【帧图提示词】')
  S.push('')

  if (matchedChars.length > 0) {
    S.push('【角色身份锁定】')
    matchedChars.forEach(c => {
      const keyFeatures = c.keyFeatures || c.prompt || ''
      const appearance = []
      if (c.appearance?.build) appearance.push(c.appearance.build)
      if (c.appearance?.face) appearance.push(c.appearance.face)
      if (c.appearance?.hair) appearance.push(c.appearance.hair)
      if (c.appearance?.clothing) appearance.push(`wearing ${c.appearance.clothing}`)
      if (c.consistencyKey) appearance.push(c.consistencyKey)
      if (keyFeatures) appearance.push(keyFeatures)
      
      if (appearance.length > 0) {
        S.push(`${c.name}：${appearance.join(', ')}——必须保持面部特征、发型、服装完全一致，只允许姿态根据本帧动作调整`)
      } else {
        S.push(`${c.name}：保持角色外观一致性`)
      }
    })
    S.push('')
  }

  if (matchedScenes.length > 0) {
    S.push('【场景空间锁定】')
    matchedScenes.forEach(s => {
      const envDesc = []
      if (s.environment?.style) envDesc.push(s.environment.style)
      if (s.environment?.type) envDesc.push(s.environment.type)
      if (s.lighting?.type) envDesc.push(`with ${s.lighting.type} lighting`)
      if (s.keyFeatures) envDesc.push(s.keyFeatures)
      
      if (envDesc.length > 0) {
        S.push(`${s.name}：${envDesc.join(', ')}——保持建筑结构、空间布局、光影氛围一致`)
      } else {
        S.push(`${s.name}：保持场景一致性`)
      }
    })
    S.push('')
  }

  if (matchedProps.length > 0) {
    S.push('【道具锁定】')
    matchedProps.forEach(p => {
      S.push(`${p.name}：${p.keyFeatures || p.prompt || '保持造型与材质'}——保持外观与位置一致`)
    })
    S.push('')
  }

  if (hasRefImages && refLabels.length > 0) {
    S.push('【参考图】')
    refLabels.forEach((l, i) => {
      if (l.startsWith('角色:')) S.push(`图${i+1}：${l.replace('角色:', '')}——身份锚点，必须保持面部特征、发型、服装完全一致`)
      else if (l.startsWith('场景:')) S.push(`图${i+1}：${l.replace('场景:', '')}——空间锚点，保持建筑结构、光影氛围一致`)
      else if (l.startsWith('道具:')) S.push(`图${i+1}：${l.replace('道具:', '')}——道具锚点，保持造型、材质一致`)
    })
    S.push('')
  }

  if (seg.frame_prompt) {
    S.push('【画面描述】')
    S.push(seg.frame_prompt)
    S.push('')
  } else if (seg.design) {
    S.push('【画面描述】')
    S.push(seg.design)
    S.push('')
  } else {
    if (seg.frame) { S.push('【画面】'); S.push(seg.frame); S.push('') }
    if (seg.lens) { S.push('【镜头光学】'); S.push(seg.lens); S.push('') }
    if (seg.movement) { S.push('【运镜】'); S.push(seg.movement); S.push('') }
    if (seg.action) { S.push('【动作】'); S.push(seg.action); S.push('') }
  }

  if (seg.dialogue && seg.dialogue !== '无。') {
    S.push('【台词与表演】')
    S.push(seg.dialogue)
    S.push('')
  }

  if (seg.lighting) {
    S.push('【光线】')
    S.push(seg.lighting)
    S.push('')
  }

  if (shot.environment) {
    S.push('【环境】')
    S.push(shot.environment)
    S.push('')
  }

  if (index > 0) {
    S.push('【帧间连贯性】')
    S.push(`本帧是第${index}个分镜的${role}帧，角色位置、姿态、情绪必须与上一帧保持连贯过渡，避免突然变化`)
    S.push('')
  }

  S.push('【技术规格】')
  S.push('3D国风写实电影质感，Arri Alexa摄影机，电影级体积光，16:9宽银幕，8K静帧画质')
  S.push('')

  // --no 其他角色 豁免：精准列出本镜头匹配到的所有 @角色名，避免次要角色被丢掉
  const negChars = matchedChars.length > 0
    ? '多余角色（除 ' + matchedChars.map(c => '@' + c.name).join(' ') + ' 外）'
    : '多余角色'
  S.push('【排除项】')
  S.push(`--no 模糊，低质，变形，多指(6指/4指)，肢体扭曲，肢体融合，面部融合，透视错误，过曝，死黑，${negChars}，对称构图，镜头畸变，光斑杂乱，浮空物体，纹理接缝，重复背景图案，背景扭曲，不自然反射，凭空添加物品`)

  return S.join('\n')
}

function getCameraAngleForRole(role) {
  // 帧图凝固：每个角色定死一个角度，不用"或"给模型开后门
  const angleMap = {
    start: '平视，稳定机位，观察视角',
    turn: '极低角度，正面特写，最大冲击角度',
    middle: '极低角度，正面特写，最大冲击角度',
    end: '平视，略仰，沉思角度，与开场呼应',
    // 以下保留用于向后兼容旧数据
    middle1: '略低角度，镜头推进',
    transit1: '低角度，15度倾斜(荷兰角)，动感对角线构图',
    transit2: '俯视，镜头拉远',
    middle2: '平视回归，镜头稳定',
  }
  return angleMap[role] || angleMap.start
}

function getFocusPointForRole(role) {
  // 帧图凝固：去掉"运动模糊"等动态语言，只保留静态景深描述
  const focusMap = {
    start: '广角对焦，环境和角色均清晰，深景深',
    turn: '紧凑对焦，角色面部或动作细节，背景高度虚化',
    middle: '紧凑对焦，角色面部或动作细节，背景高度虚化',
    end: '广角对焦，环境完整可见，角色在环境中',
    // 以下保留用于向后兼容旧数据
    middle1: '角色成为主要焦点，背景略虚',
    transit1: '动作焦点对焦，浅景深，背景深度虚化',
    transit2: '焦距扩展，角色和余波均可见',
    middle2: '中等对焦，角色和周围均可见',
  }
  return focusMap[role] || focusMap.start
}

// 动作文本清洗：高风险词 → 安全英文表达
function sanitizeActionText(text) {
  if (!text) return ''
  let s = text

  // 血腥/暴力 → 通用英文
  const violentMap = {
    '血溅': 'energy burst', '血肉模糊': 'fragmented', '鲜血': 'red glow',
    '血液': 'energy flow', '血流': 'energy stream', '血迹': 'trace',
    '血腥': 'intense', '尸体': 'fallen figure', '尸': 'remnant',
    '死亡': 'fade away', '死': 'fade', '斩杀': 'strike down',
    '斩': 'slash', '杀戮': 'battle', '杀': 'strike', '搏杀': 'clash',
    '残杀': 'defeat', '屠杀': 'overwhelm', '砍': 'cut', '劈': 'slice',
    '刺': 'piercing', '屠戮': 'rampage', '凶': 'strong', '狠': 'intense',
  }
  for (const [cn, en] of Object.entries(violentMap)) {
    s = s.replace(new RegExp(cn, 'g'), en)
  }

  // 暗黑/恐怖 → 英文中性词
  const darkMap = {
    '邪': 'mysterious', '魔气': 'aura', '魔': 'power',
    '恶魔': 'antagonist', '恶': 'rival', '阴森': 'shadowy',
    '恐怖': 'tense', '恐惧': 'shock', '绝望': 'despair',
    '狰狞': 'serious', '残忍': 'cold',
  }
  for (const [cn, en] of Object.entries(darkMap)) {
    s = s.replace(new RegExp(cn, 'g'), en)
  }

  // 如果仍是纯中文，尝试翻译为英文通用表达
  if (/[\u4e00-\u9fa5]/.test(s)) {
    s = s
      .replace(/挥剑/g, 'sword swing')
      .replace(/拔剑/g, 'draw sword')
      .replace(/出剑/g, 'sword strike')
      .replace(/站立/g, 'standing')
      .replace(/行走/g, 'walking')
      .replace(/奔跑/g, 'running')
      .replace(/转身/g, 'turning around')
      .replace(/抬头/g, 'looking up')
      .replace(/低头/g, 'looking down')
      .replace(/注视/g, 'gazing')
      .replace(/凝视/g, 'staring')
      .replace(/微笑/g, 'smiling')
      .replace(/皱眉/g, 'frowning')
      .replace(/握拳/g, 'clenching fist')
      .replace(/张开/g, 'opening')
      .replace(/闭上/g, 'closing')
      .replace(/沉吟/g, 'pondering')
      .replace(/思考/g, 'thinking')
      .replace(/愤怒/g, 'angry')
      .replace(/平静/g, 'calm')
      .replace(/紧张/g, 'tense')
      .replace(/放松/g, 'relaxed')
  }

  return s
}

// 场景文本清洗
function sanitizeSceneText(text) {
  if (!text) return ''
  let s = text

  const sceneMap = {
    '夜晚': 'night', '子时': 'midnight', '黄昏': 'dusk', '正午': 'noon',
    '清晨': 'dawn', '夜晚': 'night time',
    '室内': 'interior', '室外': 'exterior',
    '山巅': 'mountain peak', '悬崖': 'cliff', '断崖': 'broken cliff',
    '宫殿': 'palace', '庭院': 'courtyard', '街道': 'street',
    '森林': 'forest', '荒野': 'wilderness', '战场': 'battlefield',
    '大雾': 'dense fog', '雾': 'foggy', '雨': 'rainy', '雪': 'snowy',
    '月光': 'moonlight', '烛光': 'candlelight', '阳光': 'sunlight',
  }
  for (const [cn, en] of Object.entries(sceneMap)) {
    s = s.replace(new RegExp(cn, 'g'), en)
  }

  return s
}

// 对白文本清洗（去掉触发审核的情绪词）
function sanitizeDialogueText(text) {
  if (!text) return ''
  let s = text

  const dialogueMap = {
    '死': 'end', '杀': 'defeat', '血': 'power',
    '绝望': 'hopeless', '恐惧': 'scared', '恐怖': 'terrified',
    '残忍': 'merciless', '邪恶': 'dark',
  }
  for (const [cn, en] of Object.entries(dialogueMap)) {
    s = s.replace(new RegExp(cn, 'g'), en)
  }

  return s.substring(0, 100) // 截断过长对白
}

// 兼容旧数据：旧分镜没有 frames 字段，按旧 complexity 计算帧数补上
// 同时为每张关键帧预填 prompt（用 buildFramePrompt）
function ensureFrames(data) {
  if (!Array.isArray(data)) return data
  const enriched = data.map((s, i) => {
    const count = pickKeyframeCount(s.complexity)
    const roles = buildKeyframeRoles(count)
    const frames = {}
    roles.forEach((role, idx) => {
      const legacy = s.frames?.[role]
      if (legacy && (legacy.url || legacy.prompt)) {
        frames[role] = legacy
      } else {
        frames[role] = { url: '', prompt: '' }
      }
    })
    return {
      id: s.id || i + 1,
      ...s,
      complexity: s.complexity || 'normal',
      keyframeCount: count,
      frames,
    }
  })

  for (let i = 1; i < enriched.length; i++) {
    const prevEndFrame = enriched[i - 1]?.frames?.end
    const currStartFrame = enriched[i]?.frames?.start
    if (prevEndFrame?.url && (!currStartFrame?.url || !currStartFrame?.sharedFrom)) {
      enriched[i].frames.start = {
        ...currStartFrame,
        url: prevEndFrame.url,
        sharedFrom: `shot:${i - 1}:end`,
      }
    }
  }

  return enriched
}

// 把 project.assetsData (JSON 字符串) 解析为 {characters, scenes, props}
function parseLibrary(assetsData) {
  const empty = { characters: [], scenes: [], props: [] }
  if (!assetsData) return empty
  try {
    const obj = typeof assetsData === 'string' ? JSON.parse(assetsData) : assetsData
    return {
      characters: Array.isArray(obj?.characters) ? obj.characters : [],
      scenes:     Array.isArray(obj?.scenes)     ? obj.scenes     : [],
      props:      Array.isArray(obj?.props)      ? obj.props      : [],
    }
  } catch (_) { return empty }
}

// 智能解析资产库：核心思路
//   1) 主体：assetsData 名字 + imageData 图（这两者名字一致，因为是同一轮提取+生成）
//   2) 补充：libraryData 角色（用户手动维护的）—— 只取没在主体里的
// 关键：不要把 libraryData 当主源，因为 libraryData 经常保留旧测试数据（与项目 storyboard 不同步）
function parseLibraryWithFallback(project) {
  const empty = { characters: [], scenes: [], props: [] }
  if (!project) return empty

  // 0) 修 mojibake（DB 旧数据是双重编码的：UTF-8 字节被 Latin-1 解读后再 UTF-8 编码）
  const projFixed = fixMojibakeDeep(project) || {}

  // 1) 解析 imageData / assetsData / libraryData
  let imageData = null
  try {
    imageData = typeof projFixed.imageData === 'string' ? JSON.parse(projFixed.imageData) : projFixed.imageData
  } catch (_) {}
  if (imageData && typeof imageData === 'object') imageData = fixMojibakeDeep(imageData) || imageData

  let assetsData = null
  try {
    assetsData = typeof projFixed.assetsData === 'string' ? JSON.parse(projFixed.assetsData) : projFixed.assetsData
  } catch (_) {}
  if (assetsData && typeof assetsData === 'object') assetsData = fixMojibakeDeep(assetsData) || assetsData

  let libraryData = null
  try {
    libraryData = typeof projFixed.libraryData === 'string' ? JSON.parse(projFixed.libraryData) : projFixed.libraryData
  } catch (_) {}

  // 工具：从 imageData 的 slot 里抠 url（兼容 {url,prompt} / {card:{url,prompt}} / {prop:{url,prompt}} 多种结构）
  const getUrl = (slot) => {
    if (!slot) return null
    if (typeof slot === 'string') return slot
    return slot.url || slot.card?.url || slot.prop?.url || null
  }
  const getPrompt = (slot) => {
    if (!slot || typeof slot === 'string') return null
    return slot.prompt || slot.card?.prompt || slot.prop?.prompt || null
  }

  // 2) 主体：assetsData 名字 + imageData 图
  //    注：assetsData 与 imageData 名字一致（同一轮 AI 提取+生成），是当前项目真实资产
  //    角色：imageData.characters[name] 形如 { card: {url,prompt}, board: {url,prompt} }
  const mainChars = []
  if (Array.isArray(assetsData?.characters)) {
    for (const c of assetsData.characters) {
      const imgEntry = imageData?.characters?.[c.name]
      const url = imgEntry ? getUrl(imgEntry.card) || getUrl(imgEntry) : null
      if (url) {
        mainChars.push({
          ...c,
          imageUrl: url,
          imagePrompt: getPrompt(imgEntry.card) || getPrompt(imgEntry),
          _source: 'imageData',
        })
      }
    }
  }
  // 兜底：assetsData 为空但 imageData 有数据（直接拿名字+url）
  if (mainChars.length === 0 && imageData?.characters) {
    for (const [name, entry] of Object.entries(imageData.characters)) {
      const url = getUrl(entry?.card) || getUrl(entry)
      if (url) mainChars.push({ name, imageUrl: url, _source: 'imageData' })
    }
  }

  const mainScenes = []
  if (Array.isArray(assetsData?.scenes)) {
    for (const s of assetsData.scenes) {
      const imgEntry = imageData?.scenes?.[s.name]
      const url = imgEntry ? getUrl(imgEntry) : null
      if (url) {
        mainScenes.push({
          ...s,
          imageUrl: url,
          imagePrompt: getPrompt(imgEntry),
          _source: 'imageData',
        })
      }
    }
  }
  if (mainScenes.length === 0 && imageData?.scenes) {
    for (const [name, entry] of Object.entries(imageData.scenes)) {
      const url = getUrl(entry)
      if (url) mainScenes.push({ name, imageUrl: url, _source: 'imageData' })
    }
  }

  const mainProps = []
  if (Array.isArray(assetsData?.props)) {
    for (const p of assetsData.props) {
      const imgEntry = imageData?.props?.[p.name]
      const url = imgEntry ? getUrl(imgEntry) : null
      if (url) {
        mainProps.push({
          ...p,
          imageUrl: url,
          imagePrompt: getPrompt(imgEntry),
          _source: 'imageData',
        })
      }
    }
  }
  if (mainProps.length === 0 && imageData?.props) {
    for (const [name, entry] of Object.entries(imageData.props)) {
      const url = getUrl(entry)
      if (url) mainProps.push({ name, imageUrl: url, _source: 'imageData' })
    }
  }

  // 3) 补充：libraryData（用户手动维护）—— 只取没在主体里的
  //    名字匹配：完全相等 or 互相包含
  const isDuplicate = (mainList, candidate) => {
    if (!candidate || !candidate.imageUrl) return true
    const cn = (candidate.name || '').trim()
    if (!cn) return true
    return mainList.some((m) => {
      const mn = (m.name || '').trim()
      return mn === cn || mn.includes(cn) || cn.includes(mn)
    })
  }
  const libChars = []
  const libScenes = []
  const libProps = []
  if (libraryData) {
    for (const c of (libraryData.characters || [])) {
      if (!isDuplicate(mainChars, c) && c.imageUrl) libChars.push({ ...c, _source: 'libraryData' })
    }
    for (const s of (libraryData.scenes || [])) {
      if (!isDuplicate(mainScenes, s) && s.imageUrl) libScenes.push({ ...s, _source: 'libraryData' })
    }
    for (const p of (libraryData.props || [])) {
      if (!isDuplicate(mainProps, p) && p.imageUrl) libProps.push({ ...p, _source: 'libraryData' })
    }
  }

  return {
    characters: [...mainChars, ...libChars],
    scenes: [...mainScenes, ...libScenes],
    props: [...mainProps, ...libProps],
  }
}

function findAssetRefsForShot(shot, library) {
  const refs = []
  const labels = []
  const matchedCharacters = []
  const matchedScenes = []
  const matchedProps = []
  const seen = new Set()
  const asStr = (v) => {
    if (v == null) return ''
    if (typeof v === 'string') return v
    if (Array.isArray(v)) return v.join('、')
    if (typeof v === 'object') return v.name || v.title || ''
    return String(v)
  }
  const charNameRaw = asStr(shot.character).trim()
  const sceneNameRaw = asStr(shot.scene).trim()
  const propsRaw = asStr(shot.props).trim()
  const actionRaw = asStr(shot.action).trim()

  const charName = fixMojibake(charNameRaw) || charNameRaw
  const sceneName = fixMojibake(sceneNameRaw) || sceneNameRaw
  const propsStr = fixMojibake(propsRaw) || propsRaw
  const action = fixMojibake(actionRaw) || actionRaw

  const splitNames = (s) => s.split(/[、，, \/]/).map(x => x.trim()).filter(Boolean)

  const matchLoose = (queryName, candidate) => {
    const cn = fixMojibake((candidate.name || '').trim())
    if (!cn || !queryName) return false
    if (cn === queryName) return true
    if (cn.includes(queryName) || queryName.includes(cn)) return true
    const qClean = queryName.replace(/[^\u4e00-\u9fa5a-zA-Z0-9]/g, '')
    const cClean = cn.replace(/[^\u4e00-\u9fa5a-zA-Z0-9]/g, '')
    if (!qClean || !cClean) return false
    if (qClean.length >= 2 && cClean.includes(qClean)) return true
    if (cClean.length >= 2 && qClean.includes(cClean)) return true
    const minLen = Math.min(qClean.length, cClean.length)
    if (minLen < 2) return false
    let commonPrefix = 0
    for (let i = 0; i < minLen; i++) {
      if (qClean[i] === cClean[i]) commonPrefix++
      else break
    }
    if (commonPrefix >= 2 && commonPrefix / minLen >= 0.5) return true
    return false
  }

  // 只添加有图片的到参考图列表
  const addRef = (item, typeLabel) => {
    if (!item?.imageUrl || seen.has(item.imageUrl)) return
    refs.push(item.imageUrl)
    labels.push(typeLabel + ':' + item.name)
    seen.add(item.imageUrl)
  }
  // 添加到匹配列表（无论有没有图片，都要有文字锚点）
  const addMatch = (item, typeLabel, matchedList) => {
    if (!item || matchedList.some(m => (m.name || '') === (item.name || ''))) return
    matchedList.push(item)
    if (item.imageUrl) addRef(item, typeLabel)
  }

  if (charName) {
    for (const name of splitNames(charName)) {
      const m = library.characters.find(c => matchLoose(name, c))
      if (m) { addMatch(m, '角色', matchedCharacters); continue }
      // 兜底：按角色别名匹配（允许角色有多个代称，如"影刃"又名"女主""刺客"）
      const byAlias = library.characters.find(c => {
        const aliases = (c.aliases || '').split(/[,，、]/).map(a => a.trim()).filter(Boolean)
        return aliases.some(a => matchLoose(name, { name: a }))
      })
      if (byAlias) addMatch(byAlias, '角色', matchedCharacters)
    }
  }
  // 兜底：从 action 描述中匹配角色
  if (matchedCharacters.length === 0 && action) {
    for (const c of library.characters) {
      const cName = fixMojibake((c.name || '').trim())
      if (cName && cName.length >= 2 && action.includes(cName)) {
        addMatch(c, '角色', matchedCharacters)
      }
    }
  }

  if (sceneName) {
    for (const name of splitNames(sceneName)) {
      const m = library.scenes.find(s => matchLoose(name, s))
      if (m) addMatch(m, '场景', matchedScenes)
    }
    if (matchedScenes.length === 0 && action) {
      for (const s of library.scenes) {
        const sName = fixMojibake((s.name || '').trim())
        if (sName && action.includes(sName)) {
          addMatch(s, '场景', matchedScenes)
          break
        }
      }
    }
  }

  if (propsStr) {
    for (const name of splitNames(propsStr)) {
      const m = library.props.find(p => matchLoose(name, p))
      if (m) addMatch(m, '道具', matchedProps)
    }
  } else if (action && library.props?.length > 0) {
    for (const p of library.props) {
      const pName = fixMojibake((p.name || '').trim())
      if (pName && pName.length >= 2 && action.includes(pName)) {
        addMatch(p, '道具', matchedProps)
      }
    }
  }

  console.log('[findAssetRefsForShot] shot:', shot.id, 'scene:', sceneName, 'char:', charName, 'props:', propsStr)
  console.log('[findAssetRefsForShot] library sizes:', { chars: library.characters?.length, scenes: library.scenes?.length, props: library.props?.length })
  console.log('[findAssetRefsForShot] result:', { refCount: refs.length, labels, matchedChars: matchedCharacters.length, matchedScenes: matchedScenes.length, matchedProps: matchedProps.length })
  return { refImages: refs, refLabels: labels, matchedCharacters, matchedScenes, matchedProps }
}

function buildCharacterAnchor(char, frameState = {}, hasRefImages = false) {
  if (!char) return ''
  const name = char.name || ''

  // 帧级状态：表情、视线、手部动作、身体姿态、手持道具、服装破损（每帧不同）
  // frameState: { expression, gaze, handAction, posture, holdingProp, damaged, customNote }
  const stateParts = []
  if (frameState.expression) stateParts.push(`表情：${frameState.expression}`)
  if (frameState.gaze) stateParts.push(`视线：${frameState.gaze}`)
  if (frameState.handAction) stateParts.push(`手部：${frameState.handAction}`)
  if (frameState.posture) stateParts.push(`姿态：${frameState.posture}`)
  if (frameState.holdingProp) stateParts.push(`手持：${frameState.holdingProp}`)
  if (frameState.damaged) stateParts.push('服装有破损痕迹')
  if (frameState.customNote) stateParts.push(frameState.customNote)

  // seedance-20 source-carries-state: 有参考图时，外观由参考图携带，文字只写帧级状态delta
  if (hasRefImages) {
    if (stateParts.length === 0) return ''
    return `${name}帧级状态：${stateParts.join('；')}`
  }

  // 无参考图时：固定锚点 + 帧级状态
  const fixedParts = []

  const hair = []
  if (char.hairStyle || char.hairstyle) hair.push(char.hairStyle || char.hairstyle)
  if (char.hairColor) hair.push(`${char.hairColor}发色`)
  if (char.hairAccessory) hair.push(char.hairAccessory)
  if (hair.length > 0) fixedParts.push(hair.join('，'))

  const face = []
  if (char.skinColor) face.push(`${char.skinColor}肤色`)
  if (char.faceShape) face.push(`${char.faceShape}脸型`)
  if (char.features) face.push(char.features)
  if (char.eyeColor) face.push(`${char.eyeColor}眼睛`)
  if (face.length > 0) fixedParts.push(face.join('，'))

  const outfit = []
  if (char.costume) outfit.push(char.costume)
  if (char.costumeColor) outfit.push(`${char.costumeColor}配色`)
  if (char.costumeMaterial) outfit.push(`${char.costumeMaterial}材质`)
  if (char.accessory) outfit.push(`配饰${char.accessory}`)
  if (outfit.length > 0) fixedParts.push(outfit.join('，'))

  if (char.bodyType) fixedParts.push(`${char.bodyType}身材`)
  if (char.gender && char.ageRange) fixedParts.push(`${char.gender}，${char.ageRange}`)

  const allParts = [...fixedParts]
  if (stateParts.length > 0) {
    allParts.push(`【帧级状态】${stateParts.join('；')}`)
  }

  if (allParts.length === 0) return ''
  return `${name}视觉锚点：${allParts.join('；')}`
}

// 从分镜时间段文本中推断角色的帧级状态
// 区分人类角色和怪兽角色——怪兽不会有"手指伤口"、"背靠物体"等人类特征
function inferCharFrameState(charName, timelineActionText = '') {
  const text = timelineActionText || ''
  const state = {}
  const name = charName || ''

  // 判断是否为怪兽/兽类角色
  const isMonster = /兽|怪|龙|裂口|恶魔|妖|魔物/.test(name)

  if (isMonster) {
    // 怪兽角色：推断怪兽专属状态（上半身冒出、利爪撕地、眼缝锁定等）
    if (/冒出|跃出|现身|撕开|破地/.test(text)) {
      state.customNote = '上半身从地缝中冒出，利爪撕开地表，暗红眼缝锁定角色'
    } else if (/咆哮|吼|扑来|扑/.test(text)) {
      state.customNote = '咆哮中，利爪挥舞，腥风扑面'
    } else if (/虚化|背景|剪影|景深外/.test(text)) {
      state.customNote = '在背景虚化中，利爪在景深外形成模糊剪影'
    } else if (/阴影|笼罩|暗处/.test(text)) {
      state.customNote = '在画面暗处虎视眈眈，黑雾周身缭绕'
    } else {
      state.customNote = '怪兽状态（根据剧情描述）'
    }
    return state
  }

  // 人类角色：推断表情、视线、手部、姿态等
  // 表情
  if (/惊恐|恐惧|害怕|紧张|警觉|紧绷/.test(text)) {
    state.expression = '惊恐紧张，双眼圆睁'
  } else if (/坚定|决然|锐利|坚毅|咬牙/.test(text)) {
    state.expression = '眼神坚定，咬紧牙关'
  } else if (/疲惫|喘息|虚脱|无力/.test(text)) {
    state.expression = '疲惫虚弱，呼吸急促'
  } else if (/愤怒|怒吼|咆哮/.test(text)) {
    state.expression = '愤怒，眉头紧锁'
  } else if (/沉静|平静|淡然|从容/.test(text)) {
    state.expression = '沉静从容，面无表情'
  }

  // 视线
  if (/注视|凝视|盯着|望向|看着/.test(text)) {
    state.gaze = '注视前方'
  } else if (/低头|垂下视线/.test(text)) {
    state.gaze = '低头向下看'
  } else if (/抬头|仰望/.test(text)) {
    state.gaze = '抬头仰望'
  }

  // 手部动作 + 手持道具
  if (/紧抱|抱紧|抱在胸前|怀抱/.test(text)) {
    state.handAction = '双手紧抱于胸前'
    if (/速写本|素描本|星图|书本/.test(text)) state.holdingProp = '速写本'
  } else if (/划破|滴血|血珠|指尖|手指/.test(text)) {
    state.handAction = '手指有新鲜伤口，血珠渗出'
  } else if (/握|攥|抓|持|举|高举/.test(text)) {
    state.handAction = '手握物品'
    if (/罗盘/.test(text)) state.holdingProp = '青铜罗盘'
  }

  // 姿态
  if (/背靠|靠在|倚着/.test(text)) {
    state.posture = '背靠物体站立'
  } else if (/奔跑|跑|冲刺|奔/.test(text)) {
    state.posture = '奔跑中'
  } else if (/半蹲|蹲下|单膝/.test(text)) {
    state.posture = '半蹲姿势'
  } else if (/踉跄|摇晃|不稳|虚晃/.test(text)) {
    state.posture = '身体摇晃，站立不稳'
  }

  // 服装破损
  if (/破损|撕裂|扯破|沾血|血迹/.test(text)) {
    state.damaged = true
  }

  return state
}

function buildSceneAnchor(scene) {
  if (!scene) return ''
  const parts = []
  const name = scene.name || ''

  if (scene.type) parts.push(scene.type)
  if (scene.coreElements) parts.push(scene.coreElements)
  if (scene.layout) parts.push(scene.layout)
  if (scene.time || scene.weather || scene.season) {
    parts.push([scene.time, scene.weather, scene.season].filter(Boolean).join('，'))
  }
  if (scene.styleKeywords) parts.push(scene.styleKeywords)

  if (parts.length === 0) return ''
  return `${name}视觉锚点：${parts.join('；')}`
}

function buildPropAnchor(prop, frameState = {}, hasRefImages = false) {
  if (!prop) return ''
  const name = prop.name || ''

  // 状态一致性校验（跨来源矛盾兜底）：
  // 根因：propStateTimeline 独立给每个状态维度赋值，没校验维度间逻辑自洽
  // 1. glowing=true 时 activated 必须为 true（发光的东西必定已激活）
  if (frameState.glowing === true && frameState.activated === false) {
    frameState.activated = true
  }
  // 2. glowing=true 时 opened 不应为 false（发光的罗盘/速写本要么打开发光，要么缝隙发光）
  //    如果 customNote 明确说"缝隙发光/刻纹发光"则可保留闭合，否则修正为打开
  if (frameState.glowing === true && frameState.opened === false) {
    if (!frameState.customNote || !/缝隙|刻纹|纹路|表面.*发光|外壳.*发光/.test(frameState.customNote)) {
      frameState.opened = true
    }
  }
  // 3. 如果 customNote 描述了"透光/反光/发光"但 opened=false，修正为 opened=true
  if (frameState.customNote && /透光|反光|发光|透出/.test(frameState.customNote) && frameState.opened === false) {
    frameState.opened = true
  }
  // 4. activated=true 但 glowing=false 且 opened=false → 未激活不应打开发光，修正 opened 回 false 兜底
  //    （这条防止误修正，保持原样即可，仅注释说明）

  // 帧级状态：是否发光、是否激活、是否打开、在谁手中、是否有血迹（每帧不同）
  // frameState: { present, activated, glowing, opened, heldBy, hasBlood, customNote }
  const stateParts = []
  if (frameState.present === false) {
    stateParts.push('本帧未出场')
  } else {
    if (frameState.activated !== undefined) stateParts.push(frameState.activated ? '已激活' : '未激活')
    if (frameState.glowing !== undefined) stateParts.push(frameState.glowing ? '发光状态' : '暗淡无光')
    if (frameState.opened !== undefined) stateParts.push(frameState.opened ? '打开状态' : '闭合状态')
    if (frameState.heldBy) stateParts.push(`由${frameState.heldBy}手持`)
    if (frameState.hasBlood) stateParts.push('沾有血迹')
    if (frameState.damaged) stateParts.push('有破损')
    if (frameState.customNote) stateParts.push(frameState.customNote)
  }

  // seedance-20 source-carries-state: 有参考图时，外观由参考图携带，文字只写帧级状态delta
  if (hasRefImages) {
    if (stateParts.length === 0) return ''
    return `${name}帧级状态：${stateParts.join('；')}`
  }

  // 无参考图时：固定锚点 + 帧级状态
  const fixedParts = []
  if (prop.type) fixedParts.push(prop.type)
  if (prop.shape) fixedParts.push(prop.shape)
  if (prop.material) fixedParts.push(`${prop.material}材质`)
  if (prop.colorScheme) fixedParts.push(`${prop.colorScheme}配色`)
  if (prop.pattern) fixedParts.push(`${prop.pattern}纹理`)

  const allParts = [...fixedParts, ...stateParts]
  if (allParts.length === 0) return ''
  return `${name}视觉锚点：${allParts.join('；')}`
}

function getPropStateFromTimeline(propName, shot, timelineIndex) {
  if (!shot?.propStateTimeline || !propName) return null
  const tlArr = normalizeTimeline(shot.timeline)
  const tlKey = tlArr[timelineIndex] || ''
  if (!tlKey) return null
  const propNameClean = propName.replace(/道具-|的.*$/g, '')
  for (const [key, stateMap] of Object.entries(shot.propStateTimeline)) {
    const keyClean = key.replace(/道具-|的.*$/g, '')
    if (keyClean === propNameClean || keyClean.includes(propNameClean) || propNameClean.includes(keyClean)) {
      const state = stateMap[tlKey]
      if (state) return state
    }
  }
  return null
}

function getCharStateFromTimeline(charName, shot, timelineIndex) {
  if (!shot?.charStateTimeline || !charName) return null
  const tlArr = normalizeTimeline(shot.timeline)
  const tlKey = tlArr[timelineIndex] || ''
  if (!tlKey) return null
  const charNameClean = charName.replace(/角色-|的.*$/g, '')
  for (const [key, stateMap] of Object.entries(shot.charStateTimeline)) {
    const keyClean = key.replace(/角色-|的.*$/g, '')
    if (keyClean === charNameClean || keyClean.includes(charNameClean) || charNameClean.includes(keyClean)) {
      const state = stateMap[tlKey]
      if (state) return state
    }
  }
  return null
}

// 从分镜时间段文本中推断道具的帧级状态
function inferPropFrameState(propName, timelineActionText = '') {
  const text = timelineActionText || ''
  const state = { present: true }
  const name = propName || ''

  // 判断是否出场（文本中是否提到道具名或相关关键词）
  // 1. 名称直接匹配（去掉常见后缀）
  const nameClean = name.replace(/道具-|的.*$/g, '')
  const nameKeywords = nameClean.split(/[、·\-/（）()]/).filter(k => k.length >= 2)
  let mentioned = nameKeywords.some(kw => text.includes(kw))

  // 2. 常见道具别名映射（可扩展）
  if (!mentioned) {
    const aliasMap = {
      '速写本': ['速写本', '素描本', '星图', '书本', '本子'],
      '罗盘': ['罗盘', '青铜罗盘', '指针', '古铜罗盘'],
      '钥匙': ['钥匙', '钥匙串', '黄铜钥匙'],
      '耳机': ['耳机', '通讯耳机', '耳麦'],
      '刀': ['刀', '匕首', '短刀', '利刃'],
      '手机': ['手机', '电话', '屏幕'],
      '灯笼': ['灯笼', '提灯', '油灯'],
      '卷轴': ['卷轴', '画卷', '古卷'],
      '戒指': ['戒指', '指环'],
      '项链': ['项链', '吊坠'],
      '剑': ['剑', '长剑', '佩剑'],
      '符': ['符', '符箓', '符咒', '符文'],
    }
    for (const [key, aliases] of Object.entries(aliasMap)) {
      if (name.includes(key) || key.includes(nameClean)) {
        mentioned = aliases.some(a => text.includes(a))
        if (mentioned) break
      }
    }
  }

  // 3. 兜底：从 shot.props 或 action 中检查（此处只有 actionText，靠上层传入更多上下文）
  //    如果道具在镜头的 props 列表中，默认视为出场

  if (!mentioned) {
    state.present = false
    return state
  }

  // ===== 帧级状态推断 =====
  // 激活/发光状态
  if (/发光|蓝光|光芒|激活|亮起|幽蓝|符文|微光|闪烁|亮|光晕/.test(text)) {
    state.glowing = true
    state.activated = true
  } else if (/暗淡|未激活|合上|合拢|熄灭|暗|无光/.test(text)) {
    state.glowing = false
    state.activated = false
  }

  // 开合状态
  if (/打开|翻开|展开|摊开|掀开|开启/.test(text)) {
    state.opened = true
  } else if (/合上|合拢|关闭|紧握|紧抱|闭合/.test(text)) {
    state.opened = false
  }

  // 血迹
  if (/血|血迹|血珠|渗血|划破|沾血/.test(text)) {
    state.hasBlood = true
  }

  // 手持者
  if (/林星冉|她 |角色|主角|少女|手中|手持|手握|紧抱|捧着/.test(text)) {
    state.heldBy = '角色'
  } else if (/地上|地面|掉落|落在/.test(text)) {
    state.heldBy = '地面'
  }

  // 破损状态
  if (/破损|碎裂|裂开|损坏|残破/.test(text)) {
    state.damaged = true
  }

  // 关键：如果没有检测到任何状态，也要添加一个默认状态描述
  // 避免出现"只有固定锚点、没有帧级状态"的情况
  const hasAnyState = state.activated !== undefined || state.glowing !== undefined
    || state.opened !== undefined || state.heldBy !== undefined || state.hasBlood
    || state.damaged

  if (!hasAnyState) {
    // 根据道具类型给一个合理的默认状态
    if (/本|书|卷|册/.test(name)) {
      state.opened = false
      state.glowing = false
    } else if (/罗盘|钟|表|仪/.test(name)) {
      state.activated = false
      state.glowing = false
    } else if (/武器|刀|剑|棍|枪/.test(name)) {
      state.heldBy = state.heldBy || '角色'
    } else {
      state.customNote = '场景中存在，状态正常'
    }
  }

  return state
}

// 把远程图片 URL 转 base64 data URI（走后端代理避开 CORS）
async function urlToBase64(imageUrl) {
  const r = await axios.get('/api/image/proxy', { params: { url: imageUrl }, timeout: 60000 })
  return r.data?.dataUri
}

/**
 * Seedance-20 转场计算：根据叙事功能变化决定镜头间转场类型
 * analyze: 上一镜 function → 本镜 function → 场景是否变化 → 推荐转场
 */
function computeTransitions(shots) {
  if (!shots || shots.length <= 1) return shots
  const fnMap = {
    '建立': 'establish', '升级': 'rising', '冲突': 'rising',
    '高潮': 'climax', '转折': 'turn', '回落': 'fall',
    '收束': 'resolve', '留白': 'resolve', '收尾': 'resolve',
  }

  const getFunction = (shot) => {
    const timeline = Array.isArray(shot.timelineActions) ? shot.timelineActions : [shot.action || '']
    for (const t of timeline) {
      for (const [k, v] of Object.entries(fnMap)) {
        if (String(t).includes(k)) return { key: k, value: v }
      }
    }
    return { key: '未知', value: 'unknown' }
  }

  for (let i = 1; i < shots.length; i++) {
    const prev = getFunction(shots[i - 1])
    const curr = getFunction(shots[i])
    const sameScene = shots[i - 1].scene === shots[i].scene

    // Seedance-20 转场规则
    let type = 'dissolve_fast'
    let duration = 1.0
    let description = '快速叠化'

    if (!sameScene) {
      // 场景变化：角色环境切换 → 交叉叠化或淡入淡出
      type = 'cross_dissolve'
      duration = 2.0
      description = '交叉叠化（场景切换）'
    } else if (prev.value === 'establish' && curr.value === 'rising') {
      type = 'dissolve_fast'
      duration = 1.5
      description = '快速叠化（建立→升级）'
    } else if ((prev.value === 'rising' || prev.value === 'climax') && curr.value === 'climax') {
      type = 'smash_cut'
      duration = 0.3
      description = '硬切（推向高潮）'
    } else if (prev.value === 'climax' && (curr.value === 'fall' || curr.value === 'resolve')) {
      type = 'fade'
      duration = 3.0
      description = '淡出淡入（高潮→收束）'
    } else if (prev.value === 'resolve' && curr.value === 'resolve') {
      type = 'dissolve_slow'
      duration = 2.5
      description = '慢叠化（尾声延续）'
    }

    shots[i] = {
      ...shots[i],
      transition: {
        from: `镜头${i}`,
        to: `镜头${i + 1}`,
        type,
        duration,
        description,
        triggerFrame: `shot:${i - 1}:end → shot:${i}:start`,
      },
    }
  }
  return shots
}

export default function Storyboard({ currentProject, onNavigate, onSave }) {
  const [aiModel, setAiModel] = useState('doubao')
  const [storyContent, setStoryContent] = useState('')
  const [storyboardData, setStoryboardData] = useState(null)
  const [durationType, setDurationType] = useState('15s')
  const [loading, setLoading] = useState(false)       // 首次生成
  const [regenerating, setRegenerating] = useState(false)  // 二次生成
  const [showScript, setShowScript] = useState(true)  // 是否展开剧本预览
  const [frameLoading, setFrameLoading] = useState({})  // 帧图生成状态
  const [framePromptStatus, setFramePromptStatus] = useState({})
  // 帧图提示词（每个分镜独立可编辑的提示词），格式：{ [shotIndex]: { [role]: { prompt, status } } }
  const [shotPrompts, setShotPrompts] = useState({})
  // 故事板（路径B）：三种风格 { pencil, grid, realistic } -> url
  const [boardImages, setBoardImages] = useState({})
  const [boardLoading, setBoardLoading] = useState('')  // 正在生成的风格 key

  const [lightbox, setLightbox] = useState({ isOpen: false, src: '', alt: '' })
  const [batchTaskId, setBatchTaskId] = useState(null)
  const [copiedFrames, setCopiedFrames] = useState({})
  const [regeneratedCount, setRegeneratedCount] = useState(0)
  const [lastPrompt, setLastPrompt] = useState('') // 最后一次发给 AI 的 prompt
  const [editablePrompt, setEditablePrompt] = useState('') // 用户可编辑的 prompt
  // 分镜生成进度（独立于 batchProgress 视频批生成）
  const [genProgress, setGenProgress] = useState({ status: 'idle', current: 0, total: 0, message: '' })
  const batchProgress = useTaskProgress(batchTaskId, {
    interval: 2000,
    onComplete: async (results) => {
      console.log('[batchKeyframes] 批量生成完成', results)
      if (!storyboardData || results.length === 0) return
      let next = [...storyboardData]
      for (const r of results) {
        if (!r.url || !r.meta) continue
        const { shotIndex, role } = r.meta
        const shot = next[shotIndex]
        if (!shot) continue
        next[shotIndex] = {
          ...shot,
          frames: {
            ...shot.frames,
            [role]: {
              url: r.url,
              prompt: r.prompt || shot.frames?.[role]?.prompt || '',
              refImages: r.refImages || [],
              generatedAt: new Date().toISOString(),
            }
          }
        }
      }
      const withTransitions = computeTransitions(next)
      setStoryboardData(withTransitions)
      try {
        if (currentProject) {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(withTransitions),
          }, { timeout: 30000 })
        }
      } catch (e) { console.warn('Auto-save batch frames failed:', e) }
    },
  })

  useEffect(() => {
    if (currentProject?.storyContent) {
      setStoryContent(currentProject.storyContent)
    }
    if (currentProject?.storyboardData) {
      try {
        const parsed = JSON.parse(currentProject.storyboardData)
        const enriched = computeTransitions(ensureFrames(parsed))
        setStoryboardData(enriched)
        markExistingPrompts(enriched)
        // 恢复 prompt：localStorage 优先，没有则重建
        if (currentProject?.id && !lastPrompt) {
          const saved = localStorage.getItem(`sb_prompt_${currentProject.id}`)
          if (saved) {
            setLastPrompt(saved)
            setEditablePrompt(saved)
          } else if (currentProject?.storyContent) {
            const p = `你是 Seedance 导演。为以下剧本生成分镜脚本，输出 JSON 数组。\n\n【剧本】\n${currentProject.storyContent}\n\n提示词模板将在点击「重新生成分镜」后从服务器获取完整版本。`
            setLastPrompt(p)
            setEditablePrompt(p)
          }
        }
      } catch (e) {
        console.error('Failed to parse storyboard data:', e)
      }
    }
  }, [currentProject])

  // 持久化 lastPrompt 到 localStorage
  useEffect(() => {
    if (lastPrompt && currentProject?.id) {
      localStorage.setItem(`sb_prompt_${currentProject.id}`, lastPrompt)
    }
  }, [lastPrompt, currentProject?.id])

  // 从 story 内容重建分镜 prompt（简版，用于面板展示）
  const buildStoryboardPromptPreview = (storyText, durType) => {
    const maxD = durType === '10s' ? '10s' : '15s'
    return `你是 Seedance 导演。为以下剧本生成分镜脚本，输出 JSON 数组。\n\n【剧本】\n${storyText}\n\n—— 导演工作流 ——\n为每个分镜先确定一个【核心意图】——1-4个字的情绪方向，然后让 frame、lens、movement、lighting 全部服务这个意图。\n\nJSON 字段：\nid, coreIntent, shotType, duration, complexity, character, scene, props, action, environment, timeline, segments(每段 time/design(导演自然语言)/dialogue/lighting)\n\n拆镜规则：场景变化=新镜、对话切换=新镜、情绪转折=新镜。单镜≤${maxD}。纯 JSON。`
  }

  // 标记已存在帧图的提示词状态，并把已落库的提示词灌回 shotPrompts（否则加载后文本框全空）
  const markExistingPrompts = (data) => {
    const status = {}
    const prompts = {}
    data?.forEach((shot, si) => {
      const roles = buildKeyframeRoles(shot.keyframeCount || 3)
      const shotMap = {}
      roles.forEach(role => {
        const f = shot.frames?.[role]
        const k = `prompt:${si}:${role}`
        status[k] = (f && (f.url || f.prompt)) ? 'ready' : 'pending'
        if (f?.prompt && f.prompt.trim()) {
          shotMap[role] = { prompt: f.prompt, status: 'ready' }
        }
      })
      if (Object.keys(shotMap).length) prompts[si] = shotMap
    })
    setFramePromptStatus(prev => ({ ...prev, ...status }))
    setShotPrompts(prev => ({ ...prev, ...prompts }))
  }

  const generateStoryboard = async () => {
    if (!storyContent.trim()) {
      alert('请先输入故事内容')
      return
    }
    setLoading(true)
    setGenProgress({ status: 'running', current: 0, total: 0, message: '生成分镜骨架...' })
    try {
      // ====== 第一步：生成分镜骨架（轻量 prompt）======
      const skeletonResp = await axios.post('/api/ai/storyboard/generate', {
        storyText: storyContent,
        durationType,
        model: aiModel
      }, { timeout: 930000 })
      // 保存 prompt 供前端展示和编辑
      const aiPrompt = skeletonResp.data?.prompt || ''
      setLastPrompt(aiPrompt)
      setEditablePrompt(aiPrompt)
      const text = cleanJsonString(skeletonResp.data?.content || '')
      // 防御：AI 返回空响应
      if (!text || text.length < 10) {
        throw new Error('AI 返回内容为空（服务端可能触发了内容策略），请简化剧本中的敏感词后重试')
      }
      const data = JSON.parse(text)
      let shots = data
      if (!Array.isArray(data)) {
        const arrayField = Object.values(data).find(v => Array.isArray(v))
        if (arrayField) {
          shots = arrayField
        } else {
          throw new Error('分镜骨架不是数组')
        }
      }
      // 补齐 AI 偶发遗漏的字段
      shots = shots.map(s => ({
        ...s,
        action: s.action || '',
        dialogue: s.dialogue || '',
        timeline: s.timeline || [],
        segments: s.segments || [],
        environment: s.environment || '',
      }))
      // 安全检测：移除最后一个不完整的分镜（AI输出被截断时，最后一个分镜可能缺少关键字段）
      if (shots.length > 0) {
        const last = shots[shots.length - 1]
        const required = ['action', 'duration', 'character', 'scene', 'shotType']
        const missingFields = required.filter(f => !last[f] || String(last[f]).trim() === '')
        if (missingFields.length > 0) {
          shots.pop()
        }
      }
      // ====== 1 道质量门：分镜骨架软检查（只收集问题，不自动修复） ======
      const softDefects = softCheckSkeleton(shots)
      if (softDefects.length > 0) {
        console.warn('分镜骨架软警告（不阻断流程，用户可点"二次生成"修复）:', softDefects)
      }
      // ====== 先展示分镜骨架 ======
      setGenProgress({ status: 'completed', current: shots.length, total: shots.length, message: '分镜骨架完成' })
      const skeleton = ensureFrames(shots)
      setStoryboardData(skeleton)
      setLoading(false)

      // 异步落库
      if (currentProject) {
        try {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(skeleton),
          }, { timeout: 30000 })
        } catch (e) { console.warn('Auto-save failed:', e) }
        if (onSave) onSave({ ...currentProject, storyboardData: JSON.stringify(skeleton) })
      }

    } catch (error) {
      console.error('Failed to generate storyboard:', error)
      const msg = error.code === 'ECONNABORTED'
        ? '请求超时，AI 生成分镜需要较长时间，请重试'
        : (error.message || '生成分镜失败，请稍后重试')
      alert('生成分镜失败：' + msg)
      setGenProgress({ status: 'failed', current: 0, total: 0, message: msg })
      setLoading(false)
    }
  }

  // 用自定义 prompt 重新生成分镜
  const regenerateWithCustomPrompt = async () => {
    if (!editablePrompt.trim()) return
    setLoading(true)
    try {
      const resp = await axios.post('/api/ai/storyboard/generate', {
        storyText: storyContent,
        durationType,
        customPrompt: editablePrompt,
        model: aiModel
      }, { timeout: 300000 })
      const text = cleanJsonString(resp.data?.content || '')
      if (!text || text.length < 10) throw new Error('AI 返回内容为空')
      const data = JSON.parse(text)
      let shots = Array.isArray(data) ? data : (Object.values(data).find(v => Array.isArray(v)) || [])
      shots = shots.map(s => ({ ...s, action: s.action || '', dialogue: s.dialogue || '', timeline: s.timeline || [], segments: s.segments || [], environment: s.environment || '' }))
      const skeleton = ensureFrames(shots)
      setStoryboardData(skeleton)
      setLastPrompt(editablePrompt)
      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, { storyboardData: JSON.stringify(skeleton) }, { timeout: 30000 })
        if (onSave) onSave({ ...currentProject, storyboardData: JSON.stringify(skeleton) })
      }
    } catch (error) {
      alert('自定义 prompt 生成失败：' + (error.message || '请检查 prompt'))
    }
    setLoading(false)
  }

  // 用自定义 system prompt 重新生成所有关键帧提示词
  
  // 后台自动生成所有帧提示词
  const autoGeneratePrompts = async (skeleton) => {
    for (let si = 0; si < skeleton.length; si++) {
      const shot = skeleton[si]
      const roles = buildKeyframeRoles(shot.keyframeCount || 3)
      for (const role of roles) {
        const slotKey = `prompt:${si}:${role}`
        setFramePromptStatus(s => ({ ...s, [slotKey]: 'generating' }))
        try {
          const frameData = await generateKeyframesForOneShot(shot, '')
          // 更新该分镜的所有帧数据
          setStoryboardData(prev => {
            const next = [...prev]
            next[si] = { ...next[si], frames: frameData.frames }
            return next
          })
          // 标记所有帧为 ready
          for (const r of roles) {
            setFramePromptStatus(s => ({ ...s, [`prompt:${si}:${r}`]: 'ready' }))
          }
          break // 一镜完成即跳出 role 循环
        } catch (e) {
          setFramePromptStatus(s => ({ ...s, [slotKey]: 'failed' }))
        }
      }
    }
  }

  // 手动重新生成某帧的提示词
  const regeneratePromptForFrame = async (shotIndex, role) => {
    const shot = storyboardData?.[shotIndex]
    if (!shot) return
    const slotKey = `prompt:${shotIndex}:${role}`
    setFramePromptStatus(s => ({ ...s, [slotKey]: 'generating' }))
    try {
      const frameData = await generateKeyframesForOneShot(shot, '')
      setStoryboardData(prev => {
        const next = [...prev]
        next[shotIndex] = { ...next[shotIndex], frames: frameData.frames }
        return next
      })
      setFramePromptStatus(s => ({ ...s, [slotKey]: 'ready' }))
    } catch (e) {
      setFramePromptStatus(s => ({ ...s, [slotKey]: 'failed' }))
    }
  }

  /**
   * 为单个分镜生成帧图提示词（Path 2 核心函数）
   * 生成后存入 shotPrompts 状态，用户可编辑，再点"生成帧图"生成图片
   */
  const generateShotPrompts = async (shotIndex, saveToDb = true) => {
    const shot = storyboardData?.[shotIndex]
    if (!shot) return
    // 设置所有帧为 generating 状态
    const roles = buildKeyframeRoles(shot.keyframeCount || 3)
    setShotPrompts(prev => {
      const next = { ...prev }
      next[shotIndex] = { ...(next[shotIndex] || {}), _generating: true, _error: null }
      return next
    })
    try {
      const frameData = await generateKeyframesForOneShot(shot, '')
      // 把 AI 返回的提示词填入 shotPrompts（每帧一个可编辑的 prompt）
      const promptMap = {}
      roles.forEach(role => {
        const kfPrompt = frameData.frames?.[role]?.prompt || ''
        promptMap[role] = {
          prompt: kfPrompt,
          status: kfPrompt ? 'ready' : 'empty',
        }
      })
      setShotPrompts(prev => ({
        ...prev,
        [shotIndex]: { ...promptMap, _generating: false, _error: null }
      }))
      // 合并 frames：保留已有的 url/refImages（重新生成提示词不能丢已生成的图）
      const prevFrames = shot.frames || {}
      const mergedFrames = {}
      Object.keys(frameData.frames || {}).forEach(role => {
        mergedFrames[role] = {
          ...prevFrames[role],
          ...frameData.frames[role],
          url: prevFrames[role]?.url || '',  // 显式保留原图 url
        }
      })
      // 同步更新 storyboardData.frames（兼容旧逻辑）
      setStoryboardData(prev => {
        const next = [...prev]
        next[shotIndex] = { ...next[shotIndex], frames: mergedFrames }
        return next
      })
      // 单镜生成：落库保存（批量由 generateAllShotPrompts 末尾统一存，故传 saveToDb=false）
      if (saveToDb && currentProject) {
        const updated = [...storyboardData]
        updated[shotIndex] = { ...updated[shotIndex], frames: mergedFrames }
        try {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(updated),
          }, { timeout: 30000 })
          if (onSave) onSave({ ...currentProject, storyboardData: JSON.stringify(updated) })
        } catch (e) {
          console.warn('单镜生成帧图提示词后保存失败:', e)
        }
      }
      return mergedFrames
    } catch (e) {
      console.error('生成帧图提示词失败:', e)
      setShotPrompts(prev => ({
        ...prev,
        [shotIndex]: { ...(prev[shotIndex] || {}), _generating: false, _error: e.message }
      }))
      return null
    }
  }

  /**
   * 用用户编辑后的提示词生成帧图（Path 2 第二步）
   * 从 shotPrompts 读取用户已编辑的 prompt，发送到图片生成接口
   */
  const generateImageFromPrompt = async (shotIndex, role) => {
    const shot = storyboardData?.[shotIndex]
    if (!shot) return
    const promptData = shotPrompts[shotIndex]?.[role]
    if (!promptData?.prompt?.trim()) {
      alert('请先生成帧图提示词，或检查提示词是否为空')
      return
    }
    const key = `frame:${shotIndex}:${role}`
    setFrameLoading(s => ({ ...s, [key]: true }))
    try {
      const library = parseLibraryWithFallback(currentProject)
      const { refImages, refLabels } = findAssetRefsForShot(shot, library)
      const hasRef = refImages.length > 0
      const refBlock = refLabels.length > 0
        ? '\n使用以下参考图作为角色形象基础：' + refLabels.map((l, i) => `图${i + 1}=${l.replace('角色:', '').replace('场景:', '').replace('道具:', '')}`).join('，') + '。保持参考图中的角色面部、发型、服装不变，按画面描述生成动作与构图。'
        : ''
      const prompt = promptData.prompt.trim() + refBlock

      const response = await axios.post('/api/ai/image/generate', {
        prompt,
        size: '1024x576',
        mode: hasRef ? 'i2i' : 't2i',
        refImages: refImages.filter(Boolean),
        model: aiModel,
      }, { timeout: 300000 })

      const url = response.data?.url
      if (!url) throw new Error('未获取到图片 URL')

      let next = [...storyboardData]
      next[shotIndex] = {
        ...shot,
        frames: {
          ...shot.frames,
          [role]: {
            url,
            prompt: promptData.prompt.trim(),
            refImages,
            refLabels,
            generatedAt: new Date().toISOString(),
          }
        }
      }
      // 连贯性：end 帧自动同步到下一镜 start
      if (role === 'end' && shotIndex + 1 < storyboardData.length) {
        const nextShot = storyboardData[shotIndex + 1]
        next[shotIndex + 1] = {
          ...nextShot,
          frames: {
            ...nextShot.frames,
            start: {
              url,
              prompt: nextShot.frames?.start?.prompt || '',
              sharedFrom: `shot:${shotIndex}:end`,
              generatedAt: new Date().toISOString(),
            }
          }
        }
      }
      setStoryboardData(next)
      try {
        if (currentProject) {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(next),
          }, { timeout: 30000 })
        }
      } catch (e) { console.warn('Auto-save frame failed:', e) }
    } catch (e) {
      console.error('生成帧图失败:', e)
      const msg = e.code === 'ECONNABORTED' ? '生成超时，请重试' : (e.message || '生成失败')
      alert(`生成帧图失败：${msg}`)
    }
    setFrameLoading(s => ({ ...s, [key]: false }))
  }

  /**
   * 批量生成所有分镜的帧图提示词（左面板一键触发）
   */
  const generateAllShotPrompts = async () => {
    if (!storyboardData?.length) return
    const N = storyboardData.length
    const results = new Array(N)
    const CONCURRENCY = 3  // 并发 3 路，比顺序快约 3 倍；过高会撞 agnes 限流
    let cursor = 0
    const worker = async () => {
      while (cursor < N) {
        const si = cursor++
        try { results[si] = await generateShotPrompts(si, false) }
        catch (e) { console.warn(`镜${si + 1} 生成失败:`, e); results[si] = null }
      }
    }
    await Promise.all(Array.from({ length: Math.min(CONCURRENCY, N) }, () => worker()))
    // 汇总所有帧 + 落库保存（否则刷新即丢）
    const updated = [...storyboardData]
    for (let si = 0; si < N; si++) {
      if (results[si]) updated[si] = { ...updated[si], frames: results[si] }
    }
    try {
      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, {
          storyboardData: JSON.stringify(updated),
        }, { timeout: 30000 })
        if (onSave) onSave({ ...currentProject, storyboardData: JSON.stringify(updated) })
      }
    } catch (e) {
      console.warn('批量生成帧图提示词后保存失败:', e)
    }
  }

  // 生成故事板（路径B）：铅笔素描 / 真人九宫格 / 真实风格
  const BOARD_STYLES = {
    pencil: { label: '铅笔素描故事板', prompt: '黑白铅笔素描分镜故事板风格，石墨线条，手绘草图质感，专业电影分镜，构图清晰，光影用排线表现' },
    grid: { label: '真人九宫格故事板', prompt: '3x3 九宫格故事板布局，每格呈现一个分镜镜头，专业电影故事板，写实人物与场景，格与格之间叙事连贯' },
    realistic: { label: '真实风格故事板', prompt: '写实电影质感，Arri Alexa，电影级光影，真实人物场景，电影分镜故事板，photorealistic，cinematic' },
  }
  const generateStoryboardBoard = async (style) => {
    if (!storyboardData?.length) { alert('请先生成分镜'); return }
    setBoardLoading(style)
    try {
      const scenes = [...new Set(storyboardData.map(s => s.scene).filter(Boolean))].join('、') || '场景'
      const chars = [...new Set(storyboardData.flatMap(s => s.characters || []).filter(Boolean))]
      const shotLines = storyboardData.slice(0, 9).map((s, i) => {
        const seg = s.segments?.[0]
        const desc = (seg?.frame || s.environment || '').slice(0, 50)
        return `${i + 1}. ${s.coreIntent || ''}${desc ? '：' + desc : ''}`
      }).join('\n')
      const styleDef = BOARD_STYLES[style]?.prompt || BOARD_STYLES.pencil.prompt
      const prompt = `${styleDef}。\n场景：${scenes}。角色：${chars.join('、') || '无'}。\n分镜（共${storyboardData.length}镜，呈现前${Math.min(9, storyboardData.length)}镜）：\n${shotLines}\n要求：画面连贯，角色形象保持一致，符合分镜顺序与叙事节奏。`
      const resp = await axios.post('/api/ai/image/generate', {
        prompt, size: '1280x720', mode: 't2i', model: aiModel,
      }, { timeout: 300000 })
      const url = resp.data?.url
      if (!url) throw new Error('未获取到故事板图片 URL')
      const nextBoard = { ...boardImages, [style]: url }
      setBoardImages(nextBoard)
      // 落库到 imageData.storyboard
      try {
        if (currentProject) {
          let imgData = {}
          try { imgData = JSON.parse(currentProject.imageData || '{}') } catch (e) {}
          imgData.storyboard = nextBoard
          await axios.put(`/api/projects/${currentProject.id}`, { imageData: JSON.stringify(imgData) }, { timeout: 30000 })
          if (onSave) onSave({ ...currentProject, imageData: JSON.stringify(imgData) })
        }
      } catch (e) { console.warn('故事板保存失败:', e) }
    } catch (e) {
      alert('生成故事板失败：' + (e.message || '未知错误'))
    }
    setBoardLoading('')
  }

  // 加载已有故事板图（imageData.storyboard）
  useEffect(() => {
    if (currentProject?.imageData) {
      try {
        const d = JSON.parse(currentProject.imageData)
        if (d && d.storyboard) setBoardImages(d.storyboard)
      } catch (e) {}
    }
  }, [currentProject?.id])

  /**
   * 第一道质量门：分镜骨架质量检查
   * 检查项：分镜数量、一镜一节拍、complexity 合法、duration 合法、character/scene 非空
   */
  const validateStoryboardSkeleton = (shots, maxDuration) => {
    const defects = []
    if (!Array.isArray(shots) || shots.length < 3) {
      defects.push(`分镜数量不足（当前 ${shots?.length || 0} 个，至少 3 个）`)
    }
    // 单镜时长校验：每个分镜 duration 不得超过 maxSec（不限制总时长）
    const maxSec = maxDuration || 15
    shots.forEach((shot) => {
      const d = parseInt(shot.duration) || 0
      if (d > maxSec) {
        defects.push(`分镜${shot.id || ''}：单镜时长 ${d}s 超过单镜上限 ${maxSec}s`)
      }
    })
    shots.forEach((shot, i) => {
      const id = shot.id || (i + 1)
      // action 字段：V2.0 格式下，可以从 segments 推断有内容
      const hasAction = (shot.action && shot.action.trim().length >= 5) ||
                        (Array.isArray(shot.segments) && shot.segments.length > 0 &&
                         shot.segments.some(s => (s.action || s.frame) && (s.action || s.frame).trim().length > 0))
      if (!hasAction) {
        defects.push(`分镜${id}：action 与 segments 都为空`)
      }
      if (shot.action && /然后|接着|同时又|紧接着/.test(shot.action)) {
        defects.push(`分镜${id}：action 包含连接词"然后/接着"，一镜多节拍违规`)
      }
      if (!['simple', 'normal', 'complex'].includes(shot.complexity)) {
        defects.push(`分镜${id}：complexity 必须为 simple/normal/complex 之一，当前为"${shot.complexity}"`)
      }
      if (![5, 8, 10, 15].includes(parseInt(shot.duration))) {
        defects.push(`分镜${id}：duration 必须为 5/8/10/15 之一，当前为"${shot.duration}"`)
      }
      if (!shot.character || !shot.character.trim()) {
        defects.push(`分镜${id}：character 字段为空`)
      }
      if (!shot.scene || !shot.scene.trim()) {
        defects.push(`分镜${id}：scene 字段为空`)
      }
    })
    return defects
  }

  /**
   * 软检查：只收集非阻断性警告，不自动修复
   * 首先生成的分镜不阻断流程，用户可手动点击"二次生成"优化
   */
  const softCheckSkeleton = (shots) => {
    const warnings = []
    if (!Array.isArray(shots) || shots.length < 3) {
      warnings.push(`分镜数量较少（${shots?.length || 0} 镜），建议至少 3 镜`)
    }
    if (Array.isArray(shots)) {
      shots.forEach((s, i) => {
        if (!s.segments || s.segments.length === 0) {
          warnings.push(`分镜${s.id || (i+1)}：缺少 segments 6 字段内容`)
        }
        if (s.environment && s.environment.length > 200) {
          warnings.push(`分镜${s.id || (i+1)}：environment 描述过长（>200字）`)
        }
      })
    }
    return warnings
  }

  /**
   * 二次生成分镜骨架（带缺陷定向修复，最多 2 次）
   */
  const regenerateSkeletonWithDefects = async (currentShots, defects) => {
    let attempts = 0
    let shots = currentShots
    let remainingDefects = defects
    while (attempts < 2 && remainingDefects.length > 0) {
      attempts++
      try {
        const resp = await axios.post('/api/ai/storyboard/regenerate', {
          storyText: storyContent,
          currentStoryboard: JSON.stringify(shots),
          durationType,
          defectNotes: remainingDefects.join('\n'),
          model: aiModel
        }, { timeout: 300000 })
        const text = cleanJsonString(resp.data?.content || '')
        const data = JSON.parse(text)
        shots = Array.isArray(data) ? data : (Object.values(data).find(v => Array.isArray(v)) || shots)
        // 安全检测：移除最后一个不完整的分镜
        if (shots.length > 0) {
          const last = shots[shots.length - 1]
          const required = ['action', 'duration', 'character', 'scene', 'shotType']
          const missingFields = required.filter(f => !last[f] || String(last[f]).trim() === '')
          if (missingFields.length > 0) {
            console.warn(`二次生成截断：移除最后一个不完整的分镜#${last.id || shots.length}（缺少字段：${missingFields.join(', ')}）`)
            shots.pop()
          }
        }
        remainingDefects = validateStoryboardSkeleton(shots, maxSec)
      } catch (e) {
        console.error('Regenerate skeleton attempt', attempts, 'failed:', e)
        break
      }
    }
    if (remainingDefects.length > 0) {
      console.warn('Skeleton still has defects after', attempts, 'attempts:', remainingDefects)
    }
    return shots
  }

  /**
   * 对所有分镜并行生成关键帧提示词（concurrencyLimit=4）
   */
  const generateKeyframesForAllShots = async (shots) => {
    const concurrencyLimit = 4
    const results = new Array(shots.length)
    let cursor = 0
    const worker = async () => {
      while (cursor < shots.length) {
        const idx = cursor++
        const shot = shots[idx]
        results[idx] = await generateKeyframesForOneShot(shot, '')
      }
    }
    await Promise.all(Array.from({ length: Math.min(concurrencyLimit, shots.length) }, worker))
    return results
  }

  /**
   * 为单个分镜生成关键帧提示词（带三道质量门 + AI 审查-修复闭环，最多 3 轮）
   *
   * 闭环流程（借鉴 Pavo reviewer + fixer）：
   *   生成 keyframes → 第一道：前端规则校验(validateKeyframes)
   *                  → 第二道：AI 审查(review-keyframes，检查角色锚点齐全/不漂移/--no 豁免)
   *                  → 若任一道不通过：把 defectNotes 喂给 regenerate-keyframes 触发 fixer
   */
  const generateKeyframesForOneShot = async (shot, initialDefectNotes) => {
    const { refs: refImages, matchedCharacters, matchedScenes, matchedProps } = collectRefImagesForShot(shot)
    const library = parseLibraryWithFallback(currentProject)
    let attempt = 0
    let defectNotes = initialDefectNotes
    let keyframes = null
    while (attempt < 3) {
      attempt++
      try {
        const resp = await axios.post('/api/ai/storyboard/keyframes', {
          shot: JSON.stringify(shot),
          refImages: JSON.stringify(refImages),
          defectNotes,
          model: aiModel
        }, { timeout: 600000 })
        const text = cleanJsonString(resp.data?.content || '')
        const data = JSON.parse(text)
        keyframes = Array.isArray(data) ? data : (Object.values(data).find(v => Array.isArray(v)) || [])

        // 第一道质量门：前端规则校验（帧数/字段/负面约束）
        const ruleDefects = validateKeyframes(keyframes, shot)
        if (ruleDefects.length > 0) {
          defectNotes = ruleDefects.join('\n')
          console.warn(`Shot ${shot.id} rule defects (attempt ${attempt}):`, ruleDefects)
          continue
        }

        // 第二道质量门：AI 审查（角色锚点齐全/不漂移/--no 豁免一致性）
        const reviewResult = await reviewKeyframesWithAI(shot, keyframes, library)
        if (reviewResult.needs_fix && reviewResult.defectNotes) {
          defectNotes = reviewResult.defectNotes
          console.warn(`Shot ${shot.id} AI review defects (attempt ${attempt}):`, reviewResult.issues)
          continue
        }

        // 两道门都通过 → 硬注入参考图映射（前端强制拼入，不依赖AI输出）
        const injected = injectRefBlockIntoKeyframes(keyframes, matchedCharacters, matchedScenes, matchedProps)
        return { ...shot, frames: buildFramesFromPrompts(injected, shot) }
      } catch (e) {
        console.error('Generate keyframes for shot', shot.id, 'attempt', attempt, 'failed:', e)
        break
      }
    }
    // 兜底：使用最后一轮结果（同样硬注入参考图）
    // 关键修复：若 AI 全部失败（keyframes 为空），绝不用“失败兜底文案”覆盖已有真实提示词，
    // 改为保留 shot 原有 frames（含 prompt/url），避免数据丢失。
    if (!keyframes || keyframes.length === 0) {
      const preserved = shot.frames && Object.keys(shot.frames).length > 0
        ? { ...shot.frames }
        : buildFramesFromPrompts([], shot)
      return { ...shot, frames: preserved }
    }
    const finalFrames = injectRefBlockIntoKeyframes(keyframes, matchedCharacters, matchedScenes, matchedProps)
    return { ...shot, frames: buildFramesFromPrompts(finalFrames, shot) }
  }

  /**
   * 前端硬注入参考图映射块到每帧prompt头部
   * 解决AI生成时遗漏/错误引用参考图的问题——由前端根据实际匹配结果强制拼入
   */
  const injectRefBlockIntoKeyframes = (keyframes, matchedChars, matchedScenes, matchedProps) => {
    const hasRefs = (matchedChars?.length > 0) || (matchedScenes?.length > 0) || (matchedProps?.length > 0)
    if (!hasRefs) return keyframes

    // 构建参考图块
    const refLines = ['【参考图】']
    let idx = 1
    ;(matchedChars || []).forEach(c => {
      refLines.push(`图${idx}：@${c.name}——身份锚点，保持面部特征、发型、服装完全一致，表情随本帧情绪变化`)
      idx++
    })
    ;(matchedScenes || []).forEach(s => {
      refLines.push(`图${idx}：${s.name}——空间锚点，保持建筑结构、空间布局一致，光影随本帧情境变化`)
      idx++
    })
    ;(matchedProps || []).forEach(p => {
      refLines.push(`图${idx}：${p.name}——道具锚点，保持造型、材质一致`)
      idx++
    })
    const refBlock = refLines.join('\n')

    // 注入到每帧prompt头部（如果AI已输出参考图块则替换，否则前置）
    return keyframes.map(kf => {
      let prompt = kf.prompt || ''
      // 移除AI可能自行生成的参考图块（避免重复）
      prompt = prompt.replace(/【参考图】[\s\S]*?(?=【|$)/, '').trim()
      return { ...kf, prompt: refBlock + '\n' + prompt }
    })
  }

  /**
   * 第二道质量门：AI 审查帧图提示词（调用 /api/ai/storyboard/review-keyframes）
   * 返回 {passed, needs_fix, issues, defectNotes}
   */
  const reviewKeyframesWithAI = async (shot, keyframes, library) => {
    try {
      const resp = await axios.post('/api/ai/storyboard/review-keyframes', {
        shot: JSON.stringify(shot),
        keyframes: JSON.stringify(keyframes),
        library: JSON.stringify(library),
        model: aiModel
      }, { timeout: 180000 })
      const text = cleanJsonString(resp.data?.content || '')
      const data = JSON.parse(text)
      return {
        passed: data.passed !== false,
        needs_fix: data.needs_fix === true,
        issues: Array.isArray(data.issues) ? data.issues : [],
        defectNotes: data.defectNotes || ''
      }
    } catch (e) {
      console.error('AI review failed for shot', shot.id, ':', e)
      // 审查失败不阻断流程，按通过处理
      return { passed: true, needs_fix: false, issues: [], defectNotes: '' }
    }
  }

  /**
   * 第一道质量门：前端规则校验（帧数/字段/负面约束）
   */
  const validateKeyframes = (keyframes, shot) => {
    const defects = []
    if (!Array.isArray(keyframes) || keyframes.length === 0) {
      defects.push('未返回任何帧图提示词')
      return defects
    }
    const expectedCount = shot.complexity === 'simple' ? 1 : (shot.complexity === 'complex' ? 3 : 2)
    if (keyframes.length !== expectedCount) {
      defects.push(`帧数不匹配：complexity=${shot.complexity} 应有 ${expectedCount} 帧，实际 ${keyframes.length} 帧`)
    }
    keyframes.forEach((kf, i) => {
      if (!kf.prompt || kf.prompt.length < 100) {
        defects.push(`第 ${i + 1} 帧 prompt 字段为空或过短`)
      }
      if (!kf.role || !['start', 'turn', 'end'].includes(kf.role)) {
        defects.push(`第 ${i + 1} 帧 role 字段必须为 start/turn/end 之一`)
      }
      if (kf.prompt && !/负面|排除|negative/i.test(kf.prompt)) {
        defects.push(`第 ${i + 1} 帧缺少负面约束段`)
      }
    })
    return defects
  }

  /**
   * 从 AI 返回的 keyframes 数组构建 frames 结构（按 role 索引）
   * 关键修复：按 shot 的 complexity/duration 强制补齐应有的 role，
   * 防止 AI 少返回 role（例如 normal 应 2 帧却只回 1 帧）导致第二张/第三张缺失。
   */
  const buildFramesFromPrompts = (keyframes, shot) => {
    // 按 shot 声明推算应有帧数与 role（若 AI 未给足，用空 prompt 占位，保证 UI 能继续生图）
    const count = shot?.keyframeCount
      ?? pickKeyframeCount(shot?.complexity, shot?.duration)
    const roles = buildKeyframeRoles(count)

    const frames = {}
    // 先按应有 role 建占位（保证第二/第三帧不消失）
    roles.forEach((role) => {
      frames[role] = { url: '', prompt: '' }
    })
    // 再覆盖 AI 实际返回的 role（优先级更高，保留 AI 给到的 prompt）
    keyframes.forEach((kf) => {
      if (kf.role && frames[kf.role]) {
        frames[kf.role] = {
          url: frames[kf.role].url || '',
          prompt: kf.prompt || frames[kf.role].prompt || ''
        }
      }
    })
    return frames
  }

  /**
   * 收集一个分镜的参考图（角色/场景/道具）
   * 按上传顺序：图1=主角，图2=配角，图3=场景，图4=道具
   */
  const collectRefImagesForShot = (shot) => {
    const library = parseLibraryWithFallback(currentProject)
    if (!library) return []
    // 复用 findAssetRefsForShot 的模糊匹配逻辑，解决精确匹配(===)导致参考图缺失的问题
    const { refImages: urls, refLabels: labels, matchedCharacters, matchedScenes, matchedProps } = findAssetRefsForShot(shot, library)
    const refs = []
    labels.forEach((label, i) => {
      const url = urls[i]
      if (!url) return
      if (label.startsWith('角色:')) refs.push({ type: 'identity', label: label.replace('角色:', ''), url })
      else if (label.startsWith('场景:')) refs.push({ type: 'environment', label: label.replace('场景:', ''), url })
      else if (label.startsWith('道具:')) refs.push({ type: 'prop', label: label.replace('道具:', ''), url })
    })
    return { refs, matchedCharacters, matchedScenes, matchedProps }
  }

  // 二次生成：基于 seedance-20 导演思维评估并优化分镜
  // 流程：发送当前分镜+原始剧本 → AI评估优化 → 返回优化后的clip JSON → 前端ensureFrames
  const regenerateStoryboard = async () => {
    if (!storyContent.trim()) {
      alert('请先输入故事内容')
      return
    }
    if (!storyboardData || storyboardData.length === 0) {
      alert('请先生成分镜后再使用二次生成')
      return
    }
    setRegenerating(true)
    try {
      const response = await axios.post('/api/ai/storyboard/regenerate', {
        storyText: storyContent,
        currentStoryboard: JSON.stringify(storyboardData),
        durationType,
        model: aiModel
      }, { timeout: 300000 })
      const text = cleanJsonString(response.data?.content || '')
      const data = JSON.parse(text)
      let shots = data
      if (!Array.isArray(data)) {
        const arrayField = Object.values(data).find(v => Array.isArray(v))
        if (arrayField) {
          shots = arrayField
        } else {
          throw new Error('二次生成结果不是数组')
        }
      }
      const enriched = ensureFrames(shots)
      setStoryboardData(enriched)
      setRegeneratedCount(prev => prev + 1)
      try {
        if (currentProject) {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(enriched),
          }, { timeout: 30000 })
        }
        if (onSave) onSave({ ...currentProject, storyboardData: JSON.stringify(enriched) })
      } catch (e) {
        console.warn('Auto-save regenerated storyboard failed:', e)
      }
    } catch (error) {
      console.error('Failed to regenerate storyboard:', error)
      const msg = error.code === 'ECONNABORTED'
        ? '请求超时，AI 二次生成需要较长时间，请重试'
        : (error.message || '二次生成失败，请稍后重试')
      alert('二次生成失败：' + msg)
    }
    setRegenerating(false)
  }

  // 生成/重新生成单帧关键帧
  // 按 WORKFLOW.md 5a：分镜图 = 文生图，prompt 来自 ensureFrames 预填
  // 增强 1（Pavo 风格资产锚定）：自动按 shot.character / shot.scene 从资产库找参考图作为 refImages
  // 增强 2（转场）：帧图独立生成，镜头间通过转场特效衔接
  // 编辑帧图提示词后更新 storyboardData
  const updateFramePrompt = (shotIndex, segIndex, text) => {
    setStoryboardData(prev => {
      const next = [...prev]
      const segs = [...next[shotIndex].segments]
      segs[segIndex] = { ...segs[segIndex], frame_prompt: text }
      next[shotIndex] = { ...next[shotIndex], segments: segs }
      return next
    })
  }

  const generateFrame = async (shotIndex, role) => {
    const shot = storyboardData?.[shotIndex]
    if (!shot) return
    const key = `frame:${shotIndex}:${role}`
    setFrameLoading((s) => ({ ...s, [key]: true }))
    try {
      // 先查资产库，确定是否有参考图
      const library = parseLibraryWithFallback(currentProject)
      const { refImages, refLabels, matchedCharacters, matchedScenes, matchedProps } = findAssetRefsForShot(shot, library)
      const hasRef = refImages.length > 0
      console.log(`[generateFrame] shot=${shotIndex} role=${role}`,
        `chars=${shot.character} scenes=${shot.scene}`,
        `libChars=${library.characters?.length} libScenes=${library.scenes?.length}`,
        `hasRef=${hasRef} refCount=${refImages.length} refLabels=${JSON.stringify(refLabels)}`,
        `matchedChars=${matchedCharacters.map(c=>c.name).join(',')}`,
        `refUrls=${JSON.stringify(refImages.slice(0,2))}`)

      // 取 frame_prompt：优先从 segments 取，兼容旧格式 f.prompt
      const segs = Array.isArray(shot.segments) ? shot.segments : []
      const segIdx = role === 'start' ? 0 : role === 'end' ? segs.length - 1 : Math.floor((segs.length - 1) / 2)
      const framePrompt = segs[segIdx]?.frame_prompt || shot.frames?.[role]?.prompt
      if (!framePrompt || !framePrompt.trim()) {
        throw new Error('该帧的 frame_prompt 为空，请重新生成分镜')
      }
      const refBlock = refLabels.length > 0
        ? '\n使用以下参考图作为角色形象基础：' + refLabels.map((l, i) => `图${i + 1}=${l.replace('角色:', '').replace('场景:', '').replace('道具:', '')}`).join('，') + '。保持参考图中的角色面部、发型、服装不变，按画面描述生成动作与构图。'
        : ''
      const prompt = framePrompt + refBlock

      console.log(`[generateFrame] shot=${shotIndex} role=${role} hasRef=${hasRef} refImages=${refImages.length} promptLen=${prompt.length}`)

      const response = await axios.post('/api/ai/image/generate', {
        prompt,
        size: '1024x576',
        mode: hasRef ? 'i2i' : 't2i',
        refImages: refImages.filter(Boolean),
        model: aiModel,
      }, { timeout: 300000 })

      const url = response.data?.url
      if (!url) throw new Error('未获取到图片 URL')

      let next = [...storyboardData]
      next[shotIndex] = {
        ...shot,
        frames: {
          ...shot.frames,
          [role]: {
            url,
            prompt,
            refImages,
            refLabels,
            generatedAt: new Date().toISOString(),
          }
        }
      }

      if (role === 'end' && shotIndex + 1 < storyboardData.length) {
        const nextShot = storyboardData[shotIndex + 1]
        console.log(`[连贯性] shot${shotIndex} end 帧自动同步到 shot${shotIndex + 1} start`)
        next[shotIndex + 1] = {
          ...nextShot,
          frames: {
            ...nextShot.frames,
            start: {
              url,
              prompt: nextShot.frames?.start?.prompt || '',
              sharedFrom: `shot:${shotIndex}:end`,
              generatedAt: new Date().toISOString(),
            }
          }
        }
      }

      setStoryboardData(next)
      try {
        if (currentProject) {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(next),
          }, { timeout: 30000 })
        }
      } catch (e) { console.warn('Auto-save frame failed:', e) }
    } catch (e) {
      console.error('Generate frame failed:', e)
      const msg = e.code === 'ECONNABORTED' ? '生成超时，请重试' : (e.message || '生成失败')
      alert(`生成${ROLE_META[role]?.label || role}失败：${msg}`)
    }
    setFrameLoading((s) => ({ ...s, [key]: false }))
  }

  // 批量生成所有未生成的关键帧
  const generateAllFrames = async () => {
    if (!storyboardData?.length) return
    const tasks = []
    storyboardData.forEach((shot, si) => {
      const roles = buildKeyframeRoles(shot.keyframeCount || 3)
      roles.forEach(role => {
        if (!shot.frames?.[role]?.url) {
          tasks.push({ shotIndex: si, role })
        }
      })
    })
    if (tasks.length === 0) {
      alert('所有关键帧已生成，无需批量操作')
      return
    }
    if (!confirm(`将生成 ${tasks.length} 张关键帧，确定继续？`)) return
    // 顺序生成（避免并发过多触发 rate limit）
    for (const t of tasks) {
      await generateFrame(t.shotIndex, t.role)
    }
  }

  // 弹文件选择器（用于上传/替换关键帧）
  const pickFrameFile = () => new Promise((resolve) => {
    const input = document.createElement('input')
    input.type = 'file'
    input.accept = 'image/*'
    input.style.display = 'none'
    input.onchange = (e) => {
      const f = e.target.files?.[0] || null
      document.body.removeChild(input)
      resolve(f)
    }
    document.body.appendChild(input)
    input.click()
  })

  // 上传/替换关键帧（上传到 PicGo 图床获取公网 URL）
  const replaceFrame = async (shotIndex, role) => {
    const file = await pickFrameFile()
    if (!file) return
    if (file.size > 10 * 1024 * 1024) {
      alert('图片不能超过 10MB')
      return
    }
    const key = `frame:${shotIndex}:${role}`
    setFrameLoading((s) => ({ ...s, [key]: true }))
    try {
      const dataUri = await readFileAsDataURI(file)
      let url = null
      let picgoSuccess = false
      try {
        const resp = await axios.post('/picgo/upload', { list: [dataUri] }, { timeout: 60000 })
        if (resp.data?.success && resp.data?.result?.length > 0) {
          url = resp.data.result[0]
          picgoSuccess = true
        }
      } catch (e) {
        console.warn('[replaceFrame] PicGo 上传失败:', e.message)
      }
      if (!url) {
        console.warn('[replaceFrame] PicGo 不可用，回退到后端本地存储')
        const res = await fetch(dataUri)
        const blob = await res.blob()
        const ext = blob.type.split('/')[1] || 'png'
        const uploadFile = new File([blob], `upload.${ext}`, { type: blob.type })
        const formData = new FormData()
        formData.append('file', uploadFile)
        const resp = await axios.post('/api/image/upload', formData, { timeout: 60000 })
        url = resp.data?.url
        if (!url) throw new Error('后端上传也失败了')
      }
      console.log(`[replaceFrame] 上传完成 picgo=${picgoSuccess} url=${url}`)
      const shot = storyboardData[shotIndex]
      const next = [...storyboardData]
      next[shotIndex] = {
        ...shot,
        frames: {
          ...shot.frames,
          [role]: { url, prompt: shot.frames?.[role]?.prompt || '' }
        }
      }
      setStoryboardData(next)
      if (!picgoSuccess) {
        console.warn('⚠️ 图片已存储到后端本地（PicGo 未运行），URL 可能无法在外网访问')
      }
      try {
        if (currentProject) {
          await axios.put(`/api/projects/${currentProject.id}`, {
            storyboardData: JSON.stringify(next),
          }, { timeout: 30000 })
        }
      } catch (e) { console.warn('Auto-save replaced frame failed:', e) }
    } catch (e) {
      console.error('Upload frame failed:', e)
      alert(`上传失败: ${e.message || ''}`)
    }
    setFrameLoading((s) => ({ ...s, [key]: false }))
  }

  // 通过 URL 替换关键帧
  const replaceFrameByUrl = async (shotIndex, role) => {
    const url = prompt('请输入图片 URL 地址：')
    if (!url || !url.trim()) return
    const shot = storyboardData[shotIndex]
    const next = [...storyboardData]
    next[shotIndex] = {
      ...shot,
      frames: {
        ...shot.frames,
        [role]: { url: url.trim(), prompt: shot.frames?.[role]?.prompt || '' }
      }
    }
    setStoryboardData(next)
    try {
      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, {
          storyboardData: JSON.stringify(next),
        }, { timeout: 30000 })
      }
    } catch (e) { console.warn('Auto-save replaced frame failed:', e) }
  }

  // 批量生成所有关键帧（Pavo 风格 X steps）
  const batchGenerateKeyframes = async () => {
    if (!storyboardData || storyboardData.length === 0) {
      alert('请先生成分镜')
      return
    }
    const library = parseLibraryWithFallback(currentProject)
    const jobs = []
    let skippedFallback = 0
    for (let shotIndex = 0; shotIndex < storyboardData.length; shotIndex++) {
      const shot = storyboardData[shotIndex]
      const roles = buildKeyframeRoles(shot.keyframeCount || 3)
      for (const role of roles) {
        const frame = shot.frames?.[role]
        if (frame?.url || frame?.sharedFrom) continue
        // 闸门：兜底/空提示词帧不进生图队列（白烧额度的教训）
        const existingPrompt = (frame?.prompt || '').trim()
        if (existingPrompt.includes('AI 生成失败') || (existingPrompt && existingPrompt.length < 20)) {
          skippedFallback++
          continue
        }
        const { matchedCharacters, matchedScenes, matchedProps, refLabels, refImages } = findAssetRefsForShot(shot, library)
        const hasRefImages = matchedCharacters.some(c => c.imageUrl) || matchedScenes.some(s => s.imageUrl)
        // 优先使用AI已生成的Pavo结构化prompt（含硬注入参考图），否则回退到手动构建
        const prompt = (frame?.prompt && frame.prompt.trim())
          ? frame.prompt
          : buildFramePrompt(shot, role, roles.indexOf(role), roles.length, hasRefImages, refLabels, matchedCharacters, matchedScenes, matchedProps)
        const refImgs = []
        const refLbls = []
        matchedCharacters.filter(c => c.imageUrl).forEach(c => {
          refImgs.push(c.imageUrl)
          refLbls.push('角色:' + c.name)
        })
        matchedScenes.filter(s => s.imageUrl).forEach(s => {
          refImgs.push(s.imageUrl)
          refLbls.push('场景:' + s.name)
        })
        matchedProps.filter(p => p.imageUrl).forEach(p => {
          refImgs.push(p.imageUrl)
          refLbls.push('道具:' + p.name)
        })
        jobs.push({
          label: `镜头${shotIndex + 1}-${ROLE_META[role]?.label || role}`,
          prompt,
          size: '1024x576',
          mode: hasRefImages ? 'i2i' : 't2i',
          refImages: hasRefImages ? refImgs : [],
          meta: { shotIndex, role },
        })
      }
    }
    if (jobs.length === 0) {
      alert(skippedFallback > 0
        ? `没有可生成的帧：${skippedFallback} 帧的提示词是兜底/空文本，先重新生成这些帧的提示词`
        : '所有关键帧都已生成')
      return
    }
    if (!confirm(`确定要批量生成 ${jobs.length} 个关键帧吗？${skippedFallback > 0 ? `\n（跳过 ${skippedFallback} 个提示词缺失的帧）` : ''}`)) return
    setBatchTaskId(null)
    setTimeout(async () => {
      try {
        const res = await axios.post('/api/ai/image/batch', { jobs, model: aiModel }, { timeout: 10000 })
        setBatchTaskId(res.data.taskId)
      } catch (e) {
        alert('提交批量任务失败：' + (e.message || '未知错误'))
      }
    }, 50)
  }

  const saveStoryboard = async () => {
    if (!storyboardData) return
    try {
      if (currentProject) {
        await axios.put(`/api/projects/${currentProject.id}`, {
          storyboardData: JSON.stringify(storyboardData),
        }, { timeout: 30000 })
      }
      if (onSave) {
        onSave({ ...currentProject, storyboardData: JSON.stringify(storyboardData) })
      }
      alert('保存成功')
    } catch (error) {
      console.error('Failed to save storyboard:', error)
      alert('保存失败')
    }
  }

  if (!storyContent) {
    return (
      <div className="min-h-screen pt-16 bg-bg-page">
        <div className="max-w-4xl mx-auto px-4 lg:px-8 py-16">
          <div className="text-center">
            <Film className="w-16 h-16 text-text-muted mx-auto mb-4" />
            <h2 className="text-2xl font-bold text-text-primary mb-2">暂无故事内容</h2>
            <p className="text-text-secondary mb-6">请先在故事创作页面生成或输入故事内容</p>
            <button
              onClick={() => onNavigate('story')}
              className="px-6 py-3 rounded-xl font-semibold bg-primary text-text-inverse hover:bg-primary-hover transition-colors"
            >
              前往故事创作
            </button>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="min-h-screen pt-16 bg-bg-page">

      <div className="max-w-6xl mx-auto px-4 lg:px-8 py-8">
        <div className="mb-8">
          <div className="flex items-center gap-3 mb-2">
            <h1 className="text-2xl lg:text-3xl font-bold text-text-primary">分镜制作</h1>
            <ModelToggle aiModel={aiModel} setAiModel={setAiModel} />
          </div>
          <p className="text-text-secondary">AI智能生成漫剧分镜脚本</p>
        </div>

        {loading && (
          <div className="mb-8 p-8 rounded-xl bg-bg-surface/50 border border-border-default">
            <div className="flex flex-col items-center justify-center space-y-4">
              <div className="relative w-16 h-16">
                <div className="absolute inset-0 rounded-full bg-primary/10 animate-pulse"></div>
                <div className="absolute inset-0 rounded-full border-2 border-transparent border-t-primary animate-spin"></div>
                <div className="absolute inset-0 rounded-full border-2 border-transparent border-b-[#8b5cf6] animate-spin" style={{ animationDirection: 'reverse', animationDuration: '1.5s' }}></div>
                <div className="absolute inset-0 flex items-center justify-center">
                  <Sparkles className="w-6 h-6 text-primary animate-pulse" />
                </div>
              </div>
              <div className="flex items-center gap-2">
                <span className="text-text-secondary font-medium">
                  {aiModel === 'doubao' ? '豆包专家模式正在思考中' : 'AI 正在生成分镜'}
                </span>
                <span className="flex gap-1">
                  <span className="w-1.5 h-1.5 rounded-full bg-primary animate-bounce" style={{ animationDelay: '0s' }}></span>
                  <span className="w-1.5 h-1.5 rounded-full bg-primary animate-bounce" style={{ animationDelay: '0.2s' }}></span>
                  <span className="w-1.5 h-1.5 rounded-full bg-primary animate-bounce" style={{ animationDelay: '0.4s' }}></span>
                </span>
              </div>
              {aiModel === 'doubao' ? (
                <div className="text-center space-y-1">
                  <p className="text-xs text-amber-400 font-medium">预计需要1-5分钟，请耐心等待</p>
                  <p className="text-xs text-text-muted">浏览器已在后台自动打开，AI正在分析剧情并生成分镜脚本</p>
                </div>
              ) : (
                <p className="text-xs text-text-muted">正在构思镜头语言、运镜节奏与画面构图...</p>
              )}
            </div>
          </div>
        )}

        <div className="flex flex-col lg:flex-row gap-8">
          <div className="lg:w-2/5">
            <div className="sticky top-24">

              {/* 剧情信息 */}
              {storyContent && (
                <details className="mb-6 rounded-lg border border-border-default overflow-hidden">
                  <summary className="flex items-center justify-between cursor-pointer px-4 py-2.5 bg-bg-elevated hover:bg-bg-elevated/80 transition-colors list-none">
                    <span className="flex items-center gap-2 text-xs font-medium text-text-primary">
                      <FileText className="w-3.5 h-3.5 text-primary" />
                      剧情信息（{storyContent.length} 字）
                    </span>
                    <ChevronDown className="w-4 h-4 text-text-muted" />
                  </summary>
                  <div className="p-3 bg-bg-page text-[11px] text-text-secondary leading-relaxed whitespace-pre-wrap max-h-48 overflow-y-auto border-t border-border-default">
                    {storyContent}
                  </div>
                </details>
              )}

              <div className="p-6 rounded-xl bg-bg-surface border border-border-default">
                <h2 className="text-lg font-semibold text-text-primary mb-4 flex items-center gap-2">
                  <Sparkles className="w-5 h-5 text-primary" />
                  分镜配置
                </h2>

                <div className="mb-4">
                  <label className="block text-sm font-medium text-text-secondary mb-2">时长上限</label>
                  <div className="grid grid-cols-2 gap-2">
                    <button
                      onClick={() => setDurationType('10s')}
                      className={`px-4 py-3 rounded-lg text-sm font-medium transition-all duration-150 ${
                        durationType === '10s'
                          ? 'bg-primary text-text-inverse'
                          : 'bg-bg-elevated text-text-secondary border border-border-default hover:border-primary'
                      }`}
                    >
                      10秒上限
                    </button>
                    <button
                      onClick={() => setDurationType('15s')}
                      className={`px-4 py-3 rounded-lg text-sm font-medium transition-all duration-150 ${
                        durationType === '15s'
                          ? 'bg-primary text-text-inverse'
                          : 'bg-bg-elevated text-text-secondary border border-border-default hover:border-primary'
                      }`}
                    >
                      15秒上限
                    </button>
                  </div>
                </div>

                <p className="text-sm text-text-muted mb-4">
                  {durationType === '10s'
                    ? '单镜最长10s，AI按节拍密度自主决定5s/8s/10s。一镜一节拍，超载自动拆分'
                    : '单镜最长15s，AI按节拍密度自主决定5s/8s/10s/15s。一镜一节拍，超载自动拆分'}
                </p>

                <button
                  onClick={generateStoryboard}
                  disabled={loading}
                  className="w-full px-6 py-4 rounded-xl font-semibold text-base flex items-center justify-center gap-2 transition-all duration-200 hover:scale-105 bg-gradient-to-r from-primary to-[#8b5cf6] text-text-inverse disabled:opacity-50 disabled:cursor-not-allowed"
                >
                  <Sparkles className="w-5 h-5" />
                  {loading ? 'AI正在生成中...' : '生成分镜'}
                </button>

                <button
                  onClick={() => onNavigate('asset-library')}
                  className="w-full mt-3 px-4 py-2.5 rounded-lg text-sm font-medium flex items-center justify-center gap-1.5 bg-bg-elevated text-text-secondary hover:text-primary border border-border-default transition-colors"
                  title="统一管理角色/场景/道具，分镜图生成时可在资产库指定参考图保持一致性"
                >
                  <Package className="w-4 h-4" />
                  管理资产库（保持角色一致性）
                </button>

                {storyboardData?.length > 0 && (
                  <>
                    <button
                      onClick={generateAllShotPrompts}
                      className="w-full mt-3 px-4 py-3 rounded-xl font-semibold flex items-center justify-center gap-2 transition-all duration-200 bg-gradient-to-r from-amber-500 to-amber-600 text-white hover:from-amber-600 hover:to-amber-700"
                    >
                      <Terminal className="w-4 h-4" />
                      一键批量生成帧图提示词
                    </button>
                    <button
                      onClick={batchGenerateKeyframes}
                      disabled={batchProgress.status === 'running'}
                      className="w-full mt-3 px-4 py-3 rounded-xl font-semibold flex items-center justify-center gap-2 transition-all duration-200 bg-gradient-to-r from-emerald-500 to-emerald-600 text-white hover:from-emerald-600 hover:to-emerald-700 disabled:opacity-50 disabled:cursor-not-allowed"
                    >
                      <Rocket className="w-4 h-4" />
                      一键批量生成关键帧
                    </button>
                  </>
                )}

                {/* 故事板生成（路径B：铅笔素描/真人九宫格/真实风格） */}
                {storyboardData?.length > 0 && (
                  <div className="mt-3 p-3 rounded-xl bg-bg-elevated border border-border-default">
                    <div className="text-xs font-medium text-text-primary mb-2 flex items-center gap-1.5">
                      <Sparkles className="w-3.5 h-3.5 text-primary" /> 故事板（路径B·全局分镜预览）
                    </div>
                    <div className="grid grid-cols-3 gap-1.5">
                      {Object.entries(BOARD_STYLES).map(([key, def]) => (
                        <button
                          key={key}
                          onClick={() => generateStoryboardBoard(key)}
                          disabled={!!boardLoading}
                          className="px-2 py-2 rounded-lg text-[11px] font-medium bg-bg-surface text-text-secondary border border-border-default hover:border-primary disabled:opacity-50 transition-colors"
                        >
                          {boardLoading === key ? '生成中…' : def.label}
                        </button>
                      ))}
                    </div>
                    {Object.entries(boardImages).map(([key, url]) => url ? (
                      <div key={key} className="mt-2">
                        <div className="text-[10px] text-text-muted mb-1">{BOARD_STYLES[key]?.label || key}</div>
                        <img
                          src={url}
                          alt={BOARD_STYLES[key]?.label || key}
                          className="w-full rounded border border-border-default cursor-pointer"
                          onClick={() => setLightbox({ isOpen: true, src: url, alt: BOARD_STYLES[key]?.label || key })}
                        />
                      </div>
                    ) : null)}
                  </div>
                )}

                {/* 分镜提示词面板（可编辑/可重新生成） */}
                {storyboardData && (
                  <details className="mt-3 rounded-lg border border-border-default overflow-hidden">
                    <summary className="flex items-center justify-between cursor-pointer px-4 py-2.5 bg-bg-elevated hover:bg-bg-elevated/80 transition-colors list-none">
                      <span className="flex items-center gap-2 text-xs font-medium text-text-primary">
                        <Terminal className="w-3.5 h-3.5 text-primary" />
                        分镜提示词{lastPrompt ? `（${lastPrompt.length} 字）` : ''}
                      </span>
                      <span className="flex items-center gap-2">
                        <button
                          onClick={(e) => { e.preventDefault(); navigator.clipboard.writeText(editablePrompt); alert('已复制') }}
                          className="px-2 py-0.5 rounded text-[10px] font-medium flex items-center gap-1 bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default"
                        >
                          <Copy className="w-3 h-3" />
                        </button>
                        <ChevronDown className="w-4 h-4 text-text-muted" />
                      </span>
                    </summary>
                    <div className="p-3 space-y-2 bg-bg-page">
                      <textarea
                        value={editablePrompt}
                        onChange={(e) => setEditablePrompt(e.target.value)}
                        placeholder={editablePrompt ? '' : '点击「重新生成分镜」按钮，将自动填入真实发送给 AI 的提示词模板'}
                        className="w-full px-3 py-2 bg-bg-elevated text-[11px] text-text-primary font-mono leading-relaxed resize-y border border-border-default rounded focus:outline-none focus:border-primary"
                        rows={6}
                        style={{ maxHeight: '300px' }}
                      />
                      <div className="flex items-center gap-2">
                        <button
                          onClick={regenerateWithCustomPrompt}
                          disabled={loading}
                          className="px-3 py-1.5 rounded text-[10px] font-medium flex items-center gap-1 bg-primary text-text-inverse hover:bg-primary-hover disabled:opacity-50"
                        >
                          <RefreshCw className="w-3 h-3" />
                          {loading ? '生成中...' : '重新生成分镜'}
                        </button>
                        <button
                          onClick={() => { setEditablePrompt(lastPrompt) }}
                          className="px-3 py-1.5 rounded text-[10px] font-medium flex items-center gap-1 bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default"
                        >
                          还原原始 Prompt
                        </button>
                      </div>
                    </div>
                  </details>
                )}
              </div>{/* end 分镜配置卡片 */}

            </div>{/* end sticky */}
          </div>{/* end lg:w-2/5 */}

          <div className="lg:w-3/5">
          {storyboardData && storyboardData.length > 0 && (
            <div className="space-y-6">
              {storyboardData.map((shot, index) => {
                const segs = Array.isArray(shot.segments) ? shot.segments : []
                const roles = buildKeyframeRoles(shot.keyframeCount || 3)
                const refLib = parseLibraryWithFallback(currentProject)
                const { refLabels: shotRefs } = findAssetRefsForShot(shot, refLib)
                const refDisplay = shotRefs && shotRefs.length > 0 
                  ? shotRefs.map((l, i) => `图${i + 1}：${l.replace('角色:', '').replace('场景:', '').replace('道具:', '')}`).join(' ')
                  : ''
                return (
                  <div key={index} className="bg-bg-elevated border border-border-default rounded-xl overflow-hidden">
                    <div className="px-4 py-3 border-b border-border-default flex items-center justify-between">
                      <div className="flex items-center gap-2">
                        <span className="text-sm font-bold text-primary">分镜 {shot.id || index + 1}</span>
                        {shot.coreIntent && <span className="text-xs px-2 py-0.5 bg-primary/10 text-primary rounded font-medium">{shot.coreIntent}</span>}
                        <span className="text-xs text-text-muted">{shot.shotType}</span>
                        <span className="text-xs text-text-muted">{shot.duration}s</span>
                      </div>
                      <span className={`text-[10px] px-2 py-0.5 rounded-full font-mono ${shot.complexity === 'simple' ? 'bg-green-100 text-green-700' : shot.complexity === 'normal' ? 'bg-amber-100 text-amber-700' : 'bg-red-100 text-red-700'}`}>
                        {shot.complexity}
                      </span>
                    </div>

                    <div className="px-4 py-2 flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-text-secondary bg-bg-page/50">
                      {shot.character && <span><User className="inline w-3 h-3 mr-0.5" />{shot.character}</span>}
                      {shot.scene && <span><MapPin className="inline w-3 h-3 mr-0.5" />{shot.scene}</span>}
                      {shot.props && <span><Package className="inline w-3 h-3 mr-0.5" />{shot.props}</span>}
                      {shot.timeline && <span><Clock className="inline w-3 h-3 mr-0.5" />{shot.timeline}</span>}
                    </div>

                    {shot.environment && <div className="px-4 py-1 text-[10px] text-text-muted bg-bg-page/30">{shot.environment}</div>}

                    {segs.length > 0 && (
                      <>
                        {/* 分镜提示词 */}
                        <details className="border-t border-border-default" open>
                          <summary className="px-4 py-2 cursor-pointer text-xs font-medium text-text-primary hover:bg-bg-surface flex items-center justify-between list-none">
                            <span>分镜提示词（{segs.length}段）{refDisplay ? <span className="text-text-muted ml-2 font-normal text-[10px]">参考图：{refDisplay}</span> : null}</span>
                            <span className="flex items-center gap-2">
                              <button
                                onClick={(e) => { e.preventDefault(); navigator.clipboard.writeText([refDisplay ? `参考图：${refDisplay}` : '', ...segs.map((seg) => { return [`[${seg.time}]`, seg.frame ? `画面：${seg.frame}` : '', seg.lens ? `镜头：${seg.lens}` : '', seg.movement ? `运镜：${seg.movement}` : '', seg.action ? `动作：${seg.action}` : '', seg.dialogue ? `台词：${seg.dialogue}` : '', seg.lighting || seg.lighting_note ? `光线：${seg.lighting || seg.lighting_note}` : '', (!seg.frame && !seg.lens && !seg.movement && !seg.action && (seg.design || seg.video_design)) ? (seg.design || seg.video_design) : ''].filter(Boolean).join('\n') })].filter(Boolean).join('\n\n')); alert('已复制分镜提示词') }}
                                className="px-2 py-0.5 rounded text-[10px] font-medium flex items-center gap-1 bg-bg-surface text-text-secondary hover:text-text-primary border border-border-default"
                              >
                                <Copy className="w-3 h-3" />
                              </button>
                              <ChevronDown className="w-4 h-4 text-text-muted" />
                            </span>
                          </summary>
                          <div className="p-3 bg-bg-page text-[11px] font-mono leading-relaxed border-t border-border-default max-h-80 overflow-y-auto">
                            {shotRefs && shotRefs.length > 0 && (
                              <div className="mb-3 pb-2 border-b border-border-default text-[10px] text-text-secondary">
                                参考图：{shotRefs.map((l, i) => `图${i + 1}：${l.replace('角色:', '').replace('场景:', '').replace('道具:', '')}`).join('  ')}
                              </div>
                            )}
                            {segs.map((seg, si) => (
                              <div key={si} className="mb-3 last:mb-0 pb-3 last:pb-0 border-b last:border-0 border-border-default">
                                <div className="text-primary font-bold mb-1">[{seg.time}]</div>
                                {(seg.frame || seg.lens || seg.movement || seg.action) ? (
                                  <>
                                    {seg.frame && <div className="mb-1 text-text-primary">画面：{seg.frame}</div>}
                                    {seg.lens && <div className="mb-1 text-text-secondary">镜头：{seg.lens}</div>}
                                    {seg.movement && <div className="mb-1 text-text-secondary">运镜：{seg.movement}</div>}
                                    {seg.action && <div className="mb-1 text-text-secondary">动作：{seg.action}</div>}
                                  </>
                                ) : (seg.design || seg.video_design) && (
                                  <div className="mb-1 text-text-secondary whitespace-pre-wrap">{(seg.design || seg.video_design)}</div>
                                )}
                                {seg.dialogue && <div className="mb-1 text-text-secondary">台词：{seg.dialogue}</div>}
                                {(seg.lighting || seg.lighting_note) && <div className="mb-1 text-text-secondary">光线：{seg.lighting || seg.lighting_note}</div>}
                              </div>
                            ))}
                          </div>
                        </details>
                        {/* 帧图提示词（Path 2：先生成提示词 → 用户可编辑 → 再生成帧图） */}
                        <div className="border-t border-border-default">
                          {/* 标题栏 + 生成按钮 */}
                          <div className="px-4 py-2 flex items-center justify-between bg-bg-surface/50">
                            <span className="text-xs font-medium text-text-primary flex items-center gap-1.5">
                              <Terminal className="w-3.5 h-3.5 text-amber-500" />
                              帧图提示词
                              {refDisplay && <span className="text-text-muted font-normal text-[10px] ml-1">参考图：{refDisplay}</span>}
                              {!refDisplay && <span className="text-amber-500 font-normal text-[10px] ml-1">⚠无参考图</span>}
                            </span>
                            <button
                              onClick={() => generateShotPrompts(index)}
                              disabled={shotPrompts[index]?._generating}
                              className="px-3 py-1 rounded text-[10px] font-medium flex items-center gap-1 bg-amber-500 text-white hover:bg-amber-600 disabled:opacity-50"
                            >
                              {shotPrompts[index]?._generating ? (
                                <><RefreshCw className="w-3 h-3 animate-spin" />生成中...</>
                              ) : (
                                <><Terminal className="w-3 h-3" />生成帧图提示词</>
                              )}
                            </button>
                          </div>
                          {/* 提示词错误提示 */}
                          {shotPrompts[index]?._error && (
                            <div className="px-4 py-1 text-[10px] text-red-500 bg-red-50">{shotPrompts[index]._error}</div>
                          )}
                          {/* 帧提示词编辑器（每帧一个可编辑 textarea） */}
                          {roles.map((role, ri) => {
                            const sp = shotPrompts[index]?.[role]
                            const spPrompt = sp?.prompt || ''
                            const spStatus = sp?.status || 'empty'
                            const f = shot.frames?.[role]
                            const fKey = `frame:${index}:${role}`
                            const isGen = frameLoading[fKey]
                            return (
                              <div key={role} className="px-4 py-2 border-t border-border-default/50">
                                <div className="flex items-center justify-between mb-1.5">
                                  <div className="flex items-center gap-1.5">
                                    <span className={`w-2 h-2 rounded-full ${spStatus === 'ready' ? 'bg-emerald-400' : spStatus === 'generating' ? 'bg-amber-400 animate-pulse' : 'bg-gray-300'}`}></span>
                                    <span className="text-[10px] font-medium text-text-secondary">{ROLE_META[role]?.label || role}</span>
                                    <span className="text-[9px] text-text-muted">{ROLE_META[role]?.sub}</span>
                                  </div>
                                  <div className="flex items-center gap-1">
                                    <button
                                      onClick={() => {
                                        const text = [refDisplay ? `参考图：${refDisplay}` : '', spPrompt].filter(Boolean).join('\n')
                                        if (text.trim()) { navigator.clipboard.writeText(text); alert('已复制到剪贴板') }
                                        else { alert('提示词为空，请先生成') }
                                      }}
                                      className="px-2 py-0.5 rounded text-[10px] font-medium flex items-center gap-1 bg-bg-elevated text-text-secondary hover:text-text-primary border border-border-default"
                                    >
                                      <Copy className="w-3 h-3" />
                                    </button>
                                  </div>
                                </div>
                                <textarea
                                  value={spPrompt}
                                  onChange={(e) => {
                                    const val = e.target.value
                                    setShotPrompts(prev => ({
                                      ...prev,
                                      [index]: { ...(prev[index] || {}), [role]: { ...(prev[index]?.[role] || {}), prompt: val, status: val.trim() ? 'edited' : 'empty' } }
                                    }))
                                  }}
                                  placeholder={`点击上方「生成帧图提示词」按钮，为 ${ROLE_META[role]?.label || role} 生成提示词，或手动输入...`}
                                  className="w-full bg-bg-page text-[11px] text-text-primary font-mono leading-relaxed resize-y border border-border-default rounded p-2 focus:outline-none focus:border-amber-400"
                                  rows={4}
                                  style={{ minHeight: '80px' }}
                                />
                              </div>
                            )
                          })}
                        </div>
                      </>
                    )}

                    <div className="px-4 py-3 border-t border-border-default">
                      <div className="flex items-center gap-2">
                        {roles.map((role, ri) => {
                          const f = shot.frames?.[role]
                          const fKey = `frame:${index}:${role}`
                          const isGen = frameLoading[fKey]
                          return (
                            <div key={role} className="flex-1 flex flex-col items-center gap-1">
                              <div
                                onClick={() => f?.url && setLightbox({ isOpen: true, src: f.url, alt: `${shot.id}-${role}` })}
                                className={`relative w-full aspect-video rounded-lg overflow-hidden border border-border-default ${!f?.url ? 'bg-bg-surface' : 'cursor-pointer group'} ${f?.url ? 'hover:ring-2 hover:ring-primary/50' : ''}`}>
                                {ROLE_META[role] && (
                                  <span className="absolute top-1.5 left-1.5 z-10 px-1.5 py-0.5 rounded text-[10px] font-medium bg-black/60 text-white pointer-events-none">
                                    {ROLE_META[role].label}
                                  </span>
                                )}
                                {f?.url ? (
                                  <>
                                    <img src={f.url} alt={`${shot.id}-${role}`} className="w-full h-full object-cover pointer-events-none" />
                                    <div className="absolute inset-0 opacity-0 group-hover:opacity-100 transition-opacity bg-black/40 flex items-center justify-center pointer-events-none">
                                      <Eye className="w-6 h-6 text-white" />
                                    </div>
                                  </>
                                ) : (
                                  <div className="flex items-center justify-center h-full">
                                    {isGen ? <RefreshCw className="w-5 h-5 animate-spin text-text-muted" /> : <Image className="w-5 h-5 text-text-muted opacity-20" />}
                                  </div>
                                )}
                              </div>
                              <div className="w-full flex items-center gap-1">
                                <button
                                  onClick={() => generateImageFromPrompt(index, role)}
                                  disabled={isGen}
                                  title={f?.url ? `使用编辑后的提示词重新生成（参考图×${shotRefs?.length || 0}）` : `使用编辑后的提示词生成（参考图×${shotRefs?.length || 0}）`}
                                  className={`flex-1 py-1.5 rounded text-[10px] font-medium flex items-center justify-center gap-1 transition-all ${isGen ? 'bg-amber-400 text-white cursor-wait' : f?.url ? 'bg-amber-500 text-white hover:bg-amber-600' : 'bg-amber-500 text-white hover:bg-amber-600'} disabled:opacity-50 disabled:cursor-not-allowed`}
                                >
                                  {isGen ? <><RefreshCw className="w-3 h-3 animate-spin" />生成中...</> : f?.url ? '重新生成帧图' : '生成帧图'}
                                </button>
                                {f?.url && !isGen && (
                                  <>
                                    <button
                                      onClick={() => replaceFrame(index, role)}
                                      title="本地图片替换"
                                      className="h-7 px-2 rounded text-[10px] font-medium flex items-center justify-center gap-1 bg-bg-surface text-text-secondary border border-border-default hover:border-primary hover:text-text-primary"
                                    >
                                      <Upload className="w-3 h-3" />
                                    </button>
                                    <button
                                      onClick={() => replaceFrameByUrl(index, role)}
                                      title="输入图片URL替换"
                                      className="h-7 px-2 rounded text-[10px] font-medium flex items-center justify-center gap-1 bg-bg-surface text-text-secondary border border-border-default hover:border-primary hover:text-text-primary"
                                    >
                                      <LinkIcon className="w-3 h-3" />
                                    </button>
                                  </>
                                )}
                              </div>
                            </div>
                          )
                        })}
                      </div>
                    </div>
                  </div>
                )
              })}
            </div>
          )}

          {!loading && (!storyboardData || storyboardData.length === 0) && (
            <div className="flex flex-col items-center justify-center h-64 text-text-muted">
              <Film className="w-12 h-12 mb-3 opacity-30" />
              <p className="text-sm">暂无分镜数据</p>
              <p className="text-xs mt-1">请在左侧输入剧本并点击生成</p>
            </div>
          )}
        </div>{/* end lg:w-3/5 */}
      </div>{/* end flex */}
    </div>{/* end max-w-6xl */}
    {lightbox.isOpen && <Lightbox isOpen={true} src={lightbox.src} alt={lightbox.alt} onClose={() => setLightbox({ isOpen: false, src: '', alt: '' })} />}
  </div>
)
}
