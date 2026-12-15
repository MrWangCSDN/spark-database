import { http, HttpResponse } from 'msw'
import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { DashboardPage } from './DashboardPage'
import { renderPage } from '../test/render'
import { server, batch } from '../test/server'

const dashboard = {
  serviceStatus: '运行中',
  runningCount: 0,
  todayCompletedCount: 1,
  todayDifferenceCount: 0,
  recentTasks: [],
  updatedAt: '20260920120000'
}

test('shows actual scheduler settings and batch results instead of an assumed healthy scheduler', async () => {
  server.use(http.get('/api/batches/runtime', () => HttpResponse.json({ tasksEnabled: false, concurrency: 2, maxBatchSize: 5000 })))
  renderPage(<DashboardPage />)
  expect(screen.getByRole('heading', { name: '核对工作台' })).toBeVisible()
  expect(await screen.findByText('未启用')).toBeVisible()
  expect(screen.getByLabelText('任务调度状态')).toHaveTextContent('执行并发2')
  expect(await screen.findByRole('link', { name: batch.batchId })).toHaveAttribute('href', `/batches/${batch.batchId}`)
  expect(screen.getByRole('region', { name: '最近批次' })).toHaveTextContent('执行失败')
  expect(screen.getByRole('link', { name: '发起全部比对' })).toHaveAttribute('href', '/batches/new')
})

test('shows a stable error state when scheduler settings cannot be read', async () => {
  server.use(http.get('/api/batches/runtime', () => HttpResponse.json({}, { status: 500 })))
  renderPage(<DashboardPage />)
  expect(await screen.findByRole('alert')).toHaveTextContent('调度状态读取失败')
})

test('refreshes the configuration cache once and disables the action while loading', async () => {
  let calls = 0
  let complete!: () => void
  const pending = new Promise<void>(resolve => { complete = resolve })
  server.use(
    http.get('/api/dashboard', () => HttpResponse.json(dashboard)),
    http.post('/api/cache/refresh', async () => {
      calls += 1
      await pending
      return HttpResponse.json({ code: 200, msg: '刷新成功' })
    })
  )
  const user = userEvent.setup()
  renderPage(<DashboardPage />)

  const button = await screen.findByRole('button', { name: '刷新配置缓存' })
  await user.click(button)
  expect(button).toBeDisabled()
  expect(button).toHaveTextContent('刷新中…')
  complete()

  expect(await screen.findByText('缓存已刷新')).toBeVisible()
  expect(calls).toBe(1)
})

test('shows the server message when cache refresh returns a business failure', async () => {
  server.use(
    http.get('/api/dashboard', () => HttpResponse.json(dashboard)),
    http.post('/api/cache/refresh', () => HttpResponse.json({ code: 500, msg: '当前存在运行中任务' }))
  )
  const user = userEvent.setup()
  renderPage(<DashboardPage />)

  await user.click(await screen.findByRole('button', { name: '刷新配置缓存' }))

  expect(await screen.findByText('当前存在运行中任务')).toBeVisible()
  expect(screen.queryByText('缓存已刷新')).not.toBeInTheDocument()
})

test('shows a retryable message when cache refresh has a network failure', async () => {
  server.use(
    http.get('/api/dashboard', () => HttpResponse.json(dashboard)),
    http.post('/api/cache/refresh', () => HttpResponse.error())
  )
  const user = userEvent.setup()
  renderPage(<DashboardPage />)

  await user.click(await screen.findByRole('button', { name: '刷新配置缓存' }))

  expect(await screen.findByText('网络异常，缓存刷新失败，请重试')).toBeVisible()
  expect(screen.getByRole('button', { name: '重试刷新配置缓存' })).toBeEnabled()
})

test('exports the current TSS configuration from the action beside Axon import', async () => {
  let count = 0
  server.use(http.get('/api/configurations/export-tss', () => {
    count++
    return HttpResponse.json({ message: '测试导出错误' }, { status: 422 })
  }))
  renderPage(<DashboardPage />)
  const importAction = screen.getByRole('link', { name: '导入 Axon 配置' })
  const exportAction = screen.getByRole('button', { name: '导出 TSS 配置' })
  expect(importAction.nextElementSibling).toBe(exportAction)
  await userEvent.setup().click(exportAction)
  expect(await screen.findByRole('alert')).toHaveTextContent('测试导出错误')
  expect(count).toBe(1)
  expect(exportAction).toBeEnabled()
})

