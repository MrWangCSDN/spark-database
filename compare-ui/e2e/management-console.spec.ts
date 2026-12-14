import { expect, test, type Page } from '@playwright/test'
import type { BasicConfiguration, BatchRequest, ConfigScriptImportResult, ConfigurationDetail } from '../src/api/types'

const task = {
  bcompIndex: 8, configurationName: '客户余额核对', taskBusinessDate: '20260920', verifyBusinessDate: '20260920',
  taskBatch: '1', timeNode: 'D', createdAt: '20260920120000', startedAt: null, endedAt: null,
  taskState: '1', taskResult: null, failureReason: null, file1Count: null, file2Count: null,
  file1SuccessCount: null, file2SuccessCount: null, file1FailureCount: null, file2FailureCount: null, readMode: '1'
}

const batchDatabaseContext = { originDatabaseId: 3, originDatabaseName: 'SIT', destinationDatabaseId: 4, destinationDatabaseName: 'UAT' }
const batchDatabasePage = { items: [
  { databaseId: 3, databaseName: 'SIT', url: 'jdbc:postgresql://sit.fixture.invalid/core?currentSchema=business', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true },
  { databaseId: 4, databaseName: 'UAT', url: 'jdbc:postgresql://uat.fixture.invalid/core?currentSchema=business', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true },
  { databaseId: 5, databaseName: 'DEV', url: 'jdbc:postgresql://dev.fixture.invalid/core?currentSchema=business', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true }
], page: 0, size: 100, total: 3 }

async function chooseBatchConnection(page: Page, side: '原侧' | '目标侧', keyword: string, option: string) {
  const picker = page.getByRole('combobox', { name: `${side}数据库连接` })
  await picker.click()
  await picker.fill(keyword)
  await page.getByRole('option', { name: option, exact: true }).click()
}

const importResult: ConfigScriptImportResult = {
  saved: true, cacheRefreshed: false, configurationCount: 2, fieldCount: 18, tableSqlCount: 2, warning: '配置已导入，但缓存刷新失败',
  cleanup: { retentionDays: 7, cutoff: '20261119000000', deletedResults: 4, deletedDetails: 120, deletedFieldPatterns: 8, deletedFieldCounts: 12, deletedLegacyDetails: 20 }
}

test('requires seven-day import confirmation while preserving task and batch history', async ({ page }) => {
  let imports = 0, contentType = ''
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    if (new URL(route.request().url()).pathname === '/api/configurations/import') {
      imports++
      contentType = route.request().headers()['content-type'] ?? ''
      return route.fulfill({ json: { ...importResult, cacheRefreshed: true, warning: null } })
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })
  await page.goto('/configurations/new')
  await page.getByLabel('主题').selectOption('light')
  await expect(page.getByRole('note')).toContainText('按服务时区的发布时间保留今天和前 6 个自然日')
  await expect(page.getByRole('note')).toContainText('任务和批次历史保留')
  const confirmation = page.getByRole('checkbox', { name: /确认执行后会整体替换/ })
  await expect(confirmation).toHaveAccessibleName(/今天和前 6 个自然日.*保留任务和批次历史/)
  await page.getByLabel('选择 SQL 文件').setInputFiles({ name: 'axon-config.sql', mimeType: 'application/sql', buffer: Buffer.from('START TRANSACTION; COMMIT;') })
  await page.getByRole('button', { name: '执行导入', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('请确认脚本会整体替换三张配置表，并清理保留期外的历史结果')
  expect(imports).toBe(0)
  await confirmation.check()
  await page.getByRole('button', { name: '执行导入', exact: true }).click()
  await expect(page.getByText('已导入 2 个配置')).toBeVisible()
  expect(imports).toBe(1)
  expect(contentType).toContain('multipart/form-data;')
})

test('keeps committed cleanup counts visible when cache refresh fails and is retried', async ({ page }) => {
  let imports = 0, refreshes = 0
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const path = new URL(route.request().url()).pathname
    if (path === '/api/configurations/import') { imports++; return route.fulfill({ json: importResult }) }
    if (path === '/api/cache/refresh') { refreshes++; return route.fulfill({ json: { code: 200, msg: '刷新成功' } }) }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })
  await page.goto('/configurations/new')
  await page.getByLabel('主题').selectOption('dark')
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await page.getByRole('textbox', { name: '粘贴 SQL' }).fill('START TRANSACTION; COMMIT;')
  await page.getByRole('checkbox', { name: /确认执行后会整体替换/ }).check()
  await page.getByRole('button', { name: '执行导入', exact: true }).click()
  const cleanup = page.getByRole('region', { name: '历史结果清理' })
  await expect(cleanup.getByRole('heading', { name: '历史结果清理完成' })).toBeVisible()
  await expect(cleanup).toContainText('2026-11-19 00:00:00')
  await expect(cleanup).toContainText('今天和前 6 个自然日')
  await expect(cleanup).toContainText('已清理 4 条每日结果、120 条差异明细（其中旧版明细 20 条）')
  await expect(cleanup).toContainText('字段组合统计 8 条，字段差异计数 12 条')
  await expect(page.getByText('配置已导入，但缓存刷新失败', { exact: true })).toBeVisible()
  await expect(page.getByRole('link', { name: '发起全部比对' })).toHaveCount(0)
  await page.getByRole('button', { name: '重试刷新缓存' }).click()
  await expect(page.getByRole('link', { name: '发起全部比对' })).toBeVisible()
  await expect(cleanup).toContainText('120 条差异明细')
  expect(imports).toBe(1)
  expect(refreshes).toBe(1)
})

