import type { DailySamples, SampleKey, SampleQueryContext } from '../api/types'
import { sampleFieldFormatter, SampleValue } from './sampleFieldValues'

type Field = DailySamples['items'][number]['detail']['fields'][number]
type Column = { name: string; label: string }

function columnsFor(samples: DailySamples, patternFields?: string[]): Column[] {
  const labels = new Map<string, string>()
  for (const row of samples.items) for (const field of row.detail.fields) {
    if (!labels.has(field.name)) labels.set(field.name, field.label?.trim() || field.name)
  }
  const names = patternFields ?? [...labels.keys()]
  return names.map(name => ({ name, label: labels.get(name) || name }))
}

function SampleKeyList({ keys }: { keys: SampleKey[] }) {
  return <dl className="sample-key-list">{keys.map(field => {
    const label = field.label?.trim() || field.name
    return <div key={field.name}>
      <dt>{label}{label !== field.name && <small className="mono">{field.name}</small>}</dt>
      <dd className="mono"><SampleValue value={field.value} /></dd>
    </div>
  })}</dl>
}

export function DailySampleGrid({ samples, type, originName, destinationName, patternFields, decimalFields, queryDisabledReason, onQuery }: {
  samples: DailySamples; type: string; originName: string; destinationName: string; patternFields?: string[]
  decimalFields?: SampleQueryContext['decimalFields']
  queryDisabledReason?: string; onQuery?: (sampleNo: number) => void
}) {
  const columns = columnsFor(samples, patternFields)
  const format = sampleFieldFormatter(decimalFields)
  const fullFieldDifferences = samples.summary.detailLimit === -1 && type === '4'
  return <div className="table-wrap daily-sample-grid" role="region" aria-label={samples.summary.detailLimit === -1 ? '差异明细宽表' : '差异样本宽表'} tabIndex={0}>
    {type === '4' && <div className="sample-compare-legend"><span>{originName} → {destinationName}</span><small>底色标记不同字段</small></div>}
    <table><thead><tr><th scope="col">核对主键</th>{columns.map(column => <th key={column.name} scope="col" title={column.name}>
      <span>{column.label}</span>{column.label !== column.name && <small>{column.name}</small>}
    </th>)}{onQuery && <th scope="col" className="sample-query-action">操作</th>}</tr></thead><tbody>{samples.items.map((row, index) => {
      const fields = new Map<string, Field>(row.detail.fields.map(field => [field.name, field]))
      const sampleNo = row.sampleNo
      const validSampleNo = typeof sampleNo === 'number' && Number.isSafeInteger(sampleNo) && sampleNo > 0
      const rowDisabledReason = !validSampleNo ? '该明细缺少有效样本编号'
        : row.detail.rawKeysAvailable !== true || !row.detail.keys?.length ? '原始主键不可用' : undefined
      const disabledReason = queryDisabledReason || rowDisabledReason
      return <tr key={validSampleNo ? sampleNo : `${row.businessKey}-${index}`}><td className="break-value">
        {row.detail.keys?.length ? <SampleKeyList keys={row.detail.keys} /> : <span className="mono">{row.businessKey}</span>}
        {row.detail.truncated && <small className="sample-truncated">展示已截断</small>}
      </td>{columns.map(column => {
        const field = fields.get(column.name)
        if (!field) {
          const missing = fullFieldDifferences && row.detail.truncated ? '未展示（已截断）'
            : fullFieldDifferences && !patternFields ? '无差异' : '未保存'
          return <td key={column.name} className="break-value">{missing}</td>
        }
        const values = format(field, row.detail.truncated)
        const origin = <SampleValue value={values.originValue} saved={field.originValue} />
        const destination = <SampleValue value={values.destinationValue} saved={field.destinationValue} />
        return <td key={column.name} className={`break-value${type === '4' ? ' sample-diff-cell' : ''}`}>{type === '4'
          ? <div className="sample-value-pair"><span className="sample-origin-value"><span className="sr-only">{originName} </span>{origin}</span><span className="sample-compare-arrow" aria-hidden="true">→</span><span className="sample-destination-value"><span className="sr-only">{destinationName} </span>{destination}</span></div>
          : type === '3' ? origin : destination}</td>
      })}{onQuery && <td className="sample-query-action">
        <button type="button" className="button ghost small" disabled={!!disabledReason} title={disabledReason}
          onClick={() => { if (validSampleNo) onQuery(sampleNo) }}>DB 查询</button>
        {!queryDisabledReason && rowDisabledReason && <small>{rowDisabledReason}</small>}
      </td>}</tr>
    })}</tbody></table>
  </div>
}
