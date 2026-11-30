import { useEffect, useId, useState, type KeyboardEvent } from 'react'
import type { DatabaseSummary } from '../api/types'
import { databaseConnectionLabel } from '../database/labels'

export type DatabaseOption = Pick<DatabaseSummary, 'databaseId' | 'databaseName'>

interface DatabaseConnectionSelectProps {
  label: string
  options: DatabaseOption[]
  selected?: DatabaseOption
  disabled: boolean
  onChange: (id: number) => void
}

export function DatabaseConnectionSelect({ label, options, selected, disabled, onChange }: DatabaseConnectionSelectProps) {
  const id = useId()
  const listId = `${id}-options`
  const [search, setSearch] = useState<string | null>(null)
  const [activeIndex, setActiveIndex] = useState(-1)
  const open = search !== null && !disabled
  const keyword = search?.trim().toLowerCase() ?? ''
  const idKeyword = keyword.replace(/^#/, '')
  const choices = keyword ? options.filter(option =>
    String(option.databaseId).includes(idKeyword) || option.databaseName?.toLowerCase().includes(keyword)
  ) : options
  const active = open ? choices[activeIndex] : undefined
  const optionId = (option: DatabaseOption) => `${listId}-${option.databaseId}`
  const activeId = active && optionId(active)

  useEffect(() => {
    if (activeId) document.getElementById(activeId)?.scrollIntoView?.({ block: 'nearest' })
  }, [activeId])

  const close = () => {
    setSearch(null)
    setActiveIndex(-1)
  }
  const choose = (option: DatabaseOption) => {
    onChange(option.databaseId)
    close()
  }
  const keyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.nativeEvent.isComposing) return
    if (event.key === 'Escape' && open) {
      event.preventDefault()
      close()
    }
    if (event.key === 'Enter' && open) {
      event.preventDefault()
      if (active) choose(active)
    }
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      if (!open) setSearch('')
      const last = choices.length - 1
      setActiveIndex(event.key === 'ArrowDown' ? (activeIndex >= last ? 0 : activeIndex + 1) : (activeIndex <= 0 ? last : activeIndex - 1))
    }
  }

  return <div className="database-picker">
    <label htmlFor={id}>{label}</label>
    <input id={id} role="combobox" aria-expanded={open} aria-controls={open ? listId : undefined}
      aria-autocomplete="list" aria-activedescendant={activeId} autoComplete="off" required disabled={disabled}
      value={open ? search : selected ? databaseConnectionLabel(selected.databaseId, selected.databaseName) : ''}
      placeholder="搜索名称或编号"
      onFocus={() => setSearch('')} onClick={() => { if (!open) setSearch('') }} onBlur={close} onKeyDown={keyDown}
      onChange={event => { setSearch(event.target.value); setActiveIndex(-1) }}
    />
    {open && <div className="database-picker-popup">
      <div id={listId} role="listbox" aria-label={label}>
        {choices.map(option => <div key={option.databaseId} id={optionId(option)} role="option"
          aria-selected={option.databaseId === selected?.databaseId} data-active={option === active}
          onMouseDown={event => event.preventDefault()} onClick={() => choose(option)}
        >{databaseConnectionLabel(option.databaseId, option.databaseName)}</div>)}
      </div>
      {!choices.length && <p role="status">没有符合搜索条件的连接</p>}
    </div>}
  </div>
}
