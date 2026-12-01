import { useEffect, useState } from 'react'
import { api } from '../api/client'

type SaveWarningProps = {
  message?: string | null
  storageWarning?: string | null
  cacheRefreshNeeded?: boolean
  savedTitle?: string
  successMessage?: string
  onRefreshed?: () => void
}

export function SaveWarning({ message, storageWarning, cacheRefreshNeeded = true, savedTitle = '配置已保存', successMessage = '新配置已加载到当前服务实例。', onRefreshed }: SaveWarningProps) {
  const [state, setState] = useState<'idle' | 'loading' | 'success' | 'failed'>('idle')
  useEffect(() => {
    setState('idle')
  }, [message, storageWarning, cacheRefreshNeeded])
  if (!message && !storageWarning) return null
  const refresh = async () => {
    setState('loading')
    try {
      const result = await api<{ code: number }>('/api/cache/refresh', { method: 'POST' })
      setState(result.code === 200 ? 'success' : 'failed')
      if (result.code === 200) onRefreshed?.()
    } catch { setState('failed') }
  }
  let feedback = storageWarning ? (cacheRefreshNeeded ? '缓存刷新失败，请重试。' : null) : message
  if (state === 'failed') feedback = '缓存刷新仍未成功，请稍后重试'
  if (state === 'success') feedback = successMessage
  return <div className="notice warning" role="status">
    <div>
      <strong>{state === 'success' ? '缓存已刷新' : savedTitle}</strong>
      {feedback && <p>{feedback}</p>}
      {storageWarning && <p>{storageWarning}</p>}
    </div>
    {cacheRefreshNeeded && state !== 'success' && <button type="button" className="button ghost small" disabled={state === 'loading'} onClick={refresh}>
      {state === 'loading' ? '刷新中…' : '重试刷新缓存'}
    </button>}
  </div>
}
