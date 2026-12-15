import { expect, test, type Page } from '@playwright/test'

const runId = '6652fd80-95b9-4720-959a-7f7ff438be00'
const earlierRunId = '6652fd80-95b9-4720-959a-7f7ff438be01'
const expiredRunId = '6652fd80-95b9-4720-959a-7f7ff438be02'
const filterId = '6652fd80-95b9-4720-959a-7f7ff438be10'
const laterFilterId = '6652fd80-95b9-4720-959a-7f7ff438be11'
const currentFilterId = '6652fd80-95b9-4720-959a-7f7ff438be12'
const originalFilterId = '6652fd80-95b9-4720-959a-7f7ff438be13'
const fieldRuleId = '6652fd80-95b9-4720-959a-7f7ff438be20'
const rowRuleId = '6652fd80-95b9-4720-959a-7f7ff438be21'
const unselectedRunId = '6652fd80-95b9-4720-959a-7f7ff438be03'
const statusPattern = 'a'.repeat(64)
const originalPattern = 'b'.repeat(64)
const archive = {
  bcompIndex: 34, resultDate: '20261130', runId, taskBusiDate: '20261201', taskBatch: 'batch-A', timeNode: 'D',
  configurationName: 'balances', configurationDisplayName: '账户余额', sourceTableName: 'acct_balances',
  originDatabaseId: 1, originDatabaseName: 'SIT', destinationDatabaseId: 2, destinationDatabaseName: 'UAT',
  originCount: 8, destinationCount: 7, matchedCount: 3, onlyOriginCount: 2, onlyDestinationCount: 1,
  differentCount: 3, detailLimit: -1, originSamples: 2, destinationSamples: 1, differentSamples: 3,
  publishedAt: '20261201131000', detailsExpired: '0'
}
const fieldRule = { ruleId: fieldRuleId, name: '金额容差', conditionSql: 'ABS(a.amount-b.amount)<=0.1', action: 'FIELD',
  fields: ['amount'], enabled: true, configurationIds: [34], version: 1, createdAt: '20261201131500', updatedAt: '20261201131500' }
const rowRule = { ...fieldRule, ruleId: rowRuleId, name: '测试记录', action: 'ROW', fields: [], conditionSql: "origin_exists AND difference_type IN (3, 4) AND a.status = 'TEST'" }
const summary = {
  filterId, archiveRunId: runId, state: 'COMPLETE', createdAt: '20261201132000', completedAt: '20261201132001',
  originalOnlyOriginCount: 2, originalOnlyDestinationCount: 1, originalDifferentCount: 3,
  remainingOnlyOriginCount: 1, remainingOnlyDestinationCount: 1, remainingDifferentCount: 1,
  hitRowCount: 4, excludedRowCount: 3, fieldCounts: { status: 1 }, rules: [fieldRule, rowRule],
  ruleHits: [{ ruleId: fieldRuleId, name: fieldRule.name, matchedRows: 3 }, { ruleId: rowRuleId, name: rowRule.name, matchedRows: 2 }]
}
const current = { state: 'READY', runId, tableName: 'TSS_BCOMP_FD_34', ignoreSqlAllowed: true, revision: 'revision-1',
  summary: { ...summary, filterId: currentFilterId } }
const original = { ...current, revision: 'unfiltered', summary: { ...summary, filterId: originalFilterId, remainingOnlyOriginCount: 2,
  remainingOnlyDestinationCount: 1, remainingDifferentCount: 3, hitRowCount: 0, excludedRowCount: 0,
  fieldCounts: { amount: 2, status: 1 }, rules: [], ruleHits: [] } }
const field = (name: string, originValue: string | null, destinationValue: string | null) => ({ name, originValue, destinationValue })
const ledgerRow = (sampleNo: number, value: string, columns: ReturnType<typeof field>[]) => ({
  businessKey: JSON.stringify([value]), sampleNo, detail: { keys: [{ name: 'id', value, originRawValue: value, destinationRawValue: value }], rawKeysAvailable: true, fields: columns, truncated: false }
})
const config = { basic: { bcompIndex: 34, name: 'balances', configurationName: '账户余额', sourceTableName: 'acct_balances', state: '1', range: '', timeNode: 'D', partitionNum: 1, maxPartitionNum: 64, dateMode: '1', memo: '', module: '', sampleLimit: -1 },
  tableSql: { origDatabaseId: 1, destDatabaseId: 2, origSql: 'SELECT id, amount, status FROM account', destSql: 'SELECT id, amount, status FROM account_copy' },
  fields: ['id', 'amount', 'status'].map((name, index) => ({ name, type: index === 1 ? '2' : '1', memo: '', oldIndex: index + 1, newIndex: index + 1, indexFlag: index === 0 ? '1' : '0', enumFlag: '0', enumIndex: null, partitionFlag: '0', ignoreValue: null, ignoreFlag: '0' }))
}
const archivePath = `/api/full-archives/${runId}`
const pagination = <T,>(items: T[], page = 0, size = 20, total = items.length) => ({ items, page, size, total })

