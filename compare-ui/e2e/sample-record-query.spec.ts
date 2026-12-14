import { expect, test, type Page } from '@playwright/test'
import type { ConfigurationDetail, RecordQueryRequest } from '../src/api/types'

const resultPath = '/api/results/8/20261129'
const summary = {
  bcompIndex: 8, resultDate: '20261129', runId: 'v1', taskBusiDate: '20261130', taskBatch: 'b1',
  timeNode: 'D', configurationName: 'customer', sourceTableName: 'customer', configurationScope: 'OLD_SCOPE',
  originDatabaseId: 1, originDatabaseName: 'SIT', destinationDatabaseId: 2, destinationDatabaseName: 'UAT',
  originCount: 5, destinationCount: 5, matchedCount: 0, onlyOriginCount: 2, onlyDestinationCount: 2,
  differentCount: 2, detailLimit: -1, originSamples: 2, destinationSamples: 2, differentSamples: 2,
  publishedAt: '20261130120000', detailsExpired: '0'
}
const originSql = "SELECT * FROM (SELECT CUSTOMER_ID AS ID, BRANCH_CODE AS BRANCH, ACCT_BAL AS BALANCE, ROUND(FEE, 2) AS BOOKED_FEE FROM acct.customer WHERE business_date = '20261129') t"
const destinationSql = originSql.replace('acct.customer ', 'acct.customer_v2 ')
const originQuery = `SELECT s.ID, s.BRANCH, s.BALANCE FROM (${originSql}) s WHERE s.ID = ? AND s.BRANCH IS NULL`
const physicalQuery = 'SELECT t.* FROM acct.customer t WHERE t.CUSTOMER_ID = ? AND t.BRANCH_CODE IS NULL'
const keys = [{ name: 'ID', label: '客户号' }, { name: 'BRANCH', label: '分行' }]
const record = (sampleNo: number, id: string) => ({
  sampleNo, businessKey: JSON.stringify([id, null]),
  detail: {
    rawKeysAvailable: true,
    keys: [{ ...keys[0], value: id, originRawValue: ` ${id} `, destinationRawValue: id }, { ...keys[1], value: null, originRawValue: null, destinationRawValue: null }],
    fields: [{ name: 'BALANCE', label: '余额', originValue: '100', destinationValue: '200' }],
    truncated: false
  }
})
const recordSide = (side: 'origin' | 'destination', allFields: boolean, type = '4', queryAllColumns = false) => ({
  side, databaseId: side === 'origin' ? 1 : 2, databaseName: side === 'origin' ? 'SIT' : 'UAT',
  sql: queryAllColumns ? `SELECT s.* FROM (${side === 'origin' ? originSql : destinationSql}) s WHERE s.ID = ? AND s.BRANCH IS NULL`
    : (allFields ? physicalQuery : originQuery).replace('acct.customer ', side === 'origin' ? 'acct.customer ' : 'acct.customer_v2 '),
  parameters: [{ type: 'VARCHAR', value: side === 'origin' ? ' C002 ' : 'C002' }],
  columns: [
    { name: allFields ? 'CUSTOMER_ID' : 'ID', type: 'VARCHAR' }, { name: allFields ? 'BRANCH_CODE' : 'BRANCH', type: 'VARCHAR' },
    { name: allFields ? 'ACCT_BAL' : 'BALANCE', type: 'DECIMAL', different: type === '4' },
    ...(allFields ? [{ name: 'FEE', type: 'DECIMAL' }, { name: 'BUSINESS_DATE', type: 'VARCHAR' }, { name: 'INTERNAL_NOTE', type: 'VARCHAR' }] : []),
    ...(queryAllColumns ? [{ name: 'BOOKED_FEE', type: 'DECIMAL' }] : [])
  ],
  rows: [[side === 'origin' ? ' C002 ' : 'C002', null, side === 'origin' ? '100' : '200',
    ...(allFields ? ['9.254', '20261129', '原 SQL 未投影的物理列'] : []), ...(queryAllColumns ? ['9.25'] : [])]],
  hasMore: false, truncated: false, errorCode: null, errorMessage: null
})