for (const theme of ['light', 'dark']) {
  test(`edits the HASH partition limit with browser validation in ${theme} theme`, async ({ page }) => {
    const configuration: ConfigurationDetail = {
      basic: { bcompIndex: 8, name: '客户余额核对', module: 'CORE', memo: '', range: '', timeNode: 'D', state: '1', partitionNum: 1, maxPartitionNum: 128, dateMode: '1' },
      tableSql: { origDatabaseId: 1, destDatabaseId: 2, origSql: 'select CUSTOMER_ID from old_core.customer', destSql: 'select CUSTOMER_ID from new_core.customer' },
      fields: [{ name: 'CUSTOMER_ID', type: '1', memo: '', oldIndex: 1, newIndex: 1, indexFlag: '1', enumFlag: '0', enumIndex: null, partitionFlag: '0', ignoreValue: null, ignoreFlag: '0' }]
    }
    const saved: ConfigurationDetail[] = []
    await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
      const path = new URL(route.request().url()).pathname
      if (path === '/api/configurations/8' && route.request().method() === 'PUT') {
        const body = route.request().postDataJSON() as ConfigurationDetail
        saved.push(body)
        return route.fulfill({ json: { configuration: body, saved: true, cacheRefreshed: true } })
      }
      if (path === '/api/configurations/8') return route.fulfill({ json: configuration })
      if (path === '/api/configuration-options') return route.fulfill({ json: { states: ['1'], enums: [], ignoreValues: [] } })
      if (path === '/api/databases') return route.fulfill({ json: { items: [
        { databaseId: 1, databaseName: '数据库 A', url: 'jdbc:postgresql://old/core', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true },
        { databaseId: 2, databaseName: '数据库 B', url: 'jdbc:postgresql://new/core', user: 'reader', driver: 'org.postgresql.Driver', encryption: '1', passwordConfigured: true }
      ], page: 0, size: 100, total: 2 } })
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
    })

    await page.goto('/configurations/8')
    await page.getByLabel('主题').selectOption(theme)
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme)
    const limit = page.getByRole('spinbutton', { name: '最大 HASH 分区数' })
    const save = page.getByRole('button', { name: '保存配置' })
    await expect(limit).toBeVisible()
    await expect(limit).toHaveValue('128')

    for (const invalid of ['257', '']) {
      await limit.fill(invalid)
      await save.click()
      await expect(page.getByRole('alert')).toContainText('最大 HASH 分区数必须为 1～256 的整数')
      expect(saved).toHaveLength(0)
    }

    await limit.fill('256')
    await save.click()
    await expect.poll(() => saved.length).toBe(1)
    expect(saved[0].basic.maxPartitionNum).toBe(256)
    expect(saved[0].basic.partitionNum).toBe(1)
    await expect(save).toBeEnabled()
  })

  test(`searches configurations and preserves hidden selections in ${theme} theme`, async ({ page }) => {
    const first: BasicConfiguration = { bcompIndex: 8, name: '初始配置', module: 'CORE', memo: '', range: '', timeNode: 'D', state: '1', partitionNum: 1, maxPartitionNum: 64, dateMode: '1' }
    const configurations = [first, ...Array.from({ length: 21 }, (_, index) => ({ ...first, bcompIndex: 101 + index, name: `loan_${index + 1}` }))]
    const queries: URL[] = [], previews: BatchRequest[] = []
    await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
      const url = new URL(route.request().url())
      if (url.pathname === '/api/configurations') {
        queries.push(url)
        const keyword = (url.searchParams.get('keyword') ?? '').toLowerCase()
        const matches = configurations.filter(item => item.name.toLowerCase().includes(keyword))
        const currentPage = Number(url.searchParams.get('page')), size = Number(url.searchParams.get('size'))
        return route.fulfill({ json: { items: matches.slice(currentPage * size, (currentPage + 1) * size), page: currentPage, size, total: matches.length } })
      }
      if (url.pathname === '/api/databases') return route.fulfill({ json: batchDatabasePage })
      if (url.pathname === '/api/batches/preview') {
        const body = route.request().postDataJSON() as BatchRequest
        previews.push(body)
        const items = body.configurationIds!.map(id => ({ bcompIndex: id, configurationName: configurations.find(item => item.bcompIndex === id)!.name, module: 'CORE', verifyBusinessDate: body.verifyBusinessDate, timeNode: 'D', ready: true, issueCode: null, issueMessage: null, configurationChanged: false }))
        return route.fulfill({ json: { fingerprint: 'selected-search', taskBusinessDate: body.taskBusinessDate, verifyBusinessDate: body.verifyBusinessDate, totalCount: items.length, readyCount: items.length, blockedCount: 0, changedCount: 0, items, databaseContext: batchDatabaseContext } })
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
    })

    await page.goto('/configurations?keyword=loan_&page=1')
    await page.getByLabel('主题').selectOption(theme)
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme)
    await expect(page.getByRole('checkbox', { name: '选择 loan_21', exact: true })).toBeVisible()
    await page.reload()
    const input = page.getByRole('textbox', { name: '配置名称' })
    await expect(input).toHaveValue('loan_')
    await expect(page.getByText('第 2 / 2 页 · 共 21 条')).toBeVisible()
    await page.getByRole('button', { name: '重置', exact: true }).click()
    await page.getByRole('checkbox', { name: '选择 初始配置', exact: true }).check()
    await input.fill('  loan_  ')
    await page.getByRole('button', { name: '查询', exact: true }).click()
    await expect(page.getByText('第 1 / 2 页 · 共 21 条')).toBeVisible()
    await expect(input).toHaveValue('loan_')
    expect(queries[queries.length - 1].searchParams.get('keyword')).toBe('loan_')
    expect(queries[queries.length - 1].searchParams.get('page')).toBe('0')
    await page.getByRole('checkbox', { name: '选择当前页所有配置' }).check()
    await expect(page.locator('.selection-toolbar')).toContainText('跨页已选 21 项')
    await page.getByRole('button', { name: '下一页' }).click()
    await page.getByRole('checkbox', { name: '选择 loan_21', exact: true }).check()
    await expect(page.locator('.selection-toolbar')).toContainText('跨页已选 22 项')
    await expect(page.getByRole('link', { name: '发起全部比对' })).toHaveAttribute('href', '/batches/new')
    await input.fill('missing')
    await input.press('Enter')
    await expect(page.getByText('没有符合条件的配置')).toBeVisible()
    await page.getByRole('button', { name: '重置', exact: true }).click()
    await expect(page.getByRole('checkbox', { name: '选择 初始配置', exact: true })).toBeChecked()
    await page.getByRole('button', { name: '发起所选比对' }).click()
    await expect(page.getByText('已选 22 项配置')).toBeVisible()
    await expect(page.getByRole('button', { name: '预检配置' })).toBeDisabled()
    await chooseBatchConnection(page, '原侧', '3', '#3 SIT')
    await chooseBatchConnection(page, '目标侧', 'uat', '#4 UAT')
    await page.getByRole('button', { name: '预检配置' }).click()
    await expect(page.getByRole('button', { name: '确认发起' })).toBeEnabled()
    expect(previews[0].scope).toBe('SELECTED')
    expect(previews[0].configurationIds).toEqual([8, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 112, 113, 114, 115, 116, 117, 118, 119, 120, 121])
    expect(previews[0]).toMatchObject({ originDatabaseId: 3, destinationDatabaseId: 4 })
  })
}

