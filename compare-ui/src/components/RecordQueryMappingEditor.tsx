import type { RecordQueryConfiguration, RecordQueryLookup, RecordQuerySide } from '../api/types'
import type { DatabaseLabels } from '../database/labels'

const sides: RecordQuerySide[] = ['origin', 'destination']

function mappedColumn(lookup: RecordQueryLookup | null | undefined, name: string) {
  return lookup && Object.hasOwn(lookup.keys, name) ? lookup.keys[name] : ''
}

export function normalizeRecordQuery(draft: RecordQueryConfiguration | null | undefined, keyFields: string[]) {
  const value: RecordQueryConfiguration = {}
  for (const side of sides) {
    const lookup = draft?.[side]
    if (!lookup) continue
    const table = lookup.table.trim()
    const keys = Object.fromEntries(keyFields.map(name => [name, mappedColumn(lookup, name).trim()]))
    const columns = Object.values(keys)
    if (!table && columns.every(column => !column)) continue
    if (!table) return { error: '请填写物理主表，或恢复自动识别。' }
    if (columns.some(column => !column)) return { error: '请填写全部主键的物理列，或恢复自动识别。' }
    value[side] = { table, keys }
  }
  return { value: Object.keys(value).length ? value : draft == null ? draft : null }
}

export function RecordQueryMappingEditor({ names, mapping, keyFields, onChange }: {
  names: DatabaseLabels
  mapping?: RecordQueryConfiguration | null
  keyFields: string[]
  onChange: (value: RecordQueryConfiguration | null) => void
}) {
  return <section className="section-block" aria-label="记录回查物理表映射">
    <div className="section-heading">
      <div>
        <h2>记录回查物理表映射</h2>
        <p>用于回查主表全部物理字段。每侧留空时尝试自动识别，显式指定时需填写主表和所有主键列。</p>
      </div>
    </div>
    <div className="sql-grid">
      {sides.map(side => {
        const lookup = mapping?.[side]
        const update = (next: RecordQueryLookup) => onChange({ ...mapping, [side]: next })
        return <fieldset key={side} className="record-lookup-fields">
          <legend>{names[side]}</legend>
          <div className="record-lookup-inputs">
            <label>物理主表<input value={lookup?.table ?? ''} placeholder="schema.table" onChange={event =>
              update({ table: event.target.value, keys: lookup?.keys ?? {} })} /></label>
            {keyFields.map(name => <label key={name}>{name} 物理列<input value={mappedColumn(lookup, name)} placeholder="column_name" onChange={event =>
              update({ table: lookup?.table ?? '', keys: { ...lookup?.keys, [name]: event.target.value } })} /></label>)}
          </div>
          {lookup && <button type="button" className="button ghost small" onClick={() => {
            const next = { ...mapping }
            delete next[side]
            onChange(Object.keys(next).length ? next : null)
          }}>恢复自动识别</button>}
        </fieldset>
      })}
    </div>
  </section>
}
