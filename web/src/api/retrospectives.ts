import { ApiError, http, type RequestOptions } from './client'
import type { PageResponse } from './types'

/**
 * 项目复盘（R51，契约 docs/teamflow/20261202-r51-retrospective/DESIGN-RETROSPECTIVE.md §4）。
 *
 * 约定：
 * - 主数据（列表/详情/写操作）不声明 `silentForbidden`，越权必须落到全局 /403；
 * - 反查类（需求/版本下的复盘 tab）与 KPI 探测是「读不到也不阻断」的可选探测，
 *   一律 `silentForbidden: true`，404/403 由页面降级成空态；
 * - 服务端字段以 camelCase 为准，这里仍做一层防御性整形：后端未就绪（404）
 *   或字段名漂移时页面不能白屏，也不能把「逾期」判错。
 */
const REQ = '/api/req'

export type RetroType = 'PHASE' | 'INCIDENT'
export type RetroStatus = 'DRAFT' | 'IN_PROGRESS' | 'REVIEWING' | 'CLOSED' | 'CANCELLED'
export type RetroTriggerReason = 'BIG_RELEASE' | 'ROLLBACK' | 'P0_DEFECT' | 'P1_DEFECT' | 'MANUAL'
export type RetroActionStatus = 'OPEN' | 'DOING' | 'DONE' | 'VERIFIED' | 'CANCELLED'
export type RetroTransitionAction = 'start' | 'submit_review' | 'close' | 'cancel'

export const RETRO_TYPES: RetroType[] = ['PHASE', 'INCIDENT']
export const RETRO_STATUSES: RetroStatus[] = ['DRAFT', 'IN_PROGRESS', 'REVIEWING', 'CLOSED', 'CANCELLED']
export const RETRO_TRIGGER_REASONS: RetroTriggerReason[] = [
  'BIG_RELEASE',
  'ROLLBACK',
  'P0_DEFECT',
  'P1_DEFECT',
  'MANUAL',
]
export const RETRO_ACTION_STATUSES: RetroActionStatus[] = ['OPEN', 'DOING', 'DONE', 'VERIFIED', 'CANCELLED']

export const RETRO_TYPE_TEXT: Record<RetroType, string> = {
  PHASE: '阶段复盘',
  INCIDENT: '故障复盘',
}

export const RETRO_STATUS_TEXT: Record<RetroStatus, string> = {
  DRAFT: '草稿',
  IN_PROGRESS: '进行中',
  REVIEWING: '待评审',
  CLOSED: '已关闭',
  CANCELLED: '已取消',
}

export const RETRO_TRIGGER_REASON_TEXT: Record<RetroTriggerReason, string> = {
  BIG_RELEASE: '大版本发布',
  ROLLBACK: '线上回滚',
  P0_DEFECT: 'P0 缺陷',
  P1_DEFECT: 'P1 缺陷',
  MANUAL: '手动发起',
}

export const RETRO_ACTION_STATUS_TEXT: Record<RetroActionStatus, string> = {
  OPEN: '待处理',
  DOING: '进行中',
  DONE: '已完成',
  VERIFIED: '已验证',
  CANCELLED: '已取消',
}

export const RETRO_TRANSITION_TEXT: Record<RetroTransitionAction, string> = {
  start: '开始复盘',
  submit_review: '提交评审',
  close: '关闭复盘',
  cancel: '取消复盘',
}

/** PHASE 只接受这两个触发原因；INCIDENT 只接受其余三个 + 手动（契约 §5） */
export const PHASE_TRIGGER_REASONS: RetroTriggerReason[] = ['BIG_RELEASE', 'MANUAL']
export const INCIDENT_TRIGGER_REASONS: RetroTriggerReason[] = [
  'ROLLBACK',
  'P0_DEFECT',
  'P1_DEFECT',
  'MANUAL',
]