async function mockArchive(page: Page) {
  const records: unknown[] = []
  const differences: URLSearchParams[] = []
  const applied: Array<{ requestId: string; ruleIds: string[] }> = []
  let latest = summary
  await page.route('**/api/difference-rules?*', route => route.fulfill({ json: pagination([fieldRule, rowRule]) }))
  await page.route('**/api/difference-filter-runs/*', route => {
    const id = new URL(route.request().url()).pathname.split('/').at(-1)
    if (id === filterId || id === laterFilterId) return route.fulfill({ json: { ...summary, filterId: id } })
    if (id === unselectedRunId) return route.fulfill({ json: { ...summary, archiveRunId: earlierRunId, filterId: id } })
    return route.fulfill({ status: 404, json: { code: 'FILTER_NOT_FOUND', message: '该过滤版本不存在' } })
  })
  await page.route('**/api/full-archives/**', route => {
    const url = new URL(route.request().url())
    if (url.pathname === `/api/full-archives/${expiredRunId}`) return route.fulfill({ status: 410, json: { code: 'ARCHIVE_EXPIRED', message: '归档已超过 7 天保留期限' } })
    if (url.pathname === archivePath) return route.fulfill({ json: { ...archive, current } })
    if (url.pathname === `${archivePath}/current`) {
      return route.fulfill({ json: url.searchParams.get('original') === 'true' ? original : current })
    }
    if (url.pathname === `${archivePath}/storage`) return route.fulfill({ json: {
      full: true, tableName: 'TSS_BCOMP_FD_34', ready: true, message: null
    } })
    if (url.pathname === `${archivePath}/filters/latest`) return route.fulfill({ json: latest })
    if (url.pathname === `${archivePath}/filters`) {
      if (route.request().method() === 'POST') {
        applied.push(route.request().postDataJSON())
        latest = { ...summary, filterId: laterFilterId }
        if (applied.length === 1) return route.abort('failed')
        return route.fulfill({ status: 201, json: latest })
      }
      return route.fulfill({ json: pagination([{ ...summary, filterId: laterFilterId }, summary]) })
    }
    if (url.pathname === `${archivePath}/differences`) {
      differences.push(url.searchParams)
      const filtered = url.searchParams.has('filterId') && url.searchParams.get('filterId') !== originalFilterId
      const excluded = url.searchParams.get('view') === 'excluded'
      const items = url.searchParams.get('type') === '4'
        ? excluded ? [ledgerRow(16, 'excluded-row', [field('amount', '2.0', '2.1')])]
          : [ledgerRow(17, 'account-17', [...(filtered ? [] : [field('amount', '1.0', '1.1')]), field('status', null, 'OPEN')])]
        : [ledgerRow(18, 'origin-only', [field('amount', '2.0', null)])]
      if (url.searchParams.get('type') === '4' && !filtered && !url.searchParams.has('patternId')) {
        items.push(ledgerRow(16, 'excluded-row', [field('amount', '2.0', '2.1')]), ledgerRow(19, 'account-19', [field('amount', '3.0', '3.1')]))
      }
      return route.fulfill({ json: { ...pagination(items, 0, 100), summary: archive } })
    }
    if (url.pathname === `${archivePath}/field-patterns`) {
      const fields = url.searchParams.has('filterId') && url.searchParams.get('filterId') !== originalFilterId ? ['status'] : ['amount', 'status']
      return route.fulfill({ json: [{ patternId: fields.length === 1 ? statusPattern : originalPattern, fields, differentCount: 1, sampleCount: 1, collapsedPatternCount: 0 }] })
    }
    if (url.pathname === `${archivePath}/query-context`) {
      expect(url.searchParams.get('version')).toBe(runId)
      return route.fulfill({ json: { available: true, keys: [{ name: 'id' }], originSql: config.tableSql.origSql, destinationSql: config.tableSql.destSql,
        decimalFields: { origin: ['amount'], destination: ['amount'] } } })
    }
    if (url.pathname === `${archivePath}/record-query`) {
      records.push(route.request().postDataJSON())
      return route.fulfill({ json: { queriedAt: '2026-12-01T05:30:00Z', allFields: false, sides: [{
        side: 'origin', databaseId: 1, databaseName: 'SIT', sql: 'SELECT id FROM account WHERE id = ?',
        parameters: [{ type: 'VARCHAR', value: 'account-17' }], columns: [{ name: 'id', type: 'VARCHAR' }], rows: [['account-17']],
        hasMore: false, truncated: false
      }] } })
    }
    if (url.pathname === `${archivePath}/filter-export`) {
      expect(url.searchParams.get('includeDuplicateSamples')).toBe('true')
      expect(url.searchParams.get('filterId')).toBe(currentFilterId)
      return route.fulfill({ body: 'mock workbook', headers: {
        'content-type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', 'content-disposition': 'attachment; filename="statistics.xlsx"'
      } })
    }
    return route.fulfill({ status: 404, json: { code: 'ARCHIVE_NOT_FOUND', message: '找不到归档' } })
  })
  return { records, differences, applied }
}

test('archive applies current rules by default and pins details, query, export, and alternate versions', async ({ page }, testInfo) => {
  const mock = await mockArchive(page)
  await page.goto(`/full-archives/${runId}`)
  await expect(page.getByRole('heading', { name: '账户余额' })).toBeVisible()
  await expect(page.getByText('TSS_BCOMP_FD_34', { exact: true })).toBeVisible()
  await expect(page.getByText(/今天和前 6 个自然日/)).toBeVisible()
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 1' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '仅 UAT 存在 1' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 1' })).toBeVisible()
  await expect(page.getByLabel('查看版本')).toHaveValue('current')
  await expect(page.getByRole('option', { name: /手动 ·/ })).toHaveCount(2)
  await expect.poll(() => mock.differences.at(-1)?.get('filterId')).toBe(currentFilterId)
  const grid = page.getByRole('region', { name: '差异明细宽表' })
  await expect(grid.getByRole('columnheader', { name: 'status' })).toBeVisible()
  await expect(grid.getByRole('columnheader', { name: 'amount' })).toHaveCount(0)
  await expect(grid.getByText('NULL', { exact: false })).toBeVisible()
  await expect(page.getByText('每条规则独立统计，命中行可重叠。')).toBeVisible()
  await expect(page.getByRole('row').filter({ hasText: '金额容差' }).getByRole('cell', { name: '3', exact: true })).toBeVisible()
  await expect(page.getByRole('row').filter({ hasText: '测试记录' }).getByRole('cell', { name: '2', exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('archive-filtered.png'), fullPage: true, animations: 'disabled' })
  await page.getByRole('button', { name: /\[status\]/ }).click()
  await expect.poll(() => mock.differences.at(-1)?.get('patternId')).toBe(statusPattern)
  await page.getByRole('checkbox', { name: '附带重复键样本' }).check()
  const [file] = await Promise.all([page.waitForEvent('download'), page.getByRole('button', { name: '导出过滤统计' }).click()])
  expect(file.suggestedFilename()).toBe('statistics.xlsx')
  await grid.getByRole('button', { name: 'DB 查询' }).click()
  await expect(page.getByRole('dialog').getByRole('cell', { name: 'account-17' })).toBeVisible()
  expect(mock.records).toEqual([{ version: runId, type: '4', sampleNo: 17, allFields: false, filterId: currentFilterId }])
  await page.getByRole('dialog').getByRole('checkbox', { name: '核对 SQL 全部字段' }).check()
  await expect(page.getByRole('dialog').getByText('本条样本没有可标记的核对差异字段。')).toBeVisible()
  expect(mock.records.at(-1)).toEqual({ version: runId, type: '4', sampleNo: 17, allFields: false, queryAllColumns: true, filterId: currentFilterId })
  await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('button', { name: '已排除', exact: true }).click()
  await expect(grid.getByText('excluded-row')).toBeVisible()
  await expect(grid.getByTitle('2.0', { exact: true })).toHaveText('2')
  await expect(grid.getByRole('cell', { name: /SIT 2.*UAT 2\.1/ })).toBeVisible()
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 1' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '仅 UAT 存在 0' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 2' })).toBeVisible()
  await expect.poll(() => mock.differences.at(-1)?.get('view')).toBe('excluded')
  await grid.getByRole('button', { name: 'DB 查询' }).click()
  await expect.poll(() => mock.records.at(-1)).toEqual({ version: runId, type: '4', sampleNo: 16, allFields: false, filterId: currentFilterId })
  await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByLabel('查看版本').selectOption('original')
  await expect(grid.getByRole('columnheader', { name: 'amount' })).toBeVisible()
  await expect.poll(() => mock.differences.at(-1)?.get('filterId')).toBe(originalFilterId)
  await page.getByLabel('查看版本').selectOption(laterFilterId)
  await expect(grid.getByRole('columnheader', { name: 'amount' })).toHaveCount(0)
  await expect.poll(() => mock.differences.at(-1)?.get('filterId')).toBe(laterFilterId)
  await page.getByRole('tab', { name: /仅 SIT 存在/ }).click()
  await expect(grid.getByText('origin-only')).toBeVisible()
  await expect(grid.getByTitle('2.0', { exact: true })).toHaveText('2')
})

