import type { QueryClient } from '@tanstack/react-query'
import { api, query } from '../api/client'
import type { CurrentDifferenceView, DailyResult } from '../api/types'

export function currentDifferenceSummary(view: CurrentDifferenceView | null | undefined, runId: string) {
  if (view?.state !== 'READY' || view.runId !== runId || !view.summary?.filterId || view.summary.archiveRunId !== runId) return undefined
  return view.summary
}

export function loadOriginalDifferences(runId: string, signal: AbortSignal) {
  return api<CurrentDifferenceView>(query(`/api/full-archives/${encodeURIComponent(runId)}/current`, { original: 'true' }), { signal })
}

export function currentDifferenceMessage(item: DailyResult) {
  return item.current?.message || (item.detailsExpired === '1' ? '全量明细已按保留期限清理' : '当前差异统计不可用')
}

export async function refreshCurrentDifferences(client: QueryClient) {
  const queries = ['daily-results', 'daily-result', 'full-archives', 'full-archive'].map(key => ({ queryKey: [key] }))
  await Promise.all(queries.map(query => client.cancelQueries(query)))
  await Promise.all(queries.map(query => client.invalidateQueries(query)))
}