/** R6：这三类故障复盘提交评审前必须有附件（事故报告） */
export const INCIDENT_REPORT_REQUIRED_REASONS: RetroTriggerReason[] = [
  'ROLLBACK',
  'P0_DEFECT',
  'P1_DEFECT',
]

export type RetroTone = 'primary' | 'success' | 'warning' | 'danger' | 'info' | 'neutral'

const STATUS_TONE: Record<RetroStatus, RetroTone> = {
  DRAFT: 'neutral',
  IN_PROGRESS: 'primary',
  REVIEWING: 'warning',
  CLOSED: 'success',
  CANCELLED: 'neutral',
}

const ACTION_STATUS_TONE: Record<RetroActionStatus, RetroTone> = {
  OPEN: 'info',
  DOING: 'primary',
  DONE: 'success',
  VERIFIED: 'success',
  CANCELLED: 'neutral',
}

const TRIGGER_TONE: Record<RetroTriggerReason, RetroTone> = {
  BIG_RELEASE: 'primary',
  ROLLBACK: 'danger',
  P0_DEFECT: 'danger',
  P1_DEFECT: 'warning',
  MANUAL: 'info',
}

export function retroStatusTone(value: string): RetroTone {
  return STATUS_TONE[value as RetroStatus] ?? 'neutral'
}

export function retroActionTone(value: string): RetroTone {
  return ACTION_STATUS_TONE[value as RetroActionStatus] ?? 'neutral'
}

export function retroTypeTone(value: string): RetroTone {
  return value === 'INCIDENT' ? 'danger' : 'primary'
}

export function retroTriggerTone(value: string): RetroTone {
  return TRIGGER_TONE[value as RetroTriggerReason] ?? 'info'
}

/** 状态文字：未知枚举宁可显示原文，也不猜成某个中文状态 */
export function retroStatusText(value?: string | null): string {
  if (!value) return '—'
  return RETRO_STATUS_TEXT[value as RetroStatus] ?? value
}

export function retroTypeText(value?: string | null): string {
  if (!value) return '—'
  return RETRO_TYPE_TEXT[value as RetroType] ?? value
}

export function retroTriggerText(value?: string | null): string {
  if (!value) return '—'
  return RETRO_TRIGGER_REASON_TEXT[value as RetroTriggerReason] ?? value
}

export function retroActionStatusText(value?: string | null): string {
  if (!value) return '—'
  return RETRO_ACTION_STATUS_TEXT[value as RetroActionStatus] ?? value
}

export interface RetroActionStats {
  total: number
  open: number
  done: number
  verified: number
  overdue: number
}

export interface RetroActionRow {
  id: number
  seq: number
  content: string
  ownerUserId: number | null
  ownerName: string | null
  dueDate: string | null
  verifyMethod: string | null
  status: RetroActionStatus
  /** 服务端算的逾期；缺失时页面用 `isRetroActionOverdue` 兜底 */
  overdue?: boolean
  reminderSentAt: string | null
  escalatedAt: string | null
  completedAt: string | null
  verifiedBy: number | null
  verifiedByName: string | null
  verifiedAt: string | null
}

export interface RetroRequirementRef {
  id: number
  code: string
  title: string
  status: string | null
  priority: string | null
}

export interface RetroAttachment {
  id: number
  fileName: string
  fileSize?: number | null
  size?: number | null
  uploadedBy?: number | null
  uploadedAt?: string | null
  createdAt?: string | null
}

export interface RetroRow {
  id: number
  code: string
  type: RetroType
  title: string
  projectId: number | null
  projectName: string | null
  releaseId: number | null
  releaseName: string | null
  triggerReason: RetroTriggerReason
  status: RetroStatus
  ownerUserId: number | null
  ownerName: string | null
  actionStats: RetroActionStats
  createdAt: string
  updatedAt: string
  closedAt: string | null
}

