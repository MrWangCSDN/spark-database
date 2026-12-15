import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import { api, download, query, RequestError } from '../api/client'
import type { DailyResult, DailyResults, TaskDatabaseContext } from '../api/types'
import { databaseLabels, domainLabel } from '../database/labels'
import { Pagination } from '../components/Pagination'
import { ContentState } from '../components/ContentState'
import { PageHeader } from '../components/PageHeader'
import { RuleWarnings } from '../components/RuleWarnings'
import { currentDifferenceMessage, currentDifferenceSummary, useDailyCurrentDifferences } from './currentDifferences'

const groupKey = (c: TaskDatabaseContext) => JSON.stringify([c.originDatabaseId, c.originDatabaseName, c.destinationDatabaseId, c.destinationDatabaseName])
const reviserLabel = (name: string | null, username: string | null) => {
  const displayName = name?.trim(), account = username?.trim()
  return displayName && account ? `${displayName}(${account})` : displayName || account || '—'
}

function DailyResultRow({ item, date }: { item: DailyResult; date: string }) {
  const full = item.detailLimit === -1
  const deferred = full && item.current?.state === 'DEFERRED'
  const stats = useDailyCurrentDifferences(item.runId, deferred)
  const view = deferred ? stats.data : item.current
  const current = deferred && stats.isError ? undefined : currentDifferenceSummary(view, item.runId)
  const counts = full
    ? [current?.remainingOnlyOriginCount, current?.remainingOnlyDestinationCount, current?.remainingDifferentCount, current ? current.remainingDuplicateCount ?? 0 : undefined]
    : [item.onlyOriginCount, item.onlyDestinationCount, item.differentCount, (item.duplicateOriginCount ?? 0) + (item.duplicateDestinationCount ?? 0)]
  const loading = deferred && stats.isFetching && !current
  const error = deferred && stats.isError ? stats.error.message : undefined
  return <tr><td>{domainLabel(item.configurationModule)}</td><td>{item.configurationName}
    {current && <RuleWarnings filter={current} />}</td>
    <td>{reviserLabel(item.reviserName, item.reviserUsername)}</td><td>{item.sourceTableName || '—'}</td><td>{item.configurationDisplayName || '—'}</td>
    <td className="multiline">{item.configurationScope || '—'}</td><td>{item.originCount.toLocaleString()}</td><td>{item.destinationCount.toLocaleString()}</td>
    {counts.map((count, index) => <td key={index}>{count?.toLocaleString() ?? '—'}</td>)}
    <td><Link className="row-link" to={`/results/${item.bcompIndex}/${date}`}>{full ? '查看明细' : '查看样本'}</Link>
      {full && !current && <small aria-live="polite">
        {loading ? '正在读取差异统计' : error || currentDifferenceMessage({ ...item, current: view })}
      </small>}
      {deferred && !loading && (error || view?.state === 'FAILED') &&
        <button className="text-button" disabled={stats.isFetching} onClick={() => void stats.refetch()}>重试统计</button>}
    </td>
  </tr>
}

