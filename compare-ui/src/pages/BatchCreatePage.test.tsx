import { QueryClient } from '@tanstack/react-query'
import { http, HttpResponse } from 'msw'
import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Route, Routes, useLocation } from 'react-router-dom'
import type { BatchPreviewItem, BatchRequest, TaskDatabaseContext } from '../api/types'
import { renderPage } from '../test/render'
import { batch, batchDatabaseContext as databaseContext, server } from '../test/server'
import { BatchCreatePage } from './BatchCreatePage'

const ready: BatchPreviewItem = { bcompIndex: 8, configurationName: '客户余额核对', module: 'CORE', timeNode: 'D', verifyBusinessDate: '20260922', ready: true, issueCode: null, issueMessage: null, configurationChanged: false }
const sourcePicker = '原侧数据库连接'
const targetPicker = '目标侧数据库连接'
const database = (databaseId: number, databaseName: string | null) => ({ databaseId, databaseName, url: 'jdbc:postgresql://fixture.invalid/core?currentSchema=business', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true })
const firstTwoDatabases = [database(1, '核心旧库'), database(2, '核心新库')]
const threeDatabases = [...firstTwoDatabases, database(3, '测试库')]
const databasePage = (items: typeof firstTwoDatabases) => ({ items, page: 0, size: 100, total: items.length })
function preview(items: BatchPreviewItem[] = [ready], context: TaskDatabaseContext | null = databaseContext) { return { fingerprint: 'preview-1', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', totalCount: items.length, readyCount: items.filter(item => item.ready).length, blockedCount: items.filter(item => !item.ready).length, changedCount: items.filter(item => item.configurationChanged).length, items, databaseContext: context } }
function Destination() { return <div data-testid="destination">{useLocation().pathname}</div> }
function renderCreate(route: Parameters<typeof renderPage>[1] = '/batches/new', client?: QueryClient) {
  return renderPage(<Routes><Route path="/batches/new" element={<BatchCreatePage />} /><Route path="/batches/:batchId" element={<Destination />} /></Routes>, route, client)
}

async function readyPicker(label: string) {
  const picker = await screen.findByRole('combobox', { name: label })
  await waitFor(() => expect(picker).toBeEnabled())
  return picker
}

async function choose(user: ReturnType<typeof userEvent.setup>, label: string, search: string, option: string) {
  const picker = await readyPicker(label)
  await user.click(picker)
  await user.type(picker, search)
  await user.click(await screen.findByRole('option', { name: option }))
}

async function chooseConnections(user: ReturnType<typeof userEvent.setup>) {
  await choose(user, sourcePicker, '核心旧', '#1 核心旧库')
  await choose(user, targetPicker, '核心新', '#2 核心新库')
}

beforeEach(() => {
  server.use(http.get('/api/databases', () => HttpResponse.json(databasePage(threeDatabases))))
})

test.each(['ALL', 'SELECTED'] as const)('uses each configuration’s connections for %s when two connections are available', async scope => {
  const requests: BatchRequest[] = []
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(firstTwoDatabases))),
    http.post('/api/batches/preview', async ({ request }) => {
      requests.push(await request.json() as BatchRequest)
      return HttpResponse.json(preview())
    }),
    http.post('/api/batches', async ({ request }) => {
      requests.push(await request.json() as BatchRequest)
      return HttpResponse.json(batch)
    })
  )
  const user = userEvent.setup()
  renderCreate(scope === 'ALL' ? '/batches/new' : { pathname: '/batches/new', search: '?scope=SELECTED', state: { configurationIds: [108, 8, 108] } })
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  expect(screen.queryByRole('combobox', { name: sourcePicker })).not.toBeInTheDocument()
  expect(screen.queryByRole('combobox', { name: targetPicker })).not.toBeInTheDocument()
  expect(screen.getByText(/沿用各核对配置原有的两侧连接/)).toBeVisible()
  await user.click(previewButton)
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  await screen.findByTestId('destination')
  expect(requests[0]).toMatchObject({ scope, useConfigurationDatabases: true })
  if (scope === 'SELECTED') expect(requests[0].configurationIds).toEqual([8, 108])
  expect(requests[0]).not.toHaveProperty('originDatabaseId')
  expect(requests[0]).not.toHaveProperty('destinationDatabaseId')
  expect(requests[1]).toEqual({ ...requests[0], requestId: expect.any(String), previewFingerprint: 'preview-1' })
})

