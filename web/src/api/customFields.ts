/**
 * 自定义字段（R50）。
 * 契约见 docs/teamflow/DESIGN-CUSTOM-FIELDS.md §4：
 * - 管理员定义：/api/req/admin/custom-fields
 * - 业务侧读写：/api/req/custom-fields/{effective,values}
 *
 * 错误码 → 中文提示在本文件收敛（服务端 message 可能是英文或缺失），
 * 页面统一用 `customFieldMessage(err)`，不要各自拼文案。
 */
import { ApiError, http } from './client'

const REQ = '/api/req'

/** 业务对象白名单（DESIGN §3.1，与后端 MenuRegistry 同值） */
export type BizType =
  | 'REQUIREMENT'
  | 'DEFECT'
  | 'TASK'
  | 'TEST_CASE'
  | 'RELEASE'
  | 'DEPLOY_ORDER'
  // R51：项目复盘（bizId = retrospective.id），后端白名单见 DESIGN-RETROSPECTIVE §3.4
  | 'RETROSPECTIVE'

/** 字段类型（DESIGN §3.1） */
export type ValueType = 'TEXT' | 'TEXTAREA' | 'NUMBER' | 'DATE' | 'SELECT' | 'MULTI_SELECT' | 'USER'

export interface CustomFieldOption {
  value: string
  label: string
}

export interface CustomFieldDef {
  id: number
  bizType: BizType
  /** 租户内同一 bizType 唯一，形如 `cost_center`（小写 + 下划线） */
  code: string
  name: string
  valueType: ValueType
  required: boolean
  defaultValue?: string | null
  /** 仅 SELECT / MULTI_SELECT */
  options?: CustomFieldOption[] | null
  /** null = 租户级（全部项目）；非空 = 只有该项目生效 */
  scopeProjectId?: number | null
  enabled: boolean
  sortNo?: number
  createdAt?: string
  updatedAt?: string
}

/** 单字段值：TEXT/TEXTAREA/USER 是字符串，NUMBER 是数字，MULTI_SELECT 是字符串数组 */
export type CustomFieldValue = string | number | string[] | null

/** `{fieldCode: value}`，按 sortNo 排序（对象键序由接口保证，页面不重排） */
export type CustomFieldValueMap = Record<string, CustomFieldValue>

export interface CustomFieldCreatePayload {
  bizType: BizType
  code: string
  name: string
  valueType: ValueType
  required?: boolean
  defaultValue?: string | null
  options?: CustomFieldOption[] | null
  scopeProjectId?: number | null
  sortNo?: number
}

/** code / valueType / bizType / scopeProjectId 不可改（DESIGN §4 R2） */
export interface CustomFieldUpdatePayload {
  name?: string
  required?: boolean
  defaultValue?: string | null
  options?: CustomFieldOption[] | null
  enabled?: boolean
  sortNo?: number
}

export interface CustomFieldDeleteResult {
  deletedValues?: number
}

interface DefWire extends Omit<CustomFieldDef, 'required' | 'enabled' | 'options'> {
  required?: boolean | number
  enabled?: boolean | number
  options?: CustomFieldOption[] | string | null
}

type ListWire<T> = T[] | { items?: T[]; fields?: T[] } | null | undefined

function boolOf(value: unknown, fallback = false): boolean {
  if (value === undefined || value === null) return fallback
  if (typeof value === 'boolean') return value
  if (typeof value === 'number') return value !== 0
  return value === '1' || value === 'true'
}

function optionsOf(raw: DefWire['options']): CustomFieldOption[] {
  if (!raw) return []
  if (Array.isArray(raw)) {
    return raw
      .map((item) => ({ value: String(item?.value ?? ''), label: String(item?.label ?? item?.value ?? '') }))
      .filter((item) => item.value !== '')
  }
  if (typeof raw === 'string') {
    try {
      const parsed: unknown = JSON.parse(raw)
      return optionsOf(parsed as DefWire['options'])
    } catch {
      return []
    }
  }
  return []
}

function normalizeDef(raw: DefWire): CustomFieldDef {
  return {
    ...raw,
    required: boolOf(raw.required),
    enabled: boolOf(raw.enabled, true),
    options: optionsOf(raw.options),
    defaultValue: raw.defaultValue ?? null,
    scopeProjectId: raw.scopeProjectId ?? null,
    sortNo: raw.sortNo ?? 0,
  }
}

function asDefList(raw: ListWire<DefWire>): CustomFieldDef[] {
  if (Array.isArray(raw)) return raw.map(normalizeDef)
  const list = raw?.items ?? raw?.fields ?? []
  return list.map(normalizeDef)
}

/** 定义列表（管理员）。失败按主数据请求处理：交回页面渲染 ErrorState。 */
export function listFields(params: {
  bizType: BizType
  projectId?: number | null
  enabled?: boolean
}): Promise<CustomFieldDef[]> {
  return http
    .get<ListWire<DefWire>>(`${REQ}/admin/custom-fields`, {
      bizType: params.bizType,
      projectId: params.projectId ?? undefined,
      enabled: params.enabled === undefined ? undefined : params.enabled ? 'true' : 'false',
    })
    .then(asDefList)
}

