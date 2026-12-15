import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigurationEditorPage } from './ConfigurationEditorPage'
import { renderPage } from '../test/render'
import { http, HttpResponse } from 'msw'
import { server } from '../test/server'
import type { ConfigurationDetail } from '../api/types'

const nameModeConfiguration = {
  basic: { bcompIndex: 8, name: '客户余额核对', module: '', memo: '', range: '', timeNode: 'D', state: '1', partitionNum: 1, dateMode: '1' },
  tableSql: { origDatabaseId: 1, destDatabaseId: 2, origSql: 'select ID, AMOUNT from old_core.customer', destSql: 'select AMOUNT, ID from new_core.customer' },
  fields: [
    { name: 'ID', type: '1', oldIndex: 37, newIndex: 0, indexFlag: '1' },
    { name: 'AMOUNT', type: '2', oldIndex: 37, newIndex: 0, indexFlag: '0' }
  ]
}

function nameModeResponses() {
  server.use(
    http.get('/api/configuration-options', () => HttpResponse.json({ states: ['1'], enums: [], ignoreValues: [], fieldMatchByName: true })),
    http.get('/api/configurations/8', () => HttpResponse.json(nameModeConfiguration))
  )
}

test('name mode hides positions and saves configuration with legacy positions', async () => {
  nameModeResponses()
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  expect(await screen.findByText('按字段英文名匹配两侧 SQL 返回列名或 AS 别名，不区分大小写。')).toBeVisible()
  expect(await screen.findByDisplayValue('AMOUNT')).toBeVisible()
  expect(screen.queryByLabelText(/字段位置/)).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByText('配置已保存，但缓存刷新失败')).toBeVisible()
})

test('keeps field names and business key indicators tied to the parsed SQL', async () => {
  nameModeResponses()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  expect(await screen.findByDisplayValue('AMOUNT')).toHaveAttribute('readonly')
  expect(screen.getByLabelText('业务键 1')).toBeDisabled()
  expect(screen.getByLabelText('字段类型 2')).toBeEnabled()
  expect(screen.getAllByRole('option', { name: '枚举' })[0]).toHaveValue('3')
  expect(screen.getAllByRole('option', { name: '日期时间' })[0]).toHaveValue('4')
  expect(screen.queryByRole('button', { name: '添加字段' })).not.toBeInTheDocument()
})

test('shows cache refresh warning after configuration is saved', async () => {
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await user.click(await screen.findByRole('button', { name: '保存配置' }))
  expect(await screen.findByText('配置已保存，但缓存刷新失败')).toBeVisible()
})

test('labels configuration editor sections for direct navigation', async () => {
  renderPage(<ConfigurationEditorPage />, '/configurations/8')

  expect(await screen.findByRole('region', { name: '基本信息' })).toBeVisible()
  expect(screen.getByRole('region', { name: '两侧查询' })).toBeVisible()
  expect(screen.getByRole('region', { name: '字段规则' })).toBeVisible()
})

test('names SQL and field positions after the selected database', async () => {
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  expect(await screen.findByLabelText('核心旧库 SQL')).toHaveValue('select * from old_core.customer')
  expect(screen.getByLabelText('核心旧库 字段位置 1')).toHaveValue(1)
  expect(screen.getByLabelText('核心新库 SQL')).toHaveValue('select * from new_core.customer')
  expect(document.body.textContent).not.toMatch(/旧侧|新侧/)
})

function partitionLimitResponses(maxPartitionNum?: number | null) {
  nameModeResponses()
  const saved: ConfigurationDetail[] = []
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({
      ...nameModeConfiguration,
      basic: { ...nameModeConfiguration.basic, maxPartitionNum }
    })),
    http.put('/api/configurations/8', async ({ request }) => {
      const configuration = await request.json() as ConfigurationDetail
      saved.push(configuration)
      return HttpResponse.json({ configuration, saved: true, cacheRefreshed: true })
    })
  )
  return saved
}