test('archive keeps its filtered rows available and can recover the historical shared table status', async ({ page }, testInfo) => {
  await mockArchive(page)
  let available = false
  await page.route(`**${archivePath}`, route => route.fulfill({ json: { ...archive,
    current: { state: 'UNSUPPORTED', runId, tableName: 'TSS_BCOMP_FULL_RECORD_NEW', ignoreSqlAllowed: false,
      message: '历史共享表仅支持原始差异和已有手动版本' }
  } }))
  await page.route(`**${archivePath}/storage`, route => available
    ? route.fulfill({ json: { full: true, tableName: 'TSS_BCOMP_FULL_RECORD_NEW', ready: true, message: null } })
    : route.fulfill({ status: 503, json: { code: 'TEMPORARY_FAILURE', message: '状态查询暂不可用' } }))
  await page.goto(`/full-archives/${runId}`)
  await expect(page.getByText('存储状态读取失败')).toBeVisible()
  await expect(page.getByText('历史共享表仅支持原始差异和已有手动版本')).toBeVisible()
  await expect(page.getByRole('button', { name: '生成手动过滤版本' })).toHaveCount(0)
  await page.getByLabel('查看版本').selectOption(filterId)
  const grid = page.getByRole('region', { name: '差异明细宽表' })
  await expect(grid.getByRole('columnheader', { name: 'status' })).toBeVisible()

  available = true
  await page.getByRole('button', { name: '重查状态' }).click()
  await expect(page.getByText('TSS_BCOMP_FULL_RECORD_NEW', { exact: true })).toBeVisible()
  await expect(page.getByText('历史共享表')).toBeVisible()
  await expect(page.getByText('TSS_BCOMP_FD_34', { exact: true })).toHaveCount(0)
  await expect(grid.getByRole('columnheader', { name: 'status' })).toBeVisible()
  await page.evaluate(() => window.scrollTo(0, 0))
  await page.screenshot({ path: testInfo.outputPath('archive-shared-storage.png'), fullPage: true, animations: 'disabled' })
})

test('configuration lists full storage and the editor can recheck an unready table', async ({ page }, testInfo) => {
  let ready = false
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([
    config.basic, { ...config.basic, bcompIndex: 35, name: 'balances_sampled', configurationName: '余额抽样', sampleLimit: 50 }
  ]) }))
  await page.route('**/api/configurations/34', route => route.fulfill({ json: config }))
  await page.route('**/api/configurations/34/full-sample-storage', route => route.fulfill({ json: {
    full: true, tableName: 'TSS_BCOMP_FD_34', ready, message: ready ? null : '全量差异表尚未创建'
  } }))
  await page.route('**/api/configuration-options', route => route.fulfill({ json: { states: ['1'], enums: [], ignoreValues: [] } }))
  await page.route('**/api/databases?*', route => route.fulfill({ json: pagination([{ databaseId: 1, databaseName: 'SIT' }, { databaseId: 2, databaseName: 'UAT' }]) }))

  await page.goto('/configurations')
  const full = page.getByRole('row', { name: /账户余额/ })
  await expect(full.getByText('TSS_BCOMP_FD_34', { exact: true })).toBeVisible()
  await expect(full.getByText('未就绪', { exact: true })).toBeVisible()
  await expect(page.getByRole('row', { name: /余额抽样/ }).getByText('抽样保存')).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('configurations-full-storage.png'), fullPage: true, animations: 'disabled' })
  await full.getByRole('link', { name: '编辑' }).click()

  await expect(page.getByText('全量差异表尚未创建')).toBeVisible()
  await expect(page.getByText(/保存后自动创建或复用/)).toBeVisible()
  await expect(page.getByText(/今天和前 6 个自然日/)).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('configuration-storage-unready.png'), fullPage: true, animations: 'disabled' })
  ready = true
  await page.getByRole('button', { name: '重查状态' }).click()
  await expect(page.getByText('已就绪', { exact: true })).toBeVisible()
  await expect(page.getByText('全量差异表尚未创建')).toHaveCount(0)
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(page.getByText('TSS_BCOMP_FD_34', { exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('configuration-storage-mobile.png'), fullPage: true, animations: 'disabled' })
})

test('single apply reuses a lost-response request ID after reload and retires it after success', async ({ page }) => {
  const mock = await mockArchive(page)
  await page.goto(`/full-archives/${runId}`)
  const open = () => page.getByRole('button', { name: '生成手动过滤版本' }).click()
  const dialog = page.getByRole('dialog', { name: '应用差异规则' })
  const execute = dialog.getByRole('button', { name: '生成过滤版本' })
  const amount = dialog.getByRole('checkbox', { name: /金额容差/ })
  const row = dialog.getByRole('checkbox', { name: /测试记录/ })
  await open()
  await expect(execute).toBeDisabled()
  await amount.check()
  await row.check()
  await execute.click()
  await expect(dialog.getByRole('alert')).toBeVisible()
  await page.reload()
  await open()
  await row.check()
  await amount.check()
  await execute.click()
  await expect(dialog).toHaveCount(0)
  expect(mock.applied).toEqual([
    { requestId: expect.stringMatching(/^[\da-f-]{36}$/), ruleIds: [fieldRuleId, rowRuleId] },
    mock.applied[0]
  ])
  await expect.poll(() => mock.differences.at(-1)?.get('filterId')).toBe(laterFilterId)

  await open()
  await amount.check()
  await row.check()
  await execute.click()
  await expect(dialog).toHaveCount(0)
  expect(mock.applied[2].requestId).not.toBe(mock.applied[0].requestId)
})

test('ambiguous gateway responses keep the request ID until a definitive rule rejection', async ({ page }) => {
  await mockArchive(page)
  const requests: string[] = []
  await page.route(`**${archivePath}/filters`, route => {
    if (route.request().method() !== 'POST') return route.fallback()
    requests.push(route.request().postDataJSON().requestId)
    if (requests.length === 1) return route.fulfill({ status: 502, body: 'Gateway error' })
    if (requests.length === 2) return route.fulfill({
      status: 422, json: { code: 'FILTER_RULE_DISABLED', message: '所选规则已停用' }
    })
    return route.fulfill({ status: 201, json: summary })
  })
  await page.goto(`/full-archives/${runId}`)
  await page.getByRole('button', { name: '生成手动过滤版本' }).click()
  const dialog = page.getByRole('dialog', { name: '应用差异规则' })
  await dialog.getByRole('checkbox', { name: /金额容差/ }).check()
  const execute = dialog.getByRole('button', { name: '生成过滤版本' })
  await execute.click()
  await expect(dialog.getByRole('alert')).toContainText('应用结果未确认')
  await execute.click()
  await expect(dialog.getByRole('alert')).toContainText('所选规则已停用')
  await execute.click()
  await expect(dialog).toHaveCount(0)
  expect(requests).toHaveLength(3)
  expect(requests[1]).toBe(requests[0])
  expect(requests[2]).not.toBe(requests[1])
})

