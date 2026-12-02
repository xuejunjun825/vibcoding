/**
 * r54 需求池「可保存视图」端点与定义规范化（契约 docs/teamflow/DESIGN-POOL-QUERY.md §4.2）。
 *
 * 约定：
 * - 视图列表/详情是**页内可选能力**：后端未上线（404/405）时页面降级为「视图功能未上线」，
 *   因此 list/get 显式带 `silentForbidden`（L23 约定：探测不得把人踹到全局 /403）。
 * - 写操作同样带 `silentForbidden`：重名 409、非属主 403、定义非法 400 都要在
 *   SaveViewDialog / 下拉里就地显示中文，而不是跳到 /403 打断页面。
 * - `definition` 只允许 §4.1 白名单键；未知键在**应用/保存前**被丢弃（不向前端白名单外发送），
 *   列只保留需求池可显示列白名单。
 *
 * 页面只调用这里的方法，不直接拼 URL（同 `api/req.ts` 约定）。
 */
import { ApiError, http } from './client'

const REQ = '/api/req'
const VIEWS = `${REQ}/requirements/views`

export type PoolViewScope = 'PRIVATE' | 'SHARED'
export type PoolViewFilterValue = string | number | boolean | Array<string | number>
export type PoolViewFilters = Record<string, PoolViewFilterValue>

export interface PoolViewSort {
  by: string
  desc: boolean
}

/** §4.2 规范形：{"version":1,"filters":{...},"sort":{by,desc},"columns":[...]} */
export interface PoolViewDefinition {
  version: 1
  filters: PoolViewFilters
  sort: PoolViewSort
  columns: string[]
}

export interface PoolView {
  id: number
  name: string
  scope: PoolViewScope
  ownerId: number
  ownerName?: string
  definition: PoolViewDefinition
  isDefault: boolean
  createdAt?: string
  updatedAt?: string
}

export interface PoolViewCreatePayload {
  name: string
  scope: PoolViewScope
  definition: PoolViewDefinition
  isDefault?: boolean
}

export interface PoolViewUpdatePayload {
  name?: string
  scope?: PoolViewScope
  definition?: PoolViewDefinition
  isDefault?: boolean
}

/**
 * §4.1 白名单的基础参数名。顺序即规范形 `filters` 的键序，
 * 保证同一组筛选无论从 URL 还是 definition 进来都得到逐字节相同的 JSON。
 */
export const POOL_VIEW_FILTER_KEYS = [
  'type',
  'keyword',
  'status',
  'priority',
  'ownerId',
  'domainId',
  'vendorId',
  'parentId',
  'releaseId',
  'projectId',
  'productId',
  'moduleId',
  'sprintId',
  'dateFrom',
  'dateTo',
  'overdue',
] as const

export type PoolViewFilterKey = (typeof POOL_VIEW_FILTER_KEYS)[number]

/** 多值参数（逗号串 / 数组 → IN） */
export const POOL_VIEW_MULTI_KEYS = ['type', 'status', 'priority', 'ownerId', 'domainId', 'vendorId'] as const

const MULTI_KEYS = new Set<string>(POOL_VIEW_MULTI_KEYS)
const NUMBER_KEYS = new Set([
  'ownerId',
  'domainId',
  'vendorId',
  'parentId',
  'releaseId',
  'productId',
  'moduleId',
  'sprintId',
])
const BOOLEAN_KEYS = new Set(['overdue'])
const OPERATOR_SUFFIXES = ['__in', '__ne', '__isnull'] as const

/**
 * 需求池可显示列白名单（与后端 `PoolViewViews.COLUMNS` 逐项对齐，§4.2）：
 * 导出固定列 + 列表页人读列 ownerName/domainName/vendorName/createdAt。
 * 后端对未知列是**静默裁剪**，这里保持一致以免把别人的列弄丢。
 */
