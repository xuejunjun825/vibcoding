/**
 * 逾期中心（R56 / DESIGN-ATTENTION-CENTER §4、§5、§7）。
 *
 * 契约三条：
 * - **只读聚合 + 一次提醒**：没有写接口，页面不改任何业务数据（提醒只产生通知与审计）；
 * - 三个读接口都是「页内探测型」读取——接口未上线（404/405）或越权（403）时页面走空态，
 *   不得弹全局 403 页，故一律 `silentForbidden: true`；
 * - `POST /attention/reminder-scan` 只有 ADMIN/PMO 能调（否则 403 `SCAN_FORBIDDEN`）。
 *   页面在按钮上是**禁用 + 说明**，越权时不把用户甩到 /403，所以这里也声明 silentForbidden，
 *   由页面把 403 渲染成「无提醒权限」，而不是一次整页跳转。
 *
 * 后端与前端并行开发：summary 可能缺 KPI 需要的派生字段（最久逾期天数 / 本周新增 / 待处理工时），
 * 这里只把契约字段归一化，缺的保持 `null`，由页面决定显示 `—` 还是用同源接口兜底，绝不编造。
 */
import { ApiError, http } from './client'
import { todayIso } from './retrospectives'

const DELIVER = '/api/deliver'

/* ---------------- 枚举与文案（唯一来源） ---------------- */

export type AttentionType = 'REQUIREMENT' | 'SPRINT' | 'DEFECT' | 'DEPLOY_ORDER' | 'RETRO_ACTION'

/** 五类逾期对象（§4 表；顺序即筛选器里的展示顺序） */
export const ATTENTION_TYPES: AttentionType[] = [
  'REQUIREMENT',
  'SPRINT',
  'DEFECT',
  'DEPLOY_ORDER',
  'RETRO_ACTION',
]

export const ATTENTION_TYPE_LABEL: Record<string, string> = {
  REQUIREMENT: '需求',
  SPRINT: '迭代',
  DEFECT: '缺陷',
  DEPLOY_ORDER: '发布单',
  RETRO_ACTION: '复盘措施',
}

export type AttentionSeverity = 'P0' | 'P1' | 'P2' | 'P3' | 'NONE'

/** P0<P1<P2<P3<NONE（服务端按此排序，筛选器也按此顺序） */
export const ATTENTION_SEVERITIES: AttentionSeverity[] = ['P0', 'P1', 'P2', 'P3', 'NONE']

export const SEVERITY_LABEL: Record<string, string> = {
  P0: 'P0 致命',
  P1: 'P1 严重',
  P2: 'P2 一般',
  P3: 'P3 轻微',
  NONE: '无等级',
}

/* ---------------- 类型 ---------------- */

export interface AttentionItem {
  id: number
  type: AttentionType | string
  /** 业务编号（DEMO-R-06 / DEMO-D-04 / RTO-DEMO-1 …），缺失时退化成 #id */
  code: string
  title: string
  status: string
  /** P0/P1/P2/P3/NONE；需求取 priority、缺陷取 severity、其他固定 NONE */
  severity: string
  ownerId: number | null
  ownerName: string
  domainId: number | null
  domainName: string
  /** YYYY-MM-DD；空串表示该对象没有承诺日期（理论上不会进逾期清单） */
  dueDate: string
  /** 服务端算好的逾期天数；缺失时按 dueDate 与本地日兜底（只用于展示） */
  overdueDays: number | null
  /** 服务端给的前端路由（/requirements/1 …）；缺失时按 type + id 兜底 */
  link: string
}

export interface AttentionList {
  items: AttentionItem[]
  total: number
}

export interface AttentionSummary {
  total: number
  byType: Record<string, number>
  bySeverity: Record<string, number>
  /**
   * 以下三个是「摘要若提供则直接用」的可选派生量（契约 §4 未列出，属于后端可扩展字段）：
   * 缺失时页面用同源接口兜底或显示 `—`，不在这里编造 0。
   */
  maxOverdueDays: number | null
  newThisWeek: number | null
  pendingHours: number | null
  generatedAt: string | null
}