test.each([1, 256])('shows the configured HASH partition limit and saves %i', async value => {
  const saved = partitionLimitResponses(128)
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  const limit = screen.getByRole('spinbutton', { name: '最大 HASH 分区数' })
  expect(limit).toHaveValue(128)

  await user.clear(limit)
  await user.type(limit, String(value))
  await user.click(screen.getByRole('button', { name: '保存配置' }))

  await waitFor(() => expect(saved).toHaveLength(1))
  expect(saved[0].basic.maxPartitionNum).toBe(value)
})

test.each([undefined, null])('defaults a legacy HASH partition limit of %s to 64 when saving', async value => {
  const saved = partitionLimitResponses(value)
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  expect(screen.getByRole('spinbutton', { name: '最大 HASH 分区数' })).toHaveValue(64)

  await user.click(screen.getByRole('button', { name: '保存配置' }))

  await waitFor(() => expect(saved).toHaveLength(1))
  expect(saved[0].basic.maxPartitionNum).toBe(64)
})

test.each(['', '0', '257', '1.5'])('rejects invalid HASH partition limit "%s" until corrected', async value => {
  const saved = partitionLimitResponses(128)
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  const limit = screen.getByRole('spinbutton', { name: '最大 HASH 分区数' })
  await user.clear(limit)
  if (value) await user.type(limit, value)
  await user.click(screen.getByRole('button', { name: '保存配置' }))

  expect((limit as HTMLInputElement).validity.valid).toBe(false)
  expect(await screen.findByRole('alert')).toHaveTextContent('最大 HASH 分区数必须为 1～256 的整数')
  expect(saved).toHaveLength(0)

  await user.clear(limit)
  await user.type(limit, '64')
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  await waitFor(() => expect(saved).toHaveLength(1))
  expect(saved[0].basic.maxPartitionNum).toBe(64)
})

test('preserves the returned HASH partition limit when other fields change', async () => {
  const saved = partitionLimitResponses(128)
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  const name = screen.getByLabelText('配置名称')
  await user.clear(name)
  await user.type(name, '新的核对名称')
  await user.click(screen.getByRole('button', { name: '保存配置' }))

  await waitFor(() => expect(saved).toHaveLength(1))
  expect(saved[0].basic.name).toBe('客户余额核对')
  expect(saved[0].basic.configurationName).toBe('新的核对名称')
  expect(saved[0].basic.maxPartitionNum).toBe(128)
})

test('edits the display name while keeping an imported configuration code fixed', async () => {
  nameModeResponses()
  let saved: ConfigurationDetail | undefined
  const imported = { ...nameModeConfiguration, basic: { ...nameModeConfiguration.basic, name: 'a_1', sourceTableName: 'a', configurationName: '配置乙', configurationScope: 'b=2' } }
  server.use(http.get('/api/configurations/8', () => HttpResponse.json(imported)),
    http.put('/api/configurations/8', async ({ request }) => {
      saved = await request.json() as ConfigurationDetail
      return HttpResponse.json({ configuration: saved, saved: true, cacheRefreshed: true })
    }))
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await waitFor(() => expect(screen.getByLabelText('固定配置标识')).toHaveValue('a_1'))
  expect(screen.getByLabelText('固定配置标识')).toBeDisabled()
  expect(screen.getByLabelText('真实表名')).toHaveValue('a')
  await user.clear(screen.getByLabelText('配置名称'))
  await user.type(screen.getByLabelText('配置名称'), '新配置名称')
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  await waitFor(() => expect(saved?.basic.name).toBe('a_1'))
  expect(saved?.basic.configurationName).toBe('新配置名称')
})

