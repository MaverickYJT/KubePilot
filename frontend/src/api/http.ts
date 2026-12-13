import axios, { type AxiosError } from 'axios'
import type { ApiEnvelope } from '../types/api'

export const http = axios.create({
  baseURL: '/api/v1',
  timeout: 12000,
  headers: { Accept: 'application/json' },
})

class ApiResponseError extends Error {
  code: string | number | undefined

  constructor(message: string, code: string | number | undefined) {
    super(message)
    this.name = 'ApiResponseError'
    this.code = code
  }
}

http.interceptors.response.use(
  (response) => {
    const body = response.data as ApiEnvelope<unknown> | undefined
    if (body && body.error) {
      return Promise.reject(new ApiResponseError(body.error.message || 'API 请求失败', body.code ?? body.error.code))
    }
    if (body && body.code !== undefined && body.code !== 'success' && body.code !== 0 && body.code !== 200 && body.code !== '0' && body.code !== '200') {
      return Promise.reject(new ApiResponseError(body.message || 'API 请求失败', body.code))
    }
    return response
  },
)

export function isConflict(error: unknown): boolean {
  return axios.isAxiosError(error) && error.response?.status === 409
}

export function errorMessage(error: unknown): string {
  if (axios.isAxiosError(error)) {
    const axiosError = error as AxiosError<ApiEnvelope<unknown>>
    return axiosError.response?.data?.message
      || axiosError.response?.data?.error?.message
      || (axiosError.response ? `服务返回 ${axiosError.response.status}` : '无法连接后端服务')
  }
  return error instanceof Error ? error.message : '未知错误'
}

export function unwrap<T>(body: ApiEnvelope<T>): T {
  if (body.data === undefined || body.data === null) throw new Error('API 未返回数据')
  return body.data
}