test('shows the same connection on both sides for a configuration when only one connection is available', async () => {
  const sameConnection = { ...databaseContext, destinationDatabaseId: 1, destinationDatabaseName: '核心旧库' }
  const item = { ...ready, databaseContext: sameConnection }
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(firstTwoDatabases.slice(0, 1)))),
    http.post('/api/batches/preview', () => HttpResponse.json(preview([item], sameConnection)))
  )
  const user = userEvent.setup(); renderCreate()
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  expect(screen.queryAllByRole('combobox')).toHaveLength(0)
  await user.click(previewButton)
  const row = await screen.findByRole('row', { name: /客户余额核对/ })
  expect(row).toHaveTextContent('原侧 #1 核心旧库 → 目标侧 #1 核心旧库')
})

test('shows each automatic preview item’s direction when they differ', async () => {
  const reverse = { originDatabaseId: 2, originDatabaseName: '核心新库', destinationDatabaseId: 1, destinationDatabaseName: '核心旧库' }
  const sameConnection = { ...databaseContext, destinationDatabaseId: 1, destinationDatabaseName: '核心旧库' }
  const items = [
    { ...ready, databaseContext },
    { ...ready, bcompIndex: 9, configurationName: '反向对账', databaseContext: reverse },
    { ...ready, bcompIndex: 10, configurationName: '同库对账', databaseContext: sameConnection }
  ]
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(firstTwoDatabases))),
    http.post('/api/batches/preview', () => HttpResponse.json(preview(items, null)))
  )
  const user = userEvent.setup(); renderCreate()
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  await user.click(previewButton)
  const result = within(await screen.findByRole('region', { name: '预检结果' }))
  expect(result.getByRole('row', { name: /客户余额核对/ })).toHaveTextContent('原侧 #1 核心旧库 → 目标侧 #2 核心新库')
  expect(result.getByRole('row', { name: /反向对账/ })).toHaveTextContent('原侧 #2 核心新库 → 目标侧 #1 核心旧库')
  expect(result.getByRole('row', { name: /同库对账/ })).toHaveTextContent('原侧 #1 核心旧库 → 目标侧 #1 核心旧库')
  expect(result.queryByText(/历史连接未完整记录/)).not.toBeInTheDocument()
})

test('waits for a fresh inventory when two cached connections have grown to three', async () => {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } })
  client.setQueryData(['databases', 'options'], firstTwoDatabases)
  let finish!: () => void
  const previews: BatchRequest[] = []
  server.use(
    http.get('/api/databases', async () => {
      await new Promise<void>(resolve => { finish = resolve })
      return HttpResponse.json(databasePage(threeDatabases))
    }),
    http.post('/api/batches/preview', async ({ request }) => {
      previews.push(await request.json() as BatchRequest)
      return HttpResponse.json(preview())
    })
  )
  const user = userEvent.setup(); renderCreate('/batches/new', client)
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  expect(previewButton).toBeDisabled()
  expect(screen.queryAllByRole('combobox')).toHaveLength(0)
  await user.click(previewButton)
  expect(previews).toHaveLength(0)
  await waitFor(() => expect(finish).toBeDefined())
  finish()
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(await readyPicker(targetPicker)).toHaveValue('')
  expect(previewButton).toBeDisabled()
  await chooseConnections(user)
  await user.click(previewButton)
  await screen.findByRole('region', { name: '预检结果' })
  expect(previews).toHaveLength(1)
  expect(previews[0]).toMatchObject({ originDatabaseId: 1, destinationDatabaseId: 2 })
  expect(previews[0]).not.toHaveProperty('useConfigurationDatabases')
})

test('blocks an automatic preview from creating a batch after a fresh inventory grows to three', async () => {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  let inventory = firstTwoDatabases
  const submissions: BatchRequest[] = []
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(inventory))),
    http.post('/api/batches/preview', () => HttpResponse.json(preview())),
    http.post('/api/batches', async ({ request }) => {
      submissions.push(await request.json() as BatchRequest)
      return HttpResponse.json(batch)
    })
  )
  const user = userEvent.setup(); renderCreate('/batches/new', client)
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  await user.click(previewButton)
  const confirm = await screen.findByRole('button', { name: '确认发起' })
  expect(confirm).toBeEnabled()
  inventory = threeDatabases
  act(() => { void client.invalidateQueries({ queryKey: ['databases', 'options'] }) })
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(confirm).toBeDisabled()
  await user.click(confirm)
  expect(submissions).toHaveLength(0)
})