async function mockResult(page: Page, options: { legacy?: boolean; expired?: boolean; partialFailure?: boolean; replace?: boolean; rawKeysMissing?: boolean; replaceAfterQuery?: boolean } = {}) {
  const bodies: unknown[] = []
  let version = 'v1'
  await page.route('**/api/full-archives/**', route => route.fulfill({
    status: 404, json: { code: 'ARCHIVE_NOT_FOUND', message: '该旧版全量结果没有独立归档' }
  }))
  await page.route('**/api/results/**', async route => {
    const url = new URL(route.request().url())
    if (url.pathname === resultPath) return route.fulfill({ json: { ...summary, runId: version, detailsExpired: options.expired ? '1' : '0',
      current: { state: 'UNSUPPORTED', runId: version, ignoreSqlAllowed: false, message: '该旧版全量结果没有独立归档' }
    } })
    if (url.pathname === `${resultPath}/query-context`) {
      expect(url.searchParams.get('version')).toBe(version)
      return route.fulfill({ json: options.legacy
        ? { available: false, unavailableReason: '历史核对缺少执行快照，重新核对后可用', keys: [] }
        : options.expired
          ? { available: false, unavailableReason: '此结果的差异样本已过期', keys, originSql, destinationSql }
          : { available: true, keys, originSql, destinationSql } })
    }
    if (url.pathname === `${resultPath}/differences`) return route.fulfill({ json: {
      summary: { ...summary, runId: version }, page: 0, size: 100, total: options.legacy ? 1 : 2,
      items: options.legacy ? [{ businessKey: '["LEGACY",null]', detail: { fields: [], truncated: false } }]
        : [record(18, 'C001'), options.rawKeysMissing
          ? { ...record(19, 'C002'), detail: { ...record(19, 'C002').detail, rawKeysAvailable: false } }
          : record(19, 'C002')]
    } })
    if (url.pathname === `${resultPath}/field-patterns`) return route.fulfill({ json: [] })
    if (url.pathname === `${resultPath}/record-query`) {
      const body = route.request().postDataJSON() as RecordQueryRequest
      bodies.push(body)
      expect(route.request().method()).toBe('POST')
      if (options.replace && body.version === 'v1') {
        version = 'v2'
        return route.fulfill({ status: 409, json: { code: 'RESULT_REPLACED', message: '当天结果已更新，请刷新后查看' } })
      }
      await new Promise(resolve => setTimeout(resolve, 180))
      const origin = recordSide('origin', body.allFields, body.type, body.queryAllColumns)
      const destination = recordSide('destination', body.allFields, body.type, body.queryAllColumns)
      const failed = { ...destination, columns: [], rows: [], errorCode: 'QUERY_TIMEOUT', errorMessage: '目标数据库查询超时' }
      await route.fulfill({ json: {
        queriedAt: '2026-11-30T04:00:00Z', allFields: body.allFields,
        sides: body.type === '3' ? [origin] : body.type === '2' ? [destination]
          : [origin, options.partialFailure && !body.allFields ? failed : destination]
      } })
      if (options.replaceAfterQuery) version = 'v2'
      return
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found' } })
  })
  await page.goto(options.expired ? '/results/8/20261129' : '/results/8/20261129?mode=original')
  return bodies
}

test('pairs frozen key names with their values and sends the selected sample number', async ({ page }, testInfo) => {
  const bodies = await mockResult(page)
  const grid = page.getByRole('region', { name: '差异明细宽表' })
  await expect(grid.getByRole('button', { name: 'DB 查询', exact: true })).toHaveCount(2)
  await expect(page.getByRole('link', { name: '查看该次全量存档' })).toHaveCount(0)
  const row = grid.getByRole('row', { name: /C002/ })
  await expect(row.getByRole('cell').filter({ hasText: /客户号.*ID.*C002/ })).toHaveCount(1)
  await expect(row.getByRole('cell').filter({ hasText: /分行.*BRANCH.*NULL/ })).toHaveCount(1)
  await page.screenshot({ path: testInfo.outputPath('sample-key-fields.png'), fullPage: true, animations: 'disabled' })
  await row.getByRole('button', { name: 'DB 查询' }).click()
  const dialog = page.getByRole('dialog', { name: 'DB 查询' })
  await expect(dialog.getByText('正在查询数据库')).toBeVisible()
  await expect(dialog.getByText(/当前记录/)).toBeVisible()
  const allFields = dialog.getByRole('checkbox', { name: '主表全部物理字段' })
  await expect(allFields).not.toBeChecked()
  await expect(dialog.getByRole('region', { name: /SIT/ })).toHaveCount(1)
  await expect(dialog.getByRole('region', { name: /UAT/ })).toHaveCount(0)
  await expect(dialog.getByRole('rowheader', { name: /ID.*VARCHAR/ })).toBeVisible()
  await expect(dialog.getByText('核对差异', { exact: true })).toHaveCount(0)
  await expect(dialog.locator('mark')).toHaveCount(0)
  await expect(dialog.getByRole('cell', { name: 'NULL' })).toBeVisible()
  await expect(dialog.getByRole('rowheader', { name: /INTERNAL_NOTE/ })).toHaveCount(0)
  await dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' }).check()
  await expect(dialog.getByRole('cell', { name: '9.25' })).toBeVisible()
  await expect(dialog.getByRole('region', { name: /UAT/ })).toHaveCount(0)
  await expect(dialog.getByText('本条样本没有可标记的核对差异字段。')).toHaveCount(0)
  await allFields.check()
  await expect(dialog.getByRole('rowheader', { name: /INTERNAL_NOTE/ })).toBeVisible()
  await expect(dialog.getByRole('cell', { name: '原 SQL 未投影的物理列' })).toBeVisible()
  await expect(dialog.getByText(/未定位到对应的物理差异列/)).toHaveCount(0)
  await dialog.getByRole('button', { name: '展开查询 SQL' }).click()
  await expect(dialog.getByText(physicalQuery, { exact: true })).toBeVisible()
  await expect(dialog.getByText('VARCHAR', { exact: true }).first()).toBeVisible()
  await expect(dialog.getByRole('textbox')).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('record-query-single-side.png'), animations: 'disabled' })
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(row.getByRole('button', { name: 'DB 查询' })).toBeFocused()
  await row.getByRole('button', { name: 'DB 查询' }).click()
  await expect(allFields).not.toBeChecked()
  await expect(dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' })).not.toBeChecked()
  await expect(dialog.getByRole('cell', { name: '100' })).toBeVisible()
  expect(bodies).toEqual([
    { version: 'v1', type: '3', sampleNo: 19, allFields: false },
    { version: 'v1', type: '3', sampleNo: 19, allFields: false, queryAllColumns: true },
    { version: 'v1', type: '3', sampleNo: 19, allFields: true },
    { version: 'v1', type: '3', sampleNo: 19, allFields: false }
  ])
})

