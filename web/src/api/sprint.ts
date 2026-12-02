/**
 * r53「迭代增强」端点（DESIGN-SPRINT-ENHANCE §4 / §5）。
 *
 * 为什么单独一个文件而不是继续堆进 deliver.ts / req.ts：
 * 本轮新增的是**一组跨服务的迭代能力**（deliver 的 sprint 主体 + req 的需求归属 +
 * deliver 的资源日历），放在一处才能一眼看出「哪些是新端点、哪些是旧端点」，
 * 也不动既有导出（`listSprints` / `closeSprint` 的调用方零改动）。
 *
 * 三条约定：
 * 1. 只做协议层：不拼文案、不算指标、不改字段语义；
 * 2. 探测类/可选能力（燃尽图缺数据、日历越权、需求搜索、迭代下拉）一律
 *    `silentForbidden: true`——403 交回页面就地降级，不整页甩 /403（同 `poolOps.ts`）；
 * 3. 后端未就绪时不许抛「未知错误」：404/405 由 `isMissingEndpoint()` 识别，
 *    页面据此渲染「该能力未上线」的空态 + 禁用按钮（不 mock 数据）。
 */
import { http, type RequestOptions } from './client'
import type {
  BurndownPoint,
  BurndownResponse,
  ResourceCalendarConflict,
  ResourceCalendarResponse,
  ResourceCalendarRow,
  SprintRequirementRow,
  SprintRow,
  TaskRow,
} from './types'

const DELIVER = '/api/deliver'
const REQ = '/api/req'

export type SprintStatus = 'PLANNING' | 'ACTIVE' | 'CLOSED'

export interface SprintListQuery {
  releaseId?: number | string | null
  status?: SprintStatus | '' | null
  [key: string]: unknown
}

export interface SprintUpdatePayload {
  name?: string
  goal?: string | null
  startDate?: string | null
  endDate?: string | null
  capacityDays?: number | null
}

/**
 * 后端是否还没有这个端点（r53 未合入 / 部署滞后）。
 * 404 也可能是「资源不存在」，页面再结合 `code` 判断；405 一定代表路由缺失。
 */
export function isMissingEndpoint(error: unknown): boolean {
  const status = (error as { status?: number } | null)?.status
  if (status === 405) return true
  if (status !== 404) return false
  const code = String((error as { code?: string } | null)?.code ?? '')
  return code === '' || code.startsWith('HTTP_') || code === 'NOT_FOUND'
}

function listOf<T>(raw: unknown, keys: string[]): T[] {
  if (Array.isArray(raw)) return raw as T[]
  if (raw && typeof raw === 'object') {
    for (const key of keys) {
      const value = (raw as Record<string, unknown>)[key]
      if (Array.isArray(value)) return value as T[]
    }
  }
  return []
}

/* ---------------- 迭代主体（deliver-service） ---------------- */

/** `GET /sprints?releaseId=&status=`（r53 新增 status 过滤，releaseId 保留） */
export function fetchSprints(
  params: SprintListQuery = {},
  extra?: Partial<RequestOptions>,
): Promise<SprintRow[]> {
  return http.get<unknown>(`${DELIVER}/sprints`, params, extra).then((raw) => listOf<SprintRow>(raw, ['items', 'sprints']))
}

export function fetchSprint(
  id: number | string,
  extra?: Partial<RequestOptions>,
): Promise<SprintRow> {
  return http.get<SprintRow>(`${DELIVER}/sprints/${id}`, undefined, extra)
}

/** `PUT /sprints/{id}`：仅 PLANNING 可改，否则 409 SPRINT_NOT_PLANNING */
export function updateSprint(
  id: number | string,
  payload: SprintUpdatePayload,
): Promise<SprintRow> {
  // 403 交回页面就地提示：按钮过期/越权只该是一次刷新，整页跳 /403 会丢上下文（同 actOnRequirement）
  return http.put<SprintRow>(`${DELIVER}/sprints/${id}`, payload, { silentForbidden: true })
}

/** `POST /sprints/{id}/actions {action:"start"}`：PLANNING → ACTIVE */
export function startSprint(id: number | string): Promise<SprintRow> {
  return http.post<SprintRow>(
    `${DELIVER}/sprints/${id}/actions`,
    { action: 'start' },
    { silentForbidden: true },
  )
}