test('clears the displayed manual direction when a fresh inventory shrinks to two', async () => {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  let inventory = threeDatabases
  server.use(http.get('/api/databases', () => HttpResponse.json(databasePage(inventory))))
  const user = userEvent.setup(); renderCreate('/batches/new', client)
  await chooseConnections(user)
  expect(screen.getByText('原侧 #1 核心旧库 → 目标侧 #2 核心新库')).toBeVisible()
  inventory = firstTwoDatabases
  act(() => { void client.invalidateQueries({ queryKey: ['databases', 'options'] }) })
  expect(await screen.findByText(/沿用各核对配置原有的两侧连接/)).toBeVisible()
  expect(screen.queryAllByRole('combobox')).toHaveLength(0)
  expect(screen.queryByText('原侧 #1 核心旧库 → 目标侧 #2 核心新库')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
})

test('reloads the inventory and asks for a pair when the server first detects a third connection', async () => {
  let inventory = firstTwoDatabases
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(inventory))),
    http.post('/api/batches/preview', () => {
      inventory = threeDatabases
      return HttpResponse.json({ code: 'BATCH_CONNECTIONS_REQUIRED', message: '请选择两侧连接' }, { status: 400 })
    })
  )
  const user = userEvent.setup(); renderCreate()
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  await user.click(previewButton)
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(previewButton).toBeDisabled()
})

test('reloads the inventory after an automatic submission becomes stale', async () => {
  let inventory = firstTwoDatabases
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(inventory))),
    http.post('/api/batches/preview', () => HttpResponse.json(preview())),
    http.post('/api/batches', () => {
      inventory = threeDatabases
      return HttpResponse.json({ code: 'BATCH_PREVIEW_STALE', message: '数据库连接已发生变化' }, { status: 409 })
    })
  )
  const user = userEvent.setup(); renderCreate()
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  await user.click(previewButton)
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(screen.getByRole('button', { name: '确认发起' })).toBeDisabled()
  expect(screen.getByRole('button', { name: '重新预检' })).toBeDisabled()
})

test.each([
  ['/batches/new'],
  [{ pathname: '/batches/new', search: '?scope=SELECTED', state: { configurationIds: [8] } }]
] as const)('requires explicit choices on both sides for a new batch (%j)', async route => {
  const user = userEvent.setup()
  renderCreate(route)
  const origin = await readyPicker(sourcePicker)
  const target = await readyPicker(targetPicker)
  expect(origin).toHaveValue('')
  expect(target).toHaveValue('')
  expect(origin).toBeRequired()
  expect(target).toBeRequired()
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await choose(user, targetPicker, '核心新', '#2 核心新库')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await choose(user, sourcePicker, '1', '#1 核心旧库')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
})