test('creates a task and inspects its differences', async ({ page }) => {
  let created = false
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/database-context')) return route.fulfill({ json: { originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat' } })
    if (url.pathname === '/api/configurations') return route.fulfill({ json: { items: [{ bcompIndex: 8, name: '客户余额核对', module: 'CORE', memo: '', range: '', timeNode: 'D', state: '1', partitionNum: 8, maxPartitionNum: 64, dateMode: '1' }], page: 0, size: 100, total: 1 } })
    if (url.pathname === '/api/tasks' && route.request().method() === 'POST') { created = true; return route.fulfill({ status: 201, json: task }) }
    if (url.pathname === '/api/tasks') return route.fulfill({ json: { items: [task], page: 0, size: 20, total: 1 } })
    if (url.pathname.endsWith('/differences')) return route.fulfill({ json: { items: [{ businessKey: 'C001', oldContent: '100.00|2026-09-20', newContent: '101.00|2026-09-20', lineResult: '4', reason: '字段值不一致' }], page: 0, size: 20, total: 1 } })
    if (url.pathname === '/api/tasks/8/20260920/1/D') return route.fulfill({ json: { ...task, taskState: '3', taskResult: '2', endedAt: '20260920123000', file1Count: 20, file2Count: 20 } })
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })

  await page.goto('/tasks')
  await expect(page.getByRole('heading', { name: '核对任务' })).toBeVisible()
  await page.getByRole('button', { name: '新建核对任务' }).click()
  await page.getByLabel('核对配置').selectOption('8')
  await page.getByLabel('任务业务日期').fill('20260920')
  await page.getByLabel('批次').fill('1')
  await page.getByLabel('时点').fill('D')
  await page.getByRole('button', { name: '创建任务' }).click()
  await expect.poll(() => created).toBe(true)
  await page.getByRole('link', { name: '查看' }).click()
  await expect(page.getByText('值不一致', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '查看两侧内容' }).click()
  await expect(page.getByText('100.00|2026-09-20')).toBeVisible()
  await expect(page.getByText('101.00|2026-09-20')).toBeVisible()
})

