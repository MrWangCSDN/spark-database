import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import { api, query } from '../api/client'
import type { BasicConfiguration, ConfigurationDetail, DifferenceRule, PageResult } from '../api/types'
import { ContentState } from '../components/ContentState'
import { Pagination } from '../components/Pagination'
import { formatTime } from './TasksPage'

const size = 20
export function DifferenceRulesPage() {
  const [params] = useSearchParams()
  const rawId = params.get('configurationId') ?? ''
  const configurationId = /^[1-9]\d*$/.test(rawId) && Number.isSafeInteger(Number(rawId)) ? Number(rawId) : undefined
  return <RulesList key={configurationId ?? 'all'} configurationId={configurationId} />
}

function RulesList({ configurationId }: { configurationId?: number }) {
  const [page, setPage] = useState(0)
  const list = useQuery({
    queryKey: ['difference-rules', 'manage', configurationId, page],
    queryFn: ({ signal }) => api<PageResult<DifferenceRule>>(query('/api/difference-rules', { configurationId, page, size }), { signal })
  })
  const configuration = useQuery({
    queryKey: ['configuration', configurationId],
    queryFn: ({ signal }) => api<ConfigurationDetail>(`/api/configurations/${configurationId}`, { signal }),
    enabled: configurationId !== undefined, retry: false, refetchOnMount: 'always'
  })
  const eligible = useQuery({
    queryKey: ['configurations', 'full-only', 'availability'],
    queryFn: ({ signal }) => api<PageResult<BasicConfiguration>>(query('/api/configurations', { fullOnly: 'true', size: 1 }), { signal }),
    enabled: configurationId === undefined, retry: false, refetchOnMount: 'always'
  })
  const canCreate = configurationId === undefined
    ? !eligible.isError && !!eligible.data?.items.some(item => item.sampleLimit === -1)
    : !configuration.isError && configuration.data?.basic.sampleLimit === -1
  return <div className="page rules-list">
    <div className="page-heading">
      <div><h1>差异规则</h1><p>使用 SQL 布尔条件豁免指定字段或排除整行。规则可绑定多个全量存档配置。</p>
        {configurationId !== undefined && <p>配置 #{configurationId} <Link className="row-link" to="/difference-rules">查看全部规则</Link></p>}</div>
      {canCreate && <Link className="button primary" to="/difference-rules/new">新建规则</Link>}
    </div>
    {list.isLoading && <ContentState state="loading" title="正在加载差异规则" />}
    {list.isError && <ContentState state="error" title="差异规则读取失败" description={list.error.message}
      action={<button className="button ghost small" onClick={() => void list.refetch()}>重试</button>} />}
    {list.data && !list.data.items.length && <ContentState state="empty" title="还没有差异规则" />}
    {!!list.data?.items.length && <div className="table-wrap"><table>
      <thead><tr><th scope="col">规则</th><th scope="col">处理动作</th><th scope="col">绑定配置</th><th scope="col">状态</th><th scope="col">更新时间</th><th scope="col"><span className="sr-only">操作</span></th></tr></thead>
      <tbody>{list.data.items.map(rule => <tr key={rule.ruleId}>
        <td><strong>{rule.name}</strong><small className="rules-sql-preview mono" title={rule.conditionSql}>{rule.conditionSql}</small></td>
        <td>{rule.action === 'FIELD' ? <>豁免字段<small className="break-value">{rule.fields.join('、')}</small></> : '排除整行'}</td>
        <td title={rule.configurationIds.map(id => `#${id}`).join('、')}>{rule.configurationIds.length} 项</td>
        <td>{rule.enabled ? '已启用' : '已停用'}</td><td className="mono">{formatTime(rule.updatedAt)}</td>
        <td><Link className="row-link" to={`/difference-rules/${encodeURIComponent(rule.ruleId)}`}>编辑</Link></td>
      </tr>)}</tbody>
    </table></div>}
    {list.data && (page > 0 || list.data.total > size) && <Pagination page={page} size={size} total={list.data.total} onChange={setPage} />}
  </div>
}
