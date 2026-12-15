import { useEffect, useRef, useState } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api, query, RequestError } from '../api/client'
import type { DailyResult, DailySamples, FieldPattern, RecordQueryRequest, RecordQueryResult, DifferenceCategory, SampleQueryContext } from '../api/types'
import { databaseLabels } from '../database/labels'
import { Pagination } from '../components/Pagination'
import { ContentState } from '../components/ContentState'
import { SqlReadOnlyView } from '../components/SqlReadOnlyView'
import { RuleWarnings } from '../components/RuleWarnings'
import { formatTime } from './TasksPage'
import { DuplicateKeyDetails } from './DuplicateKeyDetails'
import { useSamplePagination } from './useSamplePagination'
import { DailySampleGrid } from './DailySampleGrid'
import { RecordQueryDialog } from './RecordQueryDialog'
import { currentDifferenceMessage, currentDifferenceSummary, loadOriginalDifferences, useDailyCurrentDifferences } from './currentDifferences'

const unavailableContext = '历史结果缺少回查快照，重新核对后可用。'
const refreshableRecordErrors = new Set(['RESULT_REPLACED', 'RESULT_CHANGED', 'RESULT_EXPIRED', 'SAMPLE_NOT_FOUND', 'FILTER_NOT_FOUND'])
const blockedRecordErrors = new Set([...refreshableRecordErrors, 'QUERY_CONTEXT_CHANGED', 'KEY_LOOKUP_UNAVAILABLE'])