test('expired or unavailable versions show an explicit error', async ({ page }) => {
  await mockArchive(page)
  await page.goto(`/full-archives/${expiredRunId}`)
  await expect(page.getByRole('alert')).toContainText('归档已过期')
  await expect(page.getByRole('button', { name: '生成手动过滤版本' })).toHaveCount(0)
  await page.goto(`/full-archives/${runId}?filterId=6652fd80-95b9-4720-959a-7f7ff438beff`)
  await expect(page.getByRole('alert')).toContainText('该过滤版本不存在')
  await page.goto(`/full-archives/${runId}?filterId=${unselectedRunId}`)
  await expect(page.getByRole('alert')).toContainText('该过滤版本不属于当前归档')
  await page.getByLabel('查看版本').selectOption('original')
  await expect(page.getByRole('region', { name: '差异明细宽表' }).getByRole('columnheader', { name: 'amount' })).toBeVisible()
})

test('batch reuses a lost-response request ID after reopening and reports partial outcomes', async ({ page }) => {
  const bodies: unknown[] = []
  await page.route('**/api/full-archives?*', route => route.fulfill({ json: pagination([
    { ...archive, current }, { ...archive, runId: earlierRunId, taskBatch: 'batch-B', current: { ...current, runId: earlierRunId } },
    { ...archive, runId: expiredRunId, taskBatch: 'batch-C', current: { ...current, runId: expiredRunId } },
    { ...archive, runId: unselectedRunId, taskBatch: 'batch-D', current: { ...current, runId: unselectedRunId, ignoreSqlAllowed: false } }
  ]) }))
  await page.route('**/api/difference-rules?*', route => route.fulfill({ json: pagination([fieldRule, rowRule]) }))
  await page.route('**/api/difference-filter-runs/batch', route => {
    bodies.push(route.request().postDataJSON())
    if (bodies.length === 1) return route.abort('failed')
    return route.fulfill({ json: {
      completedCount: 1, skippedCount: 1, failedCount: 1,
      items: [{ runId, status: 'COMPLETE', filterId, message: '全部 1 条规则失效，已保留原始差异' }, { runId: earlierRunId, status: 'SKIPPED', message: '没有适用规则' },
        { runId: expiredRunId, status: 'FAILED', errorCode: 'ARCHIVE_EXPIRED', message: '归档已超过 7 天保留期限' }]
    } })
  })
  await page.goto('/full-archives')
  await expect(page.getByRole('heading', { name: '全量存档' })).toBeVisible()
  await expect(page.getByText(/今天和前 6 个自然日/)).toBeVisible()
  await expect(page.getByRole('row', { name: /batch-A/ })).toBeVisible()
  await expect(page.getByRole('row', { name: /batch-B/ })).toBeVisible()
  const batch = page.getByRole('button', { name: '批量应用规则' })
  await expect(batch).toBeDisabled()
  await expect(page.getByRole('row', { name: /batch-D/ }).getByRole('checkbox')).toBeDisabled()
  for (const batchId of ['batch-A', 'batch-B', 'batch-C']) await page.getByRole('row', { name: new RegExp(batchId) }).getByRole('checkbox').check()
  await batch.click()
  const dialog = page.getByRole('dialog', { name: '批量应用差异规则' })
  await dialog.getByRole('checkbox', { name: /金额容差/ }).check()
  const execute = dialog.getByRole('button', { name: '批量生成过滤版本' })
  await execute.click()
  await expect(dialog.getByRole('alert')).toBeVisible()
  await dialog.getByRole('button', { name: '关闭' }).click()
  await expect(dialog).toHaveCount(0)
  await batch.click()
  await dialog.getByRole('checkbox', { name: /金额容差/ }).check()
  await execute.click()
  const outcome = page.getByRole('region', { name: '批量应用结果' })
  await expect(outcome.getByText('成功 1 项 · 跳过 1 项 · 失败 1 项')).toBeVisible()
  await expect(outcome.getByText('没有适用规则')).toBeVisible()
  await expect(outcome.getByText('全部 1 条规则失效，已保留原始差异')).toBeVisible()
  await expect(outcome.getByText('归档已超过 7 天保留期限')).toBeVisible()
  await expect(outcome.getByRole('link', { name: '查看版本' })).toHaveAttribute('href', `/full-archives/${runId}?filterId=${filterId}`)
  expect(bodies).toEqual([
    { requestId: expect.stringMatching(/^[\da-f-]{36}$/), runIds: [runId, earlierRunId, expiredRunId], ruleIds: [fieldRuleId] },
    bodies[0]
  ])
})