test('switches directly between keyed SQL output, physical columns and the sample fields', async ({ page }, testInfo) => {
  const bodies = await mockResult(page)
  await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog')
  const projected = dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' })
  const physical = dialog.getByRole('checkbox', { name: '主表全部物理字段' })
  await expect(dialog.getByRole('rowheader', { name: /BOOKED_FEE/ })).toHaveCount(0)
  await projected.check()
  await expect(physical).not.toBeChecked()
  for (const [sideName, balance] of [['SIT', '100'], ['UAT', '200']]) {
    const side = dialog.getByRole('region', { name: new RegExp(sideName) })
    await expect(side.getByRole('rowheader')).toHaveText(['IDVARCHAR', 'BRANCHVARCHAR', 'BALANCEDECIMAL核对差异', 'BOOKED_FEEDECIMAL'])
    await expect(side.getByRole('cell', { name: '9.25' })).toBeVisible()
    await expect(side.locator('mark')).toHaveText([balance])
    await expect(side.getByRole('rowheader', { name: /INTERNAL_NOTE/ })).toHaveCount(0)
  }
  await dialog.screenshot({ path: testInfo.outputPath('sql-all-columns.png'), animations: 'disabled' })
  await physical.check()
  await expect(projected).not.toBeChecked()
  for (const [sideName, balance] of [['SIT', '100'], ['UAT', '200']]) {
    const side = dialog.getByRole('region', { name: new RegExp(sideName) })
    await expect(side.getByRole('rowheader')).toHaveText([
      'CUSTOMER_IDVARCHAR', 'BRANCH_CODEVARCHAR', 'ACCT_BALDECIMAL核对差异', 'FEEDECIMAL', 'BUSINESS_DATEVARCHAR', 'INTERNAL_NOTEVARCHAR'
    ])
    await expect(side.locator('mark')).toHaveText([balance])
    await expect(side.getByRole('cell', { name: '9.254', exact: true })).toBeVisible()
    await expect(side.getByRole('cell', { name: '原 SQL 未投影的物理列' })).toBeVisible()
  }
  await dialog.screenshot({ path: testInfo.outputPath('physical-all-columns.png'), animations: 'disabled' })
  await projected.check()
  await expect(dialog.getByRole('cell', { name: '9.25' })).toHaveCount(2)
  await projected.uncheck()
  await expect(dialog.getByRole('rowheader', { name: /BALANCE/ })).toHaveCount(2)
  await expect(dialog.getByRole('rowheader', { name: /BOOKED_FEE|INTERNAL_NOTE/ })).toHaveCount(0)
  const sample = { version: 'v1', type: '4', sampleNo: 19, allFields: false }
  const sqlOutput = { ...sample, queryAllColumns: true }
  expect(bodies).toEqual([sample, sqlOutput, { ...sample, allFields: true }, sqlOutput, sample])
})

