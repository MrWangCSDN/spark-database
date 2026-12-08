import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { http, HttpResponse } from 'msw'
import { afterAll, beforeAll, expect, it } from 'vitest'
import type { CurrentDifferenceView, DailyResult, DailySamples, FilterSummary, RecordQueryRequest, RecordQueryResult } from '../api/types'
import { server } from '../test/server'
import { DailyResultDetailPage } from './DailyResultDetailPage'
import { FullArchiveDetailPage } from './FullArchiveDetailPage'

const runId = 'background-refresh-run'
const identity = '34/20261130'
const archivePath = `/api/full-archives/${runId}`
const querySql = 'SELECT id, amount, extra_note FROM account WHERE id = ?'
const summary: FilterSummary = {
  filterId: 'current-filter', archiveRunId: runId, state: 'COMPLETE',
  createdAt: '20261201132000', completedAt: '20261201132001',
  originalOnlyOriginCount: 1, originalOnlyDestinationCount: 1, originalDifferentCount: 2,
  remainingOnlyOriginCount: 1, remainingOnlyDestinationCount: 1, remainingDifferentCount: 2,
  hitRowCount: 0, excludedRowCount: 0, fieldCounts: { amount: 2 }, rules: [], ruleHits: []
}
const current: CurrentDifferenceView = {
  state: 'READY', runId, tableName: 'TSS_BCOMP_FD_34', ignoreSqlAllowed: true,
  revision: 'current-revision', summary
}
const original: CurrentDifferenceView = {
  ...current, revision: 'original-revision', summary: { ...summary, filterId: 'original-filter' }
}
const result: DailyResult = {
  bcompIndex: 34, resultDate: '20261130', runId, taskBusiDate: '20261201', taskBatch: 'batch-A', timeNode: 'D',
  configurationName: 'balances', configurationDisplayName: '账户余额', configurationModule: 'CORE',
  reviserName: null, reviserUsername: null, sourceTableName: 'account',
  originDatabaseId: 1, originDatabaseName: 'SIT', destinationDatabaseId: 2, destinationDatabaseName: 'UAT',
  originCount: 6, destinationCount: 6, matchedCount: 3, onlyOriginCount: 1, onlyDestinationCount: 1,
  differentCount: 2, detailLimit: -1, originSamples: 1, destinationSamples: 1, differentSamples: 2,
  publishedAt: '20261201131000', detailsExpired: '0', current
}
const samples: DailySamples = {
  summary: result, page: 0, size: 100, total: 2,
  items: [{
    businessKey: '["account-17"]', sampleNo: 17,
    detail: {
      keys: [{ name: 'id', value: 'account-17', originRawValue: 'account-17', destinationRawValue: 'account-17' }],
      rawKeysAvailable: true, truncated: false,
      fields: [{ name: 'amount', label: '金额', originValue: '100.00', destinationValue: '101.00' }]
    }
  }]
}

function deferred() {
  let resolve = () => {}
  const promise = new Promise<void>(done => { resolve = done })
  return { promise, resolve }
}

// JSDOM does not implement these native methods. Reflect the browser's open state
// so the real dialog and its child components participate in visibility checks.
const dialogMethods = ['showModal', 'close'] as const
const dialogDescriptors = dialogMethods.map(name => Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, name))
beforeAll(() => {
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {
    configurable: true, value(this: HTMLDialogElement) { this.setAttribute('open', '') }
  })
  Object.defineProperty(HTMLDialogElement.prototype, 'close', {
    configurable: true, value(this: HTMLDialogElement) { this.removeAttribute('open') }
  })
})
afterAll(() => {
  dialogMethods.forEach((name, index) => {
    const descriptor = dialogDescriptors[index]
    if (descriptor) Object.defineProperty(HTMLDialogElement.prototype, name, descriptor)
    else Reflect.deleteProperty(HTMLDialogElement.prototype, name)
  })
})