export interface RetroDetail extends RetroRow {
  /** 展示用：项目名 / 版本编号 / 负责人姓名（后端 LEFT JOIN 取） */
  projectName: string | null
  releaseCode: string | null
  ownerName: string | null
  objective: string
  actual: string
  highlights: string
  problems: string
  risks: string
  incidentScope: string
  requirements: RetroRequirementRef[]
  actions: RetroActionRow[]
  customFields?: Record<string, unknown> | null
  attachments?: RetroAttachment[]
  /** 服务端可能直接下发可执行流转；没有时页面按状态+权限自行推导 */
  allowedTransitions?: string[]
}

export interface RetroListQuery {
  type?: string
  status?: string
  projectId?: number | string
  releaseId?: number | string
  ownerUserId?: number | string
  overdue?: boolean | string
  page?: number
  size?: number
  [key: string]: unknown
}

export interface RetroCreatePayload {
  type: RetroType
  title: string
  projectId?: number | null
  releaseId?: number | null
  triggerReason: RetroTriggerReason
  ownerUserId?: number | null
  requirementIds?: number[]
}

export interface RetroUpdatePayload {
  title?: string
  objective?: string | null
  actual?: string | null
  highlights?: string | null
  problems?: string | null
  risks?: string | null
  incidentScope?: string | null
  ownerUserId?: number | null
}

export interface RetroActionPayload {
  content: string
  ownerUserId?: number | null
  dueDate?: string | null
  verifyMethod?: string | null
  status?: RetroActionStatus
}

export interface RetroCreated {
  id: number
  code: string
}

/* ---------------- 防御性整形 ---------------- */

function asRecord(raw: unknown): Record<string, unknown> {
  return raw !== null && typeof raw === 'object' ? (raw as Record<string, unknown>) : {}
}

function readString(source: Record<string, unknown>, keys: string[]): string {
  for (const key of keys) {
    const value = source[key]
    if (typeof value === 'string' && value.trim() !== '') return value
  }
  return ''
}

function readNullableString(source: Record<string, unknown>, keys: string[]): string | null {
  const value = readString(source, keys)
  return value === '' ? null : value
}

function readNumber(source: Record<string, unknown>, keys: string[]): number | null {
  for (const key of keys) {
    const value = source[key]
    if (typeof value === 'number' && Number.isFinite(value)) return value
    if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) {
      return Number(value)
    }
  }
  return null
}

function readBoolean(source: Record<string, unknown>, keys: string[]): boolean | undefined {
  for (const key of keys) {
    const value = source[key]
    if (typeof value === 'boolean') return value
  }
  return undefined
}

function readArray(source: Record<string, unknown>, keys: string[]): unknown[] {
  for (const key of keys) {
    const value = source[key]
    if (Array.isArray(value)) return value
  }
  return []
}

function toStatus(raw: string): RetroStatus {
  return RETRO_STATUSES.includes(raw as RetroStatus) ? (raw as RetroStatus) : 'DRAFT'
}

function toType(raw: string): RetroType {
  return RETRO_TYPES.includes(raw as RetroType) ? (raw as RetroType) : 'PHASE'
}

function toTriggerReason(raw: string): RetroTriggerReason {
  return RETRO_TRIGGER_REASONS.includes(raw as RetroTriggerReason)
    ? (raw as RetroTriggerReason)
    : 'MANUAL'
}

function toActionStatus(raw: string): RetroActionStatus {
  return RETRO_ACTION_STATUSES.includes(raw as RetroActionStatus)
    ? (raw as RetroActionStatus)
    : 'OPEN'
}

/** 今天（本地）的 YYYY-MM-DD：逾期判定的统一口径，避免每处各写一次 new Date() */
export function todayIso(): string {
  const now = new Date()
  const month = String(now.getMonth() + 1).padStart(2, '0')
  const day = String(now.getDate()).padStart(2, '0')
  return `${now.getFullYear()}-${month}-${day}`
}