for (const theme of ['light', 'dark']) {
  test(`emphasizes the entire difference field and each database value in ${theme} theme`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width: 1240, height: 615 })
    await mockResult(page)
    await page.route('**/record-query', route => {
      const { queryAllColumns } = route.request().postDataJSON() as RecordQueryRequest
      return route.fulfill({ json: {
        queriedAt: '2026-11-30T04:00:00Z', allFields: false, queryAllColumns: !!queryAllColumns,
        sides: (['origin', 'destination'] as const).map(side => ({
          ...recordSide(side, false),
          columns: [...(queryAllColumns ? [{ name: 'ac_act_acd_int', type: 'numeric' }] : []),
            { name: 'lglpern_cd', type: 'varchar' }, { name: 'loan_duebill_cd', type: 'varchar' },
            { name: 'crn_perds', type: 'int8' }, { name: 'crn_sb_perds', type: 'int8' },
            { name: 'repymtddln_nxt_pnamt', type: 'numeric', different: true }],
          rows: [[...(queryAllColumns ? ['12.37500'] : []), '0000', 'DEMO-00821', '1', '1000', side === 'origin' ? '0' : '1']]
        }))
      } })
    })
    await page.getByLabel('主题').selectOption(theme)
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme)
    await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
    await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
    const dialog = page.getByRole('dialog', { name: 'DB 查询' })
    await dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' }).check()
    await expect(dialog.getByRole('cell', { name: '12.37500', exact: true })).toHaveCount(2)
    for (const [name, value] of [['SIT', '0'], ['UAT', '1']]) {
      const side = dialog.getByRole('region', { name: new RegExp(name) })
      const row = side.getByRole('row').filter({ has: page.getByRole('rowheader', { name: /repymtddln_nxt_pnamt.*核对差异/ }) })
      await expect(row).toHaveAttribute('data-different', 'true')
      const valueCell = row.getByRole('cell', { name: value, exact: true })
      const mark = valueCell.locator('mark')
      await expect(mark).toBeVisible()
      await expect(mark).toHaveText(value)
      await expect(side.locator('tbody mark')).toHaveCount(1)
      const fill = await valueCell.evaluate(cell => getComputedStyle(cell).backgroundColor)
      expect(fill).not.toBe('rgba(0, 0, 0, 0)')
      await expect(row.getByRole('rowheader')).toHaveCSS('background-color', fill)
      const neutralCell = side.getByRole('cell', { name: 'DEMO-00821' })
      await expect(neutralCell).not.toHaveCSS('background-color', fill)
      await expect(mark).not.toHaveCSS('background-color', fill)
      const contrast = await mark.evaluate(element => {
        const style = getComputedStyle(element)
        const context = document.createElement('canvas').getContext('2d')!
        function luminance(color: string) {
          context.fillStyle = color
          context.fillRect(0, 0, 1, 1)
          const [r, g, b] = Array.from(context.getImageData(0, 0, 1, 1).data, value => {
            const channel = value / 255
            return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4
          })
          return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        const text = luminance(style.color), background = luminance(style.backgroundColor)
        return (Math.max(text, background) + 0.05) / (Math.min(text, background) + 0.05)
      })
      expect(contrast).toBeGreaterThanOrEqual(4.5)
    }
    await dialog.screenshot({ path: testInfo.outputPath(`record-query-diff-${theme}.png`), animations: 'disabled' })
  })
}

test('queries only the target for target-only differences and preserves the other side on failure', async ({ page }, testInfo) => {
  const bodies = await mockResult(page, { partialFailure: true })
  await page.getByRole('tab', { name: /仅 UAT 存在/ }).click()
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('region', { name: /UAT/ })).toBeVisible()
  await expect(dialog.getByRole('region', { name: /SIT/ })).toHaveCount(0)
  await dialog.getByRole('button', { name: '关闭' }).click()
  await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  await expect(dialog.getByRole('region', { name: /SIT/ }).getByRole('cell', { name: '100' })).toBeVisible()
  await expect(dialog.getByRole('region', { name: /UAT/ }).getByRole('alert')).toContainText('目标数据库查询超时')
  await dialog.getByRole('checkbox', { name: '主表全部物理字段' }).check()
  await expect(dialog.getByRole('region', { name: /SIT/ }).getByRole('rowheader', { name: /INTERNAL_NOTE/ })).toBeVisible()
  await expect(dialog.getByRole('region', { name: /UAT/ }).getByRole('rowheader', { name: /INTERNAL_NOTE/ })).toBeVisible()
  for (const name of [/SIT/, /UAT/]) {
    const side = dialog.getByRole('region', { name })
    await expect(side.getByRole('rowheader', { name: /ACCT_BAL.*核对差异/ })).toBeVisible()
    await expect(side.getByRole('cell', { name: '原 SQL 未投影的物理列' })).not.toHaveAttribute('data-different', 'true')
  }
  await page.screenshot({ path: testInfo.outputPath('record-query-dual-side.png'), animations: 'disabled' })
  expect(bodies).toEqual([
    { version: 'v1', type: '2', sampleNo: 19, allFields: false },
    { version: 'v1', type: '4', sampleNo: 19, allFields: false },
    { version: 'v1', type: '4', sampleNo: 19, allFields: true }
  ])
})