it.each([
  { page: 'daily', mode: 'current' },
  { page: 'daily', mode: 'original' },
  { page: 'archive', mode: 'current' },
  { page: 'archive', mode: 'original' }
] as const)('keeps the $page $mode detail grid and open record query while its projection refreshes', async ({ page, mode }) => {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false }, mutations: { retry: false } } })
  const started = deferred(), response = deferred()
  let holdingRefresh = false
  const refreshPath = mode === 'original' ? `${archivePath}/current`
    : page === 'daily' ? `/api/results/${identity}` : archivePath
  const queryKey = mode === 'original' ? ['archive-original', runId]
    : page === 'daily' ? ['daily-result', identity] : ['full-archive', runId]
  const reply = async (path: string, body: DailyResult | CurrentDifferenceView) => {
    if (holdingRefresh && path === refreshPath) {
      started.resolve()
      await response.promise
    }
    return HttpResponse.json(body)
  }
  const queryContext = { available: true, keys: [{ name: 'id' }], originSql: 'SELECT id, amount FROM account', destinationSql: 'SELECT id, amount FROM account_copy' }
  const recordQuery = async ({ request }: { request: Request }) => {
    const selected = await request.json() as RecordQueryRequest
    const data: RecordQueryResult = {
      queriedAt: '2026-12-01T05:30:00Z', allFields: selected.allFields,
      sides: (['origin', 'destination'] as const).map(side => ({
        side, databaseId: side === 'origin' ? 1 : 2, databaseName: side === 'origin' ? 'SIT' : 'UAT',
        sql: querySql, parameters: [{ type: 'VARCHAR', value: 'account-17' }],
        columns: [{ name: 'id', type: 'VARCHAR' }, ...(selected.allFields ? [{ name: 'extra_note', type: 'VARCHAR' }] : [])],
        rows: [['account-17', ...(selected.allFields ? ['extra-field-value'] : [])]], hasMore: false, truncated: false
      }))
    }
    return HttpResponse.json(data)
  }
  server.use(
    http.get(`/api/results/${identity}`, () => reply(`/api/results/${identity}`, result)),
    http.get(archivePath, () => reply(archivePath, result)),
    http.get(`${archivePath}/current`, () => reply(`${archivePath}/current`, original)),
    http.get(`${archivePath}/filters`, () => HttpResponse.json({ items: [], page: 0, size: 20, total: 0 })),
    http.get(`${archivePath}/storage`, () => HttpResponse.json({ full: true, tableName: 'TSS_BCOMP_FD_34', ready: true, message: null })),
    ...[`/api/results/${identity}`, archivePath].flatMap(base => [
      http.get(`${base}/query-context`, () => HttpResponse.json(queryContext)),
      http.get(`${base}/field-patterns`, () => HttpResponse.json([{ patternId: 'amount-pattern', fields: ['amount'], differentCount: 2, sampleCount: 2, collapsedPatternCount: 1 }])),
      http.get(`${base}/differences`, () => HttpResponse.json(samples)),
      http.post(`${base}/record-query`, recordQuery)
    ])
  )
  const path = page === 'daily' ? `/results/${identity}${mode === 'original' ? '?mode=original' : ''}`
    : `/full-archives/${runId}${mode === 'original' ? '?filterId=original' : ''}`
  const view = render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[path]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
    <Routes>
      <Route path="/results/:index/:date" element={<DailyResultDetailPage />} />
      <Route path="/full-archives/:runId" element={<FullArchiveDetailPage />} />
    </Routes>
  </MemoryRouter></QueryClientProvider>)
  let refresh: Promise<void> | undefined
  try {
    const user = userEvent.setup()
    await user.click(await screen.findByRole('tab', { name: /主键相同、字段不同/ }))
    const grid = await screen.findByRole('region', { name: '差异明细宽表' })
    await user.click(within(grid).getByRole('button', { name: 'DB 查询' }))
    const dialog = await screen.findByRole('dialog', { name: 'DB 查询' })
    const allFields = within(dialog).getByRole('checkbox', { name: '主表全部物理字段' })
    await waitFor(() => expect(allFields).toBeEnabled())
    await user.click(allFields)
    await within(dialog).findAllByRole('cell', { name: 'extra-field-value' })
    const expandedSql = within(dialog).getAllByRole('button', { name: '展开查询 SQL' })[0]
    await user.click(expandedSql)
    await waitFor(() => expect(client.isFetching()).toBe(0))
    grid.scrollLeft = 180
    grid.scrollTop = 72

    const expectReadingState = () => {
      expect(screen.getByRole('region', { name: '差异明细宽表' })).toBe(grid)
      expect(grid).toBeVisible()
      expect(grid.scrollLeft).toBe(180)
      expect(grid.scrollTop).toBe(72)
      expect(screen.getByRole('dialog', { name: 'DB 查询' })).toBe(dialog)
      expect(dialog).toBeVisible()
      expect(allFields).toBeChecked()
      expect(expandedSql).toHaveAttribute('aria-expanded', 'true')
      expect(within(dialog).getByRole('button', { name: '收起查询 SQL' })).toBe(expandedSql)
    }
    expectReadingState()
    holdingRefresh = true
    await act(async () => {
      refresh = client.refetchQueries({ queryKey, exact: true })
      await started.promise
      // Query observers notify React on the next task while the network is held.
      await new Promise(resolve => setTimeout(resolve, 0))
    })
    expect(client.getQueryState(queryKey)?.fetchStatus).toBe('fetching')
    expectReadingState()

    await act(async () => { response.resolve(); await refresh })
    expect(client.getQueryState(queryKey)?.fetchStatus).toBe('idle')
    expectReadingState()
  } finally {
    await act(async () => { response.resolve(); await refresh })
    view.unmount()
    client.clear()
  }
})