export const POOL_VIEW_COLUMNS: ReadonlyArray<{ key: string; label: string }> = [
  { key: 'code', label: '编号' },
  { key: 'type', label: '类型' },
  { key: 'status', label: '状态' },
  { key: 'priority', label: '优先级' },
  { key: 'title', label: '标题' },
  { key: 'parentCode', label: '父需求编号' },
  { key: 'domainId', label: '业务域 ID' },
  { key: 'assigneeVendorId', label: '承接厂商 ID' },
  { key: 'ownerUserId', label: '负责人 ID' },
  { key: 'estimateDays', label: '预估人天' },
  { key: 'actualDays', label: '实际人天' },
  { key: 'mrUrl', label: 'MR 链接' },
  { key: 'expectedDeliveryDate', label: '期望交付日' },
  { key: 'planEndDate', label: '计划完成日' },
  { key: 'updatedAt', label: '更新时间' },
  { key: 'projectId', label: '项目 ID' },
  { key: 'projectCode', label: '项目编号' },
  { key: 'projectName', label: '项目' },
  { key: 'productId', label: '产品 ID' },
  { key: 'productName', label: '产品' },
  { key: 'moduleId', label: '模块 ID' },
  { key: 'moduleName', label: '模块' },
  { key: 'sprintId', label: '迭代 ID' },
  { key: 'sprintName', label: '迭代' },
  { key: 'ownerName', label: '负责人' },
  { key: 'domainName', label: '业务域' },
  { key: 'vendorName', label: '厂商' },
  { key: 'createdAt', label: '创建时间' },
]

const COLUMN_KEYS = new Set(POOL_VIEW_COLUMNS.map((column) => column.key))

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function splitValues(raw: unknown): string[] {
  if (Array.isArray(raw)) {
    return raw.flatMap((item) => splitValues(item))
  }
  if (typeof raw === 'number' || typeof raw === 'boolean') return [String(raw)]
  if (typeof raw !== 'string') return []
  return raw
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean)
}

function parseBoolean(raw: unknown): boolean | null {
  if (typeof raw === 'boolean') return raw
  if (raw === 'true' || raw === '1') return true
  if (raw === 'false' || raw === '0') return false
  return null
}

function normalizeScalar(base: string, raw: unknown): string | number | boolean | null {
  if (BOOLEAN_KEYS.has(base)) return parseBoolean(raw)
  if (NUMBER_KEYS.has(base)) {
    const numeric = Number(raw)
    return Number.isFinite(numeric) ? numeric : null
  }
  const text = typeof raw === 'string' ? raw.trim() : String(raw ?? '').trim()
  return text || null
}

function normalizeMulti(base: string, raw: unknown): Array<string | number> {
  const values = splitValues(raw)
  if (NUMBER_KEYS.has(base)) {
    return values
      .map((value) => Number(value))
      .filter((value): value is number => Number.isFinite(value))
  }
  return values
}

function assignFilter(target: PoolViewFilters, key: string, raw: unknown): void {
  if (raw === undefined || raw === null) return
  const base = key.replace(/(__in|__ne|__isnull)$/, '')
  if (key !== base) {
    if (key.endsWith('__isnull')) {
      const value = parseBoolean(raw)
      if (value !== null) target[key] = value
      return
    }
    if (key.endsWith('__in') || key.endsWith('__ne')) {
      if (!baseIsKnown(base)) return
      const values = normalizeMulti(base, raw)
      if (values.length) target[key] = values
      return
    }
    return
  }
  if (MULTI_KEYS.has(base)) {
    const values = normalizeMulti(base, raw)
    if (values.length) target[key] = values
    return
  }
  const value = normalizeScalar(base, raw)
  if (value !== null && value !== '') target[key] = value
}

function baseIsKnown(base: string): boolean {
  return (POOL_VIEW_FILTER_KEYS as readonly string[]).includes(base)
}

/**
 * 把任意来源（URL 字符串、definition JSON）的筛选规范化为 §4.2 结构：
 * 多值键 → 数组，ID → number，overdue/__isnull → boolean，空串/未知键丢弃。
 */