test('manager reviews dashboard, filters failed tasks, and opens a result', async ({ page }) => {
  const failed = { ...task, taskState: '4', taskResult: '1', failureReason: 'Spark 任务退出' }
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/database-context')) return route.fulfill({ json: { originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat' } })
    if (url.pathname === '/api/batches/runtime') return route.fulfill({ json: { tasksEnabled: true, concurrency: 1, maxBatchSize: 5000 } })
    if (url.pathname === '/api/batches') return route.fulfill({ json: { items: [], page: 0, size: 5, total: 0 } })
    if (url.pathname === '/api/tasks') return route.fulfill({ json: { items: [failed], page: 0, size: 20, total: 1 } })
    if (url.pathname === '/api/tasks/8/20260920/1/D') return route.fulfill({ json: failed })
    if (url.pathname.endsWith('/differences')) return route.fulfill({ json: { items: [], page: 0, size: 20, total: 0 } })
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })

  await page.goto('/')
  await expect(page.getByRole('heading', { name: '核对工作台' })).toBeVisible()
  await page.getByRole('link', { name: /查看全部单表任务/ }).click()
  await page.getByLabel('任务状态').selectOption('4')
  await page.getByRole('button', { name: '查询' }).click()
  await expect(page).toHaveURL(/taskState=4/)
  await page.getByRole('link', { name: '查看' }).first().click()
  await expect(page.getByRole('tab', { name: '差异明细' })).toBeVisible()
  await page.getByRole('tab', { name: '执行信息' }).click()
  await expect(page.getByRole('tabpanel')).toContainText('Spark 任务退出')
})