it('paginates the archive with the last difference number and starts a new cursor for excluded rows', async () => {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const requests: string[] = []
  const projection = { ...current, summary: { ...summary,
    rules: [{ ruleId: 'r1', name: '金额', action: 'ROW', conditionSql: 'difference_type = 4', fields: [] }],
    originalDifferentCount: 450, remainingDifferentCount: 225 } }
  server.use(
    http.get(archivePath, () => HttpResponse.json({ ...result, current: projection })),
    http.get(`${archivePath}/filters`, () => HttpResponse.json({ items: [], page: 0, size: 20, total: 0 })),
    http.get(`${archivePath}/storage`, () => HttpResponse.json({ full: true, tableName: 'TSS_BCOMP_FD_34', ready: true })),
    http.get(`${archivePath}/query-context`, () => HttpResponse.json({ available: true, keys: [{ name: 'id' }] })),
    http.get(`${archivePath}/field-patterns`, () => HttpResponse.json([])),
    http.get(`${archivePath}/differences`, ({ request }) => {
      const params = new URL(request.url).searchParams
      const page = Number(params.get('page')), view = params.get('view')
      requests.push(`${view}/${page}/${params.get('afterDiffNo')}`)
      const ids = view === 'remaining' ? [340, 1170, 1300] : [900, 3200, 3600]
      return HttpResponse.json({ ...samples, page, total: 225,
        items: [{ ...samples.items[0], sampleNo: ids[page], detail: { ...samples.items[0].detail,
          fields: [{ name: 'amount', originValue: `${view}-${page}`, destinationValue: '100' }] } }] })
    })
  )
  render(<QueryClientProvider client={client}><MemoryRouter initialEntries={['/full-archives/' + runId]}>
    <Routes><Route path="/full-archives/:runId" element={<FullArchiveDetailPage />} /></Routes>
  </MemoryRouter></QueryClientProvider>)
  const user = userEvent.setup()
  await screen.findByText('remaining-0')
  await user.click(screen.getByRole('button', { name: '下一页' }))
  await screen.findByText('remaining-1')
  await user.click(screen.getByRole('button', { name: '已排除' }))
  await screen.findByText('excluded-0')
  await user.click(screen.getByRole('button', { name: '下一页' }))
  await screen.findByText('excluded-1')
  expect(requests).toEqual(['remaining/0/null', 'remaining/1/340', 'excluded/0/null', 'excluded/1/900'])
})
