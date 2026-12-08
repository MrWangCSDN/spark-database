import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { api, query } from '../api/client'
import type { DailySample, PageResult, SampleKey, SampleQueryContext } from '../api/types'
import { ContentState } from '../components/ContentState'
import { Pagination } from '../components/Pagination'
import type { DatabaseLabels } from '../database/labels'
import { sampleFieldFormatter, SampleValue } from './sampleFieldValues'

interface DuplicateGroup {
  keyRef: number
  businessKey: string
  keys: SampleKey[]
  duplicateOriginCount: number
  duplicateDestinationCount: number
  originSamples: number
  destinationSamples: number
}
interface DuplicateMembers {
  group: DuplicateGroup
  origin: PageResult<DailySample>
  destination: PageResult<DailySample>
}
interface Props {
  base: string
  names: DatabaseLabels
  version?: string
  filterId?: string
  view?: string
  decimalFields?: SampleQueryContext['decimalFields']
}

function keyLabel(group: DuplicateGroup) {
  return group.keys?.map(key => `${key.name}=${key.value}`).join('，') || group.businessKey
}

export function DuplicateKeyDetails({ base, names, version, filterId, view, decimalFields }: Props) {
  const [page, setPage] = useState(0)
  const [selected, setSelected] = useState<number | null>(null)
  const groups = useQuery({
    queryKey: ['duplicate-keys', base, version, filterId, view, page],
    queryFn: ({ signal }) => api<PageResult<DuplicateGroup> & { filterId?: string }>(
      query(`${base}/duplicate-keys`, { version, filterId, view, page, size: 20 }), { signal }),
    retry: false
  })
  if (groups.isLoading) return <ContentState state="loading" title="正在读取重复键" />
  if (groups.isError) return <ContentState state="error" title="重复键读取失败" description={groups.error.message}
    action={<button className="button ghost" onClick={() => void groups.refetch()}>重新读取</button>} />
  const data = groups.data
  if (!data?.items.length) return <ContentState state="empty" title="没有已保存的重复键样本" />
  const current = data.items.find(group => group.keyRef === selected) ?? data.items[0]
  return <>
    <div className="table-wrap"><table><thead><tr>
      <th>比对键</th><th>{names.origin} 原始行数</th><th>{names.destination} 原始行数</th><th>原始合计行数</th>
    </tr></thead><tbody>{data.items.map(group => <tr key={group.keyRef}>
      <th scope="row" className="break-value"><button className="button ghost small" aria-pressed={current.keyRef === group.keyRef}
        onClick={() => setSelected(group.keyRef)}>{keyLabel(group)}</button></th>
      <td>{group.duplicateOriginCount.toLocaleString()}</td><td>{group.duplicateDestinationCount.toLocaleString()}</td>
      <td>{(group.duplicateOriginCount + group.duplicateDestinationCount).toLocaleString()}</td>
    </tr>)}</tbody></table></div>
    <Pagination page={page} size={data.size} total={data.total} onChange={next => { setPage(next); setSelected(null) }} />
    <DuplicateMembersTable key={current.keyRef} base={base} names={names} group={current}
      version={version} filterId={data.filterId ?? filterId} view={view} decimalFields={decimalFields} />
  </>
}

function DuplicateMembersTable({ base, names, version, filterId, view, group, decimalFields }: Props & { group: DuplicateGroup }) {
  const [originPage, setOriginPage] = useState(0)
  const [destinationPage, setDestinationPage] = useState(0)
  const members = useQuery({
    queryKey: ['duplicate-members', base, version, filterId, view, group.keyRef, originPage, destinationPage],
    queryFn: ({ signal }) => api<DuplicateMembers>(query(`${base}/duplicate-keys/${group.keyRef}`,
      { version, filterId, view, originPage, destinationPage, size: 10 }), { signal }),
    retry: false
  })
  if (members.isLoading) return <ContentState state="loading" title="正在读取两侧样本" />
  if (members.isError) return <ContentState state="error" title="两侧样本读取失败" description={members.error.message}
    action={<button className="button ghost" onClick={() => void members.refetch()}>重新读取</button>} />
  const data = members.data
  if (!data) return null
  const sides = ['origin', 'destination'] as const
  const format = sampleFieldFormatter(decimalFields)
  const fields = new Map<string, string>()
  for (const side of sides) for (const row of data[side].items) {
    for (const field of row.detail.fields) fields.set(field.name, field.label || field.name)
  }
  return <section aria-label="重复键字段样本"><h3 className="break-value">{keyLabel(group)}</h3>
    <p>每列列出该库已保存的样本值，两侧独立分页。</p>
    <div className="table-wrap"><table><thead><tr><th>字段</th>{sides.map(side => <th key={side}>{names[side]} 样本值</th>)}</tr></thead>
      <tbody>{Array.from(fields, ([name, label]) => <tr key={name}><th scope="row">{label === name ? name : `${label}（${name}）`}</th>
        {sides.map(side => <td key={side} className="break-value">{data[side].items.length === 0 ? '无样本' :
          <ul>{data[side].items.map(row => {
            const field = row.detail.fields.find(value => value.name === name)
            if (!field) return <li key={row.sampleNo}>未展示</li>
            const column = side === 'origin' ? 'originValue' : 'destinationValue'
            return <li key={row.sampleNo}><SampleValue value={format(field, row.detail.truncated)[column]} saved={field[column]} emptyLabel="空字符串" /></li>
          })}</ul>}</td>)}</tr>)}</tbody></table></div>
    {sides.some(side => data[side].items.some(row => row.detail.truncated)) && <p>本页部分样本的字段或值已截断。</p>}
    {sides.map(side => <div key={side} role="group" aria-label={`${names[side]} 样本分页`}>
      <strong>{names[side]} 当前可查看 {data[side].total.toLocaleString()} 行</strong>
      {data[side].total > data[side].size && <Pagination page={data[side].page} size={data[side].size} total={data[side].total}
        onChange={side === 'origin' ? setOriginPage : setDestinationPage} />}
    </div>)}
  </section>
}
