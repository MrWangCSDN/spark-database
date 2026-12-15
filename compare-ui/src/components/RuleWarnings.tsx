import { useEffect, useId, useRef, useState, type CSSProperties } from 'react'
import { createPortal } from 'react-dom'
import { Link } from 'react-router-dom'
import type { DifferenceRule, FilterSummary, FrozenRule } from '../api/types'
import { formatTime } from '../pages/TasksPage'
import './RuleWarnings.css'

interface Issue {
  key: string
  title: string
  reason: string
  note?: string
  link?: { label: string; to: string }
}

function issueForRule(rule: FrozenRule, historical: boolean): Issue {
  return {
    key: rule.ruleId, title: rule.name, reason: rule.invalidReason!, note: '规则版本 ' + rule.version,
    link: historical ? undefined : { label: '编辑当前规则', to: '/difference-rules/' + encodeURIComponent(rule.ruleId) }
  }
}

export function RuleWarnings({ filter, detailed, historical = false }: {
  filter: FilterSummary; detailed?: boolean; historical?: boolean
}) {
  const issues = filter.rules?.filter(rule => rule.invalidReason).map(rule => issueForRule(rule, historical))
  if (!issues?.length) return null
  const valid = filter.rules.length - issues.length
  const note = valid ? `已跳过 ${issues.length} 条失效规则，其余 ${valid} 条继续过滤。` : '全部规则失效，已保留原始差异。'
  const badge = <WarningButton key={filter.filterId} label={`规则失效 ${issues.length} 条`} note={note} issues={issues} />
  return detailed ? <div className="rule-warning-strip">{badge}<span>{note}</span></div>
    : <div className="rule-warning-inline">{badge}</div>
}

export function RuleStatus({ rule, count, historical }: { rule: FrozenRule; count: number; historical: boolean }) {
  if (!rule.invalidReason) return <span className={count ? 'rule-hit' : 'rule-no-hit'}>{count ? '已命中' : '未命中'}</span>
  return <WarningButton label="规则失效" note="本版本已跳过这条规则。" issues={[issueForRule(rule, historical)]} />
}

export function LatestRuleWarnings({ rule }: { rule: DifferenceRule }) {
  if (!rule.enabled || !rule.latestIssues?.length) return null
  const issues = rule.latestIssues.map(issue => ({
    key: issue.runId, title: '配置 #' + issue.configurationId, reason: issue.reason,
    note: formatTime(issue.publishedAt), link: { label: '查看存档', to: '/full-archives/' + encodeURIComponent(issue.runId) }
  }))
  return <div className="rule-warning-inline"><WarningButton label={issues.length > 1 ? `规则失效 · ${issues.length} 个配置` : '规则失效'}
    note={`「${rule.name}」与以下配置最近一次全量比对的字段不匹配。`} issues={issues} /></div>
}

// Render outside the scrolling results table. Keep the preview short and let the dialog show every field.
function tipPosition(button: HTMLElement): CSSProperties {
  const rect = button.getBoundingClientRect()
  const width = Math.min(384, window.innerWidth - 24)
  const left = Math.max(12, Math.min(rect.left, window.innerWidth - width - 12))
  const above = rect.top > window.innerHeight - rect.bottom
  const space = above ? rect.top : window.innerHeight - rect.bottom
  return { left, width, maxHeight: Math.max(60, space - 20),
    ...(above ? { bottom: window.innerHeight - rect.top + 6 } : { top: rect.bottom + 6 }) }
}

function WarningButton({ label, note, issues }: { label: string; note: string; issues: Issue[] }) {
  const id = useId()
  const [tip, setTip] = useState<CSSProperties>()
  const [opened, setOpened] = useState(false)
  const trigger = useRef<HTMLButtonElement>(null)
  const dialog = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    if (!tip) return
    const dismiss = () => setTip(undefined)
    const onScroll = () => {
      const button = trigger.current
      if (button && document.activeElement === button) {
        // Keyboard focus can scroll a wide table after the focus event.
        const rect = button.getBoundingClientRect()
        if (rect.bottom > 0 && rect.top < window.innerHeight && rect.right > 0 && rect.left < window.innerWidth) {
          setTip(tipPosition(button))
          return
        }
      }
      dismiss()
    }
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') dismiss() }
    window.addEventListener('scroll', onScroll, true)
    window.addEventListener('resize', dismiss)
    window.addEventListener('keydown', onKey)
    return () => {
      window.removeEventListener('scroll', onScroll, true)
      window.removeEventListener('resize', dismiss)
      window.removeEventListener('keydown', onKey)
    }
  }, [tip])
  useEffect(() => {
    if (!opened) return
    const element = dialog.current!
    element.showModal()
    return () => element.close()
  }, [opened])
  return <>
    <button ref={trigger} type="button" className="rule-warning-button" aria-haspopup="dialog" aria-describedby={tip ? id : undefined}
      onMouseEnter={event => setTip(tipPosition(event.currentTarget))} onMouseLeave={() => setTip(undefined)}
      onFocus={event => { if (!opened) setTip(tipPosition(event.currentTarget)) }} onBlur={() => setTip(undefined)}
      onClick={() => { setTip(undefined); setOpened(true) }}>
      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5">
        <circle cx="8" cy="8" r="6.5" /><path d="M8 4.5v4.4M8 10.6v1.1" />
      </svg>{label}
    </button>
    {tip && !opened && createPortal(<div role="tooltip" id={id} className="rule-warning-tip" style={tip}>
      {issues.slice(0, 2).map(issue => <div key={issue.key}><strong>{issue.title}</strong><span>{issue.reason}</span></div>)}
      <small>点击查看全部原因</small>
    </div>, document.body)}
    {opened && createPortal(<dialog ref={dialog} aria-label="规则失效原因" className="record-query-dialog rule-warning-dialog"
      onCancel={event => { event.preventDefault(); setOpened(false) }}>
      <div className="record-query-header">
        <div><h2>规则失效原因</h2><p>{note}</p></div>
        <button type="button" className="button ghost small" onClick={() => setOpened(false)}>关闭</button>
      </div>
      <ol>{issues.map(issue => <li key={issue.key}>
        <div className="rule-warning-heading"><strong>{issue.title}</strong><span>{issue.note}</span>
          {issue.link && <Link className="row-link" to={issue.link.to} onClick={() => setOpened(false)}>{issue.link.label}</Link>}
        </div>
        <p>{issue.reason}</p>
      </li>)}</ol>
    </dialog>, document.body)}
  </>
}
