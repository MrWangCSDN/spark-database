import type { DailySample, SampleQueryContext } from '../api/types'

type Field = DailySample['detail']['fields'][number]

function trimDecimalZeros(value: string | null) {
  if (!value || !/^[+-]?\d+\.\d+$/.test(value)) return value
  return value.replace(/0+$/, '').replace(/\.$/, '')
}

export function sampleFieldFormatter(fields: SampleQueryContext['decimalFields']) {
  const origin = new Set(fields?.origin)
  const destination = new Set(fields?.destination)
  return (field: Field, truncated: boolean) => {
    if (truncated !== false) return field
    const originValue = origin.has(field.name) ? trimDecimalZeros(field.originValue) : field.originValue
    const destinationValue = destination.has(field.name) ? trimDecimalZeros(field.destinationValue) : field.destinationValue
    // Keep a saved difference visible if its only distinction is spelling or scale.
    if (originValue === destinationValue && field.originValue !== field.destinationValue) return field
    return { originValue, destinationValue }
  }
}

export function SampleValue({ value, saved, emptyLabel = '（空字符串）' }: {
  value: string | null; saved?: string | null; emptyLabel?: string
}) {
  if (value == null) return 'NULL'
  if (value === '') return emptyLabel
  return saved != null && saved !== value ? <span title={saved}>{value}</span> : value
}
