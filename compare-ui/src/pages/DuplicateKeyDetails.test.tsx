import { http, HttpResponse } from 'msw'
import { screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { DuplicateKeyDetails } from './DuplicateKeyDetails'
import { renderPage } from '../test/render'
import { server } from '../test/server'

test('pins the filter revision and pages each side independently, resetting both pages on key change', async () => {
  const base = '/api/full-archives/run1'
  const groups = [1, 2].map(keyRef => ({ keyRef, businessKey: JSON.stringify([keyRef]),
    keys: [{ name: 'id', value: String(keyRef) }], duplicateOriginCount: 12, duplicateDestinationCount: 13,
    originSamples: 11, destinationSamples: 11 }))
  const reads: string[] = []
  server.use(
    http.get(base + '/duplicate-keys', ({ request }) => {
      const params = new URL(request.url).searchParams
      expect(params.get('view')).toBe('remaining')
      return HttpResponse.json({ items: groups, page: 0, size: 20, total: 2, filterId: 'revision-1' })
    }),
    http.get(base + '/duplicate-keys/:id', ({ request, params }) => {
      const query = new URL(request.url).searchParams
      expect(query.get('filterId')).toBe('revision-1')
      expect(query.get('view')).toBe('remaining')
      const left = Number(query.get('originPage')), right = Number(query.get('destinationPage'))
      reads.push([params.id, left, right].join('/'))
      const side = (page: number, isOrigin: boolean) => ({ size: 10, page, total: 11, items: [{
        sampleNo: page + 1,detail: { fields: [{ name: 'amount',
          originValue: isOrigin ? 'left-' + page : null, destinationValue: isOrigin ? null : 'right-' + page }] }
      }] })
      return HttpResponse.json({ group: groups[Number(params.id)-1], origin: side(left,true), destination: side(right,false) })
    })
  )
  renderPage(<DuplicateKeyDetails base={base} view="remaining" names={{ origin:'A', destination:'B' }} />)
  const user = userEvent.setup()
  await screen.findByText('left-0')
  await user.click(within(screen.getByRole('group', { name: 'B 样本分页' })).getByRole('button', { name: '下一页' }))
  expect(await screen.findByText('right-1')).toBeVisible()
  expect(screen.getByText('left-0')).toBeVisible()
  await user.click(within(screen.getByRole('group', { name: 'A 样本分页' })).getByRole('button', { name: '下一页' }))
  await screen.findByText('left-1')
  await user.click(screen.getByRole('button', { name: 'id=2' }))
  expect(await screen.findByText('right-0')).toBeVisible()
  expect(reads).toEqual(['1/0/0','1/0/1','1/1/1','2/0/0'])
})