test('sizes the dialog to the viewport and chooses the layout independently for each database', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1600, height: 900 })
  await mockResult(page)
  await page.route('**/record-query', route => {
    const { allFields } = route.request().postDataJSON()
    const origin = recordSide('origin', false), destination = recordSide('destination', false)
    return route.fulfill({ json: { queriedAt: '2026-11-30T04:00:00Z', allFields,
      sides: allFields
        ? [{ ...origin, rows: [] }, { ...destination, hasMore: true, columns: destination.columns.map(column => ({ ...column, different: false })) }]
        : [origin, { ...destination, rows: [...destination.rows, ['C004', '', '150.50'], ['C005', 'B1', null], ['C006', 'B2', '']] }]
    } })
  })
  await page.getByRole('tab', { name: /主键相同、字段不同/ }).click()
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog', { name: 'DB 查询' })
  const origin = dialog.getByRole('region', { name: /SIT/ })
  const destination = dialog.getByRole('region', { name: /UAT/ })
  await expect(origin.getByRole('row', { name: /BRANCH.*VARCHAR.*NULL/ })).toBeVisible()
  await expect(origin.getByRole('columnheader')).toHaveCount(2)
  await expect(destination.getByRole('columnheader', { name: '行号' })).toBeVisible()
  await expect(destination.getByRole('row', { name: /2.*C004.*空字符串.*150.50/ })).toBeVisible()
  await expect(origin.getByRole('rowheader', { name: /BALANCE.*核对差异/ })).toBeVisible()
  await expect(origin.getByRole('cell', { name: '100' })).toHaveAttribute('data-different', 'true')
  await expect(destination.getByRole('columnheader', { name: /BALANCE.*核对差异/ })).toBeVisible()
  for (const value of ['200', '150.50']) {
    const cell = destination.getByRole('cell', { name: value })
    await expect(cell).toHaveAttribute('data-different', 'true')
    await expect(cell.locator('mark')).toHaveText(value)
  }
  await expect(destination.getByRole('row', { name: /C005/ }).locator('mark')).toHaveText('NULL')
  await expect(destination.getByRole('row', { name: /C006/ }).locator('mark')).toHaveText('（空字符串）')
  await expect(destination.locator('tbody tr[data-different], td:not([data-different]) mark')).toHaveCount(0)
  const background = (value: string) => destination.getByRole('cell', { name: value })
    .evaluate(cell => getComputedStyle(cell).backgroundColor)
  expect(await background('150.50')).toBe(await background('200'))
  expect(await background('150.50')).not.toBe(await background('C004'))
  const desktop = await dialog.boundingBox()
  expect(desktop!.width).toBeGreaterThan(1600 * 0.9)
  expect(desktop!.height).toBeGreaterThan(900 * 0.9)
  expect((await destination.boundingBox())!.x).toBeGreaterThan((await origin.boundingBox())!.x)
  await page.screenshot({ path: testInfo.outputPath('record-query-mixed-desktop.png'), animations: 'disabled' })

  await page.setViewportSize({ width: 390, height: 844 })
  const mobile = await dialog.boundingBox()
  expect(mobile!.x).toBeGreaterThanOrEqual(0)
  expect(mobile!.x + mobile!.width).toBeLessThanOrEqual(391)
  expect(mobile!.height).toBeGreaterThan(844 * 0.9)
  expect((await destination.boundingBox())!.y).toBeGreaterThan((await origin.boundingBox())!.y)
  expect(await dialog.evaluate(element => element.scrollWidth - element.clientWidth)).toBeLessThanOrEqual(1)
  await page.screenshot({ path: testInfo.outputPath('record-query-mixed-mobile.png'), animations: 'disabled' })
  await dialog.getByRole('checkbox', { name: '主表全部物理字段' }).check()
  await expect(origin.getByText('数据库当前没有匹配记录。')).toBeVisible()
  await expect(origin.getByText(/未定位到对应的物理差异列/)).toHaveCount(0)
  await expect(destination.getByText('此侧未定位到对应的物理差异列，可取消勾选查看核对字段。')).toBeVisible()
  await expect(destination.getByText(/还有更多记录/)).toBeVisible()
  await expect(destination.getByRole('columnheader', { name: '行号' })).toBeVisible()
  await expect(destination.getByRole('rowheader', { name: '1' })).toBeVisible()
})

test('expands and copies the two frozen SQL sources and the parameterized SQL using the HTTP fallback', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined })
    const original = document.execCommand.bind(document)
    Object.defineProperty(document, 'execCommand', { value(command: string) {
      if (command === 'copy' && document.activeElement instanceof HTMLTextAreaElement) {
        const { value, selectionStart, selectionEnd } = document.activeElement
        document.body.dataset.copiedSql = value.slice(selectionStart, selectionEnd)
      }
      return original(command)
    } })
  })
  await mockResult(page)
  const sources = page.getByRole('region', { name: '核对 SQL 来源' })
  await expect(sources.getByRole('button', { name: '展开核对 SQL' })).toHaveCount(2)
  await expect(page.getByText('OLD_SCOPE')).toHaveCount(0)
  await sources.getByRole('button', { name: '展开核对 SQL' }).first().click()
  await expect(sources.getByText(originSql, { exact: true })).toBeVisible()
  await sources.getByRole('button', { name: '复制 SQL' }).first().click()
  await expect(page.locator('body')).toHaveAttribute('data-copied-sql', originSql)
  await expect(sources.getByRole('status')).toHaveText('已复制')
  await sources.getByRole('button', { name: '展开核对 SQL' }).click()
  await expect(sources.getByText(destinationSql, { exact: true })).toBeVisible()
  await sources.getByRole('button', { name: '复制 SQL' }).nth(1).click()
  await expect(page.locator('body')).toHaveAttribute('data-copied-sql', destinationSql)

  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: '展开查询 SQL' }).click()
  await expect(dialog.getByText(originQuery, { exact: true })).toBeVisible()
  const parameters = dialog.getByRole('table', { name: '绑定参数' })
  await expect(parameters).toContainText('VARCHAR')
  expect(await parameters.getByRole('cell').last().textContent()).toBe(' C002 ')
  await dialog.getByRole('button', { name: '复制 SQL' }).click()
  await expect(page.locator('body')).toHaveAttribute('data-copied-sql', originQuery)
  await expect(dialog.getByRole('status')).toHaveText('已复制')
})

