import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import type { FullStorage } from '../api/types'

export const configurationStorageKey = 'configuration-full-storage'
export const archiveStorageKey = 'archive-full-storage'

type StorageTarget = { configurationId: number; runId?: never } | { runId: string; configurationId?: never }

export function FullStorageStatus({ configurationId, runId }: StorageTarget) {
  const invalidConfigurationId = configurationId !== undefined && (!Number.isSafeInteger(configurationId) || configurationId <= 0)
  const path = runId === undefined
    ? `/api/configurations/${configurationId}/full-sample-storage`
    : `/api/full-archives/${encodeURIComponent(runId)}/storage`
  const storage = useQuery({
    queryKey: runId === undefined ? [configurationStorageKey, configurationId] : [archiveStorageKey, runId],
    queryFn: ({ signal }) => api<FullStorage>(path, { signal }),
    enabled: !invalidConfigurationId,
    retry: false
  })
  if (invalidConfigurationId) return <small className="storage-unready">配置编号无效或超出浏览器安全整数范围。</small>

  const data = storage.data
  const status = storage.isFetching ? '正在检查'
    : storage.isError || !data ? '存储状态读取失败'
    : !data.full ? '未启用全量存档'
    : data.ready ? '已就绪' : '未就绪'
  const ready = !storage.isError && data?.full && data.ready
  const checkAgain = storage.isError || !data?.full || !data.ready
  const message = storage.isError ? storage.error.message : data?.message
  const historicalShared = runId !== undefined && data?.tableName === 'TSS_BCOMP_FULL_RECORD_NEW'

  return <div className="full-storage-status">
    <div className="full-storage-details" role="status">
      {!storage.isError && data?.tableName && <>
        <code className="mono">{data.tableName}</code>
        {historicalShared && <span className="storage-checking">历史共享表</span>}
      </>}
      <span className={storage.isFetching ? 'storage-checking' : ready ? 'storage-ready' : 'storage-unready'}>{status}</span>
    </div>
    {checkAgain && <button type="button" className="text-button" disabled={storage.isFetching} onClick={() => void storage.refetch()}>重查状态</button>}
    {!storage.isFetching && message && <small className="storage-message">{message}</small>}
  </div>
}
