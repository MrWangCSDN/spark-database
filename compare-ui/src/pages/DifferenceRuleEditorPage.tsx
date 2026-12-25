import { useMemo, useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api, query, RequestError } from '../api/client'
import type { BasicConfiguration, ConfigurationDetail, DifferenceRule, DifferenceRuleAction, DifferenceRuleCommand, PageResult } from '../api/types'
import { ContentState } from '../components/ContentState'
import { Pagination } from '../components/Pagination'
import { refreshCurrentDifferences } from './currentDifferences'

const blank: DifferenceRuleCommand = { name: '', conditionSql: '', action: 'FIELD', fields: [], enabled: true, configurationIds: [] }
const pageSize = 20
const conditionLimit = 65_536
const formatCount = new Intl.NumberFormat('zh-CN')

function isPositiveSafeInteger(id: number) {
  return Number.isSafeInteger(id) && id > 0
}

export function DifferenceRuleEditorPage() {
  const { ruleId } = useParams()
  const [reloadCount, setReloadCount] = useState(0)
  const detail = useQuery({
    queryKey: ['difference-rules', 'rule', ruleId],
    queryFn: ({ signal }) => api<DifferenceRule>(`/api/difference-rules/${encodeURIComponent(ruleId!)}`, { signal }),
    enabled: !!ruleId, retry: false, refetchOnMount: 'always', refetchOnReconnect: false
  })
  if (ruleId && (!detail.isFetchedAfterMount || !detail.data || detail.isError)) return <div className="page">
    <Link className="back-link" to="/difference-rules">← 返回差异规则</Link>
    {detail.isError ? <ContentState state="error" title="规则读取失败" description={detail.error.message}
      action={<button className="button ghost small" onClick={() => void detail.refetch()}>重试</button>} />
      : <ContentState state="loading" title="正在读取差异规则" />}
  </div>
  return <RuleEditor key={`${ruleId ?? 'new'}-${reloadCount}`} loaded={ruleId ? detail.data : undefined}
    reloading={detail.isFetching && !!ruleId}
    reload={async () => {
      const result = await detail.refetch()
      if (result.isSuccess) setReloadCount(count => count + 1)
    }} />
}