export function DailyResultDetailPage() {
  const client = useQueryClient()
  const parts = useLocation().pathname.split('/'), identity = parts.slice(2, 4).map(p => encodeURIComponent(decodeURIComponent(p))).join('/')
  const [params, setParams] = useSearchParams(), [type, setType] = useState<DifferenceCategory>('3')
  const [patternId, setPatternId] = useState<string | null>(null)
  const [activeRecord, setActiveRecord] = useState<{ identity: string; request: RecordQueryRequest } | null>(null)
  const [refreshingRecordData, setRefreshingRecordData] = useState(false)
  const [expiredRun, setExpiredRun] = useState<string | null>(null)
  const recordAbort = useRef<AbortController | null>(null)
  const result = useQuery({
    queryKey: ['daily-result', identity],
    queryFn: ({ signal }) => api<DailyResult>(`/api/results/${identity}?summaryOnly=true`, { signal }),
    refetchInterval: 15000, refetchOnMount: 'always', refetchOnWindowFocus: 'always'
  })
  const version = result.data?.runId
  const fullDetails = result.data?.detailLimit === -1
  const ordinaryExpired = !fullDetails && (result.data?.detailsExpired === '1' || !!version && expiredRun === `${identity}/${version}`)
  const originalMode = fullDetails && params.get('mode') === 'original'
  const headerView = result.data?.current
  const deferred = fullDetails && headerView?.state === 'DEFERRED'
  const headerExpired = fullDetails && (result.data?.detailsExpired === '1' || headerView?.errorCode === 'ARCHIVE_EXPIRED')
  const headerMissing = fullDetails && headerView?.errorCode === 'ARCHIVE_NOT_FOUND'
  const current = useDailyCurrentDifferences(version, deferred && !originalMode && !headerExpired && !headerMissing)
  const original = useQuery({
    queryKey: ['archive-original', version],
    queryFn: ({ signal }) => loadOriginalDifferences(version!, signal),
    enabled: !!version && originalMode && !headerExpired && !headerMissing && !!headerView && headerView.state !== 'UNSUPPORTED',
    retry: false
  })
  const view = originalMode ? original.data : deferred ? current.data : headerView
  const viewError = originalMode ? original.error : deferred ? current.error : null
  const archiveExpired = headerExpired || view?.errorCode === 'ARCHIVE_EXPIRED' || viewError instanceof RequestError && viewError.status === 410
  const archiveMissing = headerMissing || view?.errorCode === 'ARCHIVE_NOT_FOUND' || viewError instanceof RequestError && viewError.status === 404
  const archiveUnavailable = archiveExpired || archiveMissing
  const viewLoading = fullDetails && (originalMode ? original.isLoading : deferred && current.isLoading)
  const selectedFilter = !archiveUnavailable && !viewError && version ? currentDifferenceSummary(view, version) : undefined
  const filterId = selectedFilter?.filterId
  const historicalOriginal = originalMode && !archiveUnavailable && !viewError && (!headerView || headerView.state === 'UNSUPPORTED' || original.data?.state === 'UNSUPPORTED')
  const canShowDifferences = !fullDetails || !archiveUnavailable && !viewLoading && (!!selectedFilter || historicalOriginal)
  const context = useQuery({
    queryKey: ['daily-query-context', identity, version],
    queryFn: ({ signal }) => api<SampleQueryContext>(query(`/api/results/${identity}/query-context`, { version }), { signal }),
    enabled: !!version,
    retry: false,
    staleTime: Infinity
  })
  const record = useMutation({
    mutationFn: ({ identity: requestedIdentity, request }: { identity: string; request: RecordQueryRequest }) => {
      recordAbort.current?.abort()
      const controller = new AbortController()
      recordAbort.current = controller
      return api<RecordQueryResult>(`/api/results/${requestedIdentity}/record-query`, {
        method: 'POST', body: JSON.stringify(request), signal: controller.signal
      })
    },
    gcTime: 0
  })
  const archiveConfirmed = !!version && headerView?.runId === version && (deferred || headerView.state === 'READY' || !!headerView.tableName)
  const patterns = useQuery({
    queryKey: ['daily-field-patterns', identity, version, filterId],
    queryFn: ({ signal }) => api<FieldPattern[]>(query(`/api/results/${identity}/field-patterns`, { version, filterId }), { signal }),
    enabled: !!version && !ordinaryExpired && canShowDifferences && type === '4', refetchInterval: fullDetails ? false : 15000
  })
  const selectablePatterns = patterns.data?.filter(pattern => pattern.patternId !== '__OTHER__') ?? []
  const collapsedPattern = patterns.data?.find(pattern => pattern.patternId === '__OTHER__')
  const selectedPattern = type === '4' ? selectablePatterns.find(pattern => pattern.patternId === (patternId ?? (fullDetails ? undefined : selectablePatterns[0]?.patternId))) : undefined
  const legacyFields = !fullDetails && type === '4' && patterns.isSuccess && patterns.data.length === 0 && !!result.data?.differentCount
  const showSamples = type !== '5' && !ordinaryExpired && canShowDifferences && (fullDetails || type !== '4' || legacyFields || !!selectedPattern)
  const revision = view?.revision
  const { page, afterDiffNo, changePage } = useSamplePagination(
    JSON.stringify([identity, version, fullDetails, originalMode, revision, filterId, type, selectedPattern?.patternId]), fullDetails)
  const samples = useQuery({
    queryKey: ['daily-samples', identity, version, filterId, type, selectedPattern?.patternId, page, afterDiffNo],
    queryFn: ({ signal }) => api<DailySamples>(query(`/api/results/${identity}/differences`, { type, patternId: selectedPattern?.patternId, version, filterId, page, afterDiffNo, size: 100 }), { signal }),
    enabled: !!version && showSamples, refetchInterval: fullDetails ? false : 15000
  })
  useEffect(() => { setPatternId(null) }, [version, revision, originalMode, type])
  const resetRecord = record.reset
  useEffect(() => {
    const expiredLookup = record.error instanceof RequestError && record.error.code === 'RESULT_EXPIRED'
      && record.variables?.identity === identity && record.variables.request.version === version
    if (!fullDetails && version && (result.data?.detailsExpired === '1' || samples.data?.summary.runId === version && samples.data.summary.detailsExpired === '1' || expiredLookup)) {
      setExpiredRun(`${identity}/${version}`)
      if (result.data?.detailsExpired !== '1') {
        void client.cancelQueries({ queryKey: ['daily-result', identity], exact: true }).then(() => {
          client.setQueryData<DailyResult>(['daily-result', identity], cached => cached?.runId === version
            ? { ...cached, detailsExpired: '1', originSamples: 0, destinationSamples: 0, differentSamples: 0, duplicateSamples: 0 } : cached)
        })
      }
    }
  }, [fullDetails, identity, version, result.data?.detailsExpired, samples.data?.summary, record.error, record.variables, client])
  useEffect(() => {
    if (archiveUnavailable || ordinaryExpired) {
      recordAbort.current?.abort()
      setActiveRecord(null)
      resetRecord()
      void client.cancelQueries({ queryKey: ['daily-samples', identity, version] })
      void client.cancelQueries({ queryKey: ['daily-field-patterns', identity, version] })
    }
  }, [archiveUnavailable, ordinaryExpired, resetRecord, client, identity, version])
  useEffect(() => () => { recordAbort.current?.abort() }, [identity, version])
  const header = samples.data?.summary.runId === result.data?.runId && samples.data?.summary.detailsExpired === '1' ? samples.data.summary : result.data
  const item = ordinaryExpired && header ? { ...header, detailsExpired: '1', originSamples: 0, destinationSamples: 0, differentSamples: 0, duplicateSamples: 0 } : header
  if (result.isLoading) return <div className="page daily-result-page"><ContentState state="loading" title="正在加载核对结果" /></div>
  if (!item || result.isError) return <div className="page daily-result-page"><Link to="/results">返回每日结果</Link><ContentState state="error" title="暂无可展示的每日结果" description={result.error?.message} /></div>
  const names = databaseLabels(item)
  const counts = selectedFilter
    ? { onlyOrigin: selectedFilter.remainingOnlyOriginCount, onlyDestination: selectedFilter.remainingOnlyDestinationCount, different: selectedFilter.remainingDifferentCount }
    : { onlyOrigin: item.onlyOriginCount, onlyDestination: item.onlyDestinationCount, different: item.differentCount }
  const duplicate = selectedFilter ? selectedFilter.remainingDuplicateCount ?? 0 : (item.duplicateOriginCount ?? 0) + (item.duplicateDestinationCount ?? 0)
  const total = type === '5' ? duplicate : type === '3' ? counts.onlyOrigin : type === '2' ? counts.onlyDestination : counts.different
  const saved = type === '5' ? item.duplicateSamples ?? 0 : type === '3' ? item.originSamples : type === '2' ? item.destinationSamples : item.differentSamples
  const replaced = params.has('sourceBatch') && (params.get('sourceBatch') !== item.taskBatch || params.get('sourceDate') !== item.taskBusiDate)
  const detailDescription = fullDetails
    ? item.detailsExpired === '1' ? '明细已按保留期限清理，汇总保留。'
      : total === saved ? '已保存全部差异明细。' : '已保存明细与实际差异数量不一致，请核查执行结果。'
    : item.detailsExpired === '1' ? '完整差异数量仍保留。'
      : total > saved ? '其余明细未保存，汇总已包含全部差异。' : '计数来自全量核对。'
  const emptyDescription = total === 0 ? '该类别没有差异。' : fullDetails
    ? '请核查明细是否已按保留期限清理。' : '请以全量差异数量为准；样本可能未启用或已清理。'
  const collapsedDetailDescription = fullDetails
    ? item.detailsExpired === '1' ? '；明细已按保留期限清理。' : '；请在“全部字段差异”中查看明细。'
    : '，未保存样本'
  const contextReason = ordinaryExpired ? '此结果的差异样本已过期'
    : context.isLoading ? '正在读取核对 SQL 来源'
    : context.error instanceof RequestError && context.error.status === 404 ? unavailableContext
    : context.isError ? context.error.message
    : !context.data?.available ? context.data?.unavailableReason || unavailableContext : undefined
  const queryDisabledReason = refreshingRecordData ? '正在刷新结果'
    : contextReason || (samples.data?.summary.runId !== item.runId ? '样本版本已更新，请刷新结果' : undefined)
  const request = activeRecord?.identity === identity ? activeRecord.request : undefined
  const resultReplaced = !!request && request.version !== item.runId
  const obsoleteRequest = !!request && (resultReplaced || request.filterId !== filterId || !viewLoading && !canShowDifferences)
  const expiredRequest = !!request && item.detailsExpired === '1'
  const errorCode = record.error instanceof RequestError ? record.error.code : ''
  const blockedRequest = obsoleteRequest || expiredRequest || blockedRecordErrors.has(errorCode)
  const recordError = resultReplaced ? '当天结果已更新，请刷新后查看。'
    : expiredRequest ? '差异明细已过期，请刷新结果。'
    : obsoleteRequest ? '差异口径已更新，请刷新后查看。' : record.error?.message

  function runRecord(request: RecordQueryRequest) {
    setActiveRecord({ identity, request })
    record.mutate({ identity, request })
  }

  function closeRecord() {
    recordAbort.current?.abort()
    setActiveRecord(null)
    record.reset()
  }

  async function refreshRecordData(refreshStatistics = false) {
    setRefreshingRecordData(true)
    try {
      const latest = await result.refetch()
      if (!latest.isError && latest.data?.runId === version) {
        await context.refetch()
        if (refreshStatistics && latest.data?.current?.state === 'DEFERRED') {
          await (originalMode ? original.refetch() : current.refetch())
        }
        if (!fullDetails) await samples.refetch()
      }
    } finally {
      setRefreshingRecordData(false)
    }
  }

  const tabs: Array<{ value: DifferenceCategory; label: string; count: number }> = [
    { value: '3', label: `仅 ${names.origin} 存在`, count: counts.onlyOrigin },
    { value: '2', label: `仅 ${names.destination} 存在`, count: counts.onlyDestination },
    { value: '4', label: '主键相同、字段不同', count: counts.different },
    { value: '5', label: '比对键重复', count: duplicate }
  ]
  const changeMode = (mode: string) => {
    const next = new URLSearchParams(params)
    if (mode === 'original') next.set('mode', mode)
    else next.delete('mode')
    setParams(next)
    closeRecord()
  }
  return <div className="page daily-result-page"><Link className="back-link" to={`/results?date=${item.resultDate}`}>← 返回每日结果</Link>
    <div className="page-heading compact"><div><span className="eyebrow">DAILY RESULT</span><h1>{item.configurationDisplayName || item.configurationName}</h1><p>核对日期 {item.resultDate} · 最近成功批次 {item.taskBatch} · 完成于 {formatTime(item.publishedAt)}</p>
    </div>{fullDetails && !archiveUnavailable && archiveConfirmed && <Link className="button ghost" to={`/full-archives/${encodeURIComponent(item.runId)}`}>查看该次全量存档</Link>}</div>
    {(item.sourceTableName || item.configurationDisplayName || item.configurationScope) && <section className="facts" aria-label="配置快照"><div><span>固定配置标识</span><strong>{item.configurationName}</strong></div><div><span>真实表名</span><strong>{item.sourceTableName || item.configurationName}</strong></div></section>}
    <section className="snapshot-sql" aria-label="核对 SQL 来源" key={version}>
      <h2>核对 SQL 来源</h2>
      {contextReason && <div className="snapshot-sql-status" role={context.isError ? 'alert' : 'status'}>
        <span>{contextReason}</span>
        {context.isError && !(context.error instanceof RequestError && context.error.status === 404) &&
          <button type="button" className="button ghost small" disabled={refreshingRecordData} onClick={() => void refreshRecordData()}>刷新核对 SQL</button>}
      </div>}
      {(context.data?.originSql || context.data?.destinationSql) && <div className="snapshot-sql-sides">
        {context.data.originSql && <SqlReadOnlyView title={names.origin} kind="核对" sql={context.data.originSql} />}
        {context.data.destinationSql && <SqlReadOnlyView title={names.destination} kind="核对" sql={context.data.destinationSql} />}
      </div>}
    </section>
    {replaced && <div className="notice" role="status">原任务的明细已被同一核对日期后续成功执行替换，当前展示当天最新成功结果。</div>}
    <section className="facts"><div><span>{names.origin} 核对时总量</span><strong>{item.originCount.toLocaleString()}</strong></div><div><span>{names.destination} 核对时总量</span><strong>{item.destinationCount.toLocaleString()}</strong></div><div><span>核对时一致行数</span><strong>{item.matchedCount.toLocaleString()}</strong></div><div><span>{fullDetails ? '明细保存方式' : '每组样本上限'}</span><strong>{fullDetails ? '全量' : `${item.detailLimit.toLocaleString()} 条`}</strong></div></section>
    {fullDetails && <div className="archive-version-controls"><label>差异口径<select value={originalMode ? 'original' : 'current'} onChange={event => changeMode(event.target.value)}>
      <option value="current">当前规则</option><option value="original">未忽略原始差异</option>
    </select></label>{historicalOriginal && <span>历史原始统计</span>}
      {!originalMode && canShowDifferences && view?.message && <span>{view.message}</span>}
    </div>}
    {!originalMode && selectedFilter && <RuleWarnings filter={selectedFilter} detailed />}
    {archiveUnavailable && <ContentState state="empty" title={archiveExpired ? '全量归档已过期' : '全量归档已清理或不存在'}
      description={viewError?.message || (headerExpired || headerMissing ? headerView?.message : view?.message) || (archiveExpired ? '明细已按保留期限清理，全量汇总仍保留。' : '该次归档明细无法读取，仍可查看核对时汇总。')} />}
    {archiveUnavailable && originalMode && <section className="facts" aria-label="历史原始差异汇总">
      <div><span>核对时仅 {names.origin} 存在</span><strong>{item.onlyOriginCount.toLocaleString()}</strong></div>
      <div><span>核对时仅 {names.destination} 存在</span><strong>{item.onlyDestinationCount.toLocaleString()}</strong></div>
      <div><span>核对时主键相同、字段不同</span><strong>{item.differentCount.toLocaleString()}</strong></div>
      <div><span>核对时比对键重复</span><strong>{((item.duplicateOriginCount ?? 0) + (item.duplicateDestinationCount ?? 0)).toLocaleString()}</strong></div>
    </section>}
    {fullDetails && !archiveUnavailable && !canShowDifferences && (viewLoading ? <ContentState state="loading" title="正在读取差异统计" />
      : <ContentState state={view?.state === 'UNSUPPORTED' ? 'empty' : 'error'} title={originalMode ? '原始差异读取失败' : '当前差异统计不可用'}
        description={viewError?.message || view?.message || (originalMode ? undefined : currentDifferenceMessage(item))}
        action={view?.state !== 'UNSUPPORTED' && <button className="button ghost" onClick={() => void (originalMode ? original.refetch() : deferred ? current.refetch() : result.refetch())}>刷新结果</button>} />)}
    {canShowDifferences && <><div className="detail-tabs" role="tablist" aria-label="差异分类">{tabs.map(tab => <button key={tab.value} role="tab" aria-selected={type === tab.value} onClick={() => { setType(tab.value); changePage(0); setPatternId(null) }}>{tab.label} <span>{tab.count.toLocaleString()}</span></button>)}</div>
    <section className="detail-panel"><div className="section-heading"><div><h2>{fullDetails ? '差异明细' : type === '4' && !legacyFields ? '字段差异组合' : '差异样本'}</h2>
      {selectedFilter ? <p>{originalMode ? '原始差异' : '剩余差异'} {total.toLocaleString()} 行</p>
        : <p>实际差异 {total.toLocaleString()} {type === '4' ? '行' : '条'} · 已保存明细 {saved.toLocaleString()} 条。{detailDescription}</p>}
      {fullDetails && <p>全量保存差异行；过长字段值或过多字段仍可能截断展示，具体行标记“展示已截断”。</p>}</div></div>
      {item.detailsExpired === '1' && <div className="notice" role="status">{fullDetails ? '明细' : '样本'}已按保留期限清理，全量汇总仍保留。</div>}
      {type === '5' && (ordinaryExpired || total === 0 || !fullDetails && saved === 0)
        && <ContentState state="empty" title={ordinaryExpired ? '重复键样本已过期' : total === 0 ? '该分类没有差异' : '没有已保存的重复键样本'} />}
      {type === '5' && !ordinaryExpired && total > 0 && (fullDetails || saved > 0) && <DuplicateKeyDetails key={JSON.stringify([identity, item.runId, filterId])} base={`/api/results/${identity}`}
        names={names} version={item.runId} filterId={filterId} decimalFields={context.data?.decimalFields} />}
      {type === '4' && patterns.isLoading && <ContentState state="loading" title="正在读取字段组合" />}
      {type === '4' && patterns.isError && <ContentState state="error" title="字段组合读取失败" description={patterns.error.message} action={<button className="button ghost" onClick={() => { void result.refetch(); void patterns.refetch() }}>刷新结果</button>} />}
      {type === '4' && legacyFields && <div className="notice" role="status">此结果没有字段组合汇总，请重新执行核对以查看各组合的精确数量。下方仍可查看旧版差异样本。</div>}
      {type === '4' && (fullDetails || !!patterns.data?.length) && <div className="daily-pattern-picker" role="group" aria-label="差异字段组合">
        {fullDetails && <button type="button" className="pattern-switch" aria-pressed={!patternId} onClick={() => { setPatternId(null); changePage(0) }}><strong>全部字段差异</strong><span>{counts.different.toLocaleString()} 行</span>{!selectedFilter && <small>已存明细 <span>{item.differentSamples.toLocaleString()} 条</span></small>}</button>}
        {selectablePatterns.map(pattern => <button key={pattern.patternId} type="button" className="pattern-switch" disabled={ordinaryExpired} aria-pressed={selectedPattern?.patternId === pattern.patternId} onClick={() => { setPatternId(pattern.patternId); changePage(0) }}><strong>[{pattern.fields.join('、')}]</strong><span>{pattern.differentCount.toLocaleString()} 行</span><small>{fullDetails ? '已存明细' : '已存样本'} <span>{(ordinaryExpired ? 0 : pattern.sampleCount).toLocaleString()} 条</span></small></button>)}
        {collapsedPattern && <div className="pattern-switch collapsed-pattern-summary" role="note">其余 {collapsedPattern.collapsedPatternCount.toLocaleString()} 种组合，共 {collapsedPattern.differentCount.toLocaleString()} 条差异{collapsedDetailDescription}</div>}
      </div>}
      {showSamples && samples.isLoading && <ContentState state="loading" title={fullDetails ? '正在读取明细' : '正在读取样本'} />}
      {showSamples && samples.isError && <ContentState state="error" title={fullDetails ? '明细读取失败' : '样本读取失败'} description={samples.error.message} action={<button className="button ghost" onClick={() => { void result.refetch(); void samples.refetch() }}>刷新结果</button>} />}
      {showSamples && samples.data && !samples.data.items.length && <ContentState state="empty" title={fullDetails ? '没有已保存的明细' : '没有已保存的样本'} description={emptyDescription} />}
      {showSamples && item.detailsExpired !== '1' && !!samples.data?.items.length && <DailySampleGrid samples={samples.data} type={type} originName={names.origin} destinationName={names.destination} patternFields={selectedPattern?.fields}
        decimalFields={samples.data.summary.runId === item.runId ? context.data?.decimalFields : undefined}
        queryDisabledReason={queryDisabledReason} onQuery={sampleNo => runRecord({ version: item.runId, type, sampleNo, allFields: false, filterId })} />}
      {showSamples && item.detailsExpired !== '1' && samples.data && <Pagination page={page} size={100} total={samples.data.total} onChange={next => changePage(next, samples.data)} />}
    </section></>}
    {request && item.detailsExpired !== '1' && !archiveUnavailable && !viewLoading && <RecordQueryDialog request={request} names={names} data={blockedRequest ? undefined : record.data}
      error={recordError} blocked={blockedRequest} isPending={!blockedRequest && record.isPending} onClose={closeRecord}
      onModeChange={runRecord}
      recovery={obsoleteRequest || expiredRequest || refreshableRecordErrors.has(errorCode)
        ? { label: '刷新结果', onClick: () => { closeRecord(); void refreshRecordData(true) } }
        : recordError && !blockedRequest ? { label: '重试查询', onClick: () => runRecord(request) } : undefined} />}
  </div>
}