export function normalizeViewFilters(raw: unknown): PoolViewFilters {
  const source = isPlainObject(raw) ? raw : {}
  const target: PoolViewFilters = {}
  for (const base of POOL_VIEW_FILTER_KEYS) {
    if (Object.prototype.hasOwnProperty.call(source, base)) assignFilter(target, base, source[base])
    for (const suffix of OPERATOR_SUFFIXES) {
      const key = `${base}${suffix}`
      if (Object.prototype.hasOwnProperty.call(source, key)) assignFilter(target, key, source[key])
    }
  }
  // 自定义字段：cf_<code> / cf_<code>__in|__gte|__lte|__ne，值保持字符串（R50 契约）
  const cfKeys = Object.keys(source)
    .filter((key) => key.startsWith('cf_'))
    .sort()
  for (const key of cfKeys) {
    const value = source[key]
    const text = Array.isArray(value) ? splitValues(value).join(',') : String(value ?? '').trim()
    if (text) target[key] = text
  }
  return target
}

/** definition → URL query 字符串（数组用逗号串，布尔用 true/false） */
export function flattenViewFilters(filters: unknown): Record<string, string> {
  const normalized = normalizeViewFilters(filters)
  const flat: Record<string, string> = {}
  for (const [key, value] of Object.entries(normalized)) {
    if (Array.isArray(value)) {
      if (value.length) flat[key] = value.join(',')
    } else if (typeof value === 'boolean') {
      flat[key] = value ? 'true' : 'false'
    } else {
      flat[key] = String(value)
    }
  }
  return flat
}

export function normalizeViewColumns(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  const columns: string[] = []
  for (const item of raw) {
    if (typeof item === 'string' && COLUMN_KEYS.has(item) && !columns.includes(item)) columns.push(item)
  }
  return columns
}

/**
 * definition 规范形：缺省 version=1、sort.updatedAt/desc、columns=[]（空列 = 页面默认列）。
 * 未知键/未知列被丢弃，不会把 §4.1 白名单外的参数发给后端。
 */
export function normalizeViewDefinition(raw: unknown): PoolViewDefinition {
  const source = isPlainObject(raw) ? raw : {}
  const sortRaw = isPlainObject(source.sort) ? source.sort : {}
  const by = typeof sortRaw.by === 'string' && sortRaw.by.trim() ? sortRaw.by.trim() : 'updatedAt'
  const desc = typeof sortRaw.desc === 'boolean' ? sortRaw.desc : true
  return {
    version: 1,
    filters: normalizeViewFilters(source.filters),
    sort: { by, desc },
    columns: normalizeViewColumns(source.columns),
  }
}

/** 从当前 URL filters 生成可保存的定义（页面「保存为新视图」用） */
export function definitionFromFilters(
  filters: unknown,
  sort: PoolViewSort = { by: 'updatedAt', desc: true },
  columns: string[] = [],
): PoolViewDefinition {
  return normalizeViewDefinition({ version: 1, filters, sort, columns })
}

/** 下拉里的「N 个筛选条件」说明 */
export function viewDefinitionSummary(definition: PoolViewDefinition | null | undefined): string {
  const count = definition ? Object.keys(normalizeViewFilters(definition.filters)).length : 0
  return count ? `${count} 个筛选条件` : '无筛选条件'
}

/* ---------------- HTTP ---------------- */

function isProbeFailure(cause: unknown): boolean {
  return cause instanceof ApiError && (cause.status === 404 || cause.status === 405)
}

/** 列表：`?scope=ALL`（默认）| PRIVATE | SHARED；404/405 表示端点未上线 */
export async function listPoolViews(scope: PoolViewScope | 'ALL' = 'ALL'): Promise<PoolView[]> {
  const response = await http.get<PoolView[] | { items?: PoolView[] }>(
    VIEWS,
    { scope },
    { silentForbidden: true },
  )
  if (Array.isArray(response)) return response
  return Array.isArray(response?.items) ? response.items : []
}

