import { QueryClient, QueryObserver } from '@tanstack/react-query'
import { expect, it } from 'vitest'
import { refreshCurrentDifferences } from './currentDifferences'

it.each(['daily-results', 'daily-result', 'daily-current', 'full-archives', 'full-archive'])(
  'refreshes a first %s read that was already in flight when a rule changed',
  async key => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const queryKey = [key, 'first-read']
    let resolveOld: (revision: string) => void = () => {}
    const oldResponse = new Promise<string>(resolve => { resolveOld = resolve })
    const requests: AbortSignal[] = []
    const observer = new QueryObserver(client, {
      queryKey,
      queryFn: ({ signal }) => {
        requests.push(signal)
        return requests.length === 1 ? oldResponse : Promise.resolve('new-revision')
      }
    })
    const unsubscribe = observer.subscribe(() => {})

    try {
      expect(requests).toHaveLength(1)
      expect(client.getQueryData(queryKey)).toBeUndefined()

      const refreshing = refreshCurrentDifferences(client)
      resolveOld('obsolete-revision')
      await refreshing

      expect(client.getQueryData(queryKey)).toBe('new-revision')
      expect(requests[0].aborted).toBe(true)
      expect(requests).toHaveLength(2)
    } finally {
      unsubscribe()
      client.clear()
    }
  }
)