test('rule form searches configurations across pages and validates SQL and FIELD or ROW shapes', async ({ page }, testInfo) => {
  const validations: unknown[] = []
  let created: unknown
  const payload = { name: '金额容差', conditionSql: 'ABS(a.amount-b.amount)<=0.1', action: 'FIELD', fields: ['amount'], enabled: true, configurationIds: [34, 367] }
  await page.route('**/api/configurations?*', route => {
    const params = new URL(route.request().url()).searchParams
    if (params.get('fullOnly') !== 'true') {
      return route.fulfill({ json: pagination([{ ...config.basic, bcompIndex: 13, configurationName: '抽样配置', sampleLimit: 5 }]) })
    }
    const next = Number(params.get('page'))
    if (params.get('keyword') === '余额') return route.fulfill({ json: pagination([config.basic], 0, 20) })
    const matching = next === 0 ? [config.basic] : [{ ...config.basic, bcompIndex: 367, name: 'balances_history', configurationName: '余额历史' }]
    return route.fulfill({ json: pagination(matching, next, 20, 21) })
  })
  await page.route('**/api/configurations/34', route => route.fulfill({ json: config }))
  await page.route(/\/api\/difference-rules(?:\?|\/|$)/, route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/validate')) {
      const request = route.request().postDataJSON()
      validations.push(request)
      return request.conditionSql.startsWith('SELECT') ? route.fulfill({ status: 400, json: { code: 'INVALID_FILTER_RULE', message: '请输入布尔表达式' } })
        : route.fulfill({ json: { valid: true, referencedFields: ['amount'] } })
    }
    if (route.request().method() === 'POST') {
      created = route.request().postDataJSON()
      return route.fulfill({ status: 201, json: { ...fieldRule, ...(created as object) } })
    }
    return route.fulfill({ json: pagination(created ? [fieldRule] : []) })
  })
  await page.goto('/difference-rules/new')
  await expect(page.getByRole('heading', { name: '新建差异规则' })).toBeVisible()
  await page.getByLabel('规则名称').fill('金额容差')
  await expect(page.getByLabel('处理动作')).toHaveValue('FIELD')
  const bindings = page.getByRole('region', { name: '绑定核对配置' })
  await bindings.getByRole('checkbox', { name: /账户余额/ }).check()
  await bindings.getByRole('button', { name: '下一页' }).click()
  await bindings.getByRole('checkbox', { name: /余额历史/ }).check()
  await bindings.getByLabel('搜索配置').fill('余额')
  await bindings.getByRole('button', { name: '搜索', exact: true }).click()
  await expect(bindings.getByRole('checkbox', { name: /账户余额/ })).toBeChecked()
  await expect(bindings.getByText('已绑定 2 项')).toBeVisible()
  await page.getByRole('checkbox', { name: 'amount', exact: true }).check()
  await page.getByLabel('SQL 条件').fill('SELECT amount FROM acct_balances')
  await page.getByRole('button', { name: '校验规则' }).click()
  await expect(page.getByRole('alert')).toContainText('请输入布尔表达式')
  await page.getByLabel('SQL 条件').fill(payload.conditionSql)
  await page.getByRole('button', { name: '校验规则' }).click()
  await expect(page.getByRole('status').filter({ hasText: '规则校验通过' })).toBeVisible()
  expect(validations.at(-1)).toEqual(payload)
  await page.evaluate(() => window.scrollTo(0, 0))
  await page.screenshot({ path: testInfo.outputPath('archive-rule-form.png'), fullPage: true, animations: 'disabled' })
  await page.getByLabel('处理动作').selectOption('ROW')
  await expect(page.getByRole('checkbox', { name: 'amount', exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '保存规则' }).click()
  await expect(page.getByRole('heading', { name: '差异规则' })).toBeVisible()
  expect(created).toEqual({ ...payload, action: 'ROW', fields: [] })
})

test('editing a legacy binding keeps removal available without offering sampled configurations', async ({ page }) => {
  const legacy = { ...config.basic, bcompIndex: 13, configurationName: '抽样配置', sampleLimit: 5 }
  let saved: number[] = []
  await page.route('**/api/configurations?*', route => {
    const params = new URL(route.request().url()).searchParams
    return route.fulfill({ json: pagination(params.get('fullOnly') === 'true' ? [config.basic] : [config.basic, legacy]) })
  })
  await page.route('**/api/configurations/34', route => route.fulfill({ json: config }))
  await page.route('**/api/difference-rules?*', route => route.fulfill({ json: pagination([fieldRule]) }))
  await page.route(`**/api/difference-rules/${fieldRuleId}`, route => {
    if (route.request().method() === 'PUT') {
      saved = route.request().postDataJSON().configurationIds
      return route.fulfill({ json: fieldRule })
    }
    return route.fulfill({ json: { ...fieldRule, configurationIds: [34, 13] } })
  })
  await page.goto(`/difference-rules/${fieldRuleId}`)
  await expect(page.getByRole('checkbox', { name: /账户余额/ })).toBeVisible()
  await expect(page.getByRole('checkbox', { name: /抽样配置/ })).toHaveCount(0)
  await page.getByRole('button', { name: '移除绑定 #13' }).click()
  await page.getByRole('button', { name: '保存规则' }).click()
  await expect(page.getByRole('heading', { name: '差异规则', exact: true })).toBeVisible()
  expect(saved).toEqual([34])
})

test('the open current archive refreshes rule changes and keeps unfiltered access after a failed revision', async ({ page }, testInfo) => {
  const mock = await mockArchive(page)
  let latest: object = current
  await page.route(`**${archivePath}`, route => route.fulfill({ json: { ...archive, current: latest } }))
  await page.route(`**${archivePath}/current?*`, route => {
    const raw = new URL(route.request().url()).searchParams.get('original') === 'true'
    return route.fulfill({ json: raw ? original : latest })
  })
  await page.clock.install()
  await page.goto(`/full-archives/${runId}`)
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 1' })).toBeVisible()
  latest = { ...current, revision: 'revision-2', summary: { ...current.summary, filterId: laterFilterId, remainingDifferentCount: 2 } }
  await page.clock.fastForward(16000)
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 2' })).toBeVisible()
  await expect.poll(() => mock.differences.at(-1)?.get('filterId')).toBe(laterFilterId)
  latest = { ...current, state: 'FAILED', revision: null, summary: null, message: '当前规则与该运行的字段不匹配' }
  await page.clock.fastForward(16000)
  await expect(page.getByText('当前规则与该运行的字段不匹配')).toBeVisible()
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 1' })).toHaveCount(0)
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 2' })).toHaveCount(0)
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 3' })).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('archive-current-failed.png'), fullPage: true, animations: 'disabled' })
  await page.getByLabel('查看版本').selectOption('original')
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 3' })).toBeVisible()
})

test('configuration selects full retention, an explicit sample size, or the service default', async ({ page }) => {
  const saved: unknown[] = []
  let sampleLimit: number | null = -1
  const current = () => ({ ...config, basic: { ...config.basic, sampleLimit } })
  await page.route('**/api/configurations/34', route => {
    if (route.request().method() === 'PUT') expect(route.request().postDataJSON().basic).not.toHaveProperty('sampleLimit')
    return route.fulfill({ json: route.request().method() === 'PUT'
      ? { saved: true, cacheRefreshed: true, configuration: current() } : current() })
  })
  await page.route('**/api/configurations/34/sample-limit', route => {
    expect(route.request().method()).toBe('PUT')
    const body = route.request().postDataJSON()
    saved.push(body)
    sampleLimit = body.sampleLimit
    return route.fulfill({ json: { saved: true, cacheRefreshed: true, configuration: current() } })
  })
  await page.route('**/api/configurations/34/full-sample-storage', route => route.fulfill({ json: {
    full: sampleLimit === -1, tableName: sampleLimit === -1 ? 'TSS_BCOMP_FD_34' : null, ready: true, message: null
  } }))
  await page.route('**/api/configuration-options', route => route.fulfill({ json: { states: ['1'], enums: [], ignoreValues: [] } }))
  await page.route('**/api/databases?*', route => route.fulfill({ json: pagination([{ databaseId: 1, databaseName: 'SIT' }, { databaseId: 2, databaseName: 'UAT' }]) }))
  await page.goto('/configurations/34')
  const mode = page.getByLabel('差异明细保存方式')
  await expect(mode).toHaveValue('full')
  await mode.selectOption('sample')
  const limit = page.getByLabel('每组样本上限')
  await limit.fill('10001')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect(page.getByRole('alert')).toContainText('0～10000')
  expect(saved).toHaveLength(0)
  await limit.fill('0')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect.poll(() => saved).toEqual([{ sampleLimit: 0 }])
  await mode.selectOption('full')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect.poll(() => saved).toEqual([{ sampleLimit: 0 }, { sampleLimit: -1 }])
  await mode.selectOption('inherit')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect.poll(() => saved).toEqual([{ sampleLimit: 0 }, { sampleLimit: -1 }, { sampleLimit: null }])
})