/**
 * 措施是否逾期：优先用服务端的 `overdue`，缺失时按「未完成且截止日早于今天」自算。
 * DONE/VERIFIED/CANCELLED 一律不算逾期（与契约 §3.2 的口径一致）。
 */
export function isRetroActionOverdue(action: RetroActionRow, today = todayIso()): boolean {
  if (typeof action.overdue === 'boolean') return action.overdue
  if (action.status === 'DONE' || action.status === 'VERIFIED' || action.status === 'CANCELLED') return false
  const due = (action.dueDate ?? '').slice(0, 10)
  if (!due) return false
  return due < today
}

function normalizeActionStats(raw: unknown, actions: RetroActionRow[]): RetroActionStats {
  const source = asRecord(raw)
  const hasExplicit = ['total', 'open', 'done', 'verified', 'overdue'].some((key) => key in source)
  if (!hasExplicit) {
    return {
      total: actions.length,
      open: actions.filter((item) => item.status === 'OPEN' || item.status === 'DOING').length,
      done: actions.filter((item) => item.status === 'DONE').length,
      verified: actions.filter((item) => item.status === 'VERIFIED').length,
      overdue: actions.filter((item) => isRetroActionOverdue(item)).length,
    }
  }
  return {
    total: readNumber(source, ['total']) ?? actions.length,
    open: readNumber(source, ['open', 'openCount']) ?? 0,
    done: readNumber(source, ['done', 'doneCount']) ?? 0,
    verified: readNumber(source, ['verified', 'verifiedCount']) ?? 0,
    overdue: readNumber(source, ['overdue', 'overdueCount']) ?? 0,
  }
}

function normalizeAction(raw: unknown, index: number): RetroActionRow {
  const source = asRecord(raw)
  return {
    id: readNumber(source, ['id', 'actionId']) ?? index + 1,
    seq: readNumber(source, ['seq', 'seqNo']) ?? index + 1,
    content: readString(source, ['content', 'text']),
    ownerUserId: readNumber(source, ['ownerUserId', 'ownerId']),
    ownerName: readNullableString(source, ['ownerName', 'owner']),
    dueDate: readNullableString(source, ['dueDate', 'due_date']),
    verifyMethod: readNullableString(source, ['verifyMethod', 'verify_method']),
    status: toActionStatus(readString(source, ['status']).toUpperCase()),
    overdue: readBoolean(source, ['overdue', 'isOverdue']),
    reminderSentAt: readNullableString(source, ['reminderSentAt']),
    escalatedAt: readNullableString(source, ['escalatedAt']),
    completedAt: readNullableString(source, ['completedAt']),
    verifiedBy: readNumber(source, ['verifiedBy']),
    verifiedByName: readNullableString(source, ['verifiedByName']),
    verifiedAt: readNullableString(source, ['verifiedAt']),
  }
}

function normalizeRequirement(raw: unknown): RetroRequirementRef {
  const source = asRecord(raw)
  const id = readNumber(source, ['id', 'requirementId']) ?? 0
  return {
    id,
    code: readString(source, ['code']) || `#${id}`,
    title: readString(source, ['title']),
    status: readNullableString(source, ['status']),
    priority: readNullableString(source, ['priority']),
  }
}

function normalizeAttachment(raw: unknown): RetroAttachment {
  const source = asRecord(raw)
  return {
    id: readNumber(source, ['id', 'attachmentId']) ?? 0,
    fileName: readString(source, ['fileName', 'name']),
    fileSize: readNumber(source, ['fileSize', 'size']),
    size: readNumber(source, ['size', 'fileSize']),
    uploadedBy: readNumber(source, ['uploadedBy', 'createdBy']),
    uploadedAt: readNullableString(source, ['uploadedAt', 'createdAt']),
    createdAt: readNullableString(source, ['createdAt']),
  }
}

