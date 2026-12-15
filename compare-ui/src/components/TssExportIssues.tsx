import { useState } from 'react'
import { Link } from 'react-router-dom'
import { downloadBlob } from '../api/client'
import type { TssExportIssue } from '../api/types'
import { domainLabel } from '../database/labels'
import { Pagination } from './Pagination'
import './TssExportIssues.css'

const pageSize = 10
const indexText = (item: TssExportIssue) => item.bcompIndexText ?? String(item.bcompIndex)

function csvCell(value: string | number | null) {
  const text = String(value ?? '')
  // Spreadsheet apps may evaluate a quoted field starting with a formula operator.
  const safe = /^[\s\u0000-\u001f]*[=+@\-＝＋－＠]/u.test(text) || /^[\t\r\n]/.test(text) ? "'" + text : text
  return '"' + safe.replaceAll('"', '""') + '"'
}

function downloadIssues(issues: TssExportIssue[]) {
  const rows = [
    ['配置编号', '配置标识', '来源表', '配置名称', '领域', '修订人', '修订人账号', '错误码', '未通过原因'],
    ...issues.map(item => [indexText(item), item.comparisonCode, item.sourceTableName, item.configurationName,
      domainLabel(item.module), item.reviserName, item.reviserUsername, item.code, item.message])
  ]
  const csv = rows.map(row => row.map(csvCell).join(',')).join('\r\n')
  downloadBlob(new Blob(['\uFEFF', csv], { type: 'text/csv;charset=utf-8' }), 'bd-tss-validation.csv')
}

type Props = { issues: TssExportIssue[]; summary: string; retry: () => void }

export function TssExportIssues({ issues, summary, retry }: Props) {
  const [filter, setFilter] = useState('')
  const [page, setPage] = useState(0)
  const keyword = filter.trim().toLowerCase()
  const matches = keyword ? issues.filter(item => [
    '#' + indexText(item), item.comparisonCode, item.sourceTableName, item.configurationName, item.module,
    domainLabel(item.module), item.reviserName, item.reviserUsername, item.code, item.message
  ].some(value => value?.toLowerCase().includes(keyword))) : issues
  const visible = matches.slice(page * pageSize, (page + 1) * pageSize)

  return <section className="tss-export-issues" aria-labelledby="tss-issues-heading">
    <div className="section-heading">
      <div>
        <h2 id="tss-issues-heading">导出校验清单</h2>
        <p role="alert">{summary}</p>
      </div>
      <div className="row-actions">
        <button type="button" className="button ghost small" onClick={() => downloadIssues(issues)}>下载清单（全部 {issues.length} 条 CSV）</button>
        <button type="button" className="button primary small" onClick={retry}>重新校验并导出</button>
      </div>
    </div>
    <div className="tss-issues-tools">
      <input type="search" aria-label="筛选未通过配置" placeholder="搜索表名、配置、领域、修订人或原因" value={filter}
        onChange={event => { setFilter(event.target.value); setPage(0) }} />
      <p>点击“编辑”在新标签页修改，保存后回到这里重新校验。</p>
    </div>
    {visible.length ? <div className="table-wrap">
      <table aria-label="未通过的核对配置">
        <thead><tr><th>配置名称 / 标识</th><th>来源表</th><th>领域 / 修订人</th><th>未通过原因</th><th>操作</th></tr></thead>
        <tbody>{visible.map(item => <tr key={indexText(item)}>
          <td><strong>{item.configurationName}</strong><small>#{indexText(item)} · {item.comparisonCode || '未设置标识'}</small></td>
          <td>{item.sourceTableName || '—'}</td>
          <td>{domainLabel(item.module)}<small>{item.reviserName || item.reviserUsername || '未登记修订人'}
            {item.reviserName && item.reviserUsername && '（' + item.reviserUsername + '）'}</small></td>
          <td>{item.message}</td>
          <td>{Number.isSafeInteger(item.bcompIndex) && item.bcompIndex > 0
            ? <Link className="row-link" to={'/configurations/' + item.bcompIndex}
                aria-label={'编辑配置 #' + item.bcompIndex} target="_blank" rel="noopener noreferrer">编辑</Link>
            : <small>编号超出编辑范围</small>}</td>
        </tr>)}</tbody>
      </table>
    </div> : <div className="empty">没有匹配的配置，请调整搜索内容。</div>}
    {matches.length > pageSize && <Pagination page={page} size={pageSize} total={matches.length} onChange={setPage} />}
  </section>
}