test('shows the automatic table policy and checks storage after saving full mode', async () => {
  let storedLimit: number | null = null
  nameModeResponses()
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({
      ...nameModeConfiguration, basic: { ...nameModeConfiguration.basic, sampleLimit: storedLimit }
    })),
    http.put('/api/configurations/8', () => HttpResponse.json({
      configuration: nameModeConfiguration, saved: true, cacheRefreshed: true, warning: null
    })),
    http.put('/api/configurations/8/sample-limit', async ({ request }) => {
      const { sampleLimit } = await request.json() as { sampleLimit: number }
      storedLimit = sampleLimit
      return HttpResponse.json({
        configuration: { ...nameModeConfiguration, basic: { ...nameModeConfiguration.basic, sampleLimit } },
        saved: true, cacheRefreshed: true, warning: '全量差异表暂未就绪'
      })
    }),
    http.get('/api/configurations/8/full-sample-storage', () => storedLimit === -1
      ? HttpResponse.json({ full: true, tableName: 'TSS_BCOMP_FD_8', ready: false, message: '核对库暂不允许建表' })
      : HttpResponse.json({ full: false, tableName: null, ready: true, message: null }))
  )
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  await user.selectOptions(screen.getByLabelText('差异明细保存方式'), 'full')

  expect(screen.getByText(/保存后自动创建或复用/)).toBeVisible()
  expect(screen.getByText(/今天和前 6 个自然日/)).toBeVisible()
  expect(screen.queryByText('TSS_BCOMP_FD_8')).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByText('TSS_BCOMP_FD_8')).toBeVisible()
  expect(screen.getByText('未就绪')).toBeVisible()
  expect(screen.getByText('核对库暂不允许建表')).toBeVisible()
  expect(screen.getByText('全量差异表暂未就绪')).toBeVisible()
  expect(screen.queryByRole('button', { name: '重试刷新缓存' })).not.toBeInTheDocument()
})

test('refreshes the existing full table status after a save prepares the table', async () => {
  let ready = false
  const configuration = {
    ...nameModeConfiguration, basic: { ...nameModeConfiguration.basic, sampleLimit: -1 }
  }
  nameModeResponses()
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json(configuration)),
    http.get('/api/configurations/8/full-sample-storage', () => HttpResponse.json({
      full: true, tableName: 'TSS_BCOMP_FD_8', ready, message: ready ? null : '差异表尚未创建'
    })),
    http.put('/api/configurations/8', () => {
      ready = true
      return HttpResponse.json({ configuration, saved: true, cacheRefreshed: true, warning: null })
    })
  )
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  expect(await screen.findByText('差异表尚未创建')).toBeVisible()

  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByText('已就绪')).toBeVisible()
  expect(screen.queryByText('差异表尚未创建')).not.toBeInTheDocument()
})

test('does not reuse a storage check started before saving a full configuration', async () => {
  let ready = false
  let firstCheckStarted = false
  let finishFirstCheck!: () => void
  const initialCheck = new Promise<void>(resolve => { finishFirstCheck = resolve })
  const configuration = {
    ...nameModeConfiguration, basic: { ...nameModeConfiguration.basic, sampleLimit: -1 }
  }
  nameModeResponses()
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json(configuration)),
    http.get('/api/configurations/8/full-sample-storage', async () => {
      const wasReady = ready
      if (!wasReady) {
        firstCheckStarted = true
        await initialCheck
      }
      return HttpResponse.json({ full: true, tableName: 'TSS_BCOMP_FD_8', ready: wasReady, message: null })
    }),
    http.put('/api/configurations/8', () => {
      ready = true
      return HttpResponse.json({ configuration, saved: true, cacheRefreshed: true, warning: null })
    })
  )
  const user = userEvent.setup()
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  try {
    await waitFor(() => expect(firstCheckStarted).toBe(true))
    const save = screen.getByRole('button', { name: '保存配置' })
    await user.click(save)
    await waitFor(() => {
      expect(ready).toBe(true)
      expect(save).toBeEnabled()
    })
    finishFirstCheck()
    expect(await screen.findByText('已就绪', {}, { timeout: 1200 })).toBeVisible()
    expect(screen.queryByText('未就绪')).not.toBeInTheDocument()
  } finally {
    finishFirstCheck()
  }
})

