import { http, HttpResponse } from 'msw'
import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Route, Routes, useLocation } from 'react-router-dom'
import type { BatchPreview, BatchPreviewItem, BatchRequest } from '../api/types'
import { renderPage } from '../test/render'
import { batch, batchDatabaseContext as databaseContext, server } from '../test/server'
import { BatchCreatePage } from './BatchCreatePage'

const ready: BatchPreviewItem = { bcompIndex: 8, configurationName: '客户余额核对', module: 'CORE', timeNode: 'D', verifyBusinessDate: '20260922', ready: true, issueCode: null, issueMessage: null, configurationChanged: false }
const sourcePicker = '原侧数据库连接'
const targetPicker = '目标侧数据库连接'
const database = (databaseId: number, databaseName: string) => ({ databaseId, databaseName, url: 'jdbc:postgresql://fixture.invalid/core?currentSchema=business', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true })
function preview(items: BatchPreviewItem[] = [ready]): BatchPreview { return { fingerprint: 'preview-1', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', totalCount: items.length, readyCount: items.filter(item => item.ready).length, blockedCount: items.filter(item => !item.ready).length, changedCount: items.filter(item => item.configurationChanged).length, items, databaseContext } }
function Destination() { return <div data-testid="destination">{useLocation().pathname}</div> }
function renderCreate(route: Parameters<typeof renderPage>[1] = '/batches/new') {
  return renderPage(<Routes><Route path="/batches/new" element={<BatchCreatePage />} /><Route path="/batches/:batchId" element={<Destination />} /></Routes>, route)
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

test('keeps options unavailable while loading and after a later page fails', async () => {
  let finish!: () => void
  let pageFailed = false
  server.use(http.get('/api/databases', async ({ request }) => {
    const page = Number(new URL(request.url).searchParams.get('page'))
    if (page === 0) return HttpResponse.json({ items: [database(1, '核心旧库')], page, size: 100, total: 101 })
    if (pageFailed) return HttpResponse.json({ items: [database(2, '核心新库')], page, size: 100, total: 101 })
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
  expect(screen.getByRole('combobox', { name: sourcePicker })).toBeDisabled()
  expect(screen.getByRole('link', { name: '管理数据库连接' })).toHaveAttribute('href', '/databases')
  await user.click(screen.getByRole('button', { name: '重新加载连接' }))
  await choose(user, targetPicker, '2', '#2 核心新库')
})

test('explains when no connections exist and links to database management', async () => {
  server.use(http.get('/api/databases', () => HttpResponse.json({ items: [], page: 0, size: 100, total: 0 })))
  renderCreate()
  expect(await screen.findByText('暂无可选数据库连接')).toBeVisible()
  expect(screen.getByRole('link', { name: '管理数据库连接' })).toHaveAttribute('href', '/databases')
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
  expect(await screen.findByText(/历史连接未完整记录/)).toBeVisible()
  expect(await readyPicker(sourcePicker)).toHaveValue('')
  expect(await readyPicker(targetPicker)).toHaveValue('')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await choose(user, sourcePicker, '核心旧', '#1 核心旧库')
  await choose(user, targetPicker, '核心新', '#2 核心新库')
  expect(screen.getByRole('button', { name: '预检配置' })).toBeEnabled()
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
  expect(await readyPicker(sourcePicker)).toHaveValue('#1 核心旧库')
  expect(await readyPicker(targetPicker)).toHaveValue('#2 核心新库')
  await choose(user, sourcePicker, '2', '#2 核心新库')
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  await screen.findByRole('region', { name: '预检结果' })
  expect(submitted).toEqual({ scope: 'FAILED', sourceBatchId: 'original-001', originDatabaseId: 2, destinationDatabaseId: 2 })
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
  await readyPicker(sourcePicker)
  await user.click(screen.getByRole('button', { name: '预检配置' }))
  expect(await screen.findByText('1 项配置已发生变化')).toBeVisible()
  expect(screen.getByText('20260919')).toBeVisible()
  await user.click(screen.getByRole('button', { name: '确认发起' }))
  await screen.findByTestId('destination')
  expect(bodies[0]).toEqual({ scope: 'FAILED', sourceBatchId: 'original-001', originDatabaseId: 1, destinationDatabaseId: 2 })
  expect(bodies[1]).toMatchObject(bodies[0])
  expect(bodies[1]).not.toHaveProperty('taskBusinessDate'); expect(bodies[1]).not.toHaveProperty('verifyBusinessDate'); expect(bodies[1]).not.toHaveProperty('timeNode')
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
