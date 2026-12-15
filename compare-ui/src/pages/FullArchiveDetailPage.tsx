import { useState } from 'react'
import { Link, useParams, useSearchParams } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api, download, query, RequestError } from '../api/client'
import type { DailyResult, DailySamples, FieldPattern, FilterSummary, PageResult, RecordQueryRequest, RecordQueryResult, DifferenceCategory, SampleQueryContext } from '../api/types'
import { ContentState } from '../components/ContentState'
import { FullStorageStatus } from '../components/FullStorageStatus'
import { Pagination } from '../components/Pagination'
import { SqlReadOnlyView } from '../components/SqlReadOnlyView'
import { RuleStatus, RuleWarnings } from '../components/RuleWarnings'
import { databaseLabels, type DatabaseLabels } from '../database/labels'
import { ApplyDifferenceRulesDialog } from './ApplyDifferenceRulesDialog'
import { DuplicateKeyDetails } from './DuplicateKeyDetails'
import { useSamplePagination } from './useSamplePagination'
import { DailySampleGrid } from './DailySampleGrid'
import { RecordQueryDialog } from './RecordQueryDialog'
import { formatTime } from './TasksPage'
import { currentDifferenceMessage, currentDifferenceSummary, loadOriginalDifferences } from './currentDifferences'

const count = (value: number) => value.toLocaleString()
const archiveErrors = new Set(['ARCHIVE_EXPIRED', 'ARCHIVE_NOT_FOUND', 'RESULT_EXPIRED', 'SAMPLE_NOT_FOUND', 'FILTER_NOT_FOUND'])
const blockedQueryErrors = new Set([...archiveErrors, 'QUERY_CONTEXT_CHANGED', 'KEY_LOOKUP_UNAVAILABLE'])

function errorCode(error: unknown) {
  return error instanceof RequestError ? error.code : ''
}

function archiveCategories(item: DailyResult, names: DatabaseLabels, filter?: FilterSummary) {
  const duplicate = (item.duplicateOriginCount ?? 0) + (item.duplicateDestinationCount ?? 0)
  return [
    { type: '3', label: `仅 ${names.origin} 存在`, original: filter?.originalOnlyOriginCount ?? item.onlyOriginCount, remaining: filter?.remainingOnlyOriginCount ?? item.onlyOriginCount },
    { type: '2', label: `仅 ${names.destination} 存在`, original: filter?.originalOnlyDestinationCount ?? item.onlyDestinationCount, remaining: filter?.remainingOnlyDestinationCount ?? item.onlyDestinationCount },
    { type: '4', label: '主键相同、字段不同', original: filter?.originalDifferentCount ?? item.differentCount, remaining: filter?.remainingDifferentCount ?? item.differentCount },
    { type: '5', label: '比对键重复', original: filter?.originalDuplicateCount ?? duplicate, remaining: filter?.remainingDuplicateCount ?? duplicate }
  ] as const
}

export function FullArchiveDetailPage() {
  const { runId = '' } = useParams()
  return <FullArchiveRun key={runId} runId={runId} />
}

