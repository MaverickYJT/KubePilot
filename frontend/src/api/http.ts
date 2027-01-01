import axios from 'axios'
import type { ApiEnvelope } from '../types/api'

export const http = axios.create({
  baseURL: '/api/v1',
  timeout: 60000,
  headers: { Accept: 'application/json' },
})

class ApiResponseError extends Error {
  code: string | number | undefined
  status: number | undefined

  constructor(message: string, code: string | number | undefined, status?: number) {
    super(message)
    this.name = 'ApiResponseError'
    this.code = code
    this.status = status
  }
}

http.interceptors.response.use(
  (response) => {
    const body = response.data as ApiEnvelope<unknown> | undefined
    if (!body || typeof body !== 'object' || body instanceof Blob) return response
    if (body.error) {
      return Promise.reject(new ApiResponseError(body.error.message || body.message || 'API 请求失败', body.code ?? body.error.code, response.status))
    }
    if (body.code !== undefined && body.code !== 'success' && body.code !== 0 && body.code !== 200 && body.code !== '0' && body.code !== '200') {
      return Promise.reject(new ApiResponseError(body.message || 'API 请求失败', body.code, response.status))
    }
    return response
  },
)

export function isConflict(error: unknown): boolean {
  if (axios.isAxiosError(error) && error.response?.status === 409) return true
  return (error as { status?: number } | null)?.status === 409
}

export function isNotFound(error: unknown): boolean {
  if (axios.isAxiosError(error) && error.response?.status === 404) return true
  return (error as { status?: number } | null)?.status === 404
}

export function errorMessage(error: unknown): string {
  if (axios.isAxiosError(error)) {
    const body = error.response?.data as ApiEnvelope<unknown> | undefined
    if (body && typeof body === 'object' && !(body instanceof Blob)) {
      const message = body.message || body.error?.message
      if (message) return message
    }
    if (error.code === 'ECONNABORTED') return '请求超时，请稍后重试'
    if (error.response) return `服务返回 ${error.response.status}`
    return '无法连接后端服务，请确认服务已启动'
  }
  return error instanceof Error && error.message ? error.message : '未知错误'
}

export function unwrap<T>(body: ApiEnvelope<T>): T {
  if (body.data === undefined || body.data === null) throw new Error('API 未返回数据')
  return body.data
}
