import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { http, HttpResponse } from 'msw'
import { act, screen, waitFor, within } from '@testing-library/react'
import { QueryClient } from '@tanstack/react-query'
import userEvent from '@testing-library/user-event'
import { renderPage } from '../test/render'
import { server } from '../test/server'
import { DailyResultsPage } from './DailyResultsPage'

const emptyResults = {
  results: { items: [], total: 0, page: 0, size: 20 },
  connections: []
}

it('shows only invalid rules for the displayed daily run and retains the remaining counts', async () => {
  const group = { originDatabaseId: 1, originDatabaseName: 'SIT', destinationDatabaseId: 2, destinationDatabaseName: 'UAT', objectCount: 1 }
  const summary = { filterId: 'with-skips', archiveRunId: 'latest', remainingOnlyOriginCount: 2, remainingOnlyDestinationCount: 3,
    remainingDifferentCount: 4, rules: [
      { ruleId: 'obsolete', name: '历史余额', invalidReason: '条件字段 a.old_balance 不存在' },
      { ruleId: 'still-valid', name: '币种筛选' }
    ], ruleHits: [{ ruleId: 'still-valid', matchedRows: 0 }] }
  const row = { ...group, bcompIndex: 34, configurationName: '余额', runId: 'latest', detailLimit: -1, originCount: 100, destinationCount: 110,
    current: { state: 'READY', runId: 'latest', summary } }
  server.use(http.get('/api/results', () => HttpResponse.json({ results: { ...emptyResults.results, items: [row], total: 1 }, connections: [group] })))
  renderPage(<DailyResultsPage />, '/results?date=20261215')
  const button = await screen.findByRole('button', { name: '规则失效 1 条' })
  expect(screen.getByText('4')).toBeVisible()
  await userEvent.hover(button)
  const tip = screen.getByRole('tooltip')
  expect(tip).toHaveTextContent('历史余额')
  expect(tip).toHaveTextContent('a.old_balance')
  expect(tip).not.toHaveTextContent('币种筛选')
  await userEvent.unhover(button)
  expect(screen.queryByRole('tooltip')).not.toBeInTheDocument()
})