test('disables historic lookup and preserves the original unlabelled key', async ({ page }) => {
  const bodies = await mockResult(page, { legacy: true })
  await expect(page.getByText('历史核对缺少执行快照，重新核对后可用')).toBeVisible()
  await expect(page.getByRole('cell', { name: '["LEGACY",null]' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'DB 查询' })).toBeDisabled()
  await expect(page.getByRole('button', { name: '展开核对 SQL' })).toHaveCount(0)
  expect(bodies).toEqual([])
})

test('expands and copies frozen SQL on a fresh navigation to an expired result', async ({ page, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write'])
  const bodies = await mockResult(page, { expired: true })
  const sources = page.getByRole('region', { name: '核对 SQL 来源' })
  await expect(sources.getByText('此结果的差异样本已过期')).toBeVisible()
  await expect(sources.getByRole('button', { name: '展开核对 SQL' })).toHaveCount(2)
  await sources.getByRole('button', { name: '展开核对 SQL' }).first().click()
  await expect(sources.getByText(originSql, { exact: true })).toBeVisible()
  await sources.getByRole('button', { name: '复制 SQL' }).first().click()
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(originSql)
  await sources.getByRole('button', { name: '展开核对 SQL' }).click()
  await expect(sources.getByText(destinationSql, { exact: true })).toBeVisible()
  await sources.getByRole('button', { name: '复制 SQL' }).nth(1).click()
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(destinationSql)
  await expect(page.getByRole('button', { name: 'DB 查询' })).toHaveCount(0)
  expect(bodies).toEqual([])
})

test('keeps labelled keys and disables lookup without raw keys', async ({ page }) => {
  const bodies = await mockResult(page, { rawKeysMissing: true })
  const row = page.getByRole('row', { name: /C002/ })
  await expect(row.getByText(/原始主键不可用/)).toBeVisible()
  await expect(row.getByRole('button', { name: 'DB 查询' })).toBeDisabled()
  expect(bodies).toEqual([])
})

test('refreshes a replaced result and queries again with the new version', async ({ page }) => {
  const bodies = await mockResult(page, { replace: true })
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('alert')).toContainText('当天结果已更新，请刷新后查看')
  await expect(dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' })).toBeDisabled()
  await expect(dialog.getByRole('checkbox', { name: '主表全部物理字段' })).toBeDisabled()
  await dialog.getByRole('button', { name: '刷新结果' }).click()
  await expect(dialog).toHaveCount(0)
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  await expect(dialog.getByRole('cell', { name: '100' })).toBeVisible()
  expect(bodies).toEqual([
    { version: 'v1', type: '3', sampleNo: 19, allFields: false },
    { version: 'v2', type: '3', sampleNo: 19, allFields: false }
  ])
})

test('invalidates an open query when the summary refresh observes a different version', async ({ page }) => {
  await page.clock.install()
  const bodies = await mockResult(page, { replaceAfterQuery: true })
  await page.getByRole('button', { name: 'DB 查询' }).nth(1).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('cell', { name: '100' })).toBeVisible()
  await page.clock.fastForward(15000)
  await expect(dialog.getByRole('alert')).toContainText('当天结果已更新')
  await expect(dialog.getByRole('cell', { name: '100' })).toHaveCount(0)
  await expect(dialog.getByRole('checkbox', { name: '核对 SQL 全部字段' })).toBeDisabled()
  await expect(dialog.getByRole('checkbox', { name: '主表全部物理字段' })).toBeDisabled()
  expect(bodies).toEqual([{ version: 'v1', type: '3', sampleNo: 19, allFields: false }])
})

