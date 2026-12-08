import { useState } from 'react'
import type { DailySamples } from '../api/types'

/** Each entry is the exclusive sample number used to open that page. */
export function useSamplePagination(scope: string, useCursor: boolean) {
  const first = { scope, page: 0, anchors: [] as Array<number | undefined> }
  const [position, setPosition] = useState(first)
  const current = position.scope === scope ? position : first
  if (current !== position) setPosition(first)

  function changePage(page: number, samples?: DailySamples) {
    if (page === 0) {
      setPosition(first)
      return
    }
    let anchors = current.anchors
    if (useCursor && page === current.page + 1) {
      const last = samples?.page === current.page ? samples.items.at(-1)?.sampleNo : undefined
      anchors = anchors.slice(0, page)
      if (last != null && Number.isSafeInteger(last) && last > 0) anchors[page] = last
    }
    setPosition({ scope, page, anchors })
  }

  return { page: current.page, afterDiffNo: current.anchors[current.page], changePage }
}