function normalizeRow(raw: unknown): RetroRow {
  const source = asRecord(raw)
  const id = readNumber(source, ['id', 'retroId', 'retrospectiveId']) ?? 0
  const actions = readArray(source, ['actions']).map(normalizeAction)
  return {
    id,
    code: readString(source, ['code']) || `RTO-${id}`,
    type: toType(readString(source, ['type']).toUpperCase()),
    title: readString(source, ['title']),
    projectId: readNumber(source, ['projectId']),
    projectName: readNullableString(source, ['projectName']),
    releaseId: readNumber(source, ['releaseId']),
    releaseName: readNullableString(source, ['releaseName', 'releaseCode']),
    triggerReason: toTriggerReason(readString(source, ['triggerReason', 'trigger_reason']).toUpperCase()),
    status: toStatus(readString(source, ['status']).toUpperCase()),
    ownerUserId: readNumber(source, ['ownerUserId', 'ownerId']),
    ownerName: readNullableString(source, ['ownerName', 'owner']),
    actionStats: normalizeActionStats(source.actionStats ?? source.stats, actions),
    createdAt: readString(source, ['createdAt', 'created_at']),
    updatedAt: readString(source, ['updatedAt', 'updated_at']) || readString(source, ['createdAt', 'created_at']),
    closedAt: readNullableString(source, ['closedAt']),
  }
}

function normalizeDetail(raw: unknown): RetroDetail {
  const source = asRecord(raw)
  const row = normalizeRow(raw)
  const actions = readArray(source, ['actions']).map(normalizeAction)
  return {
    ...row,
    projectName: row.projectName ?? readNullableString(source, ['projectName']),
    releaseCode: readNullableString(source, ['releaseCode']) ?? row.releaseName,
    ownerName: row.ownerName ?? readNullableString(source, ['ownerName']),
    actionStats: normalizeActionStats(source.actionStats ?? source.stats, actions),
    objective: readString(source, ['objective']),
    actual: readString(source, ['actual']),
    highlights: readString(source, ['highlights']),
    problems: readString(source, ['problems']),
    risks: readString(source, ['risks']),
    incidentScope: readString(source, ['incidentScope', 'incident_scope']),
    requirements: readArray(source, ['requirements', 'requirementRefs']).map(normalizeRequirement),
    actions,
    customFields:
      source.customFields !== null && typeof source.customFields === 'object'
        ? (source.customFields as Record<string, unknown>)
        : null,
    attachments: readArray(source, ['attachments']).map(normalizeAttachment),
    allowedTransitions: readArray(source, ['allowedTransitions', 'allowedActions'])
      .filter((item): item is string => typeof item === 'string'),
    updatedAt: readString(source, ['updatedAt', 'updated_at']) || row.updatedAt,
    closedAt: readNullableString(source, ['closedAt']),
  }
}

/** 列表接口可能返回数组或分页对象；反查接口两种都可能出现 */
function normalizePage(raw: unknown): PageResponse<RetroRow> {
  if (Array.isArray(raw)) {
    const items = raw.map(normalizeRow)
    return { items, total: items.length, page: 1, size: items.length }
  }
  const source = asRecord(raw)
  const items = readArray(source, ['items', 'records', 'list', 'rows']).map(normalizeRow)
  return {
    items,
    total: readNumber(source, ['total']) ?? items.length,
    page: readNumber(source, ['page']) ?? 1,
    size: readNumber(source, ['size']) ?? items.length,
  }
}

function normalizeRows(raw: unknown): RetroRow[] {
  return normalizePage(raw).items
}

/* ---------------- 接口 ---------------- */

export function listRetrospectives(
  params: RetroListQuery = {},
  extra?: Partial<RequestOptions>,
): Promise<PageResponse<RetroRow>> {
  const query: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === '') continue
    query[key] = key === 'overdue' ? (value === true || value === 'true' ? 'true' : 'false') : value
  }
  return http
    .get<unknown>(`${REQ}/retrospectives`, query, extra)
    .then((raw) => normalizePage(raw))
}