test('loads and deduplicates later pages and can preview the same connection on both sides', async () => {
  const pages: Array<string | null> = []
  let submitted: BatchRequest | undefined
  server.use(
    http.get('/api/databases', ({ request }) => {
      const url = new URL(request.url)
      const page = url.searchParams.get('page')
      pages.push(page)
      expect(url.searchParams.get('size')).toBe('100')
      const items = page === '0'
        ? Array.from({ length: 100 }, (_, index) => database(index + 1, `连接 ${index + 1}`))
        : [database(100, '连接 100'), database(101, '后续测试库')]
      return HttpResponse.json({ items, page: Number(page), size: 100, total: 101 })
    }),
    http.post('/api/batches/preview', async ({ request }) => {
      submitted = await request.json() as BatchRequest
      return HttpResponse.json({ ...preview(), databaseContext: { originDatabaseId: 101, originDatabaseName: '后续测试库', destinationDatabaseId: 101, destinationDatabaseName: '后续测试库' } })
    })
  )
  const user = userEvent.setup(); renderCreate()
  await user.click(await readyPicker(sourcePicker))
  expect(screen.getAllByRole('option', { name: '#100 连接 100' })).toHaveLength(1)
  expect(pages).toEqual(['0', '1'])
  await user.keyboard('101{ArrowDown}{Enter}')
  await choose(user, targetPicker, '后续测试', '#101 后续测试库')
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  const result = await screen.findByRole('region', { name: '预检结果' })
  expect(within(result).getByText(/原侧 #101 后续测试库 → 目标侧 #101 后续测试库/)).toBeVisible()
  expect(submitted).toMatchObject({ originDatabaseId: 101, destinationDatabaseId: 101 })
})

test('rejects the list when adjacent BIGINT connection IDs cannot be distinguished safely', async () => {
  const recordFields = '"url":"jdbc:postgresql://fixture.invalid/core?currentSchema=business","user":"reader","driver":"org.postgresql.Driver","encryption":"1","passwordConfigured":true'
  const rawPage = `{"items":[{"databaseId":9007199254740995,"databaseName":"SIT",${recordFields}},
    {"databaseId":9007199254740996,"databaseName":"UAT",${recordFields}},
    {"databaseId":3,"databaseName":"测试库",${recordFields}}],"page":0,"size":100,"total":3}`
  let previews = 0
  server.use(
    http.get('/api/databases', () => HttpResponse.text(rawPage, { headers: { 'Content-Type': 'application/json' } })),
    http.post('/api/batches/preview', () => { previews++; return HttpResponse.json(preview()) })
  )
  const user = userEvent.setup(); renderCreate()
  expect(await screen.findByRole('alert', {}, { timeout: 1000 })).toHaveTextContent('安全整数范围')
  expect(screen.getByRole('link', { name: '管理数据库连接' })).toHaveAttribute('href', '/databases')
  expect(screen.queryByRole('combobox', { name: sourcePicker })).not.toBeInTheDocument()
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  expect(previewButton).toBeDisabled()
  await user.click(previewButton)
  expect(previews).toBe(0)
})

test('searches valid names alongside a legacy unnamed connection and can find it by ID', async () => {
  server.use(http.get('/api/databases', () => HttpResponse.json(databasePage([database(1, null), ...threeDatabases.slice(1)]))))
  const user = userEvent.setup(); renderCreate()
  await choose(user, targetPicker, '核心新', '#2 核心新库')
  await choose(user, sourcePicker, '1', '#1')
  expect(screen.getByRole('combobox', { name: sourcePicker })).toHaveValue('#1')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
})

test('restarts pagination when a new connection shifts the pages', async () => {
  const original = Array.from({ length: 150 }, (_, index) => database(index + 100, `连接 ${index + 100}`))
  const updated = [database(1, '新连接'), ...original]
  const pages: number[] = []
  server.use(http.get('/api/databases', ({ request }) => {
    const page = Number(new URL(request.url).searchParams.get('page'))
    pages.push(page)
    const records = pages.length === 1 ? original : updated
    return HttpResponse.json({ items: records.slice(page * 100, (page + 1) * 100), page, size: 100, total: records.length })
  }))
  const user = userEvent.setup(); renderCreate()
  const picker = await readyPicker(sourcePicker)
  await user.click(picker)
  await user.type(picker, '新连接')
  expect(screen.getByRole('option', { name: '#1 新连接' })).toBeVisible()
  expect(pages).toEqual([0, 1, 0, 1])
})

test('offers a manual retry after repeated incomplete pagination with an unchanged total', async () => {
  const pages: number[] = []
  let repaired = false
  server.use(http.get('/api/databases', ({ request }) => {
    const page = Number(new URL(request.url).searchParams.get('page'))
    pages.push(page)
    const items = page === 0
      ? Array.from({ length: 100 }, (_, index) => database(index + 1, `连接 ${index + 1}`))
      : [repaired ? database(101, '最后一个连接') : database(100, '连接 100')]
    return HttpResponse.json({ items, page, size: 100, total: 101 })
  }))
  const user = userEvent.setup(); renderCreate()
  expect(await screen.findByRole('alert', {}, { timeout: 1000 })).toHaveTextContent('重新加载')
  expect(screen.queryByRole('combobox', { name: sourcePicker })).not.toBeInTheDocument()
  expect(pages).toEqual([0, 1, 0, 1])
  repaired = true
  await user.click(screen.getByRole('button', { name: '重新加载连接' }))
  await choose(user, sourcePicker, '101', '#101 最后一个连接')
  expect(pages).toEqual([0, 1, 0, 1, 0, 1])
})

test('keeps options unavailable while loading and after a later page fails', async () => {
  let finish!: () => void
  let pageFailed = false
  server.use(http.get('/api/databases', async ({ request }) => {
    const page = Number(new URL(request.url).searchParams.get('page'))
    if (page === 0) return HttpResponse.json({ items: Array.from({ length: 100 }, (_, index) => database(index + 1, `连接 ${index + 1}`)), page, size: 100, total: 101 })
    if (pageFailed) return HttpResponse.json({ items: [database(101, '核心新库')], page, size: 100, total: 101 })
    await new Promise<void>(resolve => { finish = resolve })
    pageFailed = true
    return HttpResponse.json({ message: '第 2 页加载失败' }, { status: 503 })
  }))
  const user = userEvent.setup()
  renderCreate()
  expect(screen.getByText('正在加载数据库连接')).toBeVisible()
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await waitFor(() => expect(finish).toBeDefined())
  finish()
  expect(await screen.findByRole('alert')).toHaveTextContent('数据库连接加载失败')
  expect(screen.queryByRole('combobox', { name: sourcePicker })).not.toBeInTheDocument()
  expect(screen.getByRole('link', { name: '管理数据库连接' })).toHaveAttribute('href', '/databases')
  await user.click(screen.getByRole('button', { name: '重新加载连接' }))
  await choose(user, targetPicker, '101', '#101 核心新库')
})

test('explains when no connections exist and links to database management', async () => {
  server.use(http.get('/api/databases', () => HttpResponse.json({ items: [], page: 0, size: 100, total: 0 })))
  renderCreate()
  expect(await screen.findByText('暂无可选数据库连接')).toBeVisible()
  expect(screen.getByRole('link', { name: '管理数据库连接' })).toHaveAttribute('href', '/databases')
  expect(screen.queryAllByRole('combobox')).toHaveLength(0)
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
})

test('requires a new preview and request identity when a selected connection changes', async () => {
  const previews: BatchRequest[] = []
  const submissions: BatchRequest[] = []
  server.use(
    http.post('/api/batches/preview', async ({ request }) => {
      previews.push(await request.json() as BatchRequest)
      return HttpResponse.json({ ...preview(), databaseContext })
    }),
    http.post('/api/batches', async ({ request }) => {
      submissions.push(await request.json() as BatchRequest)
      return submissions.length === 1 ? HttpResponse.error() : HttpResponse.json(batch)
    })
  )
  const user = userEvent.setup(); renderCreate()
  await choose(user, sourcePicker, '1', '#1 核心旧库')
  await choose(user, targetPicker, '2', '#2 核心新库')
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  await screen.findByRole('alert')

  await choose(user, targetPicker, '1', '#1 核心旧库')
  expect(screen.queryByRole('region', { name: '预检结果' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '确认发起' })).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  await screen.findByTestId('destination')
  expect(previews).toHaveLength(2)
  expect(submissions[0]).toMatchObject({ ...previews[0], originDatabaseId: 1, destinationDatabaseId: 2 })
  expect(submissions[1]).toMatchObject({ ...previews[1], originDatabaseId: 1, destinationDatabaseId: 1 })
  expect(submissions[1].requestId).not.toBe(submissions[0].requestId)
})

test('requires explicit connection selection when historical batch connections are unknown', async () => {
  const user = userEvent.setup()
  server.use(http.get('/api/batches/original-001', () => HttpResponse.json({ ...batch, databaseContext: null })))
  renderCreate('/batches/new?sourceBatchId=original-001')
  expect(await screen.findByText(/来源批次未提供统一连接/)).toBeVisible()
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(await readyPicker(targetPicker)).toHaveValue('')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await choose(user, sourcePicker, '核心旧', '#1 核心旧库')
  await choose(user, targetPicker, '核心新', '#2 核心新库')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
})

test('does not prefill either side when the source batch records an unsafe ID', async () => {
  const rawSummary = JSON.stringify(batch).replace('"originDatabaseId":1,', '"originDatabaseId":9007199254740995,')
  server.use(http.get('/api/batches/original-001', () => HttpResponse.text(rawSummary, { headers: { 'Content-Type': 'application/json' } })))
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001')
  expect(await screen.findByText(/来源批次.*安全整数范围/, {}, { timeout: 1000 })).toBeVisible()
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(await readyPicker(targetPicker)).toHaveValue('')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await chooseConnections(user)
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
})

test.each(['unknown', 'error'] as const)('requires manual selection when fresh source context is %s despite a cached pair', async outcome => {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } })
  client.setQueryData(['batch', 'original-001'], batch)
  let finish!: () => void
  const previews: BatchRequest[] = []
  server.use(
    http.get('/api/batches/original-001', async () => {
      await new Promise<void>(resolve => { finish = resolve })
      return outcome === 'unknown'
        ? HttpResponse.json({ ...batch, databaseContext: null })
        : HttpResponse.json({ code: 'TEMPORARY_FAILURE', message: '来源批次暂不可用' }, { status: 503 })
    }),
    http.post('/api/batches/preview', async ({ request }) => {
      previews.push(await request.json() as BatchRequest)
      return HttpResponse.json({ ...preview(), databaseContext: { ...databaseContext, originDatabaseId: 2, originDatabaseName: '核心新库' } })
    })
  )
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001', client)
  const origin = await readyPicker(sourcePicker)
  const target = await readyPicker(targetPicker)
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  expect(origin).toHaveValue('')
  expect(target).toHaveValue('')
  expect(previewButton).toBeDisabled()
  await user.click(previewButton)
  expect(previews).toHaveLength(0)
  await waitFor(() => expect(finish).toBeDefined())
  await choose(user, sourcePicker, '2', '#2 核心新库')

  finish()
  expect(await screen.findByText(outcome === 'unknown' ? /来源批次未提供统一连接/ : '来源批次连接读取失败')).toBeVisible()
  expect(origin).toHaveValue('#2 核心新库')
  expect(target).toHaveValue('')
  expect(previewButton).toBeDisabled()
  await choose(user, targetPicker, '2', '#2 核心新库')
  await user.click(previewButton)
  await screen.findByRole('region', { name: '预检结果' })
  expect(previews).toEqual([{ scope: 'FAILED', sourceBatchId: 'original-001', originDatabaseId: 2, destinationDatabaseId: 2 }])
})