for (const pending of [false, true]) {
  test(`ordinary samples close ${pending ? 'an in-flight' : 'a completed'} lookup at expiry and keep statistics and frozen SQL`, async ({ page }, testInfo) => {
    let expired = false
    const requests: string[] = []
    const bodies: unknown[] = []
    let lookupAborted = false
    page.on('requestfailed', request => {
      if (request.url().endsWith('/record-query')) lookupAborted = true
    })
    let releaseLookup = () => {}
    const lookupGate = new Promise<void>(resolve => { releaseLookup = resolve })
    const ordinary = { ...summary, detailLimit: 1000 }
    await page.route('**/api/results/**', async route => {
      const url = new URL(route.request().url())
      const header = expired ? { ...ordinary, detailsExpired: '1', originSamples: 0, destinationSamples: 0, differentSamples: 0 } : ordinary
      if (url.pathname === resultPath) return route.fulfill({ json: header })
      if (url.pathname.endsWith('/query-context')) return route.fulfill({ json: { available: !expired, keys, originSql, destinationSql } })
      if (url.pathname.endsWith('/field-patterns')) {
        requests.push('patterns')
        return route.fulfill({ json: [{ patternId: 'a'.repeat(64), fields: ['BALANCE'], differentCount: 2, sampleCount: expired ? 0 : 2, collapsedPatternCount: 1 }] })
      }
      if (url.pathname.endsWith('/differences')) {
        requests.push('samples')
        return route.fulfill({ json: { summary: header, items: expired ? [] : [record(19, 'CACHED-CUSTOMER')], page: 0, size: 100, total: expired ? 0 : 2 } })
      }
      if (url.pathname.endsWith('/record-query')) {
        bodies.push(route.request().postDataJSON())
        if (pending) await lookupGate
        return route.fulfill({ json: { queriedAt: '2026-12-01T05:30:00Z', allFields: false, sides: [recordSide('origin', false), recordSide('destination', false)] } }).catch(() => {})
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found' } })
    })
    await page.clock.install()
    await page.goto('/results/8/20261129')
    await page.getByRole('tab', { name: '主键相同、字段不同 2' }).click()
    await expect(page.getByRole('cell').filter({ hasText: 'CACHED-CUSTOMER' })).toBeVisible()
    await page.getByRole('button', { name: 'DB 查询' }).click()
    const dialog = page.getByRole('dialog', { name: 'DB 查询' })
    await expect(dialog).toBeVisible()
    if (!pending) await expect(dialog.getByRole('cell', { name: '100', exact: true })).toBeVisible()
    else await expect(dialog.getByText('正在查询数据库')).toBeVisible()

    expired = true
    await page.clock.fastForward(16000)
    await expect(page.getByText('样本已按保留期限清理，全量汇总仍保留。')).toBeVisible()
    await expect(dialog).toHaveCount(0)
    await expect(page.getByRole('region', { name: '差异样本宽表' })).toHaveCount(0)
    await expect(page.getByLabel('分页')).toHaveCount(0)
    await expect(page.getByRole('button', { name: /\[BALANCE\].*2 行.*0 条/ })).toBeDisabled()
    await expect(page.getByRole('tab', { name: '主键相同、字段不同 2' })).toBeVisible()
    const callsAtExpiry = requests.length
    releaseLookup()
    if (pending) await expect.poll(() => lookupAborted).toBe(true)
    await page.getByRole('tab', { name: '仅 UAT 存在 2' }).click()
    await page.getByRole('tab', { name: '主键相同、字段不同 2' }).click()
    await page.clock.fastForward(16000)
    expect(requests.length).toBe(callsAtExpiry)
    expect(bodies).toHaveLength(1)
    await expect(page.getByRole('dialog')).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'DB 查询' })).toHaveCount(0)
    await page.getByRole('button', { name: '展开核对 SQL' }).first().click()
    await expect(page.getByText(originSql, { exact: true })).toBeVisible()
    await page.screenshot({ path: testInfo.outputPath(`ordinary-expired-${pending ? 'pending' : 'completed'}.png`), fullPage: true, animations: 'disabled' })
  })
}

test('a record expiry response immediately blocks ordinary cached rows and survives remount before the next summary', async ({ page }, testInfo) => {
  const ordinary = { ...summary, detailLimit: 1000 }
  let delayHeader = false
  let releaseHeader = () => {}
  const headerGate = new Promise<void>(resolve => { releaseHeader = resolve })
  await page.route('**/api/batches/runtime', route => route.fulfill({ json: { tasksEnabled: true, concurrency: 1, maxBatchSize: 5000 } }))
  await page.route('**/api/batches?*', route => route.fulfill({ json: { items: [], page: 0, size: 5, total: 0 } }))
  await page.route('**/api/results/**', async route => {
    const path = new URL(route.request().url()).pathname
    if (path === resultPath) {
      if (delayHeader) await headerGate
      return route.fulfill({ json: delayHeader ? { ...ordinary, detailsExpired: '1', originSamples: 0, destinationSamples: 0, differentSamples: 0 } : ordinary })
    }
    if (path.endsWith('/query-context')) return route.fulfill({ json: { available: true, keys, originSql } })
    if (path.endsWith('/differences')) return route.fulfill({ json: { summary: ordinary, items: [record(19, 'EXPIRED-LOOKUP-ROW')], page: 0, size: 100, total: 2 } })
    if (path.endsWith('/record-query')) return route.fulfill({ status: 409, json: { code: 'RESULT_EXPIRED', message: '此结果的差异样本已过期' } })
    return route.fulfill({ json: [] })
  })
  await page.goto('/results/8/20261129')
  await page.getByRole('button', { name: 'DB 查询' }).click()
  await expect(page.getByText('样本已按保留期限清理，全量汇总仍保留。')).toBeVisible()
  await expect(page.getByRole('dialog')).toHaveCount(0)
  await expect(page.getByRole('region', { name: '差异样本宽表' })).toHaveCount(0)
  await expect(page.getByLabel('分页')).toHaveCount(0)
  await expect(page.getByRole('tab', { name: '主键相同、字段不同 2' })).toBeVisible()
  await page.getByRole('link', { name: '核对工作台', exact: true }).click()
  delayHeader = true
  await page.goBack()
  await expect(page.getByText('样本已按保留期限清理，全量汇总仍保留。')).toBeVisible()
  await expect(page.getByRole('region', { name: '差异样本宽表' })).toHaveCount(0)
  releaseHeader()
  await page.screenshot({ path: testInfo.outputPath('ordinary-record-expired.png'), fullPage: true, animations: 'disabled' })
})

