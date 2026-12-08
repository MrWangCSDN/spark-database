import { useEffect, useId, useRef } from 'react'
import type { RecordQueryColumn, RecordQueryRequest, RecordQueryResult, RecordQuerySide, RecordQuerySideResult } from '../api/types'
import { ContentState } from '../components/ContentState'
import { SqlReadOnlyView } from '../components/SqlReadOnlyView'
import type { DatabaseLabels } from '../database/labels'

type RecoveryAction = { label: string; onClick: () => void }

export function RecordQueryDialog({ request, names, isPending, data, error, blocked, recovery, onModeChange, onClose, archive = false }: {
  request: RecordQueryRequest
  names: DatabaseLabels
  isPending: boolean
  data?: RecordQueryResult
  error?: string
  blocked: boolean
  archive?: boolean
  recovery?: RecoveryAction
  onModeChange: (request: RecordQueryRequest) => void
  onClose: () => void
}) {
  const dialogRef = useRef<HTMLDialogElement>(null)
  const titleId = useId()
  const descriptionId = useId()
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    const trigger = document.activeElement
    dialog.showModal()
    return () => {
      dialog.close()
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
    }
  }, [])

  function changeColumns(mode: 'sample' | 'sql' | 'physical') {
    onModeChange({ ...request, allFields: mode === 'physical', queryAllColumns: mode === 'sql' || undefined })
  }
  const missingDifferenceNote = request.queryAllColumns ? '本条样本没有可标记的核对差异字段。'
    : request.allFields ? '此侧未定位到对应的物理差异列，可取消勾选查看核对字段。' : undefined
  const visibleSides: RecordQuerySide[] = request.type === '3' ? ['origin'] : request.type === '2' ? ['destination'] : ['origin', 'destination']
  return <dialog className="record-query-dialog record-query-results-dialog" ref={dialogRef} aria-labelledby={titleId} aria-describedby={descriptionId}
    onCancel={event => { event.preventDefault(); onClose() }}>
    <header className="record-query-header">
      <div>
        <h2 id={titleId}>DB 查询</h2>
        <p id={descriptionId}>{archive ? '按归档主键只读查询数据库当前记录。归档保留核对时的差异值。' : '按样本主键只读查询数据库当前记录。核对时的差异值保存在样本表格中。'}</p>
      </div>
      <button type="button" className="button ghost small" onClick={onClose}>关闭</button>
    </header>
    <div className="record-query-toolbar">
      <label><input type="checkbox" checked={request.queryAllColumns === true} disabled={blocked || isPending}
        onChange={event => changeColumns(event.target.checked ? 'sql' : 'sample')} />核对 SQL 全部字段</label>
      <label><input type="checkbox" checked={request.allFields} disabled={blocked || isPending}
        onChange={event => changeColumns(event.target.checked ? 'physical' : 'sample')} />主表全部物理字段</label>
      <span>{request.queryAllColumns ? '按 SQL 的列顺序展示，保留别名和计算结果' : request.allFields ? '按本条核对键读取数据库主表的全部列和原始值'
        : request.type === '4' ? '显示主键与差异字段' : '显示主键与核对字段'}</span>
      {data && <time dateTime={data.queriedAt}>查询于 {new Date(data.queriedAt).toLocaleString('zh-CN', { hour12: false })}</time>}
    </div>
    <div className="record-query-body" aria-busy={isPending}>
      {isPending && <ContentState state="loading" title="正在查询数据库" />}
      {error && <ContentState state="error" title="记录回查失败" description={error}
        action={recovery && <button type="button" className="button ghost small" onClick={recovery.onClick}>{recovery.label}</button>} />}
      {data && <div className={visibleSides.length === 2 ? 'record-query-sides dual' : 'record-query-sides'}>
        {visibleSides.map(side => <RecordQueryResultPanel key={side} name={names[side]} side={side}
          missingDifferenceNote={request.type === '4' ? missingDifferenceNote : undefined}
          result={data.sides.find(item => item.side === side)} />)}
      </div>}
    </div>
  </dialog>
}

function RecordQueryResultPanel({ name, side, result, missingDifferenceNote }: {
  name: string; side: RecordQuerySide; result?: RecordQuerySideResult; missingDifferenceNote?: string
}) {
  const titleId = useId()
  return <section className="record-query-side" aria-labelledby={titleId}>
    <header className="record-side-header">
      <h3 id={titleId}><small>{side === 'origin' ? '原侧' : '目标侧'}</small>{result?.databaseName?.trim() || name}</h3>
      {result && !result.errorCode && <span>{result.rows.length.toLocaleString()} 行{result.hasMore ? ' · 还有更多记录' : ''}{result.truncated ? ' · 结果已截断' : ''}</span>}
    </header>
    {!result || result.errorCode
      ? <ContentState state="error" title="数据库查询失败" description={result?.errorMessage || '未取得该侧的查询结果。'} />
      : <>
        {missingDifferenceNote && result.rows.length > 0 && result.columns.length > 0 && !result.columns.some(column => column.different) &&
          <p className="record-query-note">{missingDifferenceNote}</p>}
        {!!result.columns.length && <div className="table-wrap record-query-grid" role="region" aria-label="查询结果" tabIndex={0}>
          {result.rows.length === 1 && !result.hasMore
            ? <table className="record-query-fields">
              <thead><tr><th scope="col">字段</th><th scope="col">值</th></tr></thead>
              <tbody>{result.columns.map((column, index) => <tr key={index} data-different={column.different || undefined}>
                <th scope="row" data-different={column.different || undefined}><ColumnLabel column={column} /></th>
                <ValueCell value={result.rows[0][index]} different={column.different} />
              </tr>)}</tbody>
            </table>
            : <table>
              <thead><tr><th scope="col">行号</th>{result.columns.map((column, index) => <th key={index} scope="col" title={column.type} data-different={column.different || undefined}>
                <ColumnLabel column={column} />
              </th>)}</tr></thead>
              <tbody>{result.rows.map((row, index) => <tr key={index}>
                <th scope="row">{index + 1}</th>
                {row.map((value, column) => <ValueCell key={column} value={value} different={result.columns[column].different} />)}
              </tr>)}</tbody>
            </table>}
        </div>}
        {!result.rows.length && <p className="record-query-empty">数据库当前没有匹配记录。</p>}
      </>}
    {result?.sql && <SqlReadOnlyView sql={result.sql} kind="查询" parameters={result.parameters} />}
  </section>
}

function ColumnLabel({ column }: { column: RecordQueryColumn }) {
  return <>{column.name}<small>{column.type}{column.different && <span className="record-diff-label">核对差异</span>}</small></>
}

function ValueCell({ value, different }: { value: string | null; different?: boolean }) {
  const content = displayValue(value)
  return <td className="mono record-query-value" data-different={different || undefined}>
    {different ? <mark className="record-diff-value">{content}</mark> : content}
  </td>
}

function displayValue(value: string | null) {
  if (value === null) return <span className="record-null">NULL</span>
  if (value === '') return <span className="record-null">（空字符串）</span>
  return value
}