test('prefills the source batch pair and accepts an intentional change before retry preview', async () => {
  let submitted: BatchRequest | undefined
  server.use(
    http.get('/api/batches/original-001', () => HttpResponse.json({ ...batch, databaseContext })),
    http.post('/api/batches/preview', async ({ request }) => {
      submitted = await request.json() as BatchRequest
      return HttpResponse.json({ ...preview(), databaseContext: { ...databaseContext, originDatabaseId: 2, originDatabaseName: '核心新库' } })
    })
  )
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001')
  await waitFor(() => expect(screen.getByRole('combobox', { name: sourcePicker })).toHaveValue('#1 核心旧库'))
  expect(screen.getByRole('combobox', { name: targetPicker })).toHaveValue('#2 核心新库')
  await choose(user, sourcePicker, '2', '#2 核心新库')
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await screen.findByRole('region', { name: '预检结果' })
  expect(submitted).toEqual({ scope: 'FAILED', sourceBatchId: 'original-001', originDatabaseId: 2, destinationDatabaseId: 2 })
})

test('distinguishes legacy configuration versions that cannot be compared from confirmed changes', async () => {
  server.use(
    http.get('/api/batches/original-001', () => HttpResponse.json({ ...batch, databaseContext: null })),
    http.post('/api/batches/preview', () => HttpResponse.json(preview([
      { ...ready, configurationChangeUnknown: true },
      { ...ready, bcompIndex: 9, configurationName: '已知变化的配置', configurationChanged: true }
    ])))
  )
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001')
  await chooseConnections(user)
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await user.click(previewButton)
  const result = await screen.findByRole('region', { name: '预检结果' })
  expect(within(result).getByText(/1 项任务的历史配置版本无法比较，按当前配置执行/)).toBeVisible()
  expect(within(result).getByText('1 项配置已发生变化')).toBeVisible()
  expect(within(result).getByRole('row', { name: /客户余额核对/ })).toHaveTextContent('历史配置版本无法比较')
  expect(within(result).getByRole('row', { name: /已知变化的配置/ })).toHaveTextContent('配置已变化')
})