const parsedFields = ['TENANT', 'ID', 'REF_NO', 'AMOUNT'].map((name, pos) => ({
  name, type: pos === 3 ? '2' : '1', memo: name, oldIndex: pos + 1, newIndex: 4 - pos,
  indexFlag: '0', enumFlag: '0', enumIndex: null, partitionFlag: '0', ignoreFlag: '0', ignoreValue: null
}))
const primary = { type: 'PRIMARY_KEY', name: 'PK_ACCT', columns: ['TENANT', 'ID'] }
const unique = { type: 'UNIQUE_INDEX', name: 'UX_REF', columns: ['REF_NO'] }
const alternatives = { sourceTable: 'ACCT', targetTable: 'ACCT', fields: parsedFields, keyOptions: [primary, unique] }
const oneKey = { ...alternatives, keyOptions: [primary], fields: parsedFields.map((f, index) => ({ ...f, indexFlag: index < 2 ? '1' : '0' })) }

test('rebuilds ambiguous or blank stored fields only on preview and preserves the unambiguous settings', async () => {
  nameModeResponses()
  const user = userEvent.setup()
  const previews: ConfigurationDetail[] = []
  const saves: ConfigurationDetail[] = []
  const fields = [
    ...nameModeConfiguration.fields, { ...nameModeConfiguration.fields[0], name: ' id ' },
    { ...nameModeConfiguration.fields[0], name: null }, { ...nameModeConfiguration.fields[0], name: '  ' }
  ]
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({ ...nameModeConfiguration, fields })),
    http.post('/api/configurations/analyze-sql', async ({ request }) => {
      previews.push(await request.json() as ConfigurationDetail)
      return HttpResponse.json(oneKey)
    }),
    http.put('/api/configurations/8', async ({ request }) => {
      const configuration = await request.json() as ConfigurationDetail
      saves.push(configuration)
      return HttpResponse.json({ saved: true, configuration, cacheRefreshed: true })
    })
  )
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  const rebuild = await screen.findByRole('button', { name: '从 SQL 重新生成字段' })
  const save = screen.getByRole('button', { name: '保存配置' })
  await user.click(save)
  expect(await screen.findByRole('alert')).toHaveTextContent('请先从 SQL 重新生成字段')
  expect(saves).toHaveLength(0)
  await user.click(rebuild)
  expect(await screen.findByText(/已自动勾选主键/)).toBeVisible()
  expect(previews[0].fields).toEqual([nameModeConfiguration.fields[1]])
  expect(saves).toHaveLength(0)
  expect(screen.getByLabelText('字段类型 4')).toHaveValue('2')
  await user.click(save)
  await waitFor(() => expect(saves).toHaveLength(1))
  expect(saves[0].fields).toEqual(oneKey.fields)
})

test.each([true, false])('requires explicit repair of unreadable mappings, automatic mode %s', async automatic => {
  nameModeResponses()
  const user = userEvent.setup()
  const saves: ConfigurationDetail[] = []
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({ ...nameModeConfiguration, recordQueryInvalid: true })),
    http.put('/api/configurations/8', async ({ request }) => {
      const configuration = await request.json() as ConfigurationDetail
      saves.push(configuration)
      return HttpResponse.json({ saved: true, configuration, cacheRefreshed: true })
    })
  )
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  expect(await screen.findByText(/原物理表回查映射已损坏/)).toBeVisible()
  const save = screen.getByRole('button', { name: '保存配置' })
  await user.click(save)
  expect(await screen.findByRole('alert')).toHaveTextContent('恢复自动识别')
  expect(saves).toHaveLength(0)
  if (automatic) {
    await user.click(screen.getByRole('checkbox', { name: '确认恢复自动识别' }))
  } else {
    await user.type(screen.getAllByLabelText('物理主表')[0], 'acct')
    await user.type(screen.getAllByLabelText('ID 物理列')[0], 'acct_id')
  }
  await user.click(save)
  await waitFor(() => expect(saves).toHaveLength(1))
  expect(saves[0]).not.toHaveProperty('recordQueryInvalid')
  expect(saves[0].tableSql.recordQuery).toEqual(automatic ? {} : { origin: { table:'acct', keys:{ ID:'acct_id' } } })
  expect(screen.queryByText(/原物理表回查映射已损坏/)).not.toBeInTheDocument()
})