function RuleEditor({ loaded, reload, reloading }: { loaded?: DifferenceRule; reload: () => Promise<void>; reloading: boolean }) {
  // Keep the write version tied to the snapshot that seeded the editable fields.
  const [initial] = useState(loaded)
  const [model, setModel] = useState<DifferenceRuleCommand>(initial ?? blank)
  const [localError, setLocalError] = useState('')
  const [confirmDelete, setConfirmDelete] = useState(false)
  const client = useQueryClient()
  const navigate = useNavigate()
  const firstConfigId = model.configurationIds.find(isPositiveSafeInteger)
  const firstConfig = useQuery({
    queryKey: ['configuration', firstConfigId],
    queryFn: ({ signal }) => api<ConfigurationDetail>(`/api/configurations/${firstConfigId}`, { signal }),
    enabled: firstConfigId !== undefined && model.action === 'FIELD', retry: false
  })
  const fieldOptions = useMemo(() => [...new Set([...model.fields, ...(firstConfig.data?.fields.map(field => field.name) ?? [])])].sort(),
    [firstConfig.data, model.fields])
  const base = initial ? `/api/difference-rules/${encodeURIComponent(initial.ruleId)}` : '/api/difference-rules'
  const finish = () => {
    void client.invalidateQueries({ queryKey: ['difference-rules'] })
    void refreshCurrentDifferences(client)
    navigate('/difference-rules')
  }
  const validate = useMutation({
    mutationFn: (body: DifferenceRuleCommand & { version?: number }) => api<{ valid: true; referencedFields: string[] }>('/api/difference-rules/validate', {
      method: 'POST', body: JSON.stringify(body)
    })
  })
  const save = useMutation({
    mutationFn: (body: DifferenceRuleCommand & { version?: number }) => api<DifferenceRule>(base, {
      method: initial ? 'PUT' : 'POST', body: JSON.stringify(body)
    }), onSuccess: finish
  })
  const remove = useMutation({
    mutationFn: (version: number) => api<void>(query(base, { version }), { method: 'DELETE' }), onSuccess: finish
  })
  const busy = save.isPending || validate.isPending || remove.isPending || reloading
  const conditionSql = model.conditionSql.trim()
  const tooLong = conditionSql.length > conditionLimit
  const patch = (value: Partial<DifferenceRuleCommand>) => {
    setModel(previous => ({ ...previous, ...value }))
    setLocalError('')
    validate.reset()
    save.reset()
  }
  const requestBody = () => {
    const name = model.name.trim()
    const configurationIds = [...model.configurationIds].sort((a, b) => a - b)
    const fields = model.action === 'FIELD' ? [...model.fields].sort() : []
    const error = !name ? '请输入规则名称'
      : !conditionSql ? '请输入 SQL 布尔条件'
      : tooLong ? `SQL 条件最多 ${formatCount.format(conditionLimit)} 个字符`
      : !configurationIds.length ? '至少绑定一个核对配置'
      : configurationIds.some(id => !isPositiveSafeInteger(id)) ? '存在无效或超出浏览器安全整数范围的配置编号，请移除该绑定'
      : model.action === 'FIELD' && !fields.length ? '至少选择一个豁免字段'
      : initial && !isPositiveSafeInteger(initial.version) ? '规则版本号无效，请刷新后重试'
      : ''
    setLocalError(error)
    if (error) return undefined
    return { name, conditionSql, action: model.action, fields, enabled: model.enabled, configurationIds, version: initial?.version }
  }
  const submit = (event: FormEvent) => {
    event.preventDefault()
    if (busy || confirmDelete) return
    validate.reset()
    const body = requestBody()
    if (body) save.mutate(body)
  }
  const serverError = save.error || validate.error || remove.error
  const error = localError || serverError?.message
  const conflict = serverError instanceof RequestError && serverError.code === 'RULE_VERSION_CONFLICT'
  return <form className="page rule-editor" onSubmit={submit}>
    <Link className="back-link" to="/difference-rules">← 返回差异规则</Link>
    <div className="page-heading">
      <div><h1>{initial ? '编辑差异规则' : '新建差异规则'}</h1>{initial && <p>当前规则版本 {initial.version}</p>}</div>
      <div className="archive-actions">
        {initial && <button type="button" className="button ghost" onClick={() => setConfirmDelete(true)} disabled={busy}>删除规则</button>}
        <button type="submit" className="button primary" disabled={busy || confirmDelete || tooLong}>{save.isPending ? '保存中…' : '保存规则'}</button>
      </div>
    </div>
    {confirmDelete && initial && <div className="notice warning" role="group" aria-label="确认删除规则">
      <div><strong>删除「{initial.name}」？</strong><p>删除后这条规则无法应用到新版本。已生成的版本保留当时的规则定义。</p></div>
      <div className="archive-actions">
        <button type="button" className="button ghost small" disabled={busy} onClick={() => { setConfirmDelete(false); remove.reset() }}>取消</button>
        <button type="button" className="button ghost small" disabled={busy || !isPositiveSafeInteger(initial.version)}
          onClick={() => remove.mutate(initial.version)}>确认删除</button>
      </div>
    </div>}
    {error && <div className="notice error" role="alert">
      <span>{error}</span>
      {conflict && <button type="button" className="button ghost small" disabled={reloading} onClick={() => void reload()}>重新读取规则</button>}
    </div>}
    <fieldset className="rule-editor-fields" disabled={busy || confirmDelete}>
      <section className="section-block" aria-label="规则条件">
        <div className="editor-grid">
          <label>规则名称<input maxLength={200} value={model.name} onChange={event => patch({ name: event.target.value })} /></label>
          <label>处理动作<select value={model.action} onChange={event => {
            const action = event.target.value as DifferenceRuleAction
            patch({ action, fields: action === 'ROW' ? [] : model.fields })
          }}><option value="FIELD">豁免指定字段</option><option value="ROW">排除整行</option></select></label>
          <label className="archive-check-option"><input className="table-checkbox" type="checkbox" checked={model.enabled}
            onChange={event => patch({ enabled: event.target.checked })} />启用规则</label>
          <div className="rule-action-hint">{model.action === 'FIELD' ? '仅豁免命中的指定字段，同一行的其他差异继续保留。'
            : '命中时排除整个差异行，适用于两类单边差异和字段差异。'}</div>
          <div className="span-2">
            <label>SQL 条件<textarea rows={6} spellCheck={false} value={model.conditionSql} aria-invalid={tooLong}
              aria-describedby="rule-sql-count rule-sql-help" placeholder="ABS(a.amount - b.amount) <= 0.1"
              onChange={event => patch({ conditionSql: event.target.value })} /></label>
            <small id="rule-sql-count" className={tooLong ? 'field-error' : undefined}>
              {tooLong && `超出 ${formatCount.format(conditionSql.length - conditionLimit)} 个字符，请精简后再提交 · `}
              {formatCount.format(conditionSql.length)} / {formatCount.format(conditionLimit)}
            </small>
          </div>
          <div className="span-2 rule-sql-help" id="rule-sql-help">
            <p>填写返回布尔值的 SQL 表达式。<code>a.字段</code> 指原侧，<code>b.字段</code> 指目标侧。只有 TRUE 命中，NULL 导致的 UNKNOWN 会跳过。</p>
            <p>可用 <code>origin_exists</code>、<code>destination_exists</code>、<code>difference_type</code>。差异类型 2 表示仅目标侧、3 表示仅原侧、4 表示字段差异，5 表示比对键重复。类型 5 的每行只包含当前一侧的值，可用整行规则过滤。</p>
            <p>例如 <code>ABS(a.amount - b.amount) &lt;= 0.1</code>。表达式可用 AND、OR、IS NULL 和 CAST，SELECT 查询及脚本会被拒绝。</p>
            <p>判断原侧第 9 个字符是否为 t：<code>SUBSTRING(a.code, 9, 1) = 't'</code>。也可写 SUBSTR，省略长度则截到末尾。</p>
          </div>
        </div>
      </section>
      <ConfigurationBindings ids={model.configurationIds} onChange={configurationIds => patch({ configurationIds })} />
      {model.action === 'FIELD' && <section className="section-block" aria-label="目标字段">
        <div className="section-heading"><div><h2>目标字段</h2><p>字段列表来自首个已选配置。校验和保存时会检查所有绑定。</p></div></div>
        {firstConfig.isLoading && <ContentState state="loading" title="正在读取配置字段" />}
        {firstConfig.isError && <ContentState state="error" title="配置字段读取失败" description={firstConfig.error.message}
          action={<button type="button" className="button ghost small" onClick={() => void firstConfig.refetch()}>重试</button>} />}
        {firstConfigId === undefined && <p>绑定核对配置后选择字段。</p>}
        {fieldOptions.length > 0 && <div className="rule-field-options">
          {fieldOptions.map(field => <label className="archive-check-option" key={field}>
            <input type="checkbox" className="table-checkbox" checked={model.fields.includes(field)} onChange={event => patch({
              fields: event.target.checked ? [...model.fields, field] : model.fields.filter(name => name !== field)
            })} />{field}
          </label>)}
        </div>}
      </section>}
      <div className="archive-actions rule-validation">
        <button type="button" className="button ghost" disabled={tooLong} onClick={() => {
          save.reset()
          const body = requestBody()
          if (body) validate.mutate(body)
        }}>{validate.isPending ? '正在校验…' : '校验规则'}</button>
        {validate.data?.valid && <span role="status">规则校验通过{validate.data.referencedFields.length ? ` · 引用字段 ${validate.data.referencedFields.join('、')}` : ''}</span>}
      </div>
    </fieldset>
  </form>
}