test('previews ALL on the server without loading a capped configuration list, then creates one batch', async () => {
  const bodies: BatchRequest[] = []
  server.use(
    http.post('/api/batches/preview', async ({ request }) => { bodies.push(await request.json() as BatchRequest); return HttpResponse.json(preview(Array.from({ length: 200 }, (_, index) => ({ ...ready, bcompIndex: index + 1, configurationName: `表 ${index + 1}` })))) }),
    http.post('/api/batches', async ({ request }) => { bodies.push(await request.json() as BatchRequest); return HttpResponse.json(batch, { status: 201 }) })
  )
  const user = userEvent.setup(); renderCreate()
  await user.clear(screen.getByLabelText('任务业务日期')); await user.type(screen.getByLabelText('任务业务日期'), '20260922')
  await chooseConnections(user)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  expect(await screen.findByText(/可创建 200 项/)).toBeVisible()
  await user.click(screen.getByRole('button', { name: '确认发起' }))
  expect(await screen.findByTestId('destination')).toHaveTextContent(`/batches/${batch.batchId}`)
  expect(bodies[0]).toEqual({ scope: 'ALL', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', originDatabaseId: 1, destinationDatabaseId: 2 })
  expect(bodies[1]).toMatchObject({ ...bodies[0], previewFingerprint: 'preview-1' })
  expect(bodies[1].requestId).toMatch(/^[a-f\d-]{36}$/)
})

test('blocks creation until the user explicitly excludes problem entries and previews again', async () => {
  const bodies: BatchRequest[] = []
  const bad = { ...ready, bcompIndex: 9, configurationName: '无主键表', ready: false, issueCode: 'BUSINESS_KEY_REQUIRED', issueMessage: '请设置核对主键' }
  server.use(http.post('/api/batches/preview', async ({ request }) => { const body = await request.json() as BatchRequest; bodies.push(body); return HttpResponse.json(preview(body.excludedIds?.includes(9) ? [ready] : [ready, bad])) }))
  const user = userEvent.setup(); renderCreate()
  await chooseConnections(user)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  expect(await screen.findByText('请设置核对主键')).toBeVisible()
  expect(screen.getByRole('button', { name: '确认发起' })).toBeDisabled()
  await user.click(screen.getByRole('checkbox', { name: '排除 无主键表' }))
  await user.click(screen.getByRole('button', { name: '排除勾选的 1 项并重新预检' }))
  await waitFor(() => expect(screen.getByRole('button', { name: '确认发起' })).toBeEnabled())
  expect(bodies).toHaveLength(2); expect(bodies[1].excludedIds).toEqual([9])
  expect(screen.getByText('已明确排除 1 项：#9')).toBeVisible()
})

test('preserves the request identity on a network failure and prevents duplicate clicks during submission', async () => {
  const bodies: BatchRequest[] = []; let finish!: () => void
  server.use(
    http.post('/api/batches/preview', () => HttpResponse.json(preview())),
    http.post('/api/batches', async ({ request }) => { bodies.push(await request.json() as BatchRequest); if (bodies.length === 1) return HttpResponse.error(); await new Promise<void>(resolve => { finish = resolve }); return HttpResponse.json(batch) })
  )
  const user = userEvent.setup(); renderCreate()
  await chooseConnections(user)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('本次请求标识已保留')
  await user.dblClick(screen.getByRole('button', { name: '确认发起' }))
  await waitFor(() => expect(bodies).toHaveLength(2))
  expect(screen.getByRole('button', { name: '正在创建批次…' })).toBeDisabled()
  expect(bodies[1]).toEqual(bodies[0]); finish()
  expect(await screen.findByTestId('destination')).toBeVisible()
})

test('requires a new preview after dates change or the server declares a stale preview', async () => {
  server.use(
    http.post('/api/batches/preview', () => HttpResponse.json(preview())),
    http.post('/api/batches', () => HttpResponse.json({ code: 'BATCH_PREVIEW_STALE', message: '配置已发生变化' }, { status: 409 }))
  )
  const user = userEvent.setup(); renderCreate()
  await chooseConnections(user)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await user.click(await screen.findByRole('button', { name: '确认发起' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('请重新预检')
  expect(screen.getByRole('button', { name: '确认发起' })).toBeDisabled()
  await user.click(screen.getByRole('button', { name: '重新预检' }))
  await waitFor(() => expect(screen.getByRole('button', { name: '确认发起' })).toBeEnabled())
  await user.type(screen.getByLabelText('统一时点（可选）'), 'N')
  expect(screen.queryByRole('button', { name: '确认发起' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '预检配置' })).toBeVisible()
})

test('retries failed entries using server-retained dates and time nodes and warns about changed configuration', async () => {
  const bodies: BatchRequest[] = []
  server.use(
    http.post('/api/batches/preview', async ({ request }) => { bodies.push(await request.json() as BatchRequest); return HttpResponse.json(preview([{ ...ready, verifyBusinessDate: '20260919', timeNode: 'N', configurationChanged: true }])) }),
    http.post('/api/batches', async ({ request }) => { bodies.push(await request.json() as BatchRequest); return HttpResponse.json(batch) })
  )
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001')
  expect(screen.queryByLabelText('任务业务日期')).not.toBeInTheDocument()
  await waitFor(() => expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled())
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  expect(await screen.findByText('1 项配置已发生变化')).toBeVisible()
  expect(screen.getByText('20260919')).toBeVisible()
  await user.click(screen.getByRole('button', { name: '确认发起' }))
  await screen.findByTestId('destination')
  expect(bodies[0]).toEqual({ scope: 'FAILED', sourceBatchId: 'original-001', originDatabaseId: 1, destinationDatabaseId: 2 })
  expect(bodies[1]).toMatchObject(bodies[0])
  expect(bodies[1]).not.toHaveProperty('taskBusinessDate'); expect(bodies[1]).not.toHaveProperty('verifyBusinessDate'); expect(bodies[1]).not.toHaveProperty('timeNode')
})

test.each([null, databaseContext])('retries FAILED with current configuration connections regardless of source context (%j)', async sourceContext => {
  const bodies: BatchRequest[] = []
  const currentContext = { ...databaseContext, originDatabaseId: 2, originDatabaseName: '核心新库' }
  const item = { ...ready, verifyBusinessDate: '20260919', timeNode: 'N', databaseContext: currentContext }
  server.use(
    http.get('/api/databases', () => HttpResponse.json(databasePage(firstTwoDatabases))),
    http.get('/api/batches/original-001', () => HttpResponse.json({ ...batch, databaseContext: sourceContext })),
    http.post('/api/batches/preview', async ({ request }) => {
      bodies.push(await request.json() as BatchRequest)
      return HttpResponse.json(preview([item], currentContext))
    }),
    http.post('/api/batches', async ({ request }) => {
      bodies.push(await request.json() as BatchRequest)
      return HttpResponse.json(batch)
    })
  )
  const user = userEvent.setup(); renderCreate('/batches/new?sourceBatchId=original-001')
  const previewButton = screen.getByRole('button', { name: '预检配置' })
  await waitFor(() => expect(previewButton).toBeEnabled())
  expect(screen.queryAllByRole('combobox')).toHaveLength(0)
  await user.click(previewButton)
  const row = await screen.findByRole('row', { name: /客户余额核对/ })
  expect(row).toHaveTextContent('20260919')
  expect(within(row).getByText('N', { exact: true })).toBeVisible()
  expect(row).toHaveTextContent('原侧 #2 核心新库 → 目标侧 #2 核心新库')
  await user.click(screen.getByRole('button', { name: '确认发起' }))
  await screen.findByTestId('destination')
  expect(bodies[0]).toEqual({ scope: 'FAILED', sourceBatchId: 'original-001', useConfigurationDatabases: true })
  expect(bodies[1]).toEqual({ ...bodies[0], requestId: expect.any(String), previewFingerprint: 'preview-1' })
})

test('submits all selected identifiers without limiting the set to one configuration page', async () => {
  let submitted: BatchRequest | undefined
  server.use(http.post('/api/batches/preview', async ({ request }) => { submitted = await request.json() as BatchRequest; return HttpResponse.json(preview()) }))
  const user = userEvent.setup(); renderCreate({ pathname: '/batches/new', search: '?scope=SELECTED', state: { configurationIds: [108, 8, 108] } })
  expect(screen.getByText('已选 2 项配置')).toBeVisible()
  await chooseConnections(user)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await screen.findByRole('button', { name: '确认发起' })
  expect(submitted).toMatchObject({ scope: 'SELECTED', configurationIds: [8, 108], originDatabaseId: 1, destinationDatabaseId: 2 })
})