/** 详情：他人 PRIVATE 或跨租户 → 404（页面据此显示「视图不存在」并清掉 viewId） */
export function getPoolView(id: number): Promise<PoolView> {
  return http.get<PoolView>(`${VIEWS}/${id}`, undefined, { silentForbidden: true })
}

export function createPoolView(payload: PoolViewCreatePayload): Promise<PoolView> {
  return http.post<PoolView>(VIEWS, payload, { silentForbidden: true })
}

export function updatePoolView(id: number, payload: PoolViewUpdatePayload): Promise<PoolView> {
  return http.put<PoolView>(`${VIEWS}/${id}`, payload, { silentForbidden: true })
}

export function removePoolView(id: number): Promise<void> {
  return http.del<void>(`${VIEWS}/${id}`, { silentForbidden: true })
}

/** 设默认：契约用 PUT `{isDefault:true}`，服务端在同一事务里清掉本用户其它默认 */
export function setDefaultPoolView(id: number): Promise<PoolView> {
  return http.put<PoolView>(`${VIEWS}/${id}`, { isDefault: true }, { silentForbidden: true })
}

/** 视图接口是否未上线（仅列表探测使用；详情 404 表示「视图不存在」） */
export function isPoolViewFeatureUnavailable(cause: unknown): boolean {
  return isProbeFailure(cause)
}

/**
 * 列表探测的更宽判据：**旧部署**还没有 PoolViewController 时，`/requirements/views`
 * 会先命中 `/requirements/{id}`，GET 变成 400「请求无法解析」、POST 变成 405。
 * 列表探测本身没有用户入参（scope 固定 ALL），所以这只能是「端点没按契约部署」，
 * 与 404/405 一样降级为「视图功能未上线」，而不是把 400 当参数错误甩给用户。
 */
export function isPoolViewProbeUnavailable(cause: unknown): boolean {
  if (isProbeFailure(cause)) return true
  return cause instanceof ApiError && cause.status === 400
}

const VIEW_ERROR_TEXT: Record<string, string> = {
  POOL_VIEW_NAME_TAKEN: '视图名称已存在：同一账号下不能重名，请换一个名称',
  DUPLICATE_VIEW_NAME: '视图名称已存在：同一账号下不能重名，请换一个名称',
  INVALID_VIEW_DEFINITION: '视图定义不合法：只允许筛选/排序/列白名单内的键，请清空筛选后重试',
  NOT_VIEW_OWNER: '只有视图创建人（或平台管理员/PMO）可以修改这个视图',
  SHARED_VIEW_REQUIRES_ADMIN: '共享视图只有平台管理员/PMO 可以创建或维护，请改存为私有视图',
  FORBIDDEN: '没有管理需求池视图的权限',
  VALIDATION_FAILED: '视图参数不合法：名称必填（≤64 字），范围只能是 PRIVATE / SHARED',
}

/** 视图写操作的中文可读错误（409/403/400 逐个给原因，未登记码回退服务端 message） */
export function poolViewErrorMessage(cause: unknown): string {
  if (cause instanceof ApiError) {
    if (cause.code && VIEW_ERROR_TEXT[cause.code]) return VIEW_ERROR_TEXT[cause.code]
    if (cause.status === 409) return '视图名称已存在：同一账号下不能重名，请换一个名称'
    if (cause.status === 403) return '没有权限修改这个视图（只有创建人或管理员可以操作）'
    if (cause.status === 400) return '视图定义不合法：请检查名称与筛选条件后重试'
    if (cause.status === 404) return '视图不存在或已被删除'
    if (cause.status === 405) return '视图功能未上线，暂不能保存视图'
    if (cause.status === 0) return '无法连接服务，请确认网关已启动后重试'
    return cause.message || '保存视图失败，请稍后重试'
  }
  return cause instanceof Error && cause.message ? cause.message : '保存视图失败，请稍后重试'
}