export type WorkloadGroupBy = 'USER' | 'DOMAIN'

export interface WorkloadRow {
  /** USER 时是 userId，DOMAIN 时是 domainId（服务端原样透传给前端做 key） */
  key: string
  name: string
  /** 区间内任务 estimate_hours 之和（§5 R3） */
  totalHours: number
  /** 其中已 DONE 的部分 */
  doneHours: number
  overdueCount: number
  itemCount: number
}

export interface WorkloadView {
  from: string
  to: string
  groupBy: WorkloadGroupBy | string
  rows: WorkloadRow[]
}

export interface ReminderScanResult {
  /** 扫描到的逾期对象条数 */
  scanned: number
  /** 实际提醒到的人次（同日重复扫描为 0，§5 R4） */
  reminded: number
}

export interface AttentionFilterQuery {
  type?: string
  ownerId?: number | string
  domainId?: number | string
  severity?: string
}

export interface AttentionItemQuery {
  /**
   * 多选类型。按**重复参数**下发（type=REQUIREMENT&type=DEFECT）：单值时与契约 §4 的
   * `type=` 完全一致，多值时 Spring 的 `List<String>` 直接可用；若服务端只声明了
   * `String type`，最多退化成「只按第一个类型过滤」，不会因为 CSV 触发 400 校验失败。
   */
  type?: string[]
  ownerId?: number | string
  domainId?: number | string
  severity?: string
  /**
   * 「只看超期 N 天以上」。契约 §4 的 items 参数表**没有**这一项，
   * 前端仍按此名传（后端未实现时页面会降级为本页过滤并在页脚说明）。
   */
  minOverdueDays?: number | string
  page?: number
  size?: number
}

export interface WorkloadQuery {
  from?: string
  to?: string
  groupBy?: WorkloadGroupBy
}

/* ---------------- 归一化（接口壳未定时不白屏） ---------------- */

type Loose = Record<string, unknown>

function isObject(value: unknown): value is Loose {
  return typeof value === 'object' && value !== null
}

function num(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string' && value.trim()) {
    const parsed = Number(value)
    if (Number.isFinite(parsed)) return parsed
  }
  return null
}

function str(value: unknown): string | null {
  return typeof value === 'string' && value.trim() ? value : null
}

function toArray(body: unknown): unknown[] {
  if (Array.isArray(body)) return body
  if (isObject(body)) {
    for (const key of ['items', 'records', 'list', 'rows', 'data']) {
      const value = body[key]
      if (Array.isArray(value)) return value
    }
  }
  return []
}

/** 本地日相差天数（只用于 overdueDays 缺失时的展示兜底，服务端字段永远优先） */
export function daysBetween(fromIso: string, toIsoDate: string): number | null {
  const from = (fromIso ?? '').slice(0, 10)
  const to = (toIsoDate ?? '').slice(0, 10)
  if (!from || !to) return null
  const start = Date.parse(`${from}T00:00:00`)
  const end = Date.parse(`${to}T00:00:00`)
  if (Number.isNaN(start) || Number.isNaN(end)) return null
  return Math.round((end - start) / 86400000)
}

export function normalizeAttentionItem(raw: unknown, today = todayIso()): AttentionItem | null {
  if (!isObject(raw)) return null
  const id = num(raw.id ?? raw.objectId ?? raw.refId)
  if (id === null) return null
  const type = (str(raw.type) ?? '').toUpperCase()
  const dueDate = (str(raw.dueDate) ?? '').slice(0, 10)
  const overdueDays = num(raw.overdueDays) ?? (dueDate ? daysBetween(dueDate, today) : null)
  return {
    id,
    type,
    code: str(raw.code) ?? `#${id}`,
    title: str(raw.title) ?? '',
    status: str(raw.status) ?? '',
    severity: (str(raw.severity) ?? 'NONE').toUpperCase(),
    ownerId: num(raw.ownerId),
    ownerName: str(raw.ownerName) ?? '',
    domainId: num(raw.domainId),
    domainName: str(raw.domainName) ?? '',
    dueDate,
    overdueDays,
    link: str(raw.link) ?? '',
  }
}

