/**
 * 遗留缺陷处置（R55 / DESIGN-LEGACY-DEFECT §4）。
 *
 * 契约要点：
 * - 列表/汇总/历史是**页内探测型读取**——接口未上线（404/405）或越权（403）时
 *   页面走空态，不得弹全局 403 页，故三者都声明 `silentForbidden: true`。
 * - 写操作（登记/修改/结案）不加 silent：越权必须落到全局 /403。
 * - 后端与前端并行开发，列表/历史可能存在「平铺」与「{defect, disposition} 嵌套」两种壳，
 *   这里统一归一化（normalize*），页面只认归一化后的结构，避免接口形状微调就白屏。
 */
import { ApiError, http } from './client'
import { todayIso } from './retrospectives'
import type { Severity } from './types'

const DELIVER = '/api/deliver'

/* ---------------- 枚举与文案（唯一来源） ---------------- */

export type DispositionMeasure = 'FIX_NOW' | 'DEFER_TO_RELEASE' | 'WAIVE'
export type DispositionStatus = 'ACTIVE' | 'CLOSED' | 'SUPERSEDED'

export const DISPOSITION_MEASURES: DispositionMeasure[] = ['FIX_NOW', 'DEFER_TO_RELEASE', 'WAIVE']

export const MEASURE_LABEL: Record<string, string> = {
  FIX_NOW: '立刻修复',
  DEFER_TO_RELEASE: '顺延版本',
  WAIVE: '豁免放行',
}

/** 措施选择器的解释文案（登记弹层里逐项说明后果，避免只凭名词选处置） */
export const MEASURE_HINT: Record<string, string> = {
  FIX_NOW: '在本版本内修复；截止日到期未关闭即计为逾期',
  DEFER_TO_RELEASE: '顺延到指定目标版本修复；必须选一个未发布且不同于当前版本的目标版本',
  WAIVE: '带条件放行；原因至少 10 字，P0/P1 缺陷不允许豁免',
}

export const DISPOSITION_STATUS_LABEL: Record<string, string> = {
  ACTIVE: '在案',
  CLOSED: '已结案',
  SUPERSEDED: '已被取代',
}

/** 措施 pill 的色调（与 StatusPill 的 tone 语义对齐：默认/警告/危险） */
export const MEASURE_TONE: Record<string, 'default' | 'warning' | 'danger' | 'success'> = {
  FIX_NOW: 'success',
  DEFER_TO_RELEASE: 'warning',
  WAIVE: 'danger',
}

/* ---------------- 类型 ---------------- */

export interface LegacyDefectDisposition {
  id: number
  measure: DispositionMeasure | string
  reason: string
  closingCondition: string
  /** YYYY-MM-DD */
  dueDate: string
  targetReleaseId?: number | null
  targetReleaseCode?: string | null
  status: DispositionStatus | string
  /** 服务端判定：dueDate < 今天 且 ACTIVE；缺失时页面按同一规则兜底展示 */
  overdue?: boolean | null
  createdAt?: string | null
  createdByName?: string | null
  closedAt?: string | null
  closedByName?: string | null
  closeNote?: string | null
}

/** 列表行：缺陷本身 + 当前处置（未登记时 disposition 为 null） */
export interface LegacyDefectItem {
  defectId: number
  code: string
  title: string
  severity: Severity | string
  priority?: string | null
  status: string
  handlerId?: number | null
  handlerName?: string | null
  foundAt?: string | null
  releaseId?: number | null
  releaseCode?: string | null
  disposition: LegacyDefectDisposition | null
}

export interface LegacyDefectList {
  items: LegacyDefectItem[]
  total: number
}

/** 弹层/卡片所需的缺陷最小信息：列表行与详情页都能直接映射，不必把整行塞进组件 */
export interface LegacyDefectRef {
  id: number
  code: string
  title: string
  severity: string
  status: string
  releaseId?: number | null
  releaseCode?: string | null
}

export interface LegacyDefectSummary {
  total: number
  /** 遗留缺陷中尚未登记处置的数量 */
  pending: number
  fixNow: number
  defer: number
  waive: number
  overdue: number
}

export interface LegacyDefectQuery {
  releaseId?: number | string
  measure?: DispositionMeasure | '' | string
  status?: DispositionStatus | '' | string
  overdue?: boolean | 'true' | ''
  [key: string]: unknown
}