/** `POST /sprints/{id}/actions {action:"close"}`：复用既有 close 语义（未完成任务 409） */
export function closeSprintAction(id: number | string): Promise<SprintRow> {
  return http.post<SprintRow>(
    `${DELIVER}/sprints/${id}/actions`,
    { action: 'close' },
    { silentForbidden: true },
  )
}

/**
 * `GET /sprints/{id}/board` → 只取任务列表。
 * 后端 `SprintBoard` 是 `{sprint, columns:{STATUS:[task]}, columnOrder, openTasks}`，
 * 而前端旧类型写的是 `{columns:[{key,name}], lanes, tasks}`——两种形状都接受，
 * 关闭迭代弹层只想数「哪些任务还没做完」，不该被形状差异拖成空列表。
 */
export function fetchSprintBoardTasks(
  id: number | string,
  extra?: Partial<RequestOptions>,
): Promise<TaskRow[]> {
  return http.get<unknown>(`${DELIVER}/sprints/${id}/board`, undefined, extra).then((raw) => {
    if (!raw || typeof raw !== 'object') return []
    const board = raw as Record<string, unknown>
    if (Array.isArray(board.tasks)) return board.tasks as TaskRow[]
    const columns = board.columns
    const rows: TaskRow[] = []
    if (Array.isArray(columns)) {
      for (const column of columns as Array<{ key?: string; tasks?: TaskRow[] }>) {
        for (const task of column.tasks ?? []) rows.push({ ...task, status: task.status ?? column.key ?? '' })
      }
      return rows
    }
    if (columns && typeof columns === 'object') {
      for (const [status, tasks] of Object.entries(columns as Record<string, TaskRow[]>)) {
        for (const task of Array.isArray(tasks) ? tasks : []) rows.push({ ...task, status: task.status ?? status })
      }
    }
    return rows
  })
}

/* ---------------- 迭代内需求（deliver-service） ---------------- */

/** `GET /sprints/{id}/requirements`：按 priority, code 排序（服务端口径） */
export function fetchSprintRequirements(
  id: number | string,
  extra?: Partial<RequestOptions>,
): Promise<SprintRequirementRow[]> {
  return http
    .get<unknown>(`${DELIVER}/sprints/${id}/requirements`, undefined, extra)
    .then((raw) => listOf<SprintRequirementRow>(raw, ['items', 'requirements', 'rows']))
}

/**
 * `POST /sprints/{id}/requirements` body `{requirementIds}`（批量加入）。
 * 契约 §4.1 的表里只写了 GET，批量写是 C 段（本任务）需要的补充端点：
 * 后端若未实现（404/405），调用方退回逐个 `PUT /requirements/{id}/sprint`。
 */
export function addSprintRequirements(
  id: number | string,
  requirementIds: number[],
): Promise<unknown> {
  return http.post(
    `${DELIVER}/sprints/${id}/requirements`,
    { requirementIds },
    { silentForbidden: true },
  )
}

/** `DELETE /sprints/{id}/requirements/{requirementId}`（移出迭代） */
export function removeSprintRequirement(
  id: number | string,
  requirementId: number | string,
): Promise<void> {
  return http.del<void>(`${DELIVER}/sprints/${id}/requirements/${requirementId}`, {
    silentForbidden: true,
  })
}

/* ---------------- 需求侧归属（req-service） ---------------- */

/**
 * `PUT /requirements/{id}/sprint` body `{sprintId: number|null}`（null = 移出迭代）。
 * 409 语义：SPRINT_NOT_ASSIGNABLE（目标迭代非 PLANNING/ACTIVE）、REQUIREMENT_TERMINAL（需求终态）。
 */
export function assignRequirementSprint(
  requirementId: number | string,
  sprintId: number | null,
): Promise<unknown> {
  return http.put(
    `${REQ}/requirements/${requirementId}/sprint`,
    { sprintId },
    { silentForbidden: true },
  )
}

/* ---------------- 燃尽图（deliver-service） ---------------- */

export interface BurndownQuery {
  from?: string
  to?: string
}

/**
 * `GET /sprints/{id}/burndown?from=&to=`（DESIGN §5.1）。
 *
 * 契约只写了「空迭代返回 `[]` 与 `reason`」，没定外层信封：裸数组、`{points}`、
 * `{days}`、`{items}` 四种形状都接受，`reason` 从同层或顶层取——这样后端把
 * `[]` 包在 `{days, reason}` 里也不会变成白屏。
 */
