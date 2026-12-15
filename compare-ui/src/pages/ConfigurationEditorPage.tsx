import { FormEvent, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api, RequestError } from '../api/client'
import type { ConfigurationDetail, ConfigurationOptions, ConfigurationSaveResult, ConfigurationSqlAnalysis, DatabaseSummary, PageResult } from '../api/types'
import { databaseLabels } from '../database/labels'
import { FieldRulesEditor } from '../components/FieldRulesEditor'
import { configurationStorageKey, FullStorageStatus } from '../components/FullStorageStatus'
import { normalizeRecordQuery, RecordQueryMappingEditor } from '../components/RecordQueryMappingEditor'
import { SaveWarning } from '../components/SaveWarning'
import { refreshCurrentDifferences } from './currentDifferences'

const empty: ConfigurationDetail = { basic: { bcompIndex: 0, name: '', module: '', memo: '', range: '', timeNode: '', state: '', partitionNum: 1, maxPartitionNum: 64, dateMode: '1' }, tableSql: { origDatabaseId: 0, destDatabaseId: 0, origSql: '', destSql: '' }, fields: [] }
const partitionLimitError = '最大 HASH 分区数必须为 1～256 的整数'
const sampleLimitError = '每组样本上限必须为 0～10000 的整数'
type SampleMode = 'inherit' | 'sample' | 'full'

function reusableFields(fields: ConfigurationDetail['fields']) {
  const counts = new Map<string, number>()
  const names = fields.map(field => field.name?.trim().toLowerCase() ?? '')
  for (const name of names) counts.set(name, (counts.get(name) ?? 0) + 1)
  // Never arbitrarily retain one of several conflicting rules for the same result label.
  return fields.filter((_, i) => names[i] && counts.get(names[i]) === 1)
}

