/**
 * 全局 AI 模型选择（豆包 / Magpie 网关，网关内模型可再选）
 *
 * 原来 StoryCreation / AssetExtraction / Storyboard / VideoGeneration 各自
 * `useState('doubao')` 并各摆一份 <ModelToggle>，切页面就丢、同一件事摆四份。
 * 这里做成单一状态源：模块级 current + localStorage 持久化 + 自定义事件广播，
 * 唯一的选择控件放在 Navigation 里，页面只消费 aiModel。
 */
import { useEffect, useState } from 'react'

const STORAGE_KEY = 'comicdrama.aiModel'
const CHANGE_EVENT = 'ai-model-change'
const DEFAULT_MODEL = 'doubao'

const readStored = () => {
  try {
    return window.localStorage.getItem(STORAGE_KEY) || DEFAULT_MODEL
  } catch {
    return DEFAULT_MODEL
  }
}

let current = typeof window === 'undefined' ? DEFAULT_MODEL : readStored()

const setAiModel = (value) => {
  current = value
  try {
    window.localStorage.setItem(STORAGE_KEY, value)
  } catch {
    // 隐私模式等场景下 localStorage 不可用：只保留内存态
  }
  window.dispatchEvent(new CustomEvent(CHANGE_EVENT, { detail: value }))
}

export function useAiModel() {
  const [aiModel, setLocal] = useState(current)

  useEffect(() => {
    const onChange = (e) => setLocal(e.detail)
    window.addEventListener(CHANGE_EVENT, onChange)
    return () => window.removeEventListener(CHANGE_EVENT, onChange)
  }, [])

  return { aiModel, setAiModel }
}
