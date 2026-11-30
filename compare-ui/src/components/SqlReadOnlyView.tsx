import { useId, useState } from 'react'
import type { RecordQueryParameter } from '../api/types'

async function copySql(sql: string, button: HTMLButtonElement) {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(sql)
      return true
    } catch {
      // The selection-based fallback also works on internal HTTP origins.
    }
  }
  const selection = document.createElement('textarea')
  selection.value = sql
  selection.readOnly = true
  selection.tabIndex = -1
  selection.className = 'sql-clipboard-selection'
  const parent = button.closest('dialog') ?? document.body
  parent.appendChild(selection)
  try {
    selection.select()
    return document.execCommand('copy')
  } catch {
    return false
  } finally {
    selection.remove()
    button.focus({ preventScroll: true })
  }
}

export function SqlReadOnlyView({ title, sql, kind, parameters }: {
  title?: string
  sql: string
  kind: '核对' | '查询'
  parameters?: RecordQueryParameter[]
}) {
  const contentId = useId()
  const [expanded, setExpanded] = useState(false)
  const [copied, setCopied] = useState<boolean | null>(null)

  return <div className="sql-readonly">
    <div className="sql-readonly-toolbar">
      {title && <strong>{title}</strong>}
      <div className="sql-readonly-actions">
        <button type="button" className="button ghost small" aria-expanded={expanded} aria-controls={contentId}
          onClick={() => setExpanded(open => !open)}>{expanded ? '收起' : '展开'}{kind} SQL</button>
        <button type="button" className="button ghost small" onClick={async event => {
          const button = event.currentTarget
          const success = await copySql(sql, button)
          setCopied(success)
          if (!success) setExpanded(true)
        }}>复制 SQL</button>
      </div>
      {copied != null && <span className="sql-copy-status" role="status">{copied ? '已复制' : '复制失败，可选中 SQL 手动复制'}</span>}
    </div>
    <div id={contentId} hidden={!expanded}>
      <pre className="mono sql-source" tabIndex={0}><code>{sql}</code></pre>
      {parameters && <div className="sql-binding">
        <strong>绑定参数</strong>
        {parameters.length ? <div className="table-wrap">
          <table aria-label="绑定参数">
            <thead><tr><th scope="col">位置</th><th scope="col">类型</th><th scope="col">值</th></tr></thead>
            <tbody>{parameters.map((parameter, index) => <tr key={index}>
              <td>{index + 1}</td><td className="mono">{parameter.type}</td>
              <td className="mono sql-bound-value">{parameter.value === null ? 'NULL' : parameter.value === '' ? '（空字符串）' : parameter.value}</td>
            </tr>)}</tbody>
          </table>
        </div> : <p>无绑定参数</p>}
      </div>}
    </div>
  </div>
}