function FullArchiveRun({ runId }: { runId: string }) {
  const [params, setParams] = useSearchParams()
  const [versionPage, setVersionPage] = useState(0)
  const [applying, setApplying] = useState(false)
  const client = useQueryClient()
  const base = `/api/full-archives/${encodeURIComponent(runId)}`
  const mode = params.get('filterId') || 'current'
  const historical = mode !== 'current' && mode !== 'original'
  const archive = useQuery({
    queryKey: ['full-archive', runId],
    queryFn: ({ signal }) => api<DailyResult>(base, { signal }),
    retry: false, refetchInterval: mode === 'current' ? 15000 : false,
    refetchOnMount: 'always', refetchOnWindowFocus: 'always'
  })
  const available = archive.isSuccess && !archive.isError
  const original = useQuery({
    queryKey: ['archive-original', runId],
    queryFn: ({ signal }) => loadOriginalDifferences(runId, signal),
    enabled: available && mode === 'original' && archive.data.current?.state !== 'UNSUPPORTED',
    retry: false
  })
  const versions = useQuery({
    queryKey: ['archive-filters', runId, 'list', versionPage],
    queryFn: ({ signal }) => api<PageResult<FilterSummary>>(query(`${base}/filters`, { page: versionPage, size: 20 }), { signal }),
    enabled: available, retry: false
  })
  const version = useQuery({
    queryKey: ['archive-filters', runId, mode],
    queryFn: async ({ signal }) => {
      const path = mode === 'latest' ? `${base}/filters/latest` : `/api/difference-filter-runs/${encodeURIComponent(mode)}`
      try {
        const result = await api<FilterSummary>(path, { signal })
        if (result.archiveRunId !== runId) throw new Error('该过滤版本不属于当前归档')
        return result
      } catch (error) {
        if (mode === 'latest' && error instanceof RequestError && error.status === 404 && error.code === 'FILTER_NOT_FOUND') return null
        throw error
      }
    },
    enabled: available && historical,
    staleTime: 0, retry: false
  })
  const projection = mode === 'original' ? original.data : archive.data?.current
  const readingProjection = mode === 'current' ? archive.isLoading : mode === 'original' && original.isLoading
  const filter = historical ? version.data ?? undefined
    : mode === 'original' && original.isError ? undefined : currentDifferenceSummary(projection, runId)
  const legacyOriginal = mode === 'original' && projection?.state !== 'FAILED' &&
    (archive.data?.current?.state === 'UNSUPPORTED' || original.data?.state === 'UNSUPPORTED')
  const hasProjection = !!filter || legacyOriginal
  const [includeDuplicateSamples, setIncludeDuplicateSamples] = useState(false)
  const exportStats = useMutation({
    mutationFn: ({ filterId, original }: { filterId?: string; original?: string }) =>
      download(query(`${base}/filter-export`, { filterId, original, includeDuplicateSamples: includeDuplicateSamples ? 'true' : undefined }), `差异统计-${filterId ?? runId}.xlsx`)
  })
  const selectVersion = (next: string) => {
    const nextParams = new URLSearchParams(params)
    if (next === 'current') nextParams.delete('filterId')
    else nextParams.set('filterId', next)
    setParams(nextParams)
    exportStats.reset()
  }
  const item = archive.data
  if (archive.isLoading) return <div className="page"><ContentState state="loading" title="正在读取全量存档" /></div>
  if (!item || archive.isError) return <div className="page">
    <Link className="back-link" to="/full-archives">← 返回全量存档</Link>
    <ContentState state="error" title={errorCode(archive.error) === 'ARCHIVE_EXPIRED' ? '归档已过期'
      : errorCode(archive.error) === 'ARCHIVE_NOT_FOUND' ? '归档不存在或已清理' : '全量存档读取失败'} description={archive.error?.message}
      action={!archiveErrors.has(errorCode(archive.error)) && <button className="button ghost small" onClick={() => void archive.refetch()}>重试</button>} />
  </div>
  const names = databaseLabels(item)
  const listed = versions.data?.items ?? []
  const explicit = historical && mode !== 'latest'
  const validConfigId = Number.isSafeInteger(item.bcompIndex) && item.bcompIndex > 0
  const refreshProjection = () => {
    if (mode === 'original' && !legacyOriginal) void original.refetch()
    else void archive.refetch()
  }
  return <div className="page daily-result-page archive-detail">
    <Link to="/full-archives" className="back-link">← 返回全量存档</Link>
    <div className="page-heading compact">
      <div>
        <h1>{item.configurationDisplayName || item.configurationName}</h1>
        <p>核对日期 {item.resultDate} · 批次 {item.taskBatch} · 发布于 {formatTime(item.publishedAt)}</p>
        <p className="break-value">运行 <span className="mono">{runId}</span></p>
        <p>按发布时间保留今天和前 6 个自然日的全部运行。</p>
        <div className="full-storage-field"><span>归档差异明细表</span><FullStorageStatus runId={runId} /></div>
      </div>
      <div className="archive-actions">
        {item.current?.ignoreSqlAllowed && <button type="button" className="button primary" disabled={!validConfigId}
          title={validConfigId ? undefined : '配置编号超出浏览器安全整数范围'} onClick={() => setApplying(true)}>生成手动过滤版本</button>}
      </div>
    </div>
    <section className="facts archive-facts" aria-label="原始核对统计">
      <div><span>{names.origin} 核对时总量</span><strong>{count(item.originCount)}</strong></div>
      <div><span>{names.destination} 核对时总量</span><strong>{count(item.destinationCount)}</strong></div>
      <div><span>核对时一致行数</span><strong>{count(item.matchedCount)}</strong></div>
    </section>
    <section className="archive-version-panel" aria-label="过滤版本">
      <div className="archive-version-controls">
        <label>查看版本<select value={mode} onChange={event => selectVersion(event.target.value)}>
          <option value="current">当前规则</option>
          <option value="original">未忽略原始差异</option>
          {mode === 'latest' && <option value="latest">最新手动版本</option>}
          {explicit && !listed.some(item => item.filterId === mode) && <option value={mode}>指定版本 · {mode.slice(-8)}</option>}
          {listed.map(item => <option value={item.filterId} key={item.filterId}>手动 · {formatTime(item.completedAt)} · {item.filterId.slice(-8)}</option>)}
        </select></label>
        {hasProjection && !version.isError && <label className="archive-check-option"><input type="checkbox" className="table-checkbox"
          checked={includeDuplicateSamples} disabled={readingProjection || exportStats.isPending}
          onChange={event => setIncludeDuplicateSamples(event.target.checked)} />附带重复键样本</label>}
        {hasProjection && !version.isError && <button className="button ghost" disabled={readingProjection || exportStats.isPending}
          onClick={() => exportStats.mutate(filter ? { filterId: filter.filterId } : { original: 'true' })}>{mode === 'original' ? '导出原始统计' : '导出过滤统计'}</button>}
      </div>
      {versions.data && (versionPage > 0 || versions.data.total > versions.data.size) && <Pagination page={versionPage} size={versions.data.size} total={versions.data.total} onChange={setVersionPage} />}
      {versions.isError && <ContentState state="error" title="版本列表读取失败" description={versions.error.message}
        action={<button className="button ghost small" onClick={() => void versions.refetch()}>重试</button>} />}
      {exportStats.error && <ContentState state="error" title="过滤统计导出失败" description={exportStats.error.message} />}
      {historical && version.isLoading && <ContentState state="loading" title="正在读取手动过滤版本" />}
      {historical && version.isError && <ContentState state="error" title="过滤版本读取失败" description={version.error.message}
        action={<button className="button ghost small" onClick={() => void version.refetch()}>重试</button>} />}
      {mode === 'latest' && version.isSuccess && !filter && <p className="archive-version-note">暂无手动过滤版本。</p>}
      {legacyOriginal && <p className="archive-version-note">历史原始归档</p>}
      {mode === 'current' && !readingProjection && filter && projection?.message &&
        <p className="archive-version-note">{projection.message}</p>}
      {!historical && readingProjection && <ContentState state="loading" title="正在读取差异统计" />}
      {!historical && !readingProjection && !hasProjection &&
        <ContentState state={projection?.state === 'UNSUPPORTED' ? 'empty' : 'error'} title={mode === 'original' ? '原始差异读取失败' : '当前差异统计不可用'}
          description={mode === 'original' ? original.error?.message || projection?.message || undefined : currentDifferenceMessage(item)}
          action={projection?.state !== 'UNSUPPORTED' && <button className="button ghost small" onClick={refreshProjection}>重试</button>} />}
    </section>
    {hasProjection && !version.isError && <div hidden={readingProjection}>
      {filter && <FilterStatistics key={`statistics-${filter.filterId}`} filter={filter} item={item} names={names} isOriginal={mode === 'original'} historical={historical} />}
      <ArchiveDifferences key={filter?.filterId ?? 'original'} base={base} item={item} names={names} filter={filter}
        isOriginal={mode === 'original' || !filter} refreshing={readingProjection} refreshArchive={refreshProjection} />
    </div>}
    {applying && <ApplyDifferenceRulesDialog target={{ mode: 'single', runId, configurationId: item.bcompIndex, onComplete: result => {
      client.setQueryData(['archive-filters', runId, result.filterId], result)
      void client.invalidateQueries({ queryKey: ['archive-filters', runId] })
      setApplying(false)
      selectVersion(result.filterId)
    } }} onClose={() => setApplying(false)} />}
  </div>
}