export function createField(payload: CustomFieldCreatePayload): Promise<CustomFieldDef> {
  return http
    .post<DefWire>(`${REQ}/admin/custom-fields`, payload)
    .then((row) => normalizeDef(row))
}

export function updateField(id: number, payload: CustomFieldUpdatePayload): Promise<CustomFieldDef> {
  return http
    .put<DefWire>(`${REQ}/admin/custom-fields/${id}`, payload)
    .then((row) => normalizeDef(row))
}

/** 启用 / 停用：契约未单列端点，走 PUT 的 enabled 字段。 */
export function enableField(id: number, enabled: boolean): Promise<CustomFieldDef> {
  return updateField(id, { enabled })
}

export function deleteField(id: number): Promise<CustomFieldDeleteResult> {
  return http.del<CustomFieldDeleteResult>(`${REQ}/admin/custom-fields/${id}`).then((result) => result ?? {})
}

/**
 * 当前生效字段（租户级 + 项目级合并，同 code 项目级覆盖）。
 * 可选探测：403 降级为「没有自定义字段」，不跳 /403。
 */
export function effectiveFields(bizType: BizType, projectId?: number | null): Promise<CustomFieldDef[]> {
  return http
    .get<ListWire<DefWire>>(
      `${REQ}/custom-fields/effective`,
      { bizType, projectId: projectId ?? undefined },
      { silentForbidden: true },
    )
    .then(asDefList)
}

function valueOf(raw: unknown): CustomFieldValue {
  if (raw === null || raw === undefined) return null
  if (Array.isArray(raw)) return raw.map((item) => String(item))
  if (typeof raw === 'number' || typeof raw === 'string') return raw
  if (typeof raw === 'boolean') return String(raw)
  return null
}

function normalizeValues(raw: unknown): CustomFieldValueMap {
  const result: CustomFieldValueMap = {}
  if (!raw || typeof raw !== 'object') return result
  const record = raw as Record<string, unknown>
  // 兼容 `{values:{code:value}}` 与扁平 `{code:value}` 两种回包
  const source =
    record.values && typeof record.values === 'object' && !Array.isArray(record.values)
      ? (record.values as Record<string, unknown>)
      : record
  // 兼容 `[{fieldCode, value}]` 数组形状
  if (Array.isArray(source)) {
    for (const item of source) {
      if (!item || typeof item !== 'object') continue
      const row = item as { fieldCode?: unknown; code?: unknown; value?: unknown }
      const code = String(row.fieldCode ?? row.code ?? '')
      if (code) result[code] = valueOf(row.value)
    }
    return result
  }
  for (const [code, value] of Object.entries(source)) {
    result[code] = valueOf(value)
  }
  return result
}

/** 读某对象的值；可选探测，403/404 由页面静默隐藏整区。 */
export function getValues(bizType: BizType, bizId: number | string): Promise<CustomFieldValueMap> {
  return http
    .get<unknown>(`${REQ}/custom-fields/values`, { bizType, bizId }, { silentForbidden: true })
    .then(normalizeValues)
}

/** 全量替换：未出现的 code = 清空（DESIGN §4）。 */
export function putValues(
  bizType: BizType,
  bizId: number | string,
  values: CustomFieldValueMap,
): Promise<CustomFieldValueMap> {
  return http
    .put<unknown>(`${REQ}/custom-fields/values`, { values }, { params: { bizType, bizId } })
    .then(normalizeValues)
}

/** 后端错误码 → 用户可读中文（DESIGN §5 R1–R5） */
export const CUSTOM_FIELD_ERROR_TEXT: Record<string, string> = {
  INVALID_BIZ_TYPE: '业务对象类型不合法',
  INVALID_FIELD_TYPE: '字段类型不合法',
  INVALID_OPTIONS: '选项不能为空且不允许重复',
  INVALID_FIELD_CODE: '字段编码需以小写字母开头，只含小写字母、数字和下划线（2–48 位）',
  DUPLICATE_FIELD_CODE: '同一业务对象下字段编码已存在',
  IMMUTABLE_FIELD_PROPERTY: '字段编码、类型、业务对象与项目范围创建后不可修改',
  FIELD_NOT_FOUND: '字段不存在或已删除',
  FIELD_REQUIRED: '有必填的自定义字段未填写',
  FIELD_TYPE_MISMATCH: '字段值与字段类型不匹配',
  FIELD_OPTION_INVALID: '字段值不在可选项中',
  FIELD_USER_NOT_FOUND: '所选人员不在本租户内',
  FIELD_DISABLED: '该字段已停用，不能再写入',
}

/** 优先按错误码映射；未知码回落服务端 message，再回落通用文案。 */
export function customFieldMessage(error: unknown): string {
  if (error instanceof ApiError) {
    const mapped = CUSTOM_FIELD_ERROR_TEXT[error.code]
    if (mapped) return mapped
    return error.message || '操作失败，请稍后重试'
  }
  if (error instanceof Error && error.message) return error.message
  return '操作失败，请稍后重试'
}