export function DailyResultsPage() {
  const [params, setParams] = useSearchParams()
  const today = new Date(), defaultDate = `${today.getFullYear()}${String(today.getMonth()+1).padStart(2,'0')}${String(today.getDate()).padStart(2,'0')}`
  const date = params.get('date') || defaultDate
  const domain = params.get('domain') || '', configurationName = params.get('configurationName') || '', reviser = params.get('reviser') || ''
  const [draft, setDraft] = useState(date), [page, setPage] = useState(0)
  const [draftDomain, setDraftDomain] = useState(domain), [draftName, setDraftName] = useState(configurationName), [draftReviser, setDraftReviser] = useState(reviser)
  const [exporting, setExporting] = useState<'current' | 'original' | null>(null), [exportError, setExportError] = useState<string | null>(null)
  const [includeDuplicateSamples, setIncludeDuplicateSamples] = useState(false)
  const result = useQuery({
    queryKey: ['daily-results', date, domain, configurationName, reviser, page],
    queryFn: ({ signal }) => api<DailyResults>(query('/api/results', { date, domain, configurationName, reviser, page, size: 20, summaryOnly: 'true' }), { signal }),
    refetchInterval: 15000, refetchOnMount: 'always', refetchOnWindowFocus: 'always'
  })
  async function exportReport(mode: 'current' | 'original') {
    if(exporting) return
    setExporting(mode);setExportError(null)
    try { await download(query('/api/results/export', { date, mode, includeDuplicateSamples: includeDuplicateSamples ? 'true' : undefined }), `每日核对结果-${date}.xlsx`) }
    catch(error) { setExportError(error instanceof RequestError?error.message:'导出报表失败') }
    finally { setExporting(null) }
  }
  return <div className="page daily-results-page"><PageHeader eyebrow="DAILY RESULTS" title="每日核对结果"
    description="按核对业务日期查看每个配置最近一次成功结果。全量差异按当前规则统计，明细按配置保存为限额样本或全量差异。"
    actions={<><label className="archive-check-option"><input type="checkbox" className="table-checkbox" checked={includeDuplicateSamples}
        disabled={!!exporting} onChange={event => setIncludeDuplicateSamples(event.target.checked)} />附带重复键样本</label>
      <button className="button primary" disabled={!!exporting} onClick={() => void exportReport('current')}>{exporting === 'current' ? '正在导出…' : '导出报表'}</button>
      <button className="button ghost" disabled={!!exporting} onClick={() => void exportReport('original')}>{exporting === 'original' ? '正在导出…' : '导出原始报表'}</button>
      <Link className="button ghost" to="/batches">查看执行批次</Link></>} />
    {exportError&&<div className="notice error" role="alert">{exportError}</div>}
    <form className="daily-date-form" onSubmit={e => { e.preventDefault(); setPage(0); setParams({ date: draft, ...(draftDomain.trim() && { domain: draftDomain.trim() }), ...(draftName.trim() && { configurationName: draftName.trim() }), ...(draftReviser.trim() && { reviser: draftReviser.trim() }) }) }}><label>核对业务日期<input value={draft} onChange={e => setDraft(e.target.value)} placeholder="yyyyMMdd" pattern="[0-9]{8}" required /></label><label>领域<input value={draftDomain} onChange={e => setDraftDomain(e.target.value)} placeholder="领域名称或代码" /></label><label>表 / 核对对象<input value={draftName} onChange={e => setDraftName(e.target.value)} placeholder="表名关键词" /></label><label>负责人<input value={draftReviser} onChange={e => setDraftReviser(e.target.value)} placeholder="姓名或 username" /></label><button className="button primary">查询结果</button></form>
    {result.isLoading && <ContentState state="loading" title="正在加载每日结果" />}
    {result.isError && <ContentState state="error" title="每日结果读取失败" description={result.error.message} />}
    {result.data && <>
      <div className="section-heading"><div><h2>{date} · 已完成 {result.data.results.total} 个核对对象</h2><p>对象数按核对配置统计，不推测联表 SQL 涉及的实际数据库表数。等待、运行和失败情况请查看执行批次。</p></div></div>
      {result.data.results.total === 0 && <ContentState state="empty" title="该日期尚无成功发布的结果" />}
      {result.data.connections.map(group => {
        const names = databaseLabels(group), items = result.data.results.items.filter(item => groupKey(item) === groupKey(group))
        return <section className="section-block" key={groupKey(group)}><div className="section-heading"><div><h2>{names.origin} / {names.destination}</h2><p>{names.origin}：{group.objectCount} 个核对对象 · {names.destination}：{group.objectCount} 个核对对象</p></div></div>
          {items.length > 0 ? <div className="table-wrap"><table>
            <thead><tr><th>领域</th><th>表 / 核对对象</th><th>负责人</th><th>真实表名</th><th>配置名称</th><th>查询条件</th>
              <th>{names.origin} 核对时总量</th><th>{names.destination} 核对时总量</th>
              <th>仅 {names.origin} 存在</th><th>仅 {names.destination} 存在</th><th>主键相同、字段不同</th><th>比对键重复</th><th></th></tr></thead>
            <tbody>{items.map(item => <DailyResultRow key={item.bcompIndex} item={item} date={date} />)}</tbody>
          </table></div> : <p className="muted">该连接对的核对对象位于其他分页。</p>}
        </section>
      })}
      <Pagination page={page} size={20} total={result.data.results.total} onChange={setPage} />
    </>}
  </div>
}