function ConfigurationBindings({ ids, onChange }: { ids: number[]; onChange: (ids: number[]) => void }) {
  const [draft, setDraft] = useState('')
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(0)
  const options = useQuery({
    queryKey: ['configurations', 'full-only', keyword, page],
    queryFn: ({ signal }) => api<PageResult<BasicConfiguration>>(query('/api/configurations', { keyword, page, size: pageSize, fullOnly: 'true' }), { signal }),
    refetchOnMount: 'always'
  })
  const items = options.data?.items.filter(item => item.sampleLimit === -1) ?? []
  const currentPageIds = items.map(item => item.bcompIndex).filter(isPositiveSafeInteger)
  const search = () => { setKeyword(draft.trim()); setPage(0) }
  return <section className="section-block" aria-label="绑定核对配置">
    <div className="section-heading"><div><h2>绑定核对配置</h2><p>可绑定全量存档配置。切换页或修改搜索条件会保留已选绑定。</p></div></div>
    <div className="archive-actions rule-config-search">
      <label>搜索配置<input value={draft} maxLength={100} placeholder="配置名称、标识或真实表名"
        onChange={event => setDraft(event.target.value)} onKeyDown={event => { if (event.key === 'Enter') { event.preventDefault(); search() } }} /></label>
      <button type="button" className="button ghost" onClick={search}>搜索</button>
    </div>
    <div className="rule-selected-configs">
      <strong aria-live="polite">已绑定 {ids.length} 项</strong>
      {ids.map(id => <button type="button" className="button ghost small" key={id} aria-label={`移除绑定 #${id}`}
        onClick={() => onChange(ids.filter(selected => selected !== id))}>#{id} ×</button>)}
    </div>
    {options.isLoading && <ContentState state="loading" title="正在查找核对配置" />}
    {options.isError && <ContentState state="error" title="核对配置读取失败" description={options.error.message}
      action={<button type="button" className="button ghost small" onClick={() => void options.refetch()}>重试</button>} />}
    {options.data && !items.length && <ContentState state="empty" title="没有符合条件的全量配置" />}
    {!!items.length && <div className="table-wrap rule-bindings-table"><table>
      <thead><tr><th scope="col"><input className="table-checkbox" type="checkbox" aria-label="选择当前页所有配置"
        disabled={!currentPageIds.length} checked={!!currentPageIds.length && currentPageIds.every(id => ids.includes(id))}
        onChange={event => onChange(event.target.checked ? [...new Set([...ids, ...currentPageIds])] : ids.filter(id => !currentPageIds.includes(id)))} /></th>
        <th scope="col">核对配置</th><th scope="col">真实表名</th></tr></thead>
      <tbody>{items.map(item => {
        const label = item.configurationName || item.name
        const id = item.bcompIndex
        return <tr key={isPositiveSafeInteger(id) ? id : `${id}-${item.name}`}>
          <td><input className="table-checkbox" type="checkbox" aria-label={`选择 ${label} #${id}`}
            disabled={!isPositiveSafeInteger(id)} checked={ids.includes(id)}
            onChange={event => onChange(event.target.checked ? [...ids, id] : ids.filter(value => value !== id))} /></td>
          <td><strong>{label}</strong><small>{item.name} · #{id}{!isPositiveSafeInteger(id) && ' · 编号超出浏览器安全整数范围'}</small></td>
          <td>{item.sourceTableName || '—'}</td>
        </tr>
      })}</tbody>
    </table></div>}
    {options.data && (page > 0 || options.data.total > pageSize) && <Pagination page={page} size={pageSize} total={options.data.total} onChange={setPage} />}
  </section>
}
