import { useEffect, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import { useMutation, useQuery } from '@tanstack/react-query'
import { api, query, RequestError, requestIdentity } from '../api/client'
import type { DifferenceRule, FilterBatchResult, FilterSummary, PageResult } from '../api/types'
import { ContentState } from '../components/ContentState'
import { Pagination } from '../components/Pagination'

type ApplyTarget =
  | { mode: 'single'; runId: string; configurationId: number; onComplete: (result: FilterSummary) => void }
  | { mode: 'batch'; runIds: string[]; onComplete: (result: FilterBatchResult) => void }

const pendingRequests = new Map<string, string>()
const definitiveErrors = new Set([
  'INVALID_FILTER_REQUEST', 'FILTER_REQUEST_CONFLICT', 'ARCHIVE_NOT_FOUND', 'ARCHIVE_EXPIRED',
  'FILTER_RULE_NOT_FOUND', 'FILTER_RULE_NOT_APPLICABLE', 'FILTER_RULE_DISABLED',
  'FILTER_EXPRESSION_INVALID', 'ARCHIVE_CONTEXT_UNAVAILABLE', 'ARCHIVE_ROW_INVALID', 'FILTER_EVALUATION_FAILED',
  'RULE_REQUIRES_FULL_SAMPLES'
])

function isDefinitiveRejection(error: unknown) {
  return error instanceof RequestError && error.status >= 400 && error.status < 500 && definitiveErrors.has(error.code)
}

function reserveRequestId(key: string) {
  let requestId = pendingRequests.get(key)
  // Retain the ID for this tab across reloads. The in-memory map also covers blocked browser storage.
  try { requestId = sessionStorage.getItem(key) ?? requestId } catch { /* Browser storage is unavailable. */ }
  requestId ??= requestIdentity()
  pendingRequests.set(key, requestId)
  try { sessionStorage.setItem(key, requestId) } catch { /* Keep the in-memory ID. */ }
  return requestId
}

function retireRequestId(key: string, requestId: string) {
  if (pendingRequests.get(key) === requestId) pendingRequests.delete(key)
  try {
    if (sessionStorage.getItem(key) === requestId) sessionStorage.removeItem(key)
  } catch { /* Browser storage is unavailable. */ }
}

export function ApplyDifferenceRulesDialog({ target, onClose }: { target: ApplyTarget; onClose: () => void }) {
  const batch = target.mode === 'batch'
  const configurationId = target.mode === 'single' ? target.configurationId : undefined
  const [page, setPage] = useState(0)
  const [selected, setSelected] = useState<string[]>([])
  const dialog = useRef<HTMLDialogElement>(null)
  const rules = useQuery({
    queryKey: ['difference-rules', 'apply', configurationId, page],
    queryFn: ({ signal }) => api<PageResult<DifferenceRule>>(query('/api/difference-rules', { page, size: 20, configurationId }), { signal })
  })
  const apply = useMutation({
    mutationFn: async (selection: string[]) => {
      const ruleIds = [...selection].sort()
      const runIds = target.mode === 'batch' ? [...target.runIds].sort() : [target.runId]
      const key = `bd:difference-filter-request:${JSON.stringify([target.mode, runIds, ruleIds])}`
      const requestId = reserveRequestId(key)
      try {
        if (target.mode === 'batch') {
          const result = await api<FilterBatchResult>('/api/difference-filter-runs/batch', {
            method: 'POST', body: JSON.stringify({ requestId, runIds, ruleIds })
          })
          if (!Array.isArray(result?.items)) throw new Error('未收到完整的批量应用结果')
          retireRequestId(key, requestId)
          target.onComplete(result)
        } else {
          const result = await api<FilterSummary>(`/api/full-archives/${encodeURIComponent(target.runId)}/filters`, {
            method: 'POST', body: JSON.stringify({ requestId, ruleIds })
          })
          if (result?.state !== 'COMPLETE' || !result.filterId || result.archiveRunId !== target.runId) {
            throw new Error('未收到完整的过滤版本')
          }
          retireRequestId(key, requestId)
          target.onComplete(result)
        }
      } catch (error) {
        if (isDefinitiveRejection(error)) retireRequestId(key, requestId)
        throw error
      }
    }
  })
  useEffect(() => {
    const element = dialog.current
    const trigger = document.activeElement
    element?.showModal()
    return () => {
      element?.close()
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
    }
  }, [])

  const available = rules.data?.items.filter(rule => rule.enabled && (configurationId === undefined || rule.configurationIds.includes(configurationId))) ?? []
  const title = batch ? '批量应用差异规则' : '应用差异规则'
  return <dialog ref={dialog} className="record-query-dialog archive-apply-dialog" aria-label={title}
    onCancel={event => { event.preventDefault(); if (!apply.isPending) onClose() }}>
    <div className="record-query-header">
      <div><h2>{title}</h2><p>{target.mode === 'batch' ? `已选 ${target.runIds.length} 次归档。每次运行仅应用绑定到该配置的所选规则。` : '所选规则按原始差异独立求值，生成一个新的过滤版本。'}</p></div>
      <button type="button" className="button ghost small" disabled={apply.isPending} onClick={onClose}>关闭</button>
    </div>
    <div className="record-query-body">
      {rules.isLoading && <ContentState state="loading" title="正在加载规则" />}
      {rules.isError && <ContentState state="error" title="规则读取失败" description={rules.error.message}
        action={<button type="button" className="button ghost small" onClick={() => void rules.refetch()}>重试</button>} />}
      {rules.isSuccess && !available.length && <ContentState state="empty" title="本页没有可用规则"
        action={<Link className="button ghost small" to="/difference-rules" onClick={onClose}>管理差异规则</Link>} />}
      {available.length > 0 && <fieldset className="archive-rule-options" disabled={apply.isPending}>
        <legend className="sr-only">选择要应用的规则</legend>
        {available.map(rule => <label className="archive-check-option" key={rule.ruleId}>
          <input type="checkbox" className="table-checkbox" checked={selected.includes(rule.ruleId)} onChange={event => {
            const checked = event.target.checked
            setSelected(current => checked ? [...current, rule.ruleId] : current.filter(id => id !== rule.ruleId))
            apply.reset()
          }} />
          <span><strong>{rule.name}</strong><small>{rule.action === 'ROW' ? '排除整行' : `豁免字段 ${rule.fields.join('、')}`}</small></span>
        </label>)}
      </fieldset>}
      {rules.data && (page > 0 || rules.data.total > rules.data.size) && <Pagination page={page} size={rules.data.size} total={rules.data.total} onChange={setPage} />}
      {apply.error && (isDefinitiveRejection(apply.error)
        ? <ContentState state="error" title="应用规则失败" description={apply.error.message} />
        : <ContentState state="error" title="应用结果未确认" description="选择相同运行和规则重试时会沿用原请求。" />)}
      <div className="archive-actions archive-dialog-footer">
        <span aria-live="polite">已选 {selected.length} 条规则</span>
        <button type="button" className="button primary" disabled={!selected.length || apply.isPending}
          onClick={() => apply.mutate(selected)}>
          {apply.isPending ? '正在生成…' : batch ? '批量生成过滤版本' : '生成过滤版本'}
        </button>
      </div>
    </div>
  </dialog>
}