export function getRetrospective(id: number | string): Promise<RetroDetail> {
  return http.get<unknown>(`${REQ}/retrospectives/${id}`).then(normalizeDetail)
}

export function createRetrospective(payload: RetroCreatePayload): Promise<RetroCreated> {
  return http.post<unknown>(`${REQ}/retrospectives`, payload).then((raw) => {
    const source = asRecord(raw)
    const id = readNumber(source, ['id', 'retroId', 'retrospectiveId']) ?? 0
    return { id, code: readString(source, ['code']) || `RTO-${id || ''}`.trim() }
  })
}

export function updateRetrospective(
  id: number | string,
  payload: RetroUpdatePayload,
): Promise<RetroDetail> {
  return http
    .put<unknown>(`${REQ}/retrospectives/${id}`, payload)
    .then((raw) => normalizeDetail(raw ?? { id }))
}

export function addRetroAction(
  id: number | string,
  payload: RetroActionPayload,
): Promise<RetroActionRow> {
  return http
    .post<unknown>(`${REQ}/retrospectives/${id}/actions`, payload)
    .then((raw) => normalizeAction(raw, 0))
}

export function updateRetroAction(
  id: number | string,
  actionId: number | string,
  payload: Partial<RetroActionPayload>,
): Promise<RetroActionRow> {
  return http
    .put<unknown>(`${REQ}/retrospectives/${id}/actions/${actionId}`, payload)
    .then((raw) => normalizeAction(raw, 0))
}

export function deleteRetroAction(
  id: number | string,
  actionId: number | string,
): Promise<void> {
  return http.del<void>(`${REQ}/retrospectives/${id}/actions/${actionId}`)
}

export function transitionRetrospective(
  id: number | string,
  action: RetroTransitionAction,
): Promise<void> {
  return http.post<void>(`${REQ}/retrospectives/${id}/transitions`, { action })
}

/**
 * 版本下的复盘（只读反查）。契约写的是**单数** `/release/{id}/retrospectives`，
 * 但同域既有接口都是复数 `/releases/...`；先按契约打，404 时回落复数，
 * 后端两条都实现后这里自然只剩一次请求。探测失败一律降级为空列表。
 */
export function listReleaseRetrospectives(releaseId: number | string): Promise<RetroRow[]> {
  return http
    .get<unknown>(`${REQ}/release/${releaseId}/retrospectives`, undefined, { silentForbidden: true })
    .then(normalizeRows)
    .catch((error: unknown) => {
      if (!isNotFound(error)) throw error
      return http
        .get<unknown>(`${REQ}/releases/${releaseId}/retrospectives`, undefined, {
          silentForbidden: true,
        })
        .then(normalizeRows)
    })
}

export function listRequirementRetrospectives(requirementId: number | string): Promise<RetroRow[]> {
  return http
    .get<unknown>(`${REQ}/requirements/${requirementId}/retrospectives`, undefined, {
      silentForbidden: true,
    })
    .then(normalizeRows)
}

function isNotFound(error: unknown): boolean {
  return error instanceof ApiError ? error.status === 404 : false
}

/* ---------------- 错误码 → 人话 ---------------- */

export const RETRO_ERROR_TEXT: Record<string, string> = {
  RETRO_TRIGGER_NOT_MET: '触发条件不满足：这次复盘的类型与触发原因对不上',
  RETRO_ACTIONS_OPEN: '还有未完成的改进措施，先完成或取消才能关闭复盘',
  RETRO_CLOSED: '复盘已关闭，正文与措施都不能再修改',
  RETRO_INCIDENT_REPORT_REQUIRED: '故障类复盘提交评审前必须上传事故报告附件（至少 1 个）',
  FIELD_REQUIRED: '有必填的自定义字段未填写，请补齐「扩展信息」后再试',
  FIELD_OPTION_INVALID: '自定义字段的选项值不合法，请重新选择',
  FORBIDDEN: '你没有该操作的权限',
  NOT_FOUND: '复盘不存在，或你没有查看权限（跨项目/跨租户一律按不存在处理）',
  NETWORK_ERROR: '无法连接服务，请确认网关已启动后重试',
}