test('daily FULL counts and row queries use the same current version and support the unfiltered view', async ({ page }, testInfo) => {
  await mockArchive(page)
  const requests: URLSearchParams[] = []
  await page.route('**/api/results/**', route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/query-context')) return route.fulfill({ json: { available: true, keys: [] } })
    if (url.pathname.endsWith('/differences')) {
      requests.push(url.searchParams)
      const items = url.searchParams.get('type') === '4'
        ? [ledgerRow(17, 'account-17', [field('status', null, 'OPEN')])] : []
      return route.fulfill({ json: { ...pagination(items, 0, 100), summary: archive } })
    }
    if (url.pathname.endsWith('/field-patterns')) {
      requests.push(url.searchParams)
      return route.fulfill({ json: [{ patternId: statusPattern, fields: ['status'], differentCount: 1, sampleCount: 1, collapsedPatternCount: 0 }] })
    }
    if (url.pathname.endsWith('/record-query')) return route.fulfill({ json: { queriedAt: '2026-12-01T05:30:00Z', allFields: false, sides: [] } })
    return route.fulfill({ json: { ...archive, current } })
  })
  await page.goto('/results/34/20261130')
  const link = page.getByRole('link', { name: '查看该次全量存档' })
  await expect(link).toHaveAttribute('href', `/full-archives/${runId}`)
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 1' })).toBeVisible()
  await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
  await expect(page.getByRole('button', { name: /\[status\]/ })).toBeVisible()
  await expect.poll(() => requests.filter(params => params.get('filterId') === currentFilterId).length).toBe(3)
  await page.evaluate(() => window.scrollTo(0, 0))
  await page.screenshot({ path: testInfo.outputPath('daily-current.png'), fullPage: true, animations: 'disabled' })
  const [lookup] = await Promise.all([
    page.waitForRequest(request => request.url().endsWith('/record-query')),
    page.getByRole('button', { name: 'DB 查询' }).click()
  ])
  expect(lookup.postDataJSON()).toEqual({ version: runId, type: '4', sampleNo: 17, allFields: false, filterId: currentFilterId })
  await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByLabel('差异口径').selectOption('original')
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 2' })).toBeVisible()
  await expect.poll(() => requests.at(-1)?.get('filterId')).toBe(originalFilterId)
  await link.click()
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 1' })).toBeVisible()
})

const unavailableArchives = [
  { name: 'crosses the retention deadline', detailFlag: '0', state: 'FAILED', code: 'ARCHIVE_EXPIRED', status: '全量归档已过期' },
  { name: 'loses its archived run', detailFlag: '0', state: 'FAILED', code: 'ARCHIVE_NOT_FOUND', status: '全量归档已清理或不存在' },
  { name: 'reports cleanup complete', detailFlag: '1', state: 'UNSUPPORTED', code: null, status: '全量归档已过期' }
]

for (const unavailable of unavailableArchives) {
  test(`daily original hides pinned counts, rows and an open lookup when it ${unavailable.name}`, async ({ page }) => {
    await mockArchive(page)
    let header: object = { ...archive, current }
    await page.route('**/api/results/**', route => {
      const pathname = new URL(route.request().url()).pathname
      if (pathname.endsWith('/query-context')) return route.fulfill({ json: { available: true, keys: [] } })
      if (pathname.endsWith('/field-patterns')) {
        return route.fulfill({ json: [{ patternId: statusPattern, fields: ['status'], differentCount: 3, sampleCount: 3, collapsedPatternCount: 0 }] })
      }
      if (pathname.endsWith('/differences')) {
        const items = [ledgerRow(17, 'cached-original-row', [field('status', null, 'OPEN')])]
        return route.fulfill({ json: { ...pagination(items, 0, 100, 3), summary: archive } })
      }
      if (pathname.endsWith('/record-query')) return route.fulfill({ json: { queriedAt: '2026-12-01T05:30:00Z', allFields: false, sides: [] } })
      return route.fulfill({ json: header })
    })
    await page.clock.install()
    await page.goto('/results/34/20261130?mode=original')
    await page.getByRole('tab', { name: '主键相同、字段不同 3' }).click()
    await expect(page.getByRole('button', { name: /\[status\]/ })).toBeVisible()
    await expect(page.getByText('cached-original-row')).toBeVisible()
    await page.getByRole('button', { name: 'DB 查询' }).click()
    await expect(page.getByRole('dialog', { name: 'DB 查询' })).toBeVisible()

    header = { ...archive, originCount: 9, current: { ...current, state: 'FAILED', errorCode: 'FILTER_EVALUATION_FAILED', revision: null, summary: null } }
    await page.clock.fastForward(16000)
    await expect(page.getByText('9', { exact: true })).toBeVisible()
    await expect(page.getByRole('dialog', { name: 'DB 查询' })).toBeVisible()

    header = { ...archive, detailsExpired: unavailable.detailFlag,
      current: { state: unavailable.state, runId, ignoreSqlAllowed: false, errorCode: unavailable.code, revision: null, summary: null } }
    await page.clock.fastForward(16000)
    await expect(page.getByText(unavailable.status, { exact: true })).toBeVisible()
    await expect(page.getByRole('dialog')).toHaveCount(0)
    await expect(page.getByRole('tablist', { name: '差异分类' })).toHaveCount(0)
    await expect(page.getByRole('group', { name: '差异字段组合' })).toHaveCount(0)
    await expect(page.getByText('cached-original-row')).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'DB 查询' })).toHaveCount(0)
    await expect(page.getByLabel('分页')).toHaveCount(0)
  })
}

test('rule update and confirmed deletion carry the optimistic version', async ({ page }) => {
  const writes: unknown[] = []
  let stored = { ...fieldRule, version: 3 }
  await page.route(/\/api\/difference-rules(?:\?|\/|$)/, route => {
    const request = route.request()
    const url = new URL(request.url())
    if (request.method() === 'PUT') {
      expect(url.pathname).toBe(`/api/difference-rules/${fieldRuleId}`)
      const body = request.postDataJSON()
      writes.push(body)
      expect(body).toMatchObject({ version: 3, enabled: false })
      stored = { ...stored, ...body, version: 4 }
      return route.fulfill({ json: stored })
    }
    if (request.method() === 'DELETE') {
      expect(url.pathname).toBe(`/api/difference-rules/${fieldRuleId}`)
      expect(url.searchParams.get('version')).toBe('4')
      return route.fulfill({ status: 204 })
    }
    return route.fulfill({ json: url.pathname.endsWith(fieldRuleId) ? stored : pagination([stored]) })
  })
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([config.basic]) }))
  await page.route('**/api/configurations/34', route => route.fulfill({ json: config }))
  await page.goto(`/difference-rules/${fieldRuleId}`)
  await page.getByRole('checkbox', { name: '启用规则' }).uncheck()
  await page.getByRole('button', { name: '保存规则' }).click()
  await expect(page.getByRole('heading', { name: '差异规则' })).toBeVisible()
  expect(writes).toHaveLength(1)
  await page.getByRole('link', { name: '编辑' }).click()
  await expect(page.getByText('当前规则版本 4')).toBeVisible()
  await page.getByRole('button', { name: '删除规则' }).click()
  await page.getByRole('button', { name: '确认删除' }).click()
  await expect(page.getByRole('heading', { name: '差异规则' })).toBeVisible()
})

