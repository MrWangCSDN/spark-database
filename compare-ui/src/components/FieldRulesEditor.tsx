import { useEffect, useRef } from 'react'
import type { DatabaseLabels } from '../database/labels'
import type { ConfigurationSqlAnalysis, FieldRule, KeyOption } from '../api/types'

interface FieldRulesEditorProps {
  names: DatabaseLabels
  fields: FieldRule[]
  onChange: (fields: FieldRule[]) => void
  fieldMatchByName: boolean
  analysis?: ConfigurationSqlAnalysis
  stale: boolean
}

function keyName(key: KeyOption) {
  return key.type === 'PRIMARY_KEY' ? '主键' : '唯一索引'
}

export function FieldRulesEditor({ fields, onChange, names, fieldMatchByName, analysis, stale }: FieldRulesEditorProps) {
  const choices = useRef<HTMLFieldSetElement>(null)
  const keys = analysis?.keyOptions ?? []
  const selected = fields.filter(field => field.indexFlag === '1').map(field => field.name)
  const choose = (key: KeyOption) => {
    const columns = new Set(key.columns)
    onChange(fields.map(field => ({ ...field, indexFlag: columns.has(field.name) ? '1' : '0' })))
  }
  useEffect(() => {
    if (analysis && analysis.keyOptions.length > 1) choices.current?.querySelector('input')?.focus()
  }, [analysis])
  return <section className="section-block field-rules" aria-label="字段规则">
    <div className="section-heading">
      <div>
        <h2>字段规则{fields.length > 0 && <span className="field-count">{fields.length} 个字段</span>}</h2>
        <p>{fieldMatchByName ? '按字段英文名匹配两侧 SQL 返回列名或 AS 别名，不区分大小写。' : '按两侧查询返回的实际列位置比对，位置从 1 开始。'}</p>
      </div>
    </div>
    {stale && fields.length > 0 && <p className="notice warning" role="status">字段待校验。下方保留上次的字段设置，解析或保存时会重新匹配。</p>}
    {analysis && keys.length === 1 && <div className="notice sql-key-auto" role="status">
      已自动勾选{keyName(keys[0])} {keys[0].name}（{keys[0].columns.join('、')}）
    </div>}
    {keys.length > 1 && <fieldset className="business-key-options" ref={choices}>
      <legend>选择业务键</legend>
      <p>主表 {analysis?.sourceTable} 匹配到 {keys.length} 组完整键。请选择一组，系统会勾选全部对应字段。</p>
      <div>{keys.map(option => {
        const checked = selected.length === option.columns.length && option.columns.every(name => selected.includes(name))
        return <label key={option.type + option.name} className={checked ? 'is-selected' : ''}>
          <input type="radio" name="businessKey" checked={checked} onChange={() => choose(option)} />
          <span><strong>{keyName(option)}</strong> {option.name}<code>{option.columns.join('、')}</code></span>
        </label>
      })}</div>
      <div className="key-actions">
        <button className="button primary small" type="submit" disabled={!selected.length}>确认业务键并保存</button>
      </div>
    </fieldset>}
    {!fields.length ? <p className="notice">点击「解析 SQL」或「保存配置」自动生成字段规则。</p> :
      <div className="table-wrap"><table><thead><tr>
        <th>字段英文名</th><th>类型</th>
        {!fieldMatchByName && <><th>{names.origin} 字段位置</th><th>{names.destination} 字段位置</th></>}
        <th>业务键</th>
      </tr></thead><tbody>{fields.map((field, index) => <tr key={index}>
        <td><input aria-label={`字段英文名 ${index + 1}`} value={field.name ?? ''} readOnly /></td>
        <td><select aria-label={`字段类型 ${index + 1}`} value={field.type ?? ''} onChange={event =>
          onChange(fields.map((value, i) => i === index ? { ...value, type: event.target.value } : value))}>
          {!['1','2','3','4'].includes(field.type) && <option value={field.type ?? ''} disabled>类型无效，请重选</option>}
          <option value="1">字符</option><option value="2">数值</option><option value="3" disabled={field.enumIndex == null}>枚举</option><option value="4">日期时间</option>
        </select></td>
        {!fieldMatchByName && <>
          <td><input type="number" aria-label={`${names.origin} 字段位置 ${index + 1}`} value={field.oldIndex} readOnly /></td>
          <td><input type="number" aria-label={`${names.destination} 字段位置 ${index + 1}`} value={field.newIndex} readOnly /></td>
        </>}
        <td><input type="checkbox" aria-label={`业务键 ${index + 1}`} checked={field.indexFlag === '1'} disabled /></td>
      </tr>)}</tbody></table></div>}
  </section>
}
