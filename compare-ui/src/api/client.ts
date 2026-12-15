import type { ApiError } from './types'

export class RequestError extends Error {
  constructor(public status: number, public body: ApiError) { super(body.message) }
  get code() { return this.body.code }
  get traceId() { return this.body.traceId }
  get analysis() { return this.body.analysis }
}

export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers)
  if (!(init?.body instanceof FormData) && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json')
  const response = await fetch(path, { ...init, headers })
  if (!response.ok) {
    const body = await response.json().catch(() => ({ code: 'HTTP_ERROR', message: '请求失败' })) as ApiError
    throw new RequestError(response.status, body)
  }
  if (response.status === 204) return undefined as T
  return response.json() as Promise<T>
}

export async function download(path: string, fallbackFilename: string): Promise<void> {
  const response = await fetch(path)
  if (!response.ok) {
    const body = await response.json().catch(() => ({ code: 'HTTP_ERROR', message: '请求失败' })) as ApiError
    throw new RequestError(response.status, body)
  }
  const disposition = response.headers.get('Content-Disposition') ?? ''
  const encoded = disposition.match(/filename\*\s*=\s*UTF-8''([^;]+)/i)?.[1]
  const quoted = disposition.match(/filename\s*=\s*"([^"]+)"/i)?.[1]
  let filename = quoted ?? fallbackFilename
  if (encoded) {
    try { filename = decodeURIComponent(encoded) } catch { filename = quoted ?? fallbackFilename }
  }
  downloadBlob(await response.blob(), filename)
}

export function downloadBlob(blob: Blob, filename: string): void {
  const objectUrl = URL.createObjectURL(blob)
  try {
    const anchor = document.createElement('a')
    anchor.href = objectUrl
    anchor.download = filename
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
  } finally {
    URL.revokeObjectURL(objectUrl)
  }
}

export function query(path: string, values: Record<string, string | number | undefined | null>) {
  const params = new URLSearchParams()
  Object.entries(values).forEach(([key, value]) => { if (value !== undefined && value !== null && value !== '') params.set(key, String(value)) })
  const text = params.toString()
  return text ? `${path}?${text}` : path
}

// getRandomValues also works on internal HTTP pages where randomUUID is unavailable.
export function requestIdentity() {
  const bytes = crypto.getRandomValues(new Uint8Array(16)); bytes[6] = (bytes[6] & 15) | 64; bytes[8] = (bytes[8] & 63) | 128
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}
