import { useEffect, useRef, useState } from 'react'
import axios from 'axios'

/**
 * Sub-step 进度轮询 hook（参考 Pavo 的 "X steps" 进度可视化）
 *
 * @param {string|null} taskId 任务 ID，传 null 时不轮询
 * @param {object} options
 *   - interval: 轮询间隔 ms（默认 1500）
 *   - onComplete: 任务完成回调（results, status）
 *   - onError: 任务失败回调
 * @returns {{progress: number, done: number, total: number, currentStep: string, status: string, results: Array, error: string|null}}
 *
 * 用法：
 *   const { progress, done, total, currentStep, status, results } = useTaskProgress(taskId, { onComplete })
 */
export function useTaskProgress(taskId, options = {}) {
  const { interval = 1500, onComplete, onError } = options
  const [data, setData] = useState({
    progress: 0,
    done: 0,
    total: 0,
    currentStep: '',
    status: 'pending',
    results: [],
    error: null,
  })
  const onCompleteRef = useRef(onComplete)
  const onErrorRef = useRef(onError)
  onCompleteRef.current = onComplete
  onErrorRef.current = onError

  useEffect(() => {
    if (!taskId) return
    let stopped = false
    let timer = null

    const poll = async () => {
      if (stopped) return
      try {
        const res = await axios.get(`/api/task/${taskId}`, { timeout: 5000 })
        if (stopped) return
        const d = {
          progress: res.data.progress || 0,
          done: res.data.done || 0,
          total: res.data.total || 0,
          currentStep: res.data.currentStep || '',
          status: res.data.status || 'pending',
          results: res.data.results || [],
          error: res.data.error || null,
        }
        setData(d)
        if (d.status === 'completed') {
          onCompleteRef.current?.(d.results, d)
          return
        }
        if (d.status === 'failed') {
          onErrorRef.current?.(d.error, d)
          return
        }
        timer = setTimeout(poll, interval)
      } catch (err) {
        if (stopped) return
        setData(prev => ({ ...prev, status: 'error', error: err.message || '轮询失败' }))
        onErrorRef.current?.(err.message, data)
      }
    }

    poll()
    return () => {
      stopped = true
      if (timer) clearTimeout(timer)
    }
  }, [taskId, interval])

  return data
}