function detailText(detail: unknown): string {
  if (typeof detail === 'string') return detail.trim()
  if (detail !== null && typeof detail === 'object') {
    const source = detail as Record<string, unknown>
    for (const key of ['message', 'reason', 'hint', 'text']) {
      const value = source[key]
      if (typeof value === 'string' && value.trim()) return value.trim()
    }
  }
  return ''
}

/** 409 RETRO_ACTIONS_OPEN 的 detail 是「未完成措施的 seq」，用于把拒绝原因说具体 */
export function openActionSeqs(detail: unknown): number[] {
  const collect = (value: unknown): number[] => {
    if (!Array.isArray(value)) return []
    const seqs: number[] = []
    for (const item of value) {
      if (typeof item === 'number' && Number.isFinite(item)) seqs.push(item)
      else if (typeof item === 'string' && /^\d+$/.test(item)) seqs.push(Number(item))
      else if (item !== null && typeof item === 'object') {
        const source = item as Record<string, unknown>
        const seq = typeof source.seq === 'number' ? source.seq : Number(source.seq ?? NaN)
        if (Number.isFinite(seq)) seqs.push(seq)
      }
    }
    return seqs
  }
  if (Array.isArray(detail)) return collect(detail)
  if (detail !== null && typeof detail === 'object') {
    const source = detail as Record<string, unknown>
    for (const key of ['openSeqs', 'seqs', 'actions', 'openActions']) {
      const seqs = collect(source[key])
      if (seqs.length) return seqs
    }
  }
  return []
}

export function retroMessage(error: unknown): string {
  if (error instanceof ApiError) {
    const detail = detailText(error.detail)
    if (error.code === 'RETRO_ACTIONS_OPEN') {
      const seqs = openActionSeqs(error.detail)
      return seqs.length
        ? `还有 ${seqs.length} 条改进措施未完成（#${seqs.join('、#')}），先完成或取消再关闭`
        : RETRO_ERROR_TEXT.RETRO_ACTIONS_OPEN
    }
    if (error.code === 'RETRO_TRIGGER_NOT_MET') {
      return detail ? `触发条件不满足：${detail}` : RETRO_ERROR_TEXT.RETRO_TRIGGER_NOT_MET
    }
    if (error.code === 'RETRO_INCIDENT_REPORT_REQUIRED') {
      return detail
        ? `${RETRO_ERROR_TEXT.RETRO_INCIDENT_REPORT_REQUIRED}（${detail}）`
        : RETRO_ERROR_TEXT.RETRO_INCIDENT_REPORT_REQUIRED
    }
    if (error.code === 'RETRO_CLOSED') {
      return detail ? `${RETRO_ERROR_TEXT.RETRO_CLOSED}（${detail}）` : RETRO_ERROR_TEXT.RETRO_CLOSED
    }
    const known = RETRO_ERROR_TEXT[error.code]
    if (known) return detail ? `${known}（${detail}）` : known
    if (error.status === 404) return RETRO_ERROR_TEXT.NOT_FOUND
    if (error.status === 403) return RETRO_ERROR_TEXT.FORBIDDEN
    if (error.status === 400 && detail) return detail
    return detail || error.message || '请求失败，请稍后重试'
  }
  const status = (error as { status?: number } | null)?.status
  if (status === 404) return RETRO_ERROR_TEXT.NOT_FOUND
  return (error as Error | null)?.message || '请求失败，请稍后重试'
}

/** 列表/详情的 404 区分「服务未上线」与「无权查看」：登录后一律 404 的只有未实现的情况 */
export function isServiceMissing(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404
}

export function isForbiddenError(error: unknown): boolean {
  return error instanceof ApiError && (error.status === 403 || error.isForbidden)
}