test('an archive with zero enabled rules uses a real unfiltered version and fits a narrow viewport', async ({ page }, testInfo) => {
  const mock = await mockArchive(page)
  await page.route(`**${archivePath}`, route => route.fulfill({ json: { ...archive, current: original } }))
  await page.route(`**${archivePath}/current?*`, route => route.fulfill({ json: original }))
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(`/full-archives/${runId}`)
  await expect(page.getByLabel('查看版本')).toHaveValue('current')
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 3' })).toBeVisible()
  await expect(page.getByRole('region', { name: '差异明细宽表' }).getByRole('columnheader', { name: 'amount' })).toBeVisible()
  expect(mock.differences.at(-1)?.get('filterId')).toBe(originalFilterId)
  const viewport = await page.evaluate(() => ({
    width: document.documentElement.scrollWidth,
    overflow: [...document.querySelectorAll('.archive-detail *')].flatMap(element => {
      const { right } = element.getBoundingClientRect()
      return right > window.innerWidth ? [`${element.tagName}.${element.getAttribute('class')}: ${Math.round(right)}`] : []
    })
  }))
  expect(viewport.width, viewport.overflow.join('; ')).toBe(390)
  const tabs = page.getByRole('tablist', { name: '差异分类' })
  expect(await tabs.evaluate(element => element.scrollWidth)).toBe(await tabs.evaluate(element => element.clientWidth))
  await expect(page.getByText('第 1 / 1 页 · 共 3 条')).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('archive-current-mobile.png'), fullPage: true, animations: 'disabled' })
})

test('a fresh revision opens with values and version from the same rule snapshot', async ({ page }) => {
  let stored = { ...fieldRule, version: 3 }
  const submissions: unknown[] = []
  await page.route(/\/api\/difference-rules(?:\?|\/|$)/, route => {
    const request = route.request()
    const url = new URL(request.url())
    if (request.method() === 'PUT') {
      const body = request.postDataJSON()
      submissions.push(body)
      return route.fulfill({ json: { ...stored, ...body, version: 5 } })
    }
    return route.fulfill({ json: url.pathname.endsWith(fieldRuleId) ? stored : pagination([stored]) })
  })
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([config.basic]) }))
  await page.route('**/api/configurations/34', route => route.fulfill({ json: config }))
  await page.clock.install()
  await page.goto(`/difference-rules/${fieldRuleId}`)
  await expect(page.getByText('当前规则版本 3')).toBeVisible()
  await page.getByRole('link', { name: /返回差异规则/ }).click()
  stored = { ...stored, version: 4, name: '其他人更新的规则' }
  await page.clock.fastForward(3500)
  await page.getByRole('link', { name: '编辑' }).click()
  await expect(page.getByText('当前规则版本 4')).toBeVisible()
  await page.getByRole('button', { name: '保存规则' }).click()
  await expect(page.getByRole('heading', { name: '差异规则' })).toBeVisible()
  expect(submissions).toEqual([expect.objectContaining({ version: 4, name: stored.name })])
})

test('copy opens the new editor with both preparation warnings and a working cache retry', async ({ page }) => {
  const copy = { ...config, basic: { ...config.basic, bcompIndex: 42, name: 'balances_copy' } }
  const storageWarning = '配置 42 的全量差异表仍需准备'
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([config.basic]) }))
  await page.route('**/api/configurations/34/full-sample-storage', route => route.fulfill({ json: { full: true, ready: true, tableName: 'TSS_BCOMP_FD_34', message: null } }))
  await page.route('**/api/configurations/34/copy', route => route.fulfill({ json: { saved: true, configuration: copy, cacheRefreshed: false, warning: '副本已保存，缓存与存储待处理', storageWarning } }))
  await page.route('**/api/configurations/42', route => route.fulfill({ json: copy }))
  await page.route('**/api/configurations/42/full-sample-storage', route => route.fulfill({ json: { full: true, ready: false, tableName: 'TSS_BCOMP_FD_42', message: '尚未就绪' } }))
  await page.route('**/api/configuration-options', route => route.fulfill({ json: { states: ['1'], enums: [], ignoreValues: [] } }))
  await page.route('**/api/databases?*', route => route.fulfill({ json: pagination([]) }))
  let retries = 0
  await page.route('**/api/cache/refresh', route => { retries++; return route.fulfill({ json: { code: 200 } }) })
  await page.goto('/configurations')
  await page.getByRole('button', { name: '复制', exact: true }).click()
  await page.getByLabel('新配置编号').fill('42')
  await page.getByRole('button', { name: '创建副本' }).click()
  await expect(page.getByRole('heading', { name: '编辑配置 #42' })).toBeVisible()
  await page.getByRole('button', { name: '重试刷新缓存' }).click({ timeout: 4000 })
  await expect(page.getByText('缓存已刷新')).toBeVisible()
  await expect(page.getByText(storageWarning, { exact: true })).toBeVisible()
  expect(retries).toBe(1)
})

const missingAmount = '本轮结果中条件字段 a.old_amount、b.old_amount 不存在。豁免字段 old_amount 不存在'
const skipped = { ...fieldRule, name: '旧金额容差', conditionSql: 'ABS(a.old_amount-b.old_amount)<=0.1',
  fields: ['old_amount'], invalidReason: missingAmount }

