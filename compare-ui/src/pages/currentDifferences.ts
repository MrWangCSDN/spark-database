import { useQuery, type QueryClient } from '@tanstack/react-query'
import { api, query } from '../api/client'
import type { CurrentDifferenceView, DailyResult } from '../api/types'

export function currentDifferenceSummary(view: CurrentDifferenceView | null | undefined, runId: string) {
  if (view?.state !== 'READY' || view.runId !== runId || !view.summary?.filterId || view.summary.archiveRunId !== runId) return undefined
  return view.summary
}

export function loadOriginalDifferences(runId: string, signal: AbortSignal) {
  return api<CurrentDifferenceView>(query(`/api/full-archives/${encodeURIComponent(runId)}/current`, { original: 'true' }), { signal })
}

// A list can contain 20 full archives. Limit concurrent rule computations across visible rows.
const activeReads = new Set<Promise<void>>()
async function loadDailyCurrentDifferences(runId: string, signal: AbortSignal) {
  while (activeReads.size >= 2 && !signal.aborted) await Promise.race(activeReads)
  if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
  const request = api<CurrentDifferenceView>(`/api/full-archives/${encodeURIComponent(runId)}/current`, { signal })
  const settled = request.then(() => {}, () => {})
  activeReads.add(settled)
  try {
    return await request
  } finally {
    activeReads.delete(settled)
  }
}

export function useDailyCurrentDifferences(runId: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['daily-current', runId],
    queryFn: ({ signal }) => loadDailyCurrentDifferences(runId!, signal),
    enabled: !!runId && enabled,
    staleTime: 15000,
    retry: false,
    refetchOnWindowFocus: false,
    refetchInterval: query => query.state.status === 'success' && query.state.data?.state === 'READY' ? 15000 : false
  })
}

export function currentDifferenceMessage(item: DailyResult) {
  return item.current?.message || (item.detailsExpired === '1' ? '全量明细已按保留期限清理' : '当前差异统计不可用')
}

export async function refreshCurrentDifferences(client: QueryClient) {
  const queries = ['daily-results', 'daily-result', 'full-archives', 'full-archive'].map(key => ({ queryKey: [key] }))
  const statistics = { queryKey: ['daily-current'] }
  await Promise.all([...queries, statistics].map(query => client.cancelQueries(query)))
  await Promise.all([
    client.resetQueries(statistics),
    ...queries.map(query => client.invalidateQueries(query))
  ])
}
