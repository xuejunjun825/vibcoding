/**
 * r52 发布单据化（DESIGN-RELEASE-ORDERS §4）的前端封装。
 *
 * 为什么单独立文件：发布单从 r50 的「一条生产线」变成 r52 的「两类单据 + 两段式」，
 * 列表/新建/详情都要读 orderType / userTestOrderId / interopRequired / submitWindow。
 * 把这些端点集中在一处，页面只关心「传什么、拿什么」，不再各自拼 URL 与参数名。
 *
 * 服务端尚未上线时的降级约定（**不允许 mock 假数据**）：
 * - 列表接口 404/405 → 页面渲染「发布单接口尚未上线」空态，筛选与新建按钮禁用；
 * - 未知字段（老服务端不回 orderType）→ 按「—/未返回」展示，不猜成生产单；
 * - 409 一律交回页面用 detail 渲染，不吞成 toast（client.ts 的既有约定）。
 */
import { http } from './client'
import type {
  DeployOrderDetail,
  DeployOrderRow,
  DeployOrderType,
  PageResponse,
} from './types'

const REQ = '/api/req'

/** 契约 §4 的命名别名：两类单据 */
export type OrderType = DeployOrderType

/** 两类单据的固定目标环境（契约 §5 R1）：用户测试 → 准生产，生产发版 → 生产 */
export const ORDER_TYPE_TARGET_ENV: Record<DeployOrderType, string> = {
  USER_TEST: 'UAT',
  PROD_RELEASE: 'PROD',
}

/** 提交时间窗的天数（契约 §5 R3：用户测试 T-3、生产发版 T-1） */
export const ORDER_TYPE_LEAD_DAYS: Record<DeployOrderType, number> = {
  USER_TEST: 3,
  PROD_RELEASE: 1,
}

/** 新建弹层的类型卡片：目标环境与审批链都由类型决定，选定后 targetEnv 不可改 */
export const ORDER_TYPE_CARDS: Array<{
  value: DeployOrderType
  label: string
  env: string
  envLabel: string
  approver: string
  desc: string
}> = [
  {
    value: 'USER_TEST',
    label: '用户测试申请',
    env: 'UAT',
    envLabel: '准生产（UAT）',
    approver: '测试负责人会签',
    desc: '在准生产跑一轮用户验收测试；登记 PASS 后才能解锁同版本的生产发版单。',
  },
  {
    value: 'PROD_RELEASE',
    label: '发版申请',
    env: 'PROD',
    envLabel: '生产（PROD）',
    approver: 'PMO → 平台管理员 两级',
    desc: '面向生产的正式发版；须先有同版本用户测试单登记 PASS，涉互联互通还要上传联调报告。',
  },
]

export function orderTypeLabel(orderType?: string | null): string {
  if (orderType === 'USER_TEST') return '用户测试申请'
  if (orderType === 'PROD_RELEASE') return '发版申请'
  return '—'
}

/** 老单（orderType 为空）返回空串，由调用方按「未知」展示 */
export function targetEnvOf(orderType?: string | null): string {
  return orderType === 'USER_TEST' ? ORDER_TYPE_TARGET_ENV.USER_TEST : ORDER_TYPE_TARGET_ENV.PROD_RELEASE
}

/** 计划日：优先 plannedReleaseDate，为空回退 endDate（契约 §5 R3 的同一条回退规则） */
export function plannedDateOf(release?: {
  plannedReleaseDate?: string
  endDate?: string
} | null): string {
  return release?.plannedReleaseDate || release?.endDate || ''
}

/** ISO 日期加天数（yyyy-MM-dd），纯字符串运算避免时区把日期推错一天 */
export function shiftDate(date: string, days: number): string {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return ''
  const [year, month, day] = date.split('-').map(Number)
  const value = new Date(Date.UTC(year, month - 1, day))
  value.setUTCDate(value.getUTCDate() + days)
  return value.toISOString().slice(0, 10)
}