function FilterStatistics({ item, names, filter, isOriginal, historical }: { item: DailyResult; names: DatabaseLabels; filter: FilterSummary; isOriginal: boolean; historical: boolean }) {
  const hits = new Map(filter.ruleHits.map(hit => [hit.ruleId, hit.matchedRows]))
  return <section className="archive-filter-stats section-block" aria-label={isOriginal ? '原始差异统计' : '过滤统计'}>
    <div className="section-heading">
      <div><h2>{isOriginal ? '原始差异统计' : '过滤统计'}</h2><p>版本 {filter.filterId} · 完成于 {formatTime(filter.completedAt)}</p></div>
      {!!filter.ruleHits.length && <div className="archive-stat-totals"><span>命中 <strong>{count(filter.hitRowCount)}</strong> 行（去重）</span><span>整行移除 <strong>{count(filter.excludedRowCount)}</strong> 行</span></div>}
    </div>
    {!isOriginal && <RuleWarnings filter={filter} detailed historical={historical} />}
    <div className="archive-stat-grid">
      <div className="table-wrap"><table>
        <thead><tr><th scope="col">差异分类</th><th scope="col">原始</th>{!isOriginal && <><th scope="col">剩余</th><th scope="col">已排除</th></>}</tr></thead>
        <tbody>{archiveCategories(item, names, filter).map(category => <tr key={category.type}>
          <th scope="row">{category.label}</th><td>{count(category.original)}</td>{!isOriginal && <><td>{count(category.remaining)}</td><td>{count(category.original - category.remaining)}</td></>}
        </tr>)}</tbody>
      </table></div>
      {!!filter.rules.length && <div>
        <p className="archive-hits-note">每条规则独立统计，命中行可重叠。</p>
        <div className="table-wrap archive-hits"><table>
          <thead><tr><th scope="col">本版本规则</th><th scope="col">执行状态</th><th scope="col">命中行</th></tr></thead>
          <tbody>{filter.rules.map(rule => <tr key={rule.ruleId}>
            <td><details><summary>{rule.name}<small>{rule.action === 'ROW' ? '排除整行' : `豁免 ${rule.fields.join('、')}`}</small></summary>
              <pre className="mono break-value">{rule.conditionSql}</pre><small>规则版本 {rule.version}</small>
            </details></td>
            <td><RuleStatus rule={rule} count={hits.get(rule.ruleId) ?? 0} historical={historical} /></td>
            <td>{rule.invalidReason ? '—' : count(hits.get(rule.ruleId) ?? 0)}</td>
          </tr>)}</tbody>
        </table></div>
      </div>}
    </div>
    {!!Object.keys(filter.fieldCounts).length && <details className="archive-field-counts">
      <summary>{isOriginal ? '原始差异字段计数' : '剩余字段计数'}</summary>
      <div className="table-wrap"><table>
        <thead><tr><th scope="col">字段</th><th scope="col">差异行</th></tr></thead>
        <tbody>{Object.entries(filter.fieldCounts).map(([field, rows]) => <tr key={field}><th scope="row">{field}</th><td>{count(rows)}</td></tr>)}</tbody>
      </table></div>
    </details>}
  </section>
}