export function fetchBurndown(
  id: number | string,
  query: BurndownQuery = {},
  extra?: Partial<RequestOptions>,
): Promise<BurndownResponse> {
  return http.get<unknown>(`${DELIVER}/sprints/${id}/burndown`, { ...query }, extra).then((raw) => {
    const points = listOf<BurndownPoint>(raw, ['points', 'days', 'items', 'rows'])
    const reason =
      raw && typeof raw === 'object' && !Array.isArray(raw)
        ? ((raw as Record<string, unknown>).reason as string | undefined) ?? null
        : null
    return { points, reason }
  })
}

/* ---------------- 资源日历（deliver-service） ---------------- */

export interface ResourceCalendarQuery {
  from: string
  to: string
  userId?: number | string | null
}

/**
 * `GET /resources/calendar?from=&to=&userId=`（DESIGN §5.2）。
 *
 * 越权口径是「不可见的人按空集返回，不 403」，但网关层的页面/动作判定仍可能先
 * 403（路由表尚未登记本路径），所以这里声明 silentForbidden：页面就地显示
 * 「无权查看资源日历」，而不是把用户甩到 /403。
 *
 * **形状归一**：deliver-service 的 `ResourceCalendar` 是 `{rows:[{userId,userName,
 * totalHours,days:[{date,hours}]}], conflicts, skippedTaskIds, capacityHours}`——
 * 行是「一个人 + 一串天」，不是扁平的 (userId,date) 行。日历要按「行=人、列=天」
 * 渲染，扁平的 `(userId,date,hours)` 正好是它需要的形状，所以在这里摊平一次；
 * 兼容后端若直接回扁平行（带 `date` + `assignedHours`/`hours`）。
 */
export function fetchResourceCalendar(
  query: ResourceCalendarQuery,
  extra?: Partial<RequestOptions>,
): Promise<ResourceCalendarResponse> {
  return http
    .get<unknown>(`${DELIVER}/resources/calendar`, { ...query }, { silentForbidden: true, ...extra })
    .then((raw) => {
      const bag =
        raw && typeof raw === 'object' && !Array.isArray(raw)
          ? (raw as Record<string, unknown>)
          : {}
      const capacityHours = typeof bag.capacityHours === 'number' ? bag.capacityHours : null
      const entries = listOf<unknown>(raw, ['rows', 'entries', 'items', 'days'])
      return {
        rows: flattenCalendarRows(entries, capacityHours),
        conflicts: listOf<ResourceCalendarConflict>(raw, ['conflicts']),
        skippedTaskIds: Array.isArray(bag.skippedTaskIds) ? (bag.skippedTaskIds as number[]) : [],
        capacityHours,
      }
    })
}

/** 「人 + 天数组」或「扁平 (人,天) 行」→ 扁平 `(userId,date)` 行，按 userId,date 排序 */
function flattenCalendarRows(entries: unknown[], capacityHours: number | null): ResourceCalendarRow[] {
  const flat: ResourceCalendarRow[] = []
  for (const entry of entries) {
    if (!entry || typeof entry !== 'object') continue
    const record = entry as Record<string, unknown>
    const userId = Number(record.userId)
    if (!Number.isFinite(userId)) continue
    const userName = typeof record.userName === 'string' ? record.userName : undefined
    const dayCapacity =
      typeof record.capacityHours === 'number' ? record.capacityHours : capacityHours ?? undefined

    if (Array.isArray(record.days)) {
      for (const day of record.days as Array<Record<string, unknown>>) {
        const date = typeof day?.date === 'string' ? day.date : ''
        if (!date) continue
        flat.push({
          userId,
          userName,
          date,
          assignedHours: Number(day.hours ?? day.assignedHours ?? 0) || 0,
          capacityHours: dayCapacity,
        })
      }
      continue
    }

    // 扁平行：后端已按 (userId,date) 逐行回
    const date = typeof record.date === 'string' ? record.date : ''
    if (!date) continue
    flat.push({
      userId,
      userName,
      date,
      assignedHours: Number(record.assignedHours ?? record.hours ?? 0) || 0,
      capacityHours: dayCapacity,
    })
  }
  return flat.sort((a, b) =>
    a.userId === b.userId ? a.date.localeCompare(b.date) : a.userId - b.userId,
  )
}