test('a new suffixed configuration shows the actual SQL source table instead of using its code', async () => {
  const user = userEvent.setup()
  server.use(http.post('/api/configurations/analyze-sql', () => HttpResponse.json(oneKey)))
  renderPage(<ConfigurationEditorPage />, '/configurations/new')
  await user.type(screen.getByLabelText('固定配置标识'), 'ACCT_1')
  await screen.findAllByRole('option', { name: /1 · 核心旧库/ })
  await user.selectOptions(screen.getByLabelText('数据库 A'), '1')
  await user.selectOptions(screen.getByLabelText('数据库 B'), '2')
  await user.type(screen.getByLabelText('核心旧库 SQL'), 'select * from acct')
  await user.type(screen.getByLabelText('核心新库 SQL'), 'select * from acct')
  await user.click(screen.getByRole('button', { name: '解析 SQL' }))
  expect(await screen.findByText(/已自动勾选主键/)).toBeVisible()
  expect(screen.getByLabelText('真实表名')).toHaveValue('ACCT')
  expect(screen.getByLabelText('固定配置标识')).toHaveValue('ACCT_1')
  await user.clear(screen.getByLabelText('核心旧库 SQL'))
  expect(screen.getByLabelText('真实表名')).toHaveValue('')
})

test('direct save can start with no fields and displays the complete auto-selected key from the server', async () => {
  const user = userEvent.setup()
  const stored = { ...nameModeConfiguration, fields: oneKey.fields }
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({ ...nameModeConfiguration, fields: [] })),
    http.put('/api/configurations/8', () => HttpResponse.json({ saved: true, configuration: stored, cacheRefreshed: true }))
  )
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('select ID, AMOUNT from old_core.customer')
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByDisplayValue('TENANT')).toBeVisible()
  expect(screen.getByLabelText('业务键 1')).toBeChecked()
  expect(screen.getByLabelText('业务键 2')).toBeChecked()
  expect(screen.getByLabelText('业务键 3')).not.toBeChecked()
  expect(screen.getByLabelText('业务键 1')).toBeDisabled()
  expect(screen.getByLabelText('核心新库 字段位置 1')).toHaveValue(4)
  expect(screen.getByLabelText('字段类型 4')).toHaveValue('2')
})

test('direct save requires the user to choose one candidate, replaces stale checkmarks and saves only the whole selected key', async () => {
  nameModeResponses()
  const user = userEvent.setup()
  const attempts: ConfigurationDetail[] = []
  server.use(http.put('/api/configurations/8', async ({ request }) => {
    const configuration = await request.json() as ConfigurationDetail
    attempts.push(configuration)
    if (attempts.length === 1) return HttpResponse.json({
      code: 'BUSINESS_KEY_SELECTION_REQUIRED', message: '请先选择一组业务键', analysis: alternatives
    }, { status: 400 })
    return HttpResponse.json({ saved: true, configuration, cacheRefreshed: true })
  }))
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue('AMOUNT')
  const save = screen.getByRole('button', { name: '保存配置' })
  await user.click(save)
  const index = await screen.findByRole('radio', { name: /唯一索引.*UX_REF.*REF_NO/ })
  expect(index).not.toBeChecked()
  expect(attempts[0].fields.some(f => f.indexFlag === '1')).toBe(false)
  expect(screen.getByLabelText('业务键 2')).not.toBeChecked()
  await user.click(save)
  expect(attempts).toHaveLength(1)
  await user.click(screen.getByRole('radio', { name: /主键.*PK_ACCT.*TENANT.*ID/ }))
  expect(screen.getByLabelText('业务键 1')).toBeChecked()
  expect(screen.getByLabelText('业务键 2')).toBeChecked()
  await user.click(index)
  expect(screen.getByLabelText('业务键 1')).not.toBeChecked()
  expect(screen.getByLabelText('业务键 2')).not.toBeChecked()
  expect(screen.getByLabelText('业务键 3')).toBeChecked()
  expect(screen.getAllByLabelText('REF_NO 物理列')).toHaveLength(2)
  await user.click(screen.getByRole('button', { name: '确认业务键并保存' }))
  await waitFor(() => expect(attempts).toHaveLength(2))
  expect(attempts[1].fields.filter(f => f.indexFlag === '1').map(f => f.name)).toEqual(['REF_NO'])
})