it('loads current differences per run while ordinary rows, ready counts and detail links stay visible', async () => {
  const group = { originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', objectCount: 4 }
  const rows = ['slow', 'fast', 'ordinary', 'queued'].map((runId, index) => ({
    ...group, bcompIndex: index + 1, configurationName: runId, runId, detailLimit: index === 2 ? 100 : -1,
    originCount: 170, destinationCount: 180, onlyOriginCount: 40, onlyDestinationCount: 41, differentCount: 42,
    current: index === 2 ? null : { state: 'DEFERRED', runId }
  }))
  const list = { results: { items: rows, total: rows.length, page: 0, size: 20 }, connections: [group] }
  const ready = (runId: string) => ({ state: 'READY', runId, ignoreSqlAllowed: true,
    summary: { filterId: 'filter-' + runId, archiveRunId: runId, remainingOnlyOriginCount: 2,
      remainingOnlyDestinationCount: 3, remainingDifferentCount: 4, remainingDuplicateCount: 5 } })
  let releaseSlow!: () => void, releaseFast!: () => void, releaseHeader!: () => void
  const slow = new Promise<void>(resolve => { releaseSlow = resolve })
  const fast = new Promise<void>(resolve => { releaseFast = resolve })
  const header = new Promise<void>(resolve => { releaseHeader = resolve })
  let slowCalls = 0, fastCalls = 0, queuedCalls = 0, listCalls = 0
  server.use(
    http.get('/api/results', async ({ request }) => {
      expect(new URL(request.url).searchParams.get('summaryOnly')).toBe('true')
      if (++listCalls > 1) await header
      return HttpResponse.json(list)
    }),
    http.get('/api/full-archives/fast/current', async () => { fastCalls++; await fast; return HttpResponse.json(ready('fast')) }),
    http.get('/api/full-archives/queued/current', () => { queuedCalls++; return HttpResponse.json(ready('queued')) }),
    http.get('/api/full-archives/slow/current', async () => {
      if (++slowCalls === 1) {
        await slow
        return HttpResponse.json({ state: 'FAILED', runId: 'slow', message: '当前规则统计超时' })
      }
      if (slowCalls > 2) return HttpResponse.json({ code: 'ARCHIVE_EXPIRED', message: '存档已过期' }, { status: 410 })
      return HttpResponse.json(ready('slow'))
    })
  )
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const page = renderPage(<DailyResultsPage />, '/results?date=20260920', client)
  const getRow = (name: string) => within(screen.getByText(name).closest('tr')!)
  try {
    await screen.findByText('ordinary')
    expect(getRow('ordinary').getByText('42')).toBeVisible()
    expect(getRow('slow').getByText('170')).toBeVisible()
    expect(getRow('slow').getByRole('link', { name: '查看明细' })).toHaveAttribute('href', '/results/1/20260920')
    expect(getRow('slow').getByText('正在读取差异统计')).toBeVisible()
    expect(getRow('slow').queryByText('42')).not.toBeInTheDocument()
    await waitFor(() => expect([fastCalls, slowCalls]).toEqual([1, 1]))
    expect(queuedCalls).toBe(0)
    expect(getRow('queued').getByText('正在读取差异统计')).toBeVisible()
    releaseFast()
    expect(await getRow('fast').findByText('4')).toBeVisible()
    expect(await getRow('queued').findByText('4')).toBeVisible()
    act(() => { void client.invalidateQueries({ queryKey: ['daily-results'] }) })
    await waitFor(() => expect(listCalls).toBe(2))
    expect(getRow('fast').getByText('4')).toBeVisible()
    releaseSlow()
    expect(await getRow('slow').findByText('当前规则统计超时')).toBeVisible()
    expect(getRow('fast').getByText('4')).toBeVisible()
    await userEvent.click(getRow('slow').getByRole('button', { name: '重试统计' }))
    expect(await getRow('slow').findByText('4')).toBeVisible()
    expect(slowCalls).toBe(2)
    expect(fastCalls).toBe(1)
    expect(listCalls).toBe(2)
    await act(() => client.invalidateQueries({ queryKey: ['daily-current', 'slow'] }))
    expect(await getRow('slow').findByText('存档已过期')).toBeVisible()
    expect(getRow('slow').queryByText('4')).not.toBeInTheDocument()
    expect(getRow('fast').getByText('4')).toBeVisible()
  } finally {
    releaseHeader()
    releaseFast()
    releaseSlow()
    page.unmount()
    client.clear()
  }
})

describe('DailyResultsPage export', () => {
  const createObjectURL = vi.fn(() => 'blob:daily-result')
  const revokeObjectURL = vi.fn()
  let clickedDownload = ''
  let clickedHref = ''

  beforeEach(() => {
    createObjectURL.mockClear()
    revokeObjectURL.mockClear()
    clickedDownload = ''
    clickedHref = ''
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL, revokeObjectURL }))
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clickedDownload = this.download
      clickedHref = this.href
    })
    server.use(http.get('/api/results', () => HttpResponse.json(emptyResults)))
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('downloads the currently queried date using the response filename', async () => {
    let requestedDate = ''
    let requestedMode = ''
    server.use(http.get('/api/results/export', ({ request }) => {
      expect(new URL(request.url).searchParams.has('includeDuplicateSamples')).toBe(false)
      requestedDate = new URL(request.url).searchParams.get('date') ?? ''
      requestedMode = new URL(request.url).searchParams.get('mode') ?? ''
      return new HttpResponse(new Uint8Array([0x50, 0x4b, 0x03, 0x04]), {
        headers: {
          'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
          'Content-Disposition': "attachment; filename=\"daily-results.xlsx\"; filename*=UTF-8''%E6%AF%8F%E6%97%A5%E6%A0%B8%E5%AF%B9%E7%BB%93%E6%9E%9C-20260920.xlsx"
        }
      })
    }))
    const user = userEvent.setup()
    renderPage(<DailyResultsPage />, '/results?date=20260920')

    await user.clear(screen.getByLabelText('核对业务日期'))
    await user.type(screen.getByLabelText('核对业务日期'), '20261001')
    await user.click(screen.getByRole('button', { name: '导出报表' }))

    await waitFor(() => expect(clickedDownload).toBe('每日核对结果-20260920.xlsx'))
    expect(requestedDate).toBe('20260920')
    expect(requestedMode).toBe('current')
    expect(clickedHref).toContain('blob:daily-result')
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:daily-result')
  })

  it('uses the explicit original mode for the original workbook', async () => {
    let requestedMode: string | null = null
    server.use(http.get('/api/results/export', ({ request }) => {
      expect(new URL(request.url).searchParams.get('includeDuplicateSamples')).toBe('true')
      requestedMode = new URL(request.url).searchParams.get('mode')
      return new HttpResponse(new Uint8Array([0x50, 0x4b, 0x03, 0x04]))
    }))
    renderPage(<DailyResultsPage />, '/results?date=20260920')
    await userEvent.click(screen.getByRole('checkbox', { name: '附带重复键样本' }))
    await userEvent.click(screen.getByRole('button', { name: '导出原始报表' }))
    await waitFor(() => expect(clickedDownload).toBe('每日核对结果-20260920.xlsx'))
    expect(requestedMode).toBe('original')
  })

  it('uses remaining FULL counts and shows an explicit failure in place of stale raw counts', async () => {
    const item = {
      bcompIndex: 34, runId: 'run-34', configurationName: '余额配置', configurationModule: 'dept',
      originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat',
      originCount: 44, destinationCount: 47, onlyOriginCount: 41, onlyDestinationCount: 42, differentCount: 43, detailLimit: -1
    }
    server.use(http.get('/api/results', () => HttpResponse.json({
      results: { page: 0, size: 20, total: 2, items: [
        { ...item, current: { state: 'READY', runId: 'run-34', revision: 'active', ignoreSqlAllowed: true,
          summary: { filterId: 'active-34', archiveRunId: 'run-34', remainingOnlyOriginCount: 1, remainingOnlyDestinationCount: 2, remainingDifferentCount: 3 } } },
        { ...item, bcompIndex: 35, configurationName: '余额核对失败', runId: 'run-35',
          current: { state: 'FAILED', runId: 'run-35', ignoreSqlAllowed: true, message: '当前规则无法求值' } }
      ] },
      connections: [{ originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', objectCount: 2 }]
    })))
    renderPage(<DailyResultsPage />, '/results?date=20260920')
    const current = (await screen.findByText('余额配置')).closest('tr')!
    const failed = (await screen.findByText('余额核对失败')).closest('tr')!
    const differenceCells = (row: HTMLTableRowElement) => [...row.cells].slice(8, 11).map(cell => cell.textContent)
    expect(differenceCells(current)).toEqual(['1', '2', '3'])
    expect(differenceCells(failed)).toEqual(['—', '—', '—'])
    expect(failed).toHaveTextContent('当前规则无法求值')
  })

  it('shows reviser beside object and sends three fuzzy filters', async () => {
    let requested = new URLSearchParams()
    server.use(http.get('/api/results', ({ request }) => {
      requested = new URL(request.url).searchParams
      return HttpResponse.json({
        results: { page: 0, size: 20, total: 1, items: [{
          bcompIndex: 1, resultDate: '20260920', configurationName: 'acct', configurationModule: 'dept',
          reviserName: '王山河', reviserUsername: 'c-wangsh8', originDatabaseId: 1, originDatabaseName: 'sit',
          destinationDatabaseId: 2, destinationDatabaseName: 'uat', originCount: 1, destinationCount: 1,
          onlyOriginCount: 0, onlyDestinationCount: 0, differentCount: 0
        }] },
        connections: [{ originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', objectCount: 1 }]
      })
    }))
    const user = userEvent.setup()
    renderPage(<DailyResultsPage />, '/results?date=20260920')
    expect(await screen.findByText('王山河(c-wangsh8)')).toBeInTheDocument()
    const headings = screen.getAllByRole('columnheader').map(node => node.textContent)
    expect(headings.indexOf('负责人')).toBe(headings.indexOf('表 / 核对对象') + 1)
    await user.type(screen.getByLabelText('领域'), '存款')
    await user.type(screen.getByLabelText('表 / 核对对象'), 'acc')
    await user.type(screen.getByLabelText('负责人'), 'wang')
    await user.click(screen.getByRole('button', { name: '查询结果' }))
    await waitFor(() => expect(requested.get('reviser')).toBe('wang'))
    expect(requested.get('domain')).toBe('存款')
    expect(requested.get('configurationName')).toBe('acc')
  })

  it('shows a placeholder for historical results without reviser data', async () => {
    server.use(http.get('/api/results', () => HttpResponse.json({
      results: { page: 0, size: 20, total: 1, items: [{
        bcompIndex: 1, configurationName: '旧结果', configurationModule: 'dept', reviserName: null, reviserUsername: null,
        originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat',
        originCount: 0, destinationCount: 0, onlyOriginCount: 0, onlyDestinationCount: 0, differentCount: 0
      }] },
      connections: [{ originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', objectCount: 1 }]
    })))
    renderPage(<DailyResultsPage />, '/results?date=20260920')
    const row = await screen.findByText('旧结果')
    expect(row.closest('tr')).toHaveTextContent('—')
  })

  it('shows the server error and never saves an error response as xlsx', async () => {
    server.use(http.get('/api/results/export', () => HttpResponse.json({
      code: 'RESULT_NOT_FOUND',
      message: '该日期没有可导出的核对结果'
    }, { status: 404 })))
    const user = userEvent.setup()
    renderPage(<DailyResultsPage />, '/results?date=20260920')

    await user.click(screen.getByRole('button', { name: '导出报表' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('该日期没有可导出的核对结果')
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(clickedDownload).toBe('')
  })

  it('showsRerunMessageWithoutDownloadingJsonWhenFieldCountsAreUnavailable', async () => {
    server.use(http.get('/api/results/export', () => HttpResponse.json({
      code: 'FIELD_COUNTS_UNAVAILABLE', message: '部分表缺少完整字段统计，请重新核对后导出。', traceId: 'export-test'
    }, { status: 409 })))
    renderPage(<DailyResultsPage />, '/results?date=20260920')
    await userEvent.setup().click(screen.getByRole('button', { name: '导出报表' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('请重新核对后导出')
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(clickedDownload).toBe('')
    expect(screen.getByRole('button', { name: '导出报表' })).toBeEnabled()
  })

  it('disables repeated export clicks while the download is pending', async () => {
    let release!: () => void
    const pending = new Promise<void>(resolve => { release = resolve })
    let requestCount = 0
    server.use(http.get('/api/results/export', async () => {
      requestCount += 1
      await pending
      return new HttpResponse(new Uint8Array([0x50, 0x4b]), {
        headers: { 'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' }
      })
    }))
    const user = userEvent.setup()
    renderPage(<DailyResultsPage />, '/results?date=20260920')

    const button = screen.getByRole('button', { name: '导出报表' })
    await user.click(button)

    expect(screen.getByRole('button', { name: '正在导出…' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: '正在导出…' }))
    expect(requestCount).toBe(1)
    release()
    await waitFor(() => expect(screen.getByRole('button', { name: '导出报表' })).toBeEnabled())
  })
})

it('shows the saved source, display name and scope without hiding the fixed code', async () => {
  server.use(http.get('/api/results', () => HttpResponse.json({
    results: { page: 0, size: 20, total: 1, items: [{
      bcompIndex: 2, configurationName: 'a_1', sourceTableName: 'a', configurationDisplayName: '配置乙', configurationScope: 'b=2',
      originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat',
      originCount: 2, destinationCount: 2, onlyOriginCount: 0, onlyDestinationCount: 0, differentCount: 1
    }] }, connections: [{ originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', objectCount: 1 }]
  })))
  renderPage(<DailyResultsPage />, '/results?date=20261126')
  expect(await screen.findByText('配置乙')).toBeVisible()
  expect(screen.getByText('a_1')).toBeVisible()
  expect(screen.getByText('b=2')).toBeVisible()
})