test('invalid rules show each reason on hover and click while zero hits and raw rows remain distinct', async ({ page }, testInfo) => {
  await mockArchive(page)
  const active = { ...current, summary: { ...current.summary,
    rules: [skipped, rowRule, { ...fieldRule, ruleId: 'valid', name: '余额忽略' }],
    ruleHits: [{ ...summary.ruleHits[1], matchedRows: 0 }, { ...summary.ruleHits[0], ruleId: 'valid' }] } }
  await page.route('**' + archivePath, route => route.fulfill({ json: { ...archive, current: active } }))
  await page.route(url => url.pathname === '/api/full-archives', route => route.fulfill({ json: pagination([{ ...archive, current: active }]) }))
  await page.goto('/full-archives')
  await expect(page.getByRole('button', { name: '规则失效 1 条' })).toBeVisible()
  await page.getByRole('link', { name: '查看存档' }).click()
  const stats = page.getByRole('region', { name: '过滤统计' })
  await expect(stats.getByText(/其余 2 条/)).toBeVisible()
  const row = stats.getByRole('row').filter({ hasText: '旧金额容差' })
  await expect(row.getByRole('cell', { name: '—', exact: true })).toBeVisible()
  await expect(stats.getByRole('row').filter({ hasText: '测试记录' })).toContainText('未命中')
  await expect(stats.getByRole('row').filter({ hasText: '余额忽略' })).toContainText('已命中')
  const badge = row.getByRole('button', { name: '规则失效', exact: true })
  await badge.hover()
  const tip = page.getByRole('tooltip')
  await expect(tip).toContainText(missingAmount)
  await expect(tip).toBeInViewport({ ratio: 1 })
  await page.screenshot({ path: testInfo.outputPath('invalid-rule-hover.png'), animations: 'disabled' })
  await badge.click()
  const dialog = page.getByRole('dialog', { name: '规则失效原因' })
  await expect(dialog).toContainText(missingAmount)
  await expect(dialog.getByRole('link', { name: '编辑当前规则' })).toHaveAttribute('href', '/difference-rules/' + fieldRuleId)
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await page.getByLabel('查看版本').selectOption('original')
  await expect(page.getByRole('region', { name: '原始差异统计' })).toBeVisible()
  await expect(page.getByText(/规则失效/)).toHaveCount(0)
})

test('invalid rules in the management list identify the affected binding on focus and narrow screens', async ({ page }, testInfo) => {
  await page.route('**/api/difference-rules?*', route => {
    const check = new URL(route.request().url()).searchParams.get('checkLatest') === 'true'
    const latestIssues = [{ configurationId: 34, runId, publishedAt: archive.publishedAt, reason: missingAmount },
      { configurationId: 36, runId: earlierRunId, publishedAt: archive.publishedAt, reason: '豁免字段 ' + 'old_field'.repeat(35) + ' 不存在' }]
    return route.fulfill({ json: pagination([{ ...fieldRule, configurationIds: [34, 35, 36], latestIssues: check ? latestIssues : [] }, rowRule]) })
  })
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([config.basic]) }))
  await page.setViewportSize({ width: 390, height: 690 })
  await page.goto('/difference-rules')
  const badge = page.getByRole('button', { name: /规则失效/ })
  await expect(badge).toHaveCount(1)
  await expect(badge).toBeInViewport({ ratio: 1 })
  await expect(page.getByText('金额容差', { exact: true })).toBeInViewport({ ratio: 1 })
  await badge.scrollIntoViewIfNeeded()
  await badge.focus()
  await expect(page.getByRole('tooltip')).toContainText('配置 #34')
  await page.keyboard.press('Enter')
  const dialog = page.getByRole('dialog', { name: '规则失效原因' })
  await expect(dialog).toContainText('配置 #34')
  await expect(dialog).toContainText('配置 #36')
  await expect(dialog).not.toContainText('配置 #35')
  await expect(dialog.getByRole('link', { name: '查看存档' }).first()).toHaveAttribute('href', '/full-archives/' + runId)
  expect(await dialog.evaluate(element => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('invalid-rule-narrow.png'), animations: 'disabled' })
  await dialog.getByRole('button', { name: '关闭' }).click()
  await expect(dialog).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('invalid-rule-list-narrow.png'), animations: 'disabled' })
})

test('invalid rules in daily details retain all raw counts when none can run', async ({ page }) => {
  await mockArchive(page)
  const active = { ...current, summary: { ...original.summary, filterId: currentFilterId, rules: [skipped] } }
  await page.route('**/api/results/**', route => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/query-context')) return route.fulfill({ json: { available: true, keys: [] } })
    if (url.pathname.endsWith('/differences')) return route.fulfill({ json: { ...pagination([]), summary: archive } })
    return route.fulfill({ json: { ...archive, current: active } })
  })
  await page.goto('/results/34/20261130')
  await expect(page.getByText(/全部规则失效，已保留原始差异/)).toBeVisible()
  await expect(page.getByRole('tab', { name: '仅 SIT 存在 2' })).toBeVisible()
  await page.getByRole('button', { name: '规则失效 1 条' }).click()
  await expect(page.getByRole('dialog')).toContainText(missingAmount)
  await page.keyboard.press('Escape')
  await page.getByLabel('差异口径').selectOption('original')
  await expect(page.getByText(/规则失效/)).toHaveCount(0)
})

test('an open invalid rule explanation survives polling only for the same archive version', async ({ page }) => {
  await page.clock.install()
  let changed = false, pause = false
  let finish!: () => void
  const pending = new Promise<void>(resolve => { finish = resolve })
  const old = { ...current, summary: { ...current.summary, rules: [skipped], ruleHits: [] } }
  await page.route(url => url.pathname === '/api/full-archives', async route => {
    if (pause) await pending
    return route.fulfill({ json: pagination([{ ...archive, current: changed ? original : old }]) })
  })
  await page.goto('/full-archives')
  const badge = page.getByRole('button', { name: '规则失效 1 条' })
  await badge.click()
  const dialog = page.getByRole('dialog', { name: '规则失效原因' })
  await expect(dialog).toContainText(missingAmount)
  pause = true
  try {
    await page.clock.fastForward(16000)
    await expect(page.getByText(/正在读取差异/)).toBeAttached()
    await expect(dialog).toBeVisible()
  } finally {
    pause = false
    finish()
  }
  await expect(page.getByText(/正在读取差异/)).toHaveCount(0)
  await expect(dialog).toBeVisible()
  await expect(dialog.getByRole('button', { name: '关闭' })).toBeFocused()
  changed = true
  await page.clock.fastForward(16000)
  await expect(dialog).toHaveCount(0)
  await expect(badge).toHaveCount(0)
})

test('failed management refresh hides stale invalid rule diagnoses until a successful retry', async ({ page }) => {
  let failed = false
  const latestIssues = [{ configurationId: 34, runId, publishedAt: archive.publishedAt, reason: missingAmount }]
  await page.route(url => url.pathname === '/api/difference-rules', route => failed
    ? route.fulfill({ status: 500, json: { code: 'UNAVAILABLE', message: '读取异常' } })
    : route.fulfill({ json: pagination([{ ...fieldRule, latestIssues }]) }))
  await page.route('**/api/configurations?*', route => route.fulfill({ json: pagination([config.basic]) }))
  await page.goto('/difference-rules')
  const badge = page.getByRole('button', { name: '规则失效' })
  await expect(badge).toBeVisible()
  failed = true
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange', { bubbles: true })))
  await expect(page.getByText('差异规则读取失败')).toBeVisible()
  await expect(badge).toHaveCount(0)
  await expect(page.getByText(/按各配置最近一次/)).toHaveCount(0)
  failed = false
  await page.getByRole('button', { name: '重试' }).click()
  await expect(badge).toBeVisible()
})