test('a late expiry response for an old run cannot expire the replacement run', async ({ page }) => {
  let version = 'v1', release = () => {}
  const responseGate = new Promise<void>(resolve => { release = resolve })
  await page.route('**/api/results/**', async route => {
    const path = new URL(route.request().url()).pathname
    const header = { ...summary, runId: version, detailLimit: 1000, originCount: version === 'v1' ? 5 : 9 }
    if (path === resultPath) return route.fulfill({ json: header })
    if (path.endsWith('/query-context')) return route.fulfill({ json: { available: true, keys, originSql } })
    if (path.endsWith('/differences')) return route.fulfill({ json: { summary: header, items: [record(19, `CUSTOMER-${version}`)], page: 0, size: 100, total: 2 } })
    if (path.endsWith('/record-query')) {
      await responseGate
      return route.fulfill({ status: 409, json: { code: 'RESULT_EXPIRED', message: '旧结果已过期' } }).catch(() => {})
    }
    return route.fulfill({ json: [] })
  })
  await page.clock.install()
  await page.goto('/results/8/20261129')
  await page.getByRole('button', { name: 'DB 查询' }).click()
  await expect(page.getByRole('dialog')).toBeVisible()
  version = 'v2'
  await page.clock.fastForward(16000)
  await expect(page.getByRole('cell').filter({ hasText: 'CUSTOMER-v2' })).toBeVisible()
  await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click()
  release()
  await expect(page.getByText('样本已按保留期限清理，全量汇总仍保留。')).toHaveCount(0)
  await expect(page.getByRole('region', { name: '差异样本宽表' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'DB 查询' })).toBeEnabled()
})

test('saves a full key mapping for one side and leaves the other side on auto-detection', async ({ page }) => {
  const field = (name: string, position: number, indexFlag: string) => ({
    name, type: '1', memo: '', oldIndex: position, newIndex: position, indexFlag, enumFlag: '0',
    enumIndex: null, partitionFlag: '0', ignoreValue: null, ignoreFlag: '0'
  })
  const configuration: ConfigurationDetail = {
    basic: { bcompIndex: 8, name: 'customer', module: '', memo: '', range: '', timeNode: 'D', state: '1', partitionNum: 1, dateMode: '1' },
    tableSql: { origDatabaseId: 1, destDatabaseId: 2, origSql: 'select ID, BRANCH, AMOUNT from customers', destSql: 'select ID, BRANCH, AMOUNT from customers2' },
    fields: [field('ID', 1, '1'), field('BRANCH', 2, '1'), field('AMOUNT', 3, '0')]
  }
  const saved: ConfigurationDetail[] = []
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const url = new URL(route.request().url())
    if (url.pathname === '/api/configurations/8' && route.request().method() === 'PUT') {
      const payload = route.request().postDataJSON() as ConfigurationDetail
      // A direct save now asks the service to derive the only complete key (ID, BRANCH).
      const stored = { ...payload, fields: configuration.fields }
      saved.push(stored)
      return route.fulfill({ json: { configuration: stored, saved: true, cacheRefreshed: true } })
    }
    if (url.pathname === '/api/configurations/8') return route.fulfill({ json: saved.at(-1) ?? configuration })
    if (url.pathname === '/api/configuration-options') return route.fulfill({ json: { states: ['1'], enums: [], ignoreValues: [] } })
    if (url.pathname === '/api/databases') return route.fulfill({ json: { items: [
      { databaseId: 1, databaseName: 'SIT' }, { databaseId: 2, databaseName: 'UAT' }
    ], page: 0, size: 100, total: 2 } })
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'not found' } })
  })
  await page.goto('/configurations/8')
  const mapping = page.getByRole('region', { name: '记录回查物理表映射' })
  const origin = mapping.getByRole('group', { name: 'SIT' })
  const dest = mapping.getByRole('group', { name: 'UAT' })
  await expect(dest.getByLabel('物理主表')).toHaveValue('')
  await expect(origin.getByLabel('AMOUNT 物理列')).toHaveCount(0)
  await origin.getByLabel('物理主表').fill('acct.customer')
  await origin.getByLabel('ID 物理列').fill('CUSTOMER_ID')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect(page.getByRole('alert')).toContainText('请填写全部主键的物理列')
  expect(saved).toHaveLength(0)
  await origin.getByLabel('BRANCH 物理列').fill('BRANCH_CODE')
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect.poll(() => saved.length).toBe(1)
  expect(saved[0].tableSql).toEqual({ ...configuration.tableSql, recordQuery: {
    origin: { table: 'acct.customer', keys: { ID: 'CUSTOMER_ID', BRANCH: 'BRANCH_CODE' } }
  } })
  await page.reload()
  await expect(origin.getByLabel('ID 物理列')).toHaveValue('CUSTOMER_ID')
  await expect(origin.getByLabel('BRANCH 物理列')).toHaveValue('BRANCH_CODE')
  await expect(page.getByLabel('SIT SQL')).toBeEditable()
  await origin.getByRole('button', { name: '恢复自动识别' }).click()
  await page.getByRole('button', { name: '保存配置' }).click()
  await expect.poll(() => saved.length).toBe(2)
  expect(saved[1].tableSql.recordQuery).toBeNull()
})