/** summary：byType / bySeverity 一律补齐成完整键集（缺键=0，服务端未给整块=null 由页面判定） */
export function normalizeSummary(raw: unknown): AttentionSummary {
  const source: Loose = isObject(raw) ? raw : {}
  const byTypeRaw = isObject(source.byType) ? source.byType : {}
  const bySeverityRaw = isObject(source.bySeverity) ? source.bySeverity : {}
  const byType: Record<string, number> = {}
  for (const type of ATTENTION_TYPES) byType[type] = num(byTypeRaw[type]) ?? 0
  const bySeverity: Record<string, number> = {}
  for (const severity of ATTENTION_SEVERITIES) bySeverity[severity] = num(bySeverityRaw[severity]) ?? 0
  return {
    total: num(source.total ?? source.totalCount) ?? 0,
    byType,
    bySeverity,
    maxOverdueDays: num(source.maxOverdueDays ?? source.oldestOverdueDays),
    newThisWeek: num(source.newThisWeek ?? source.newOverdueThisWeek ?? source.weekNew),
    pendingHours: num(source.pendingHours ?? source.openHours),
    generatedAt: str(source.generatedAt),
  }
}

export function normalizeWorkloadRow(raw: unknown): WorkloadRow | null {
  if (!isObject(raw)) return null
  const idNum = num(raw.id)
  const key = str(raw.key) ?? (idNum !== null ? String(idNum) : null)
  const name = str(raw.name) ?? str(raw.ownerName) ?? str(raw.domainName)
  if (key === null && name === null) return null
  return {
    key: key ?? name ?? '',
    name: name ?? key ?? '',
    totalHours: num(raw.totalHours) ?? 0,
    doneHours: num(raw.doneHours) ?? 0,
    overdueCount: num(raw.overdueCount) ?? 0,
    itemCount: num(raw.itemCount) ?? 0,
  }
}

/* ---------------- 多类型合并（服务端 type 是单值参数） ---------------- */

/**
 * 每个类型最多取多少条再合并。
 *
 * 契约 §4 的 `type` 是**单值**参数（服务端 `@RequestParam(required = false) String type`），
 * 而页面要支持五类多选：这里按类型各取一页（上限 = 服务的 size 上限 100），合并后按契约排序
 * （overdueDays DESC → severity ASC → id ASC）再在本页分页。单类型时不走这条路，服务端分页。
 *
 * 代价：多选时每类最多 100 条（页脚会说明），且一次筛选最多 5 个请求。
 */
const MULTI_TYPE_PAGE_SIZE = 100

const SEVERITY_RANK: Record<string, number> = { P0: 0, P1: 1, P2: 2, P3: 3, NONE: 4 }

function compareItems(a: AttentionItem, b: AttentionItem): number {
  const days = (b.overdueDays ?? 0) - (a.overdueDays ?? 0)
  if (days !== 0) return days
  const rank = (SEVERITY_RANK[a.severity] ?? 4) - (SEVERITY_RANK[b.severity] ?? 4)
  if (rank !== 0) return rank
  return a.type === b.type ? a.id - b.id : String(a.type).localeCompare(String(b.type))
}