test('tests and saves a database connection, then retries cache refresh', async ({ page }) => {
  let testedPassword: string | null = null
  let savedPassword: string | null = null
  let refreshCalls = 0
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/database-context')) return route.fulfill({ json: { originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat' } })
    if (url.pathname === '/api/databases' && route.request().method() === 'GET') {
      return route.fulfill({ json: { items: [], page: 0, size: 100, total: 0 } })
    }
    if (url.pathname === '/api/databases/test') {
      testedPassword = (route.request().postDataJSON() as { newPassword: string }).newPassword
      return route.fulfill({ json: { success: true, databaseProduct: 'GaussDB', databaseVersion: 'V500', elapsedMs: 31 } })
    }
    if (url.pathname === '/api/databases' && route.request().method() === 'POST') {
      const body = route.request().postDataJSON() as Record<string, unknown>
      savedPassword = body.newPassword as string
      return route.fulfill({ status: 201, json: { ...body, newPassword: undefined, passwordConfigured: true } })
    }
    if (url.pathname === '/api/cache/refresh') {
      refreshCalls += 1
      return route.fulfill({ json: refreshCalls === 1 ? { code: 500, msg: '刷新失败' } : { code: 200, msg: '刷新成功' } })
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })

  await page.goto('/databases')
  await page.getByRole('button', { name: '新建连接' }).click()
  await page.getByLabel('连接编号').fill('9')
  await page.getByLabel('连接名称').fill('GaussDB A')
  await page.getByLabel('JDBC URL').fill('jdbc:postgresql://db/core?currentSchema=business')
  await page.getByLabel('用户名').fill('reader')
  await page.getByLabel('新密码').fill('browser-secret')
  await page.getByRole('button', { name: '测试连接' }).click()
  await expect(page.getByText('连接成功 · GaussDB V500 · 31 ms')).toBeVisible()
  expect(testedPassword).toBe('browser-secret')

  await page.getByRole('button', { name: '保存连接' }).click()
  await expect(page.getByText('连接已保存，但缓存刷新失败')).toBeVisible()
  expect(savedPassword).toBe('browser-secret')
  await expect(page.getByText('browser-secret')).toHaveCount(0)
  await page.getByRole('button', { name: '重试刷新缓存' }).click()
  await expect(page.getByText('新连接已加载到当前服务实例。')).toBeVisible()
  expect(refreshCalls).toBe(2)
})