describe('TSS export validation', () => {
  const issues = Array.from({ length: 11 }, (_, i) => ({
    bcompIndex: i+1, comparisonCode: 'acct_'+(i+1), sourceTableName: 'acct',
    configurationName: i === 0 ? '期末账户' : '账户'+(i+1), module: i === 10 ? 'loan' : 'dept',
    reviserName: i === 10 ? '钱明' : '李华', reviserUsername: i === 10 ? null : 'lihua',
    code: 'SQL_FIELD_NOT_FOUND', message: '目标 SQL EXPLAIN 校验失败，查询字段在表中不存在。列 "balance" 缺失'
  }))
  const failure = () => HttpResponse.json({
    code: 'TSS_CONFIGURATION_VALIDATION_FAILED', message: '共校验 32 条配置，11 条未通过，未生成 SQL 文件',
    total: 32, traceId: 'ref', issues
  }, { status: 422 })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  function mockDownloads() {
    const downloads: string[] = []
    const blobs: Blob[] = []
    const original = URL
    vi.stubGlobal('URL', class extends original {
      static createObjectURL(blob: Blob) { blobs.push(blob); return 'blob:test' }
      static revokeObjectURL() {}
    })
    vi.spyOn(HTMLAnchorElement.prototype,'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloads.push(this.download)
    })
    return { downloads, blobs }
  }

  test('shows failure reasons, assignee and edit links, filters and paginates without a second request', async () => {
    const { downloads } = mockDownloads()
    let calls = 0
    server.use(http.get('/api/configurations/export-tss', () => { calls++; return failure() }))
    renderPage(<DashboardPage />)
    const user = userEvent.setup()
    await user.click(screen.getByRole('button',{ name: '导出 TSS 配置' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('共校验 32 条配置，11 条未通过，未生成 SQL 文件')
    expect(screen.getByRole('region', { name: '导出校验清单' })).toBeVisible()
    const row = screen.getByRole('row',{ name: /期末账户/ })
    expect(row).toHaveTextContent('acct_1')
    expect(row).toHaveTextContent('存款组')
    expect(row).toHaveTextContent('李华')
    expect(row).toHaveTextContent('lihua')
    expect(row).toHaveTextContent('目标 SQL EXPLAIN 校验失败')
    const edit = screen.getByRole('link',{ name: '编辑配置 #1' })
    expect(edit).toHaveAttribute('href','/configurations/1')
    expect(edit).toHaveAttribute('target','_blank')
    expect(screen.queryByText('钱明')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button',{ name: '下一页' }))
    expect(screen.getByText('钱明')).toBeVisible()
    const filter = screen.getByRole('searchbox',{ name: '筛选未通过配置' })
    await user.type(filter, '存款组')
    expect(screen.queryByText('钱明')).not.toBeInTheDocument()
    expect(screen.getByText('期末账户')).toBeVisible()
    await user.clear(filter)
    await user.type(filter,'钱明')
    expect(screen.getByText('钱明')).toBeVisible()
    expect(downloads).toEqual([])
    expect(calls).toBe(1)
  })

  test('exports a safe UTF-8 CSV containing all issues even while filtered', async () => {
    let calls=0
    const { downloads,blobs } = mockDownloads()
    server.use(http.get('/api/configurations/export-tss', () => {
      calls++
      return HttpResponse.json({
        code: 'INCOMPLETE_TSS_CONFIGURATION',message: '有 11 项待修改', total: 11,
        issues: [{ ...issues[0], bcompIndex: Number('9007199254740993'), bcompIndexText: '9007199254740993',
          configurationName: '  =1+2', reviserName: '+test', message: '第一行,"引号"\r\n下一行' }, ...issues.slice(1)]
      },{ status:422 })
    }))
    renderPage(<DashboardPage />)
    const user = userEvent.setup()
    await user.click(screen.getByRole('button',{ name: '导出 TSS 配置' }))
    await screen.findByRole('alert')
    expect(screen.getByRole('table',{ name: '未通过的核对配置' })).toHaveTextContent('#9007199254740993')
    expect(screen.queryByRole('link',{name: /编辑配置 #9007199/})).not.toBeInTheDocument()
    await user.type(screen.getByRole('searchbox'), '钱明')
    await user.click(screen.getByRole('button',{ name: /下载清单/ }))
    expect(calls).toBe(1)
    expect(downloads).toEqual(['bd-tss-validation.csv'])
    expect(blobs[0].type).toContain('text/csv')
    const bytes = await new Promise<ArrayBuffer>((resolve,reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(reader.result as ArrayBuffer)
      reader.onerror = () => reject(reader.error)
      reader.readAsArrayBuffer(blobs[0])
    })
    expect([...new Uint8Array(bytes).slice(0,3)]).toEqual([239,187,191])
    const csv = new TextDecoder().decode(bytes)
    expect(csv).toContain('修订人')
    expect(csv).toContain('9007199254740993')
    expect(csv).not.toContain('9007199254740992')
    expect(csv).toContain('acct_11')
    expect(csv).toContain('钱明')
    expect(csv).toContain('SQL_FIELD_NOT_FOUND')
    expect(csv).toContain('第一行,""引号""')
    expect(csv).toContain("'  =1+2")
    expect(csv).toContain("'+test")
    expect(csv).not.toContain('undefined')
  })

  test('rechecks once, clears the failure report and downloads SQL only after success', async () => {
    const { downloads } = mockDownloads()
    let calls=0
    let release!: () => void
    const gate=new Promise<void>(resolve => { release=resolve })
    server.use(http.get('/api/configurations/export-tss', async () => {
      if (++calls===1) return failure()
      await gate
      return new HttpResponse('-- BD TSS BACKFILL V1\n', { headers: { 'Content-Type': 'application/sql' } })
    }))
    renderPage(<DashboardPage />)
    const user = userEvent.setup()
    await user.click(screen.getByRole('button',{ name:'导出 TSS 配置' }))
    await screen.findByRole('alert')
    await user.click(screen.getByRole('button',{ name:'重新校验并导出' }))
    expect(screen.getByRole('button',{ name:/正在校验/ })).toBeDisabled()
    expect(downloads).toEqual([])
    release()
    await screen.findByRole('button',{ name: '导出 TSS 配置' })
    expect(downloads).toEqual(['bd-tss-config.sql'])
    expect(screen.queryByRole('region',{ name:'导出校验清单' })).not.toBeInTheDocument()
    expect(calls).toBe(2)
  })
})
