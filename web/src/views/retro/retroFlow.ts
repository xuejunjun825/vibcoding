import {
  INCIDENT_REPORT_REQUIRED_REASONS,
  RETRO_TRANSITION_TEXT,
  type RetroDetail,
  type RetroTransitionAction,
  type RetroTriggerReason,
} from '@/api/retrospectives'

/**
 * 复盘流转的页面侧推导（契约 §5）：
 * 服务端仍是唯一权威（403/409 兜底），这里只负责**渲染哪些按钮、禁用时说什么**。
 * 状态 → 可执行动作是硬规则；能否执行由动作码 `retro.action.manage` 与前置条件决定。
 */
export type RetroSectionKey = 'objective' | 'actual' | 'highlights' | 'problems' | 'risks'

export interface RetroSectionDef {
  key: RetroSectionKey
  label: string
  hint: string
}

export const RETRO_SECTIONS: RetroSectionDef[] = [
  { key: 'objective', label: '复盘目标', hint: '这次复盘要回答的问题，例如「大版本发布为什么延期 5 天」' },
  { key: 'actual', label: '实际结果', hint: '与目标相比实际发生了什么：结论、数据、时间线' },
  { key: 'highlights', label: '亮点', hint: '做对了什么、可复用的做法，别只写问题' },
  { key: 'problems', label: '问题与根因', hint: '问题现象 → 直接原因 → 根本原因，根因要能对上改进措施' },
  { key: 'risks', label: '风险登记', hint: '还没发生但要盯住的风险，以及应对与观察窗' },
]

export function retroSectionText(detail: RetroDetail | null, key: RetroSectionKey): string {
  if (!detail) return ''
  return detail[key] ?? ''
}

export interface TransitionOption {
  action: RetroTransitionAction
  label: string
  tone: 'primary' | 'default' | 'danger'
  disabled: boolean
  /** 禁用原因：渲染成 `title`，让用户知道为什么点不动 */
  reason: string
}

export interface TransitionContext {
  detail: RetroDetail
  /** 无 `retro.action.manage` 时的禁用原因；空串 = 有权限 */
  manageReason: string
  /** 已上传的附件数（R6：故障复盘提交评审前 ≥1） */
  attachmentCount: number
}

/** 未完成的措施（OPEN / DOING）：关闭复盘前必须清零 */
export function openActions(detail: RetroDetail): RetroDetail['actions'] {
  return detail.actions.filter((item) => item.status === 'OPEN' || item.status === 'DOING')
}

export function needsIncidentReport(detail: RetroDetail): boolean {
  if (detail.type !== 'INCIDENT') return false
  return INCIDENT_REPORT_REQUIRED_REASONS.includes(detail.triggerReason as RetroTriggerReason)
}

/**
 * 当前状态可执行的流转（只列该状态下合法的动作）：
 * DRAFT → start / cancel；IN_PROGRESS → submit_review / cancel；
 * REVIEWING → close；CLOSED / CANCELLED → 无。
 */
export function transitionOptions(ctx: TransitionContext): TransitionOption[] {
  const { detail, manageReason, attachmentCount } = ctx
  const pending = openActions(detail)
  const base = (action: RetroTransitionAction, tone: TransitionOption['tone']): TransitionOption => ({
    action,
    label: RETRO_TRANSITION_TEXT[action],
    tone,
    disabled: false,
    reason: '',
  })

  switch (detail.status) {
    case 'DRAFT':
      return [
        { ...base('start', 'primary'), disabled: Boolean(manageReason), reason: manageReason },
        { ...base('cancel', 'danger'), disabled: Boolean(manageReason), reason: manageReason },
      ]
    case 'IN_PROGRESS': {
      const reportReason =
        needsIncidentReport(detail) && attachmentCount === 0
          ? '故障类复盘提交评审前必须上传事故报告附件（至少 1 个）'
          : ''
      const blocked = manageReason || reportReason
      return [
        { ...base('submit_review', 'primary'), disabled: Boolean(blocked), reason: blocked },
        { ...base('cancel', 'danger'), disabled: Boolean(manageReason), reason: manageReason },
      ]
    }
    case 'REVIEWING': {
      const openReason = pending.length
        ? `还有 ${pending.length} 条改进措施未完成（#${pending.map((item) => item.seq).join('、#')}），先完成或取消再关闭`
        : ''
      const blocked = manageReason || openReason
      return [{ ...base('close', 'primary'), disabled: Boolean(blocked), reason: blocked }]
    }
    default:
      return []
  }
}

/** 当前状态是否还能改内容（正文/措施/附件/自定义字段）：CLOSED、CANCELLED 全只读 */
export function isRetroReadOnly(detail: RetroDetail | null): boolean {
  if (!detail) return true
  return detail.status === 'CLOSED' || detail.status === 'CANCELLED'
}

/** 关闭复盘时给确认弹层的补充说明：把「为什么现在能关」说清楚 */
export function closeImpact(detail: RetroDetail): string {
  const pending = openActions(detail)
  if (pending.length) return `措施清单还有 ${pending.length} 条未完成，服务端会拒绝关闭（RETRO_ACTIONS_OPEN）。`
  return '关闭后正文、改进措施、附件与扩展信息全部转为只读，且不可撤销。'
}