test('uses configuration directions and creates a batch without connection selectors when there are two connections', async ({ page }, testInfo) => {
  const requests: BatchRequest[] = []
  const batchId = '20260922-002'
  const summary = { batchId, taskBusinessDate: '20260922', verifyBusinessDate: '20260922', createdAt: '20260922120000', sourceBatchId: null, totalCount: 2, waitingCount: 2, runningCount: 0, consistentCount: 0, differenceCount: 0, failedCount: 0, cancelledCount: 0, otherCount: 0, endedCount: 0, databaseContext: null }
  const ready = { bcompIndex: 8, configurationName: '客户余额核对', module: 'CORE', timeNode: 'D', verifyBusinessDate: '20260922', ready: true, issueCode: null, issueMessage: null, configurationChanged: false, databaseContext: batchDatabaseContext }
  const reverse = { originDatabaseId: 4, originDatabaseName: 'UAT', destinationDatabaseId: 3, destinationDatabaseName: 'SIT' }
  const items = [ready, { ...ready, bcompIndex: 9, configurationName: '反向核对', databaseContext: reverse }]
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const path = new URL(route.request().url()).pathname
    if (path === '/api/databases') return route.fulfill({ json: { ...batchDatabasePage, items: batchDatabasePage.items.slice(0, 2), total: 2 } })
    if (path === '/api/batches/preview') {
      requests.push(route.request().postDataJSON())
      return route.fulfill({ json: { fingerprint: 'preview-auto', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', totalCount: 2, readyCount: 2, blockedCount: 0, changedCount: 0, items, databaseContext: null } })
    }
    if (path === '/api/batches' && route.request().method() === 'POST') {
      requests.push(route.request().postDataJSON())
      return route.fulfill({ status: 201, json: summary })
    }
    if (path === `/api/batches/${batchId}`) return route.fulfill({ json: summary })
    if (path === `/api/batches/${batchId}/tasks`) return route.fulfill({ json: { items: [task, { ...task, bcompIndex: 9, configurationName: '反向核对' }], page: 0, size: 20, total: 2 } })
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })
  await page.goto('/batches/new')
  await page.getByLabel('任务业务日期').fill('20260922')
  await expect(page.getByText(/沿用各核对配置原有的两侧连接/)).toBeVisible()
  await expect(page.getByRole('combobox', { name: /原侧数据库连接|目标侧数据库连接/ })).toHaveCount(0)
  await page.getByRole('button', { name: '预检配置' }).click()
  await expect(page.getByRole('row', { name: /客户余额核对/ })).toContainText('原侧 #3 SIT → 目标侧 #4 UAT')
  await expect(page.getByRole('row', { name: /反向核对/ })).toContainText('原侧 #4 UAT → 目标侧 #3 SIT')
  await page.getByRole('button', { name: '确认发起' }).click()
  await expect(page).toHaveURL(`/batches/${batchId}`)
  await expect(page.getByText('未提供统一连接，请查看各任务连接记录')).toBeVisible()
  expect(requests[0]).toEqual({ scope: 'ALL', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', useConfigurationDatabases: true })
  expect(requests[1]).toEqual({ ...requests[0], requestId: expect.any(String), previewFingerprint: 'preview-auto' })
  await testInfo.attach('automatic-batch-requests', { body: JSON.stringify(requests), contentType: 'application/json' })
})

test('previews all configurations, excludes a blocked item, creates a batch and opens the task', async ({ page }, testInfo) => {
  const requests: Record<string, unknown>[] = []
  const switchedContext = { ...batchDatabaseContext, destinationDatabaseId: 3, destinationDatabaseName: 'SIT' }
  const summary = { batchId: '20260922-001', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', createdAt: '20260922120000', sourceBatchId: null, totalCount: 1, waitingCount: 1, runningCount: 0, consistentCount: 0, differenceCount: 0, failedCount: 0, cancelledCount: 0, otherCount: 0, endedCount: 0, databaseContext: switchedContext }
  const ready = { bcompIndex: 8, configurationName: '客户余额核对', module: 'CORE', timeNode: 'D', verifyBusinessDate: '20260922', ready: true, issueCode: null, issueMessage: null, configurationChanged: false }
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/databases') return route.fulfill({ json: batchDatabasePage })
    if (url.pathname.endsWith('/database-context')) return route.fulfill({ json: { ...switchedContext, contextSource: 'TASK_SNAPSHOT' } })
    if (url.pathname === '/api/batches/preview') {
      const body = route.request().postDataJSON(); requests.push(body)
      const excluded = body.excludedIds?.includes(9)
      const items = excluded ? [ready] : [ready, { ...ready, bcompIndex: 9, configurationName: '未配置主键表', ready: false, issueCode: 'BUSINESS_KEY_REQUIRED', issueMessage: '请设置核对主键' }]
      const databaseContext = body.destinationDatabaseId === 3 ? switchedContext : batchDatabaseContext
      const fingerprint = body.destinationDatabaseId === 3 ? 'preview-2' : 'preview-1'
      return route.fulfill({ json: { fingerprint, taskBusinessDate: '20260922', verifyBusinessDate: '20260922', totalCount: items.length, readyCount: 1, blockedCount: excluded ? 0 : 1, changedCount: 0, items, databaseContext } })
    }
    if (url.pathname === '/api/batches' && route.request().method() === 'POST') { requests.push(route.request().postDataJSON()); return route.fulfill({ json: summary, status: 201 }) }
    if (url.pathname === '/api/batches/20260922-001') return route.fulfill({ json: summary })
    if (url.pathname === '/api/batches/20260922-001/tasks') return route.fulfill({ json: { items: [task], page: 0, size: 20, total: 1 } })
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found', traceId: 'e2e' } })
  })
  await page.goto('/batches/new')
  await page.getByLabel('任务业务日期').fill('20260922')
  await expect(page.getByRole('button', { name: '预检配置' })).toBeDisabled()
  await chooseBatchConnection(page, '原侧', 'sit', '#3 SIT')
  await chooseBatchConnection(page, '目标侧', '4', '#4 UAT')
  await page.getByRole('button', { name: '预检配置' }).click()
  const preview = page.getByRole('region', { name: '预检结果' })
  await expect(preview).toContainText('原侧 #3 SIT → 目标侧 #4 UAT')
  await expect(page.getByRole('button', { name: '确认发起' })).toBeDisabled()
  await page.getByRole('checkbox', { name: '排除 未配置主键表' }).check()
  await page.getByRole('button', { name: '排除勾选的 1 项并重新预检' }).click()
  await expect(page.getByRole('button', { name: '确认发起' })).toBeEnabled()
  await chooseBatchConnection(page, '目标侧', 'SIT', '#3 SIT')
  await expect(preview).toHaveCount(0)
  await page.getByRole('button', { name: '预检配置' }).click()
  await expect(preview).toContainText('原侧 #3 SIT → 目标侧 #3 SIT')
  await page.getByRole('button', { name: '确认发起' }).click()
  await expect(page).toHaveURL('/batches/20260922-001')
  await expect(page.getByRole('heading', { name: '批次详情' })).toBeVisible()
  await expect(page.getByRole('progressbar')).toHaveAttribute('value', '0')
  await expect(page.getByText('原侧 #3 SIT → 目标侧 #3 SIT')).toBeVisible()
  expect(requests[0]).toEqual({ scope: 'ALL', taskBusinessDate: '20260922', verifyBusinessDate: '20260922', originDatabaseId: 3, destinationDatabaseId: 4 })
  expect(requests[1]).toMatchObject({ ...requests[0], excludedIds: [9] })
  expect(requests[2]).toMatchObject({ ...requests[1], destinationDatabaseId: 3 })
  expect(requests[3]).toMatchObject({ ...requests[2], previewFingerprint: 'preview-2' })
  expect(requests[3].requestId).toBeTruthy()
  expect(requests.every(body => !('useConfigurationDatabases' in body))).toBe(true)
  await testInfo.attach('manual-batch-requests', { body: JSON.stringify(requests), contentType: 'application/json' })
  await expect(page.getByRole('link', { name: '查看任务' })).toHaveAttribute('href', '/tasks/8/20260920/1/D?batchId=20260922-001')
})

test('shows sit and uat names with the correct missing direction', async ({ page }) => {
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/database-context')) return route.fulfill({ json: { originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat' } })
    if (path.endsWith('/differences')) return route.fulfill({ json: { items: [
      { businessKey: 'AC001', oldContent: null, newContent: 'AC001|+|100.00', lineResult: '2', reason: '生产少' },
      { businessKey: 'AC002', oldContent: 'AC002|+|200.00', newContent: null, lineResult: '3', reason: '信创少' },
      { businessKey: 'AC003', oldContent: 'AC003|+|300.00', newContent: 'AC003|+|301.00', lineResult: '4', reason: 'AMOUNT 字段值不一致' }
    ], page: 0, size: 20, total: 3 } })
    return route.fulfill({ json: { ...task, taskState: '3', taskResult: '1', file1Count: 7, file2Count: 1729516, file1FailureCount: 1729516, file2FailureCount: 7 } })
  })
  await page.goto('/tasks/8/20260920/1/D')
  await expect(page.getByText('仅 uat 存在', { exact: true })).toBeVisible()
  await expect(page.getByText('sit 缺少记录', { exact: true })).toBeVisible()
  await expect(page.getByText('仅 sit 存在', { exact: true })).toBeVisible()
  await expect(page.getByText('uat 缺少记录', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '查看两侧内容' }).first().click()
  await expect(page.getByText('sit 内容', { exact: true })).toBeVisible()
  await expect(page.getByText('uat 内容', { exact: true })).toBeVisible()
  await expect(page.locator('body')).not.toContainText(/旧侧|新侧|生产少|信创少/)
  await page.screenshot({ path: '../output/playwright/result-database-names.png', fullPage: true, animations: 'disabled' })
})