test('preview populates rules, clears the selection when SQL or either database changes, and shows target diagnostics', async () => {
  const user = userEvent.setup()
  let error = false
  server.use(http.post('/api/configurations/analyze-sql', () => error
    ? HttpResponse.json({ code: 'SQL_EXPLAIN_FAILED', message: '目标 SQL EXPLAIN 校验失败，列 TX_DATE 不存在' }, { status: 400 })
    : HttpResponse.json(oneKey)))
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  const sql = await screen.findByLabelText('核心旧库 SQL')
  const preview = screen.getByRole('button', { name: '解析 SQL' })
  await user.click(preview)
  expect(await screen.findByDisplayValue('TENANT')).toHaveAttribute('readonly')
  expect(screen.getByLabelText('业务键 2')).toBeChecked()
  await user.type(sql,' where id > 0')
  expect(screen.getByLabelText('业务键 2')).not.toBeChecked()
  await user.click(preview)
  await waitFor(() => expect(screen.getByLabelText('业务键 2')).toBeChecked())
  await user.selectOptions(screen.getByLabelText('数据库 B'), '1')
  expect(screen.getByLabelText('业务键 1')).not.toBeChecked()
  error = true
  await user.click(preview)
  expect(await screen.findByRole('alert')).toHaveTextContent('目标 SQL EXPLAIN 校验失败，列 TX_DATE 不存在')
  expect(sql).toHaveValue('select * from old_core.customer where id > 0')
})

test('explains the main table requirement and keeps both SQL drafts on a table mismatch', async () => {
  const user = userEvent.setup()
  const message = '源 SQL 和目标 SQL 主表不一致。源端主表 acct，目标端主表 acct_archive。请检查两侧 FROM 首表。'
  const original = 'select id from acct'
  const other = 'select id from acct_archive'
  server.use(
    http.get('/api/configurations/8', () => HttpResponse.json({
      ...nameModeConfiguration, tableSql: { ...nameModeConfiguration.tableSql, origSql: original, destSql: other }
    })),
    http.put('/api/configurations/8', () => HttpResponse.json({ code: 'SQL_MAIN_TABLE_MISMATCH', message }, { status: 400 }))
  )
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByDisplayValue(other)
  const queries = screen.getByRole('region', { name: '两侧查询' })
  expect(queries).toHaveTextContent('两侧 SQL 必须归属同一张主表')
  expect(queries).toHaveTextContent('分组汇总列可与主表字段共同计算')
  expect(queries).toHaveTextContent('old_amt AS balance')
  expect(queries).toHaveTextContent('new_amt AS balance')
  expect(queries).toHaveTextContent('MAX(id) AS id')
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByRole('alert')).toHaveTextContent(message)
  expect(screen.getByLabelText('核心旧库 SQL')).toHaveValue(original)
  expect(screen.getByLabelText('核心新库 SQL')).toHaveValue(other)
  expect(screen.getByLabelText('业务键 1')).not.toBeChecked()
})

test('failed revalidation removes outdated automatic key notices and keeps the draft', async () => {
  const user = userEvent.setup()
  server.use(
    http.post('/api/configurations/analyze-sql', () => HttpResponse.json(oneKey)),
    http.put('/api/configurations/8', () => HttpResponse.json({
      code: 'SQL_KEY_NOT_COVERED', message: '查询字段中没有覆盖主键或者唯一索引所有字段'
    }, { status: 400 }))
  )
  renderPage(<ConfigurationEditorPage />, '/configurations/8')
  await screen.findByLabelText('核心旧库 SQL')
  await user.click(screen.getByRole('button', { name: '解析 SQL' }))
  expect(await screen.findByText(/已自动勾选主键/)).toBeVisible()
  await user.click(screen.getByRole('button', { name: '保存配置' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('查询字段中没有覆盖主键或者唯一索引所有字段')
  expect(screen.queryByText(/已自动勾选主键/)).not.toBeInTheDocument()
  expect(screen.getByLabelText('业务键 1')).not.toBeChecked()
  expect(screen.getByDisplayValue('TENANT')).toBeVisible()
})