export interface DispositionPayload {
  measure: DispositionMeasure | string
  reason: string
  closingCondition: string
  /** YYYY-MM-DD */
  dueDate: string
  targetReleaseId?: number | null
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

function bool(value: unknown): boolean | null {
  if (typeof value === 'boolean') return value
  if (value === 'true') return true
  if (value === 'false') return false
  return null
}

export function normalizeDisposition(raw: unknown): LegacyDefectDisposition | null {
  if (!isObject(raw)) return null
  const id = num(raw.id ?? raw.dispositionId)
  if (id === null) return null
  return {
    id,
    measure: str(raw.measure) ?? '',
    reason: str(raw.reason) ?? '',
    closingCondition: str(raw.closingCondition) ?? '',
    dueDate: str(raw.dueDate) ?? '',
    targetReleaseId: num(raw.targetReleaseId),
    targetReleaseCode: str(raw.targetReleaseCode),
    status: str(raw.status) ?? 'ACTIVE',
    overdue: bool(raw.overdue),
    createdAt: str(raw.createdAt),
    createdByName: str(raw.createdByName ?? raw.createdBy),
    closedAt: str(raw.closedAt),
    closedByName: str(raw.closedByName),
    closeNote: str(raw.closeNote),
  }
}

export function normalizeLegacyDefect(raw: unknown): LegacyDefectItem | null {
  if (!isObject(raw)) return null
  // 兼容 {defect:{...}, disposition:{...}} 与平铺两种返回壳
  const defect = isObject(raw.defect) ? raw.defect : raw
  const defectId = num(defect.id ?? defect.defectId ?? raw.defectId)
  if (defectId === null) return null
  const dispositionRaw =
    raw.disposition ?? raw.currentDisposition ?? (isObject(raw.defect) ? raw.defect.disposition : null)
  return {
    defectId,
    code: str(defect.code) ?? `#${defectId}`,
    title: str(defect.title) ?? '',
    severity: str(defect.severity) ?? '',
    priority: str(defect.priority),
    status: str(defect.status) ?? '',
    handlerId: num(defect.handlerId),
    handlerName: str(defect.handlerName),
    foundAt: str(defect.foundAt),
    releaseId: num(defect.releaseId ?? raw.releaseId),
    releaseCode: str(defect.releaseCode ?? raw.releaseCode),
    disposition: normalizeDisposition(dispositionRaw),
  }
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

/* ---------------- 端点 ---------------- */

/** GET /defects/legacy —— 探测型读取：404/405/403 交页面走空态 */
export async function listLegacyDefects(params: LegacyDefectQuery): Promise<LegacyDefectList> {
  const body = await http.get<unknown>(
    `${DELIVER}/defects/legacy`,
    {
      releaseId: params.releaseId,
      measure: params.measure,
      status: params.status,
      overdue: params.overdue === '' ? undefined : params.overdue,
    },
    { silentForbidden: true },
  )
  const items = toArray(body)
    .map(normalizeLegacyDefect)
    .filter((item): item is LegacyDefectItem => item !== null)
  const total = isObject(body) ? num(body.total) : null
  return { items, total: total ?? items.length }
}

/** GET /defects/legacy/summary —— KPI 唯一口径来自服务端，前端不二次统计 */
export async function getLegacySummary(params: {
  releaseId?: number | string
}): Promise<LegacyDefectSummary> {
  const body = await http.get<unknown>(
    `${DELIVER}/defects/legacy/summary`,
    { releaseId: params.releaseId },
    { silentForbidden: true },
  )
  const source: Loose = isObject(body) ? body : {}
  const pick = (...keys: string[]): number => {
    for (const key of keys) {
      const value = num(source[key])
      if (value !== null) return value
    }
    return 0
  }
  return {
    total: pick('total', 'totalCount'),
    pending: pick('pending', 'pendingCount'),
    fixNow: pick('fixNow', 'fixNowCount'),
    defer: pick('defer', 'deferCount'),
    waive: pick('waive', 'waiveCount'),
    overdue: pick('overdue', 'overdueCount'),
  }
}

/** POST /defects/{id}/disposition —— 登记（一缺陷一 ACTIVE，冲突由服务端 409 裁决） */
export async function createDisposition(
  defectId: number | string,
  payload: DispositionPayload,
): Promise<LegacyDefectDisposition | null> {
  const body = await http.post<unknown>(`${DELIVER}/defects/${defectId}/disposition`, payload)
  return normalizeDisposition(body)
}

/** PUT /defects/dispositions/{id} —— 改处置（仅 ACTIVE；measure 变更按新规则重校） */
export async function updateDisposition(
  dispositionId: number | string,
  payload: DispositionPayload,
): Promise<LegacyDefectDisposition | null> {
  const body = await http.put<unknown>(
    `${DELIVER}/defects/dispositions/${dispositionId}`,
    payload,
  )
  return normalizeDisposition(body)
}

/** POST /defects/dispositions/{id}/close —— 结案（note 可选） */
export async function closeDisposition(
  dispositionId: number | string,
  note?: string,
): Promise<LegacyDefectDisposition | null> {
  const body = await http.post<unknown>(`${DELIVER}/defects/dispositions/${dispositionId}/close`, {
    note: note ?? '',
  })
  return normalizeDisposition(body)
}

/** GET /defects/{id}/dispositions —— 历史（含 SUPERSEDED/CLOSED），探测型读取 */
export async function listDefectDispositions(
  defectId: number | string,
): Promise<LegacyDefectDisposition[]> {
  const body = await http.get<unknown>(
    `${DELIVER}/defects/${defectId}/dispositions`,
    undefined,
    { silentForbidden: true },
  )
  return toArray(body)
    .map(normalizeDisposition)
    .filter((item): item is LegacyDefectDisposition => item !== null)
}

/* ---------------- 判定与错误文案 ---------------- */

/**
 * 处置是否逾期：优先用服务端 `overdue`，缺失时按「仍在案且截止日早于今天」自算。
 * 与 `retrospectives.isRetroActionOverdue` 同一口径（服务端字段优先，绝不改判）。
 */
export function isDispositionOverdue(
  disposition: LegacyDefectDisposition,
  today = todayIso(),
): boolean {
  if (typeof disposition.overdue === 'boolean') return disposition.overdue
  if (disposition.status !== 'ACTIVE') return false
  const due = (disposition.dueDate ?? '').slice(0, 10)
  if (!due) return false
  return due < today
}

/** 结案后不再计入逾期（服务端同理），列表用它决定是否标红 */
export function isLegacyOverdue(item: LegacyDefectItem, today = todayIso()): boolean {
  if (!item.disposition) return false
  return isDispositionOverdue(item.disposition, today)
}

/**
 * 接口尚未就绪（后端未上线/未部署）：404、405。
 *
 * 另有第三种形态，并行开发时最常见：控制器还没注册 `/defects/legacy`，请求被
 * `/defects/{id}` 抢先匹配，Spring 把 `legacy` 转 long 失败 → 400 VALIDATION_FAILED，
 * detail.reason 里带 `Failed to convert value`。那是路由缺失而不是调用方参数错，
 * 因此与 404/405 同等对待（页面走「尚未就绪」空态，而不是给用户一条报错）。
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

function detailField(detail: unknown, key: string): string {
  if (!isObject(detail)) return ''
  const value = detail[key]
  if (value === null || value === undefined) return ''
  return Array.isArray(value) ? value.join('、') : String(value)
}

/**
 * 契约 §5 错误码 → 中文（页面内联展示，409 不弹 toast）。
 * 未识别的错误码回落到服务端 message，再回落到 HTTP 语义文案。
 */
export function dispositionErrorText(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return error instanceof Error && error.message ? error.message : '操作失败，请稍后重试'
  }
  if (isEndpointMissing(error)) {
    return `遗留处置接口尚未就绪（HTTP ${error.status}）：后端上线后本操作自动可用，当前不会写入任何本地假数据`
  }
  switch (error.code) {
    case 'DISPOSITION_EXISTS':
      return '该缺陷已有在案处置：请用「改处置」修订，或先结案再重新登记'
    case 'RELEASE_NOT_PUBLISHED':
      return `只能对已发布版本中的缺陷登记处置（当前版本状态：${
        detailField(error.detail, 'releaseStatus') || '非 PUBLISHED'
      }）`
    case 'DEFECT_ALREADY_CLOSED':
      return '缺陷已关闭，不能再登记或修改处置（如需继续跟踪请先重新打开缺陷）'
    case 'TARGET_RELEASE_INVALID':
      return '目标版本无效：必须是未发布、且不同于缺陷当前版本的版本'
    case 'WAIVE_FORBIDDEN_SEVERITY':
      return `P0/P1 缺陷不允许豁免放行（当前严重度：${
        detailField(error.detail, 'severity') || 'P0/P1'
      }），请改选「立刻修复」或「顺延版本」`
    case 'VALIDATION_FAILED': {
      const allowed = detailField(error.detail, 'allowed')
      return allowed
        ? `提交内容未通过校验：处置措施只能是 ${allowed}`
        : error.message || '提交内容未通过校验，请检查后重试'
    }
    default:
      return error.message || `操作失败（HTTP ${error.status || '网络异常'}）`
  }
}