test('daily results show full counts and bounded named field samples', async ({ page }) => {
  const summary = { bcompIndex: 1, resultDate: '20260920', runId: 'v1', taskBusiDate: '20260921', taskBatch: 'b1', timeNode: 'D', configurationName: 'customer', originDatabaseId: 1, originDatabaseName: 'sit', destinationDatabaseId: 2, destinationDatabaseName: 'uat', originCount: 1000005, destinationCount: 2000005, matchedCount: 3, onlyOriginCount: 1000000, onlyDestinationCount: 2000000, differentCount: 2, detailLimit: 1000, originSamples: 1000, destinationSamples: 1000, differentSamples: 2, publishedAt: '20260922120000', detailsExpired: '0' }
  await page.route(/^http:\/\/127\.0\.0\.1:4173\/api\//, async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/results') return route.fulfill({ json: { results: { items: [summary], total: 1, page: 0, size: 20 }, connections: [{ ...summary, objectCount: 1 }] } })
    if (url.pathname.endsWith('/field-patterns')) {
      expect(url.searchParams.get('version')).toBe('v1')
      return route.fulfill({ json: [
        { patternId: 'balance-status', fields: ['BALANCE', 'STATUS'], differentCount: 1, sampleCount: 1 },
        { patternId: 'balance', fields: ['BALANCE'], differentCount: 1, sampleCount: 1 }
      ] })
    }
    if (url.pathname.endsWith('/differences')) {
      expect(url.searchParams.get('version')).toBe('v1')
      if (url.searchParams.get('type') === '4') expect(url.searchParams.get('patternId')).toBe('balance-status')
      expect(url.searchParams.get('size')).toBe('100')
      const fields = url.searchParams.get('type') === '4'
        ? [{ name: 'BALANCE', label: '余额', originValue: '100.00', destinationValue: '120.00' }, { name: 'STATUS', label: '状态', originValue: '正常', destinationValue: '冻结' }]
        : [{ name: 'CUSTOMER_NO', label: '客户号', originValue: 'C001', destinationValue: null }, { name: 'BALANCE', label: '余额', originValue: '100.00', destinationValue: null }]
      return route.fulfill({ json: { summary, items: [{ businessKey: '["C001"]', detail: { fields, truncated: false } }], page: 0, size: 100, total: url.searchParams.get('type') === '4' ? 1 : 1000 } })
    }
    return route.fulfill({ json: summary })
  })
  await page.goto('/results?date=20260920')
  await expect(page.getByText('1,000,005', { exact: true })).toBeVisible()
  await expect(page.getByText('sit 核对时总量', { exact: true })).toBeVisible()
  await page.screenshot({ path: '../output/playwright/daily-results.png', fullPage: true, animations: 'disabled' })
  await page.getByRole('link', { name: '查看样本' }).click()
  await expect(page.getByText(/实际差异 1,000,000 条 · 已保存明细 1,000 条/)).toBeVisible()
  await expect(page.getByText('客户号', { exact: true })).toBeVisible()
  await expect(page.getByText('C001', { exact: true })).toBeVisible()
  await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
  await expect(page.getByRole('button', { name: /BALANCE.*STATUS/ })).toBeVisible()
  await expect(page.getByText('uat 冻结')).toBeVisible()
  await expect(page.getByRole('button', { name: '查看字段' })).toHaveCount(0)
  await page.screenshot({ path: '../output/playwright/daily-result-fields.png', fullPage: true, animations: 'disabled' })
})

