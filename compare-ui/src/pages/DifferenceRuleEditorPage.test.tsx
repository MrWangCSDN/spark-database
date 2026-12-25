import { http, HttpResponse } from 'msw'
import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Route, Routes } from 'react-router-dom'
import { renderPage } from '../test/render'
import { server } from '../test/server'
import { DifferenceRuleEditorPage } from './DifferenceRuleEditorPage'

const rule = { name: '旧规则', conditionSql: 'difference_type=3', action: 'ROW', fields: [],
  enabled: true, configurationIds: [34], version: 7, ruleId: 'prior' }
const longSql = "a.memo='" + '账'.repeat(65_536 - "a.memo='😀'".length) + "😀'"

test.each(['new', 'prior'])('preserves a long condition through validation and save (%s)', async mode => {
  const user = userEvent.setup()
  const requests: unknown[] = []
  const save = async ({ request }: { request: Request }) => {
    requests.push(await request.json())
    return HttpResponse.json(rule)
  }
  server.use(
    http.get('/api/configurations', () => HttpResponse.json({
      items: [{ bcompIndex: 34, name: '账户', sampleLimit: -1 }], page: 0, size: 20, total: 1
    })),
    http.get('/api/difference-rules/prior', () => HttpResponse.json(rule)),
    http.post('/api/difference-rules/validate', async ({ request }) => {
      requests.push(await request.json())
      return HttpResponse.json({ valid: true, referencedFields: ['memo'] })
    }),
    http.post('/api/difference-rules', save),
    http.put('/api/difference-rules/prior', save)
  )
  renderPage(<Routes>
    <Route path="/difference-rules/new" element={<DifferenceRuleEditorPage />} />
    <Route path="/difference-rules/:ruleId" element={<DifferenceRuleEditorPage />} />
    <Route path="/difference-rules" element={<div>已返回列表</div>} />
  </Routes>, '/difference-rules/' + mode)

  const input = await screen.findByRole('textbox', { name: 'SQL 条件' })
  expect(input).not.toHaveAttribute('maxlength')
  if (mode === 'new') {
    await user.type(screen.getByLabelText('规则名称'), rule.name)
    await user.selectOptions(screen.getByLabelText('处理动作'), 'ROW')
    await user.click(await screen.findByRole('checkbox', { name: '选择 账户 #34' }))
  } else {
    expect(input).toHaveValue(rule.conditionSql)
    await user.clear(input)
  }
  const validate = screen.getByRole('button', { name: '校验规则' })
  const submit = screen.getByRole('button', { name: '保存规则' })
  await user.click(input)
  await user.paste(longSql + '1')
  expect(input).toHaveValue(longSql + '1')
  expect(input).toHaveAttribute('aria-invalid', 'true')
  expect(screen.getByText(/超出 1 个字符/)).toBeVisible()
  expect(validate).toBeDisabled()
  expect(submit).toBeDisabled()
  expect(requests).toHaveLength(0)

  await user.keyboard('{Backspace}')
  await user.paste('  ')
  expect(input).toHaveValue(longSql + '  ')
  expect(screen.getByText('65,536 / 65,536')).toBeVisible()
  await user.click(validate)
  expect(await screen.findByText(/规则校验通过/)).toBeVisible()
  await user.click(submit)
  expect(await screen.findByText('已返回列表')).toBeVisible()
  const expected = { name: rule.name, conditionSql: longSql, action: 'ROW', fields: [],
    enabled: true, configurationIds: [34], ...(mode === 'prior' ? { version: 7 } : {}) }
  expect(requests).toEqual([expected, expected])
})
