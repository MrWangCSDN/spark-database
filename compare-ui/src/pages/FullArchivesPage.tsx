import { useState } from 'react'
import { Link } from 'react-router-dom'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { api, query } from '../api/client'
import type { DailyResult, FilterBatchResult, PageResult } from '../api/types'
import { ContentState } from '../components/ContentState'
import { FilterBar } from '../components/FilterBar'
import { Pagination } from '../components/Pagination'
import { RuleWarnings } from '../components/RuleWarnings'
import { databaseLabels } from '../database/labels'
import { ApplyDifferenceRulesDialog } from './ApplyDifferenceRulesDialog'
import { formatTime } from './TasksPage'
import { currentDifferenceMessage, currentDifferenceSummary } from './currentDifferences'

const size = 20
const batchStatus = { COMPLETE: '成功', SKIPPED: '跳过', FAILED: '失败' }

export function FullArchivesPage() {
  const [page, setPage] = useState(0)
  const [draft, setDraft] = useState({ configurationId: '', date: '' })
  const [filters, setFilters] = useState(draft)
  const [selected, setSelected] = useState<Record<string, string>>({})
  const [applying, setApplying] = useState(false)
  const [outcome, setOutcome] = useState<{ result: FilterBatchResult; names: Record<string, string> }>()
  const client = useQueryClient()
  const list = useQuery({
    queryKey: ['full-archives', filters, page],
    queryFn: ({ signal }) => api<PageResult<DailyResult>>(query('/api/full-archives', { ...filters, page, size }), { signal }),
    refetchInterval: 15000, refetchOnMount: 'always', refetchOnWindowFocus: 'always'
  })
  const selectedIds = Object.keys(selected)
  return <div className="page archive-list">
    <div className="page-heading"><div><h1>全量存档</h1><p>按发布时间保留今天和前 6 个自然日内的每次全量运行。差异按当前规则统计。</p></div></div>
    <FilterBar label="存档筛选" onSubmit={event => { event.preventDefault(); setFilters(draft); setPage(0) }}
      onReset={() => { const empty = { configurationId: '', date: '' }; setDraft(empty); setFilters(empty); setPage(0) }}>
      <label>配置编号<input value={draft.configurationId} inputMode="numeric" pattern="[1-9][0-9]*" onChange={event => setDraft({ ...draft, configurationId: event.target.value })} /></label>
      <label>核对日期<input value={draft.date} inputMode="numeric" pattern="[0-9]{8}" maxLength={8} placeholder="YYYYMMDD" onChange={event => setDraft({ ...draft, date: event.target.value })} /></label>
    </FilterBar>
    <div className="selection-toolbar">
      <span>跨页已选 <strong>{selectedIds.length}</strong> 次运行</span>
      <button className="text-button" disabled={!selectedIds.length} onClick={() => setSelected({})}>清空选择</button>
      <button className="button primary small" disabled={!selectedIds.length} onClick={() => { setOutcome(undefined); setApplying(true) }}>批量应用规则</button>
    </div>
    {list.isLoading && <ContentState state="loading" title="正在加载全量存档" />}
    {list.isError && <ContentState state="error" title="全量存档加载失败" description={list.error.message}
      action={<button className="button ghost small" onClick={() => void list.refetch()}>重试</button>} />}
    {list.data && !list.data.items.length && <ContentState state="empty" title="没有可查看的全量存档" description="请调整筛选条件或在核对配置中启用全量保存。" />}
    {!!list.data?.items.length && <div className="table-wrap"><table><thead><tr>
      <th scope="col"><span className="sr-only">选择运行</span></th><th scope="col">核对配置</th><th scope="col">日期 / 批次</th>
      <th scope="col">数据库</th><th scope="col">当前差异</th><th scope="col">发布时间</th><th scope="col"><span className="sr-only">操作</span></th>
    </tr></thead><tbody>{list.data.items.map(item => {
      const label = item.configurationDisplayName || item.configurationName
      const names = databaseLabels(item)
      const current = list.isError ? undefined : currentDifferenceSummary(item.current, item.runId)
      const differenceCount = list.isFetching ? undefined : current && current.remainingOnlyOriginCount + current.remainingOnlyDestinationCount + current.remainingDifferentCount + (current.remainingDuplicateCount ?? 0)
      const selectedRun = Object.hasOwn(selected, item.runId)
      return <tr key={item.runId}>
        <td><input className="table-checkbox" type="checkbox" checked={selectedRun} disabled={!item.current?.ignoreSqlAllowed && !selectedRun}
          aria-label={`选择 ${label} ${item.taskBatch} ${item.runId}`} onChange={event => {
            const checked = event.target.checked
            setSelected(current => {
              const next = { ...current }
              if (checked) next[item.runId] = `${label} · ${item.taskBatch} · ${item.runId.slice(-8)}`
              else delete next[item.runId]
              return next
            })
          }} /></td>
        <td><strong>{label}</strong><small>#{item.bcompIndex} · {item.sourceTableName || item.configurationName}</small></td>
        <td>{item.resultDate}<small>批次 {item.taskBatch} · {item.timeNode}</small><small className="mono" title={item.runId}>运行 {item.runId.slice(-8)}</small></td>
        <td>{names.origin} → {names.destination}</td>
        <td>{differenceCount === undefined ? (list.isFetching ? '正在读取差异' : currentDifferenceMessage(item)) : `${differenceCount.toLocaleString()} 行`}
          {current && <RuleWarnings filter={current} />}</td>
        <td className="mono">{formatTime(item.publishedAt)}</td>
        <td><Link className="row-link" to={`/full-archives/${encodeURIComponent(item.runId)}`}>查看存档</Link></td>
      </tr>
    })}</tbody></table></div>}
    {list.data && (page > 0 || list.data.total > size) && <Pagination page={page} size={size} total={list.data.total} onChange={setPage} />}
    {outcome && <section className="archive-outcome section-block" aria-label="批量应用结果">
      <div className="section-heading"><div><h2>批量应用结果</h2><p aria-live="polite">成功 {outcome.result.completedCount} 项 · 跳过 {outcome.result.skippedCount} 项 · 失败 {outcome.result.failedCount} 项</p></div></div>
      <div className="table-wrap"><table><thead><tr><th scope="col">运行</th><th scope="col">状态</th><th scope="col">结果</th></tr></thead><tbody>
        {outcome.result.items.map(item => <tr key={item.runId}><td>{outcome.names[item.runId] ?? item.runId}</td><td>{batchStatus[item.status]}</td>
          <td>{item.filterId
            ? <><Link className="row-link" to={query(`/full-archives/${encodeURIComponent(item.runId)}`, { filterId: item.filterId })}>查看版本</Link>
              {item.message && <small>{item.message}</small>}</>
            : item.message || item.errorCode || '—'}</td></tr>)}
      </tbody></table></div>
    </section>}
    {applying && <ApplyDifferenceRulesDialog target={{ mode: 'batch', runIds: selectedIds.sort(), onComplete: result => {
      setOutcome({ result, names: selected })
      setApplying(false)
      for (const item of result.items) if (item.status === 'COMPLETE') void client.invalidateQueries({ queryKey: ['archive-filters', item.runId] })
    } }} onClose={() => setApplying(false)} />}
  </div>
}