test('old task differences revalidate on focus and polling and remove an expanded expired row', async ({ page }, testInfo) => {
  let expired = false, businessKey = 'OLD-TASK-ROW'
  await page.route(/\/api\/tasks\/8\/20260920\/1\/D(?:\/|\?|$)/, route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/database-context')) return route.fulfill({ json: { originDatabaseName: 'SIT', destinationDatabaseName: 'UAT', contextSource: 'TASK_SNAPSHOT' } })
    if (path.endsWith('/differences')) return route.fulfill({ json: {
      items: expired ? [] : [{ businessKey, oldContent: 'PRIVATE-LEGACY-CONTENT', newContent: 'other value', lineResult: '4', reason: '字段值不一致' }],
      page: 0, size: 20, total: expired ? 0 : 21
    } })
    return route.fulfill({ json: { ...task, taskState: '3', taskResult: '1', file1Count: 321, file2Count: 320, endedAt: '20260920123000' } })
  })
  await page.clock.install()
  await page.goto('/tasks/8/20260920/1/D')
  await expect(page.getByText('OLD-TASK-ROW', { exact: true })).toBeVisible()
  businessKey = 'FOCUS-REVALIDATED'
  await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')))
  await expect(page.getByText('FOCUS-REVALIDATED', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '查看两侧内容' }).click()
  await expect(page.getByText('PRIVATE-LEGACY-CONTENT', { exact: true })).toBeVisible()
  expired = true
  await page.clock.fastForward(16000)
  await expect(page.getByText('PRIVATE-LEGACY-CONTENT', { exact: true })).toHaveCount(0)
  await expect(page.getByText('FOCUS-REVALIDATED', { exact: true })).toHaveCount(0)
  await expect(page.getByLabel('分页')).toHaveCount(0)
  await expect(page.getByText(/今天和前 6 个自然日/)).toBeVisible()
  await expect(page.getByText('321', { exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('old-task-expired.png'), fullPage: true, animations: 'disabled' })
})
