/**
 * 迭代状态与数值口径（R53 · DESIGN-SPRINT-ENHANCE §4.1 / §5）。
 *
 * 为什么不在 `stores/dict.ts` 加一个 `sprint` kind：那张表是**服务端词典的镜像**
 * （`analytics-i18n-verify` 逐字符串比对 sys_dict 种子），而迭代三态没有对应词典行。
 * 这里保持「界面永不出现裸枚举码」的同一条规则，只是把三个码放在使用它的域内，
 * 免得为三个常量去动一张被门禁钉住的共享表。
 */

export type SprintStatus = 'PLANNING' | 'ACTIVE' | 'CLOSED'

export type SprintTone = 'info' | 'primary' | 'neutral' | 'success' | 'warning' | 'danger'

interface SprintStatusMeta {
  label: string
  tone: SprintTone
  /** 一句话说明「现在能不能改/关」，用于行内禁用按钮的 title */
  hint: string
}

const STATUS_META: Record<string, SprintStatusMeta> = {
  PLANNING: {
    label: '规划中',
    tone: 'info',
    hint: '规划中的迭代可编辑范围、可移入移出需求；启动后进入进行中',
  },
  ACTIVE: {
    label: '进行中',
    tone: 'primary',
    hint: '进行中的迭代可移入移出需求（不再可改范围），任务全部完成后可关闭',
  },
  CLOSED: {
    label: '已关闭',
    tone: 'neutral',
    hint: '已关闭的迭代为只读：不能编辑、不能再排入需求',
  },
}

export function sprintStatusMeta(status?: string | null): SprintStatusMeta {
  const key = String(status ?? '').toUpperCase()
  return (
    STATUS_META[key] ?? {
      // 未知枚举不猜：中文原样显示，英文去下划线，绝不出现裸码
      label: status && /[\u4e00-\u9fa5]/.test(status) ? status : String(status ?? '—').replace(/_/g, ' '),
      tone: 'neutral',
      hint: '状态未登记，按只读处理',
    }
  )
}

export function sprintStatusLabel(status?: string | null): string {
  return sprintStatusMeta(status).label
}

/**
 * 迭代生命周期的写动作码。
 *
 * 平台只登记了 `sprint.action.create` / `sprint.action.close` 两个动作（ActionRegistry
 * §迭代），「启动」没有独立动作码；启动与关闭同属「迭代生命周期收口」，因此共用
 * `sprint.action.close` 的授权判定——这**不是**新权限，只是把已有收口动作复用到新入口。
 * 若后端补了 `sprint.action.start`，只改这一个常量即可。
 */
// 启停/编辑走 `PUT /sprints/{id}` 与 `POST /sprints/{id}/actions`，服务端按页级收口（req.iteration），
// 没有单独的动作码；前端用「能新建迭代」作为同一能力面的判据（有创建权即有维护权）。
export const SPRINT_LIFECYCLE_ACTION = 'sprint.action.create'

/** 「新建」动作码（a6-W14 用字面量 `canAction('sprint.action.create')` 钉住，别改成常量） */
export const SPRINT_CREATE_ACTION = 'sprint.action.create'

/** 需求 ↔ 迭代归属动作码（DESIGN §6 新增的 `req.action.sprint_assign`，挂 req:deliver） */
export const SPRINT_ASSIGN_ACTION = 'req.action.sprint_assign'

/** 小时：1 位小数（DESIGN §5 数字口径） */
export function formatHours(value?: number | null): string {
  if (value === null || value === undefined) return '—'
  const numeric = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(numeric)) return '—'
  return numeric.toFixed(1)
}

/** 容量：`x 天`（DESIGN §5 数字口径；与人天区分，容量是团队可投入日历天数） */
export function formatCapacityDays(value?: number | null): string {
  if (value === null || value === undefined) return '—'
  const numeric = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(numeric)) return '—'
  return `${numeric} 天`
}

/** 日期区间：`YYYY-MM-DD ~ YYYY-MM-DD`；缺一端口显示「—」而不是半个区间 */
export function formatDateRange(start?: string | null, end?: string | null): string {
  const from = start ? String(start).slice(0, 10) : ''
  const to = end ? String(end).slice(0, 10) : ''
  if (!from && !to) return '—'
  if (!from || !to) return `${from || '—'} ~ ${to || '—'}`
  return `${from} ~ ${to}`
}

/**
 * 进度百分比（0~100，保留 1 位）。
 * 服务端的 `completionRate` 是 `MetricFormulas.passRate` 的分数（0~1），
 * 也兼容已乘 100 的实现：>1 视为百分比。
 */
export function sprintProgressPercent(rate?: number | null): number | null {
  if (rate === null || rate === undefined) return null
  const numeric = typeof rate === 'number' ? rate : Number(rate)
  if (!Number.isFinite(numeric)) return null
  const percent = numeric <= 1 ? numeric * 100 : numeric
  return Math.max(0, Math.min(100, Number(percent.toFixed(1))))
}

/** 进度条文案：「x%」；无数据时显示「—」而不是 0%（0% 是有意义的结论） */
export function sprintProgressText(rate?: number | null): string {
  const percent = sprintProgressPercent(rate)
  return percent === null ? '—' : `${percent.toFixed(1)}%`
}

/**
 * 「今天是否落在迭代窗口内」——只影响按钮默认值与提示，不参与权限判定。
 * 传 `today` 便于测试；默认取本地当天（YYYY-MM-DD）。
 */
export function sprintWindowState(
  start?: string | null,
  end?: string | null,
  today: string = new Date().toISOString().slice(0, 10),
): 'before' | 'during' | 'after' | 'unknown' {
  const from = start ? String(start).slice(0, 10) : ''
  const to = end ? String(end).slice(0, 10) : ''
  if (!from || !to) return 'unknown'
  if (today < from) return 'before'
  if (today > to) return 'after'
  return 'during'
}