function ArchiveDifferences({ base, item, names, filter, isOriginal, refreshing, refreshArchive }: {
  base: string; item: DailyResult; names: DatabaseLabels; filter?: FilterSummary; isOriginal: boolean; refreshing: boolean; refreshArchive: () => void
}) {
  const [type, setType] = useState<DifferenceCategory>('4')
  const [view, setView] = useState<'remaining' | 'excluded'>('remaining')
  const [patternId, setPatternId] = useState<string>()
  const [request, setRequest] = useState<RecordQueryRequest>()
  const access = { filterId: filter?.filterId, view: filter ? view : undefined }
  const context = useQuery({
    queryKey: ['archive-query-context', item.runId],
    queryFn: ({ signal }) => api<SampleQueryContext>(query(`${base}/query-context`, { version: item.runId }), { signal }),
    retry: false
  })
  const patterns = useQuery({
    queryKey: ['archive-patterns', item.runId, access],
    queryFn: ({ signal }) => api<FieldPattern[]>(query(`${base}/field-patterns`, access), { signal }),
    enabled: type === '4' && view === 'remaining', retry: false
  })
  const { page, afterDiffNo, changePage } = useSamplePagination(
    JSON.stringify([item.runId, access.filterId, access.view, type, patternId]), true)
  const samples = useQuery({
    queryKey: ['archive-differences', item.runId, access, type, patternId, page, afterDiffNo],
    queryFn: ({ signal }) => api<DailySamples>(query(`${base}/differences`, { ...access, type, patternId, page, afterDiffNo, size: 100 }), { signal }),
    enabled: type !== '5', retry: false
  })
  const record = useMutation({
    mutationFn: (selected: RecordQueryRequest) => api<RecordQueryResult>(`${base}/record-query`, {
      method: 'POST', body: JSON.stringify(selected)
    }), gcTime: 0
  })
  const resetPage = () => { changePage(0); setPatternId(undefined) }
  const contextReason = context.isLoading ? '正在读取核对 SQL 来源'
    : context.error?.message ?? (!context.data?.available ? context.data?.unavailableReason || '此归档无法回查当前记录' : undefined)
  const runRecord = (selected: RecordQueryRequest) => { setRequest(selected); record.mutate(selected) }
  const closeRecord = () => { setRequest(undefined); record.reset() }
  const blocked = blockedQueryErrors.has(errorCode(record.error))
  const availablePatterns = patterns.data?.filter(pattern => pattern.patternId !== '__OTHER__') ?? []
  const collapsedPattern = patterns.data?.find(pattern => pattern.patternId === '__OTHER__')
  const selectedPattern = availablePatterns.find(pattern => pattern.patternId === patternId)
  const categories = archiveCategories(item, names, filter)
  const rowCount = (category: typeof categories[number]) => view === 'excluded' ? category.original - category.remaining : category.remaining
  const refreshDifferences = () => {
    refreshArchive()
    void samples.refetch()
    if (type === '4' && view === 'remaining') void patterns.refetch()
  }
  return <>
    <section className="snapshot-sql" aria-label="核对 SQL 来源">
      <h2>核对 SQL 来源</h2>
      {contextReason && <div className="snapshot-sql-status" role={context.isError ? 'alert' : 'status'}>{contextReason}
        {context.isError && <button className="button ghost small" onClick={() => { refreshArchive(); void context.refetch() }}>刷新核对 SQL</button>}
      </div>}
      {(context.data?.originSql || context.data?.destinationSql) && <div className="snapshot-sql-sides">
        {context.data.originSql && <SqlReadOnlyView title={names.origin} kind="核对" sql={context.data.originSql} />}
        {context.data.destinationSql && <SqlReadOnlyView title={names.destination} kind="核对" sql={context.data.destinationSql} />}
      </div>}
    </section>
    {!!filter?.rules.length && !isOriginal && <div className="archive-actions archive-view-toggle" role="group" aria-label="过滤明细范围">
      <button className="button small" aria-pressed={view === 'remaining'} onClick={() => { setView('remaining'); resetPage() }}>剩余差异</button>
      <button className="button small" aria-pressed={view === 'excluded'} onClick={() => { setView('excluded'); resetPage() }}>已排除</button>
    </div>}
    <div className="detail-tabs" role="tablist" aria-label="差异分类">{categories.map(category =>
      <button key={category.type} role="tab" aria-selected={type === category.type} onClick={() => { setType(category.type); resetPage() }}>
        {category.label} <span>{count(rowCount(category))}</span>
      </button>
    )}</div>
    <section className="detail-panel">
      <div className="section-heading"><div><h2>{isOriginal ? '原始差异明细' : view === 'excluded' ? '已排除明细' : '剩余差异明细'}</h2>
        <p>{view === 'excluded' ? '展示被完全移除的行。' : !isOriginal && type === '4' ? '仅展示过滤后仍有差异的字段。' : '过长的字段值或过多字段可能截断展示。'}</p>
      </div></div>
      {type === '4' && view === 'remaining' && <>
        {patterns.isError && <ContentState state="error" title="字段组合读取失败" description={patterns.error.message} />}
        {!!availablePatterns.length && <div className="daily-pattern-picker" role="group" aria-label="差异字段组合">
          <button type="button" className="pattern-switch" aria-pressed={!patternId} onClick={resetPage}><strong>全部字段差异</strong><span>{count(categories[2].remaining)} 行</span></button>
          {availablePatterns.map(pattern => <button className="pattern-switch" key={pattern.patternId} aria-pressed={patternId === pattern.patternId}
            onClick={() => { setPatternId(pattern.patternId); changePage(0) }}><strong>[{pattern.fields.join('、')}]</strong><span>{count(pattern.differentCount)} 行</span></button>)}
          {collapsedPattern && <div className="pattern-switch collapsed-pattern-summary" role="note">其余 {count(collapsedPattern.collapsedPatternCount)} 种组合，共 {count(collapsedPattern.differentCount)} 行。可在全部字段差异中查看。</div>}
        </div>}
      </>}
      {type === '5' && rowCount(categories[3]) === 0 && <ContentState state="empty" title={view === 'excluded' ? '该分类没有被排除的行' : '该分类没有差异'} />}
      {type === '5' && rowCount(categories[3]) > 0 && <DuplicateKeyDetails key={JSON.stringify([item.runId, access.filterId, access.view])} base={base} names={names}
        filterId={access.filterId} view={access.view} decimalFields={context.data?.decimalFields} />}
      {type !== '5' && samples.isLoading && <ContentState state="loading" title="正在读取差异明细" />}
      {type !== '5' && samples.isError && <ContentState state="error" title="差异明细读取失败" description={samples.error.message}
        action={<button className="button ghost small" onClick={refreshDifferences}>刷新存档</button>} />}
      {type !== '5' && samples.isSuccess && !samples.isError && (samples.data.items.length
        ? <DailySampleGrid samples={samples.data} type={type} originName={names.origin} destinationName={names.destination} patternFields={selectedPattern?.fields}
          decimalFields={samples.data.summary.runId === item.runId ? context.data?.decimalFields : undefined}
          queryDisabledReason={contextReason || (samples.data.summary.runId !== item.runId ? '明细版本与归档不一致' : undefined)}
          onQuery={sampleNo => runRecord({ version: item.runId, type, sampleNo, allFields: false, filterId: filter?.filterId })} />
        : <ContentState state="empty" title={view === 'excluded' ? '该分类没有被排除的行' : '该分类没有差异'} />)}
      {type !== '5' && samples.data && !samples.isError && <Pagination page={page} size={samples.data.size} total={samples.data.total} onChange={next => changePage(next, samples.data)} />}
    </section>
    {request && !refreshing && <RecordQueryDialog request={request} names={names} archive isPending={record.isPending} data={blocked ? undefined : record.data}
      error={record.error?.message} blocked={blocked} onClose={closeRecord} onModeChange={runRecord}
      recovery={archiveErrors.has(errorCode(record.error))
        ? { label: '刷新存档', onClick: () => { closeRecord(); refreshDifferences(); void context.refetch() } }
        : record.error && !blocked ? { label: '重试查询', onClick: () => runRecord(request) } : undefined} />}
  </>
}