/** 多类型清单：按类型分取 + 去重 + 合并排序 + 本页切片（单类型请直接用 listAttentionItems） */
export async function listAttentionItemsByTypes(
  types: string[],
  query: Omit<AttentionItemQuery, 'type'> = {},
): Promise<AttentionList> {
  const size = Math.min(100, Math.max(1, Number(query.size) || 20))
  const page = Math.max(1, Math.floor(Number(query.page) || 1))
  const minDays = Number(query.minOverdueDays) || 0
  const pages = await Promise.all(
    types.map((type) =>
      listAttentionItems({ ...query, type: [type], page: 1, size: MULTI_TYPE_PAGE_SIZE }),
    ),
  )
  const seen = new Set<string>()
  const merged: AttentionItem[] = []
  for (const part of pages) {
    for (const item of part.items) {
      const key = `${item.type}:${item.id}`
      if (seen.has(key)) continue
      seen.add(key)
      if (minDays && item.overdueDays !== null && item.overdueDays < minDays) continue
      merged.push(item)
    }
  }
  merged.sort(compareItems)
  const start = (page - 1) * size
  return { items: merged.slice(start, start + size), total: merged.length }
}

/* ---------------- 端点 ---------------- */

/** GET /attention/items —— 逾期清单（探测型读取：404/405/403 交页面走空态） */
export async function listAttentionItems(
  params: AttentionItemQuery = {},
): Promise<AttentionList> {
  const body = await http.get<unknown>(
    `${DELIVER}/attention/items`,
    {
      type: params.type && params.type.length ? params.type : undefined,
      ownerId: params.ownerId,
      domainId: params.domainId,
      severity: params.severity,
      minOverdueDays: params.minOverdueDays,
      page: params.page,
      size: params.size,
    },
    { silentForbidden: true },
  )
  const items = toArray(body)
    .map((row) => normalizeAttentionItem(row))
    .filter((item): item is AttentionItem => item !== null)
  const total = isObject(body) ? num(body.total) : null
  return { items, total: total ?? items.length }
}

/**
 * GET /attention/summary —— KPI 唯一口径来自服务端，前端不二次统计。
 *
 * 服务端 summary 与 items **吃同一组筛选**（§5 R1 的「只算一次」），所以页面把当前筛选也带过来，
 * 否则 KPI 是全局数、清单是筛选后的数，两个数字对不上就是 bug。
 */
export async function getAttentionSummary(params: AttentionFilterQuery = {}): Promise<AttentionSummary> {
  const body = await http.get<unknown>(
    `${DELIVER}/attention/summary`,
    {
      type: params.type,
      ownerId: params.ownerId,
      domainId: params.domainId,
      severity: params.severity,
    },
    { silentForbidden: true },
  )
  return normalizeSummary(body)
}

/** 多份 summary 相加：byType / bySeverity 的键互不重叠，逐键相加即为并集的精确计数 */
export function mergeSummaries(parts: AttentionSummary[]): AttentionSummary {
  const byType: Record<string, number> = {}
  for (const type of ATTENTION_TYPES) byType[type] = 0
  const bySeverity: Record<string, number> = {}
  for (const severity of ATTENTION_SEVERITIES) bySeverity[severity] = 0
  let total = 0
  let maxOverdueDays: number | null = null
  let newThisWeek: number | null = null
  let pendingHours: number | null = null
  for (const part of parts) {
    total += part.total
    for (const type of ATTENTION_TYPES) byType[type] += part.byType[type] ?? 0
    for (const severity of ATTENTION_SEVERITIES) bySeverity[severity] += part.bySeverity[severity] ?? 0
    if (part.maxOverdueDays != null) {
      maxOverdueDays = Math.max(maxOverdueDays ?? 0, part.maxOverdueDays)
    }
    if (part.newThisWeek != null) newThisWeek = (newThisWeek ?? 0) + part.newThisWeek
    if (part.pendingHours != null) pendingHours = (pendingHours ?? 0) + part.pendingHours
  }
  return {
    total,
    byType,
    bySeverity,
    maxOverdueDays,
    newThisWeek,
    pendingHours,
    generatedAt: parts.find((part) => part.generatedAt)?.generatedAt ?? null,
  }
}