/**
 * 提交时间窗提示（纯提示，服务端仍硬校验）。
 * 返回 null 表示版本没有计划日 —— 此时不编造截止日，由页面提示「计划日缺失」。
 */
export function submitWindowHint(
  orderType: DeployOrderType,
  plannedDate: string,
): { leadDays: number; mustSubmitBefore: string; late: boolean } | null {
  if (!plannedDate) return null
  const leadDays = ORDER_TYPE_LEAD_DAYS[orderType]
  const mustSubmitBefore = shiftDate(plannedDate, -leadDays)
  const today = new Date()
  const todayText = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, '0')}-${String(
    today.getDate(),
  ).padStart(2, '0')}`
  return { leadDays, mustSubmitBefore, late: Boolean(mustSubmitBefore) && todayText > mustSubmitBefore }
}

export interface CreateDeployOrderPayload {
  releaseId: number | string
  /** r52：单据类型决定目标环境与审批链 */
  orderType: DeployOrderType
  /** r52：选定类型后固定（用户测试 UAT / 生产发版 PROD） */
  targetEnv: string
  /** 兼容字段：老服务端只认 env，与 targetEnv 同值 */
  env?: string
  windowStart: string
  windowEnd: string
  artifactVersion?: string
  /** 服务端要求 [{name}]（空数组会 400）：页面把多行文本按行拆成步骤 */
  steps?: Array<{ name: string }>
  rollbackPlan?: string
  impact?: string
  ownerId?: number
  /** 可选：创建时就钉一张用户测试单（提交时服务端会再校验资格） */
  userTestOrderId?: number | null
  /** 可选：创建时就钉一份联调报告附件 */
  interopReportAttachmentId?: number | null
}

export function listDeployOrders(params: {
  releaseId?: number | string
  orderType?: DeployOrderType | ''
  env?: string
  status?: string
  page?: number
  size?: number
}): Promise<PageResponse<DeployOrderRow>> {
  return http.get<PageResponse<DeployOrderRow>>(`${REQ}/deploy-orders`, {
    ...params,
    // 空串也会被 buildQuery 丢掉，这里显式置 undefined 让「全部类型」不参与过滤
    orderType: params.orderType || undefined,
  })
}

export function createDeployOrder(payload: CreateDeployOrderPayload): Promise<DeployOrderDetail> {
  return http.post<DeployOrderDetail>(`${REQ}/deploy-orders`, {
    ...payload,
    env: payload.env || payload.targetEnv,
  })
}

export function getDeployOrder(id: number | string): Promise<DeployOrderDetail> {
  return http.get<DeployOrderDetail>(`${REQ}/deploy-orders/${id}`)
}

/**
 * r52 局部更新（契约 §4 的 `PUT /deploy-orders/{id}`）：
 * 目前前端只用来回填联调报告附件 id；类型与用户测试链接是只读的，
 * 传不同的值会 409 IMMUTABLE_ORDER_TYPE / IMMUTABLE_USER_TEST_LINK。
 */
export function updateDeployOrder(
  id: number | string,
  payload: {
    targetEnv?: string
    orderType?: DeployOrderType
    userTestOrderId?: number | null
    interopReportAttachmentId?: number | null
  },
): Promise<DeployOrderDetail> {
  return http.put<DeployOrderDetail>(`${REQ}/deploy-orders/${id}`, payload)
}

/** r52 R7：登记用户测试结果；PASS 才会把用户测试单推进 EXECUTED */
export function registerUserTestResult(
  id: number | string,
  payload: { result: 'PASS' | 'FAIL'; note?: string },
): Promise<DeployOrderDetail> {
  return http.put<DeployOrderDetail>(`${REQ}/deploy-orders/${id}/user-test-result`, {
    result: payload.result,
    note: payload.note?.trim() || undefined,
  })
}

/** 版本是否涉互联互通（r52）：PUT /releases/{id} 只带这一个字段 */
export function updateReleaseInterconnect(
  releaseId: number | string,
  interconnect: boolean,
): Promise<unknown> {
  return http.put(`${REQ}/releases/${releaseId}`, { interconnect })
}