export function ConfigurationEditorPage() {
  const location = useLocation()
  const raw = location.pathname.split('/').filter(Boolean)[1], creating = raw === 'new', index = Number(raw)
  const validIndex = Number.isSafeInteger(index) && index > 0
  const navigate = useNavigate(), [model, setModel] = useState<ConfigurationDetail>(empty), [validation, setValidation] = useState('')
  const [notice, setNotice] = useState<Pick<ConfigurationSaveResult, 'warning' | 'storageWarning' | 'cacheRefreshed'> | undefined>(location.state?.saveNotice)
  const [sampleMode, setSampleMode] = useState<SampleMode>('inherit')
  const [sampleSize, setSampleSize] = useState('100')
  const [savedSampleLimit, setSavedSampleLimit] = useState<number | null>(null)
  const [bindingConflict, setBindingConflict] = useState(false)
  const [analysis, setAnalysis] = useState<ConfigurationSqlAnalysis>()
  const [stale, setStale] = useState(false)
  const [saved, setSaved] = useState(false)
  const [resetMapping, setResetMapping] = useState(false)
  const previewFields = useMemo(() => reusableFields(model.fields), [model.fields])
  const needsRebuild = previewFields.length !== model.fields.length
  const alert = useRef<HTMLDivElement>(null)
  const client = useQueryClient()
  const detail = useQuery({ queryKey: ['configuration', index], queryFn: () => api<ConfigurationDetail>(`/api/configurations/${index}`), enabled: !creating && validIndex })
  const options = useQuery({ queryKey: ['configuration-options'], queryFn: () => api<ConfigurationOptions>('/api/configuration-options') })
  const databases = useQuery({ queryKey: ['databases-all'], queryFn: () => api<PageResult<DatabaseSummary>>('/api/databases?page=0&size=100') })
  useEffect(() => {
    if (!detail.data) return
    setAnalysis(undefined)
    setStale(false)
    setSaved(false)
    setResetMapping(false)
    const { basic } = detail.data
    setModel({ ...detail.data, basic: { ...basic, maxPartitionNum: basic.maxPartitionNum ?? 64, configurationName: basic.configurationName ?? basic.name } })
    const stored = basic.sampleLimit ?? null
    setSavedSampleLimit(stored)
    setSampleMode(stored === -1 ? 'full' : stored === null ? 'inherit' : 'sample')
    setSampleSize(stored === null || stored === -1 ? '100' : String(stored))
  }, [detail.data])
  const applyAnalysis = (value: ConfigurationSqlAnalysis) => {
    setAnalysis(value)
    setStale(false)
    setModel(current => ({ ...current, fields: value.fields }))
  }
  const invalidateAnalysis = (patch: Partial<ConfigurationDetail['tableSql']> = {}) => {
    setAnalysis(undefined)
    setStale(true)
    setModel(value => ({ ...value, tableSql: { ...value.tableSql, ...patch },
      fields: value.fields.map(field => ({ ...field, indexFlag: '0' })) }))
  }
  const requestFailed = (error: Error) => {
    if (error instanceof RequestError && error.code === 'BUSINESS_KEY_SELECTION_REQUIRED' && error.analysis) {
      applyAnalysis(error.analysis)
    } else if (error instanceof RequestError && (error.code?.startsWith('SQL_') ||
      ['INVALID_BUSINESS_KEY', 'CONFIGURATION_DATABASE_CHANGED', 'INVALID_CONFIGURATION_SQL', 'DUPLICATE_FIELD_NAME'].includes(error.code))) {
      invalidateAnalysis()
    }
    setValidation(error.message)
  }
  const preview = useMutation({
    mutationFn: () => api<ConfigurationSqlAnalysis>('/api/configurations/analyze-sql', {
      method: 'POST', body: JSON.stringify({ tableSql: model.tableSql, fields: previewFields })
    }),
    onSuccess: applyAnalysis,
    onError: requestFailed
  })
  const save = useMutation({
    mutationFn: async ({ configuration, sampleLimit }: { configuration: ConfigurationDetail; sampleLimit: number | null }) => {
      // The configuration update also serves older clients. Only the dedicated endpoint changes this setting.
      const { sampleLimit: _sampleLimit, ...basic } = configuration.basic
      const result = await api<ConfigurationSaveResult>(creating ? '/api/configurations' : `/api/configurations/${index}`, {
        method: creating ? 'POST' : 'PUT', body: JSON.stringify({ ...configuration, basic })
      })
      if (!result.saved || sampleLimit === savedSampleLimit) return { result }
      try {
        const updated = await api<ConfigurationSaveResult>(`/api/configurations/${creating ? result.configuration.basic.bcompIndex : index}/sample-limit`, {
          method: 'PUT', body: JSON.stringify({ sampleLimit })
        })
        return { result: updated, sampleLimit }
      } catch (error) {
        return { result, settingError: error instanceof Error ? error : new Error('请求失败') }
      }
    },
    onSuccess: async ({ result, sampleLimit, settingError }) => {
      const saveNotice = { warning: result.warning, storageWarning: result.storageWarning, cacheRefreshed: result.cacheRefreshed }
      setNotice(saveNotice)
      if (settingError) setValidation(`配置已保存，差异明细设置保存失败。 ${settingError.message}`)
      setBindingConflict(settingError instanceof RequestError && settingError.code === 'CONFIGURATION_HAS_IGNORE_RULES')
      if (result.saved) {
        // The server is authoritative even on a direct save without an earlier preview.
        if (result.configuration.fields) {
          setModel(current => ({ ...current, recordQueryInvalid: result.configuration.recordQueryInvalid,
            fields: result.configuration.fields, tableSql: result.configuration.tableSql,
            basic: { ...current.basic, sourceTableName: result.configuration.basic.sourceTableName } }))
        }
        setStale(false)
        setSaved(!settingError)
        const savedIndex = creating ? result.configuration.basic.bcompIndex : index
        const storageQueryKey = [configurationStorageKey, savedIndex]
        await client.cancelQueries({ queryKey: storageQueryKey })
        if (sampleLimit !== undefined) {
          setSavedSampleLimit(sampleLimit)
          void refreshCurrentDifferences(client)
        }
        void client.invalidateQueries({ queryKey: ['configurations'] })
        void client.invalidateQueries({ queryKey: ['configuration', savedIndex], refetchType: 'none' })
        void client.invalidateQueries({ queryKey: storageQueryKey })
      }
      if (creating) navigate(`/configurations/${result.configuration.basic.bcompIndex}`, { replace: true, state: { saveNotice } })
    },
    onError: requestFailed
  })
  const fieldMatchByName = options.data?.fieldMatchByName ?? false
  const busy = preview.isPending || save.isPending
  const { origDatabaseId, destDatabaseId, origSql, destSql } = model.tableSql
  const sqlError = !origDatabaseId || !destDatabaseId || !origSql.trim() || !destSql.trim() ? '请完整填写两侧数据库和 SQL' : ''
  const localError = useMemo(() => {
    if (!Number.isSafeInteger(model.basic.bcompIndex) || model.basic.bcompIndex <= 0) return '请输入有效的配置编号'
    if (!model.basic.name || !model.basic.state) return '请完整填写基本信息'
    const limit = model.basic.maxPartitionNum
    if (limit == null || !Number.isInteger(limit) || limit < 1 || limit > 256) return partitionLimitError
    return ''
  }, [model.basic])
  const keyFields = previewFields.filter(field => field.indexFlag === '1').map(field => field.name)
  const needsChoice = !!analysis && analysis.keyOptions.length > 1 && !keyFields.length
  useEffect(() => {
    if (validation && !needsChoice) alert.current?.focus()
  }, [validation, needsChoice])
  const clearFeedback = () => {
    setValidation('')
    setSaved(false)
    setBindingConflict(false)
    setNotice(undefined)
  }
  const analyze = () => {
    if (busy) return
    clearFeedback()
    if (sqlError) return setValidation(sqlError)
    preview.mutate()
  }
  const submit = (event: FormEvent) => {
    event.preventDefault()
    if (busy) return
    clearFeedback()
    const sampleLimit = sampleMode === 'full' ? -1 : sampleMode === 'inherit' ? null : Number(sampleSize)
    const badSample = sampleMode === 'sample' && (!sampleSize || !Number.isInteger(sampleLimit) || Number(sampleLimit) < 0 || Number(sampleLimit) > 10000)
    const error = localError || sqlError || (badSample ? sampleLimitError : '')
    if (error) return setValidation(error)
    if (needsRebuild) return setValidation('旧字段名为空或重复，请先从 SQL 重新生成字段，核对类型和业务键后保存')
    if (needsChoice) return setValidation('请选择一组业务键后保存')
    if (stale && model.tableSql.recordQuery) {
      preview.mutate(undefined, { onSuccess: () => setValidation('查询已变更，请核对新的业务键和物理表回查映射后保存') })
      return
    }
    const mapping = normalizeRecordQuery(model.tableSql.recordQuery, keyFields)
    if (mapping.error) return setValidation(mapping.error)
    if (model.recordQueryInvalid && !mapping.value && !resetMapping)
      return setValidation('请重新填写物理表回查映射，或确认恢复自动识别')
    const recordQuery = model.recordQueryInvalid && !mapping.value ? {} : mapping.value
    // Imported flags describe the previous query. Only submit a key selected in this analysis.
    const fields = analysis ? model.fields : model.fields.map(field => ({ ...field, indexFlag: '0' }))
    save.mutate({ configuration: { basic: model.basic, fields, tableSql: { ...model.tableSql, recordQuery } }, sampleLimit })
  }
  const basic = (patch: Partial<ConfigurationDetail['basic']>) => setModel(value => ({ ...value, basic: { ...value.basic, ...patch } }))
  const sql = (patch: Partial<ConfigurationDetail['tableSql']>) => {
    clearFeedback()
    invalidateAnalysis(patch)
  }
  const names = databaseLabels({
    originDatabaseId: model.tableSql.origDatabaseId || null,
    originDatabaseName: databases.data?.items.find(db => db.databaseId === model.tableSql.origDatabaseId)?.databaseName ?? null,
    destinationDatabaseId: model.tableSql.destDatabaseId || null,
    destinationDatabaseName: databases.data?.items.find(db => db.databaseId === model.tableSql.destDatabaseId)?.databaseName ?? null
  })
  if (!creating && !validIndex) return <div className="page"><div className="notice error" role="alert">配置编号无效或超出浏览器安全整数范围。</div></div>
  return <form className="page configuration-editor" onSubmit={submit} onChange={() => setSaved(false)} aria-busy={busy}><div className="page-heading"><div><span className="eyebrow">CONFIG EDITOR</span><h1>{creating ? '新建核对配置' : `编辑配置 #${index}`}</h1><p>保存时校验两侧 SQL，自动同步字段规则。运行中的配置不可修改。</p></div><button className="button primary" disabled={busy || (!creating && !detail.data)}>{save.isPending ? '校验并保存中…' : '保存配置'}</button></div>
    <SaveWarning message={notice?.warning} storageWarning={notice?.storageWarning} cacheRefreshNeeded={notice?.cacheRefreshed === false} />
    {saved && !notice?.warning && <div className="notice sql-key-auto" role="status">两侧 SQL 校验通过，已保存 {model.fields.length} 个字段。业务键为 {keyFields.join('、')}。</div>}
    {validation && <div className="notice error" role="alert" tabIndex={-1} ref={alert}>
      <span>{validation}</span>{bindingConflict && <Link className="row-link" to={`/difference-rules?configurationId=${index}`}>查看并解绑差异规则</Link>}
    </div>}
    <fieldset className="configuration-fields" disabled={busy}>
    <section className="section-block" aria-label="基本信息"><div className="section-heading"><div><h2>基本信息</h2><p>按全部业务键字段 HASH 分区；运行前根据两侧数据量自动计算实际分区数，不超过本表上限，默认 64。</p></div></div><div className="editor-grid"><label>配置编号<input type="number" min="1" disabled={!creating} value={model.basic.bcompIndex || ''} onChange={e => basic({ bcompIndex: Number(e.target.value) })} /></label><label>固定配置标识<input maxLength={100} disabled={!creating} value={model.basic.name} onChange={e => basic({ name: e.target.value })} /></label><label>配置名称<input maxLength={200} value={model.basic.configurationName ?? model.basic.name} onChange={e => basic({ configurationName: e.target.value })} /></label><label>真实表名<input maxLength={256} readOnly={!creating} placeholder="按源 SQL 主表自动填写" value={model.basic.sourceTableName ?? analysis?.sourceTable ?? ''} onChange={e => basic({ sourceTableName: e.target.value })} /></label><label>所属模块<input value={model.basic.module} onChange={e => basic({ module: e.target.value })} /></label><label>状态<select value={model.basic.state} onChange={e => basic({ state: e.target.value })}><option value="">请选择</option>{options.data?.states.map(value => <option key={value}>{value}</option>)}</select></label><label>时点<input value={model.basic.timeNode} onChange={e => basic({ timeNode: e.target.value })} /></label><label>日期模式<select value={model.basic.dateMode ?? ''} onChange={e => basic({ dateMode: e.target.value || null })}><option value="">未指定</option><option value="1">1 · 同日</option><option value="2">2 · 指定核验日期</option></select></label>
      <label>最大 HASH 分区数<input type="number" min="1" max="256" step="1" required value={model.basic.maxPartitionNum ?? ''} onChange={e => basic({ maxPartitionNum: e.target.value === '' ? null : Number(e.target.value) })} onInvalid={() => setValidation(partitionLimitError)} /></label>
      <div className={sampleMode === 'full' || savedSampleLimit === -1 ? 'full-storage-setting span-2' : 'full-storage-setting'}>
        <label>差异明细保存方式<select value={sampleMode} aria-describedby={sampleMode === 'full' ? 'full-storage-policy' : undefined}
          onChange={event => { setSampleMode(event.target.value as SampleMode); setValidation(''); setBindingConflict(false) }}>
          <option value="inherit">沿用全局抽样上限</option><option value="sample">按表设定抽样上限</option><option value="full">全量存档</option>
        </select></label>
        {sampleMode === 'full' && <small id="full-storage-policy">保存后自动创建或复用本配置的全量差异表。按发布时间保留今天和前 6 个自然日的全部运行。</small>}
        {savedSampleLimit === -1 && !creating && <div className="full-storage-field">
          <span>当前全量差异表</span><FullStorageStatus configurationId={index} />
          {sampleMode === 'full' && <Link className="row-link" to={`/difference-rules?configurationId=${index}`}>管理差异规则</Link>}
        </div>}
      </div>
      {sampleMode === 'sample' && <label>每组样本上限<input type="number" min="0" max="10000" step="1" required value={sampleSize}
        onChange={event => { setSampleSize(event.target.value); setValidation('') }} onInvalid={() => setValidation(sampleLimitError)} />
        <small>0 只保存汇总。</small></label>}
      <label className="span-2">查询条件<textarea rows={3} readOnly value={model.basic.configurationScope ?? ''} /></label><label className="span-2">备注<input value={model.basic.memo} onChange={e => basic({ memo: e.target.value })} /></label></div></section>
    <section className="section-block" aria-label="两侧查询"><div className="section-heading"><div><h2>两侧查询</h2><p>两侧 SQL 必须归属同一张主表，以 FROM 首表为准。筛选条件和列顺序可不同。解析和保存时分别执行 EXPLAIN。</p>
      <p>普通字段按结果列名匹配，例如 <code>old_amt AS balance</code> 和 <code>new_amt AS balance</code>。分组汇总列可与主表字段共同计算。</p>
      <p>业务键按两侧最终结果列名匹配主表完整主键或唯一索引。<code>MAX(id) AS id</code> 可匹配 id，<code>id AS id1</code> 不覆盖 id。请确认键值稳定、唯一且非空。</p></div>
      <button type="button" className="button ghost" onClick={analyze} disabled={busy}>
        {preview.isPending ? '解析中…' : needsRebuild ? '从 SQL 重新生成字段' : '解析 SQL'}
      </button>
    </div><div className="sql-grid"><div><label>数据库 A<select value={model.tableSql.origDatabaseId || ''} onChange={e => sql({ origDatabaseId: Number(e.target.value) })}><option value="">请选择</option>{databases.data?.items.map(db => <option key={db.databaseId} value={db.databaseId}>{db.databaseId} · {db.databaseName}</option>)}</select></label><label>{names.origin} SQL<textarea rows={10} value={model.tableSql.origSql} onChange={e => sql({ origSql: e.target.value })} /></label></div><div><label>数据库 B<select value={model.tableSql.destDatabaseId || ''} onChange={e => sql({ destDatabaseId: Number(e.target.value) })}><option value="">请选择</option>{databases.data?.items.map(db => <option key={db.databaseId} value={db.databaseId}>{db.databaseId} · {db.databaseName}</option>)}</select></label><label>{names.destination} SQL<textarea rows={10} value={model.tableSql.destSql} onChange={e => sql({ destSql: e.target.value })} /></label></div></div></section>
    {needsRebuild && <div className="notice warning" role="status">
      旧字段名为空或重复。请点击「从 SQL 重新生成字段」，仅保留能按名称唯一匹配的规则。核对字段类型和业务键后再保存。
    </div>}
    <FieldRulesEditor fieldMatchByName={fieldMatchByName} names={names} fields={model.fields} analysis={analysis} stale={stale}
      onChange={fields => { clearFeedback(); setModel(value => ({ ...value, fields })) }} />
    {model.recordQueryInvalid && <div className="notice warning" role="status">
      <span>原物理表回查映射已损坏。请在下方重新填写，或确认恢复自动识别。保存后才会替换原配置。</span>
      <label className="mapping-reset"><input type="checkbox" checked={resetMapping} disabled={!!model.tableSql.recordQuery}
        onChange={event => { clearFeedback(); setResetMapping(event.target.checked) }} />确认恢复自动识别</label>
    </div>}
    <RecordQueryMappingEditor names={names} mapping={model.tableSql.recordQuery} keyFields={keyFields}
      onChange={recordQuery => {
        clearFeedback()
        setResetMapping(false)
        setModel(value => ({ ...value, tableSql: { ...value.tableSql, recordQuery } }))
      }} />
    </fieldset>
  </form>
}