/** GET /attention/workload —— 按人/按域的区间工时（from/to 缺省时服务端取本周一~周日） */
export async function getWorkload(params: WorkloadQuery = {}): Promise<WorkloadView> {
  const body = await http.get<unknown>(
    `${DELIVER}/attention/workload`,
    { from: params.from, to: params.to, groupBy: params.groupBy },
    { silentForbidden: true },
  )
  const source: Loose = isObject(body) ? body : {}
  const rows = toArray(body)
    .map(normalizeWorkloadRow)
    .filter((row): row is WorkloadRow => row !== null)
  return {
    from: str(source.from) ?? params.from ?? '',
    to: str(source.to) ?? params.to ?? '',
    groupBy: str(source.groupBy) ?? params.groupBy ?? 'USER',
    rows,
  }
}

/**
 * POST /attention/reminder-scan —— 立即提醒（ADMIN/PMO）。
 *
 * 越权返回 403 `SCAN_FORBIDDEN`：不弹全局 403，页面把按钮转成禁用态并给原因。
 * 同日重复扫描返回 `reminded: 0`（§5 R4），页面据此显示「今日已提醒，无新增」。
 */
export async function scanReminders(): Promise<ReminderScanResult> {
  const body = await http.post<unknown>(
    `${DELIVER}/attention/reminder-scan`,
    {},
    { silentForbidden: true },
  )
  const source: Loose = isObject(body) ? body : {}
  return {
    scanned: num(source.scanned) ?? 0,
    reminded: num(source.reminded) ?? 0,
  }
}

/* ---------------- 判定与错误文案 ---------------- */

/** 单个对象的详情路由：优先用服务端 link，缺失时按 §4 的映射兜底 */
export function attentionLink(item: AttentionItem): string {
  const link = (item.link ?? '').trim()
  if (link.startsWith('/')) return link
  switch (String(item.type).toUpperCase()) {
    case 'REQUIREMENT':
      return `/requirements/${item.id}`
    case 'SPRINT':
      return `/iterations/${item.id}`
    case 'DEFECT':
      return `/defects/${item.id}`
    case 'DEPLOY_ORDER':
      return `/deploy-orders/${item.id}`
    case 'RETRO_ACTION':
      return `/retrospectives/${item.id}`
    default:
      return ''
  }
}

/** >7 天加粗（用户口径；与红色标记同时成立，便于一眼分出「刚逾期」和「逾期很久」） */
export function isSevereOverdue(item: AttentionItem): boolean {
  return (item.overdueDays ?? 0) > 7
}

/**
 * 接口尚未就绪（后端未上线/未部署）：404、405。
 *
 * 并行开发时第三种形态更常见：`/attention` 控制器还没注册，请求被同前缀的
 * `/attention/{id}` 之类抢先匹配，Spring 把非数字段当 long 转失败 →
 * 400 VALIDATION_FAILED 且 detail.reason 带 `Failed to convert value`。
 * 那是路由缺失而非调用方参数错，与 404/405 同待遇（走「尚未就绪」空态）。
 */
export function isEndpointMissing(error: unknown): boolean {
  if (!(error instanceof ApiError)) return false
  if (error.status === 404 || error.status === 405) return true
  if (error.code === 'HTTP_404' || error.code === 'HTTP_405') return true
  if (error.status === 400 && error.code === 'VALIDATION_FAILED') {
    const detail = error.detail
    const reason = isObject(detail) ? String(detail.reason ?? '') : ''
    return /Failed to convert value/i.test(reason)
  }
  return false
}

/** 越权（silentForbidden 拦下来的 403）：读不到就空态，不跳全局 403 */
export function isForbidden(error: unknown): boolean {
  return error instanceof ApiError && error.status === 403
}

/** 提醒接口的越权：403 或显式的 SCAN_FORBIDDEN 码 */
export function isScanForbidden(error: unknown): boolean {
  if (!(error instanceof ApiError)) return false
  return error.status === 403 || error.code === 'SCAN_FORBIDDEN'
}

/** 目录/域下拉不可用的错误文案（页面把它渲染成 select 的 empty 提示，不弹 toast） */
export function errorText(error: unknown): string {
  if (error instanceof ApiError) return error.message
  if (error instanceof Error) return error.message
  return '请求失败'
}
