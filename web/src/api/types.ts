/**
 * 与 req-service / deliver-service 的契约类型（TECHNICAL §4）。
 * 只声明前端实际读取的字段；服务端多返回的字段不影响类型兼容。
 */

import type { PdrReviewDetail } from './types.pdr'

/* ---------------- 通用 ---------------- */

export interface PageResponse<T> {
  items: T[]
  total: number
  page: number
  size: number
  nextCursor?: string | null
}

export interface PageQuery {
  page?: number
  size?: number
}

/** 后端错误体：{status,code,message,detail}（TECHNICAL §4.2） */
export interface ApiErrorBody {
  status?: number
  code?: string
  message?: string
  detail?: unknown
  traceId?: string
}

export type FunctionCode =
  | 'tenant:manage'
  | 'org:manage'
  | 'req:report:bus'
  | 'req:report:dev'
  | 'req:review'
  | 'req:split'
  | 'release:plan'
  | 'req:assign-vendor'
  | 'req:deliver'
  | 'test:quick'
  | 'deploy:create'
  | 'deploy:execute'
  | 'deploy:force'
  | 'defect:report'
  | 'defect:handle'
  | 'defect:board'
  | 'task:manage'
  | 'case:manage'
  | 'plan:manage'
  // M6 质量域（PermissionMatrix 41 码；与服务端同一个码，前端不另起别名）
  | 'strategy:manage'
  | 'plan:edit'
  | 'plan:approve'
  | 'plan:execute'
  | 'plan:assign'
  | 'env:manage'
  | 'report:generate'
  | 'report:sign'
  | 'report:export'
  | 'gate:view'
  | 'waiver:apply'
  | 'waiver:approve'
  | 'review:manage'
  | 'proddefect:report'
  | 'qualitymetric:view'
  | 'trace:view'
  | 'metric:manage'
  | 'workflow:manage'
  | 'apiclient:manage'
  | 'export:detail'
  | 'audit:view'
  // M7 集成域（PermissionMatrix 追加 1 码；前端只引用同一个码，不另起别名）
  | 'integration:manage'

/* ---------------- 认证 ---------------- */

export interface LoginPayload {
  tenantCode: string
  username: string
  password: string
}

export interface SessionUser {
  id: number
  name: string
  roles: string[]
  domainIds: number[]
  vendorId?: number | null
  tenantId?: number
  tenantName?: string
}

export interface LoginResponse {
  token: string
  expiresIn: number
  user: SessionUser
  permissions: Array<string | { code: string; access?: 'ALLOW' | 'RESTRICTED' | 'DENY' }>
  defaultRoute: string
  tenantId?: number
  tenantCode?: string
}

export interface ScopeInfo {
  type?: 'ALL' | 'DOMAIN' | 'VENDOR' | 'ORG' | 'SELF' | string
  domainIds: number[]
  vendorId?: number | null
  orgIds?: number[]
  label?: string
}

export interface MeResponse {
  /** 服务端可能有嵌套 {user, scope} 或扁平两种形态，两种都要认 */
  user?: SessionUser
  id?: number
  name?: string
  roles?: string[]
  domainIds?: number[]
  vendorId?: number | null
  permissions?: unknown[]
  scope?: ScopeInfo
}

/* ---------------- 通知 ---------------- */

export interface NotificationRow {
  id: number
  type: string
  title: string
  content?: string
  bizType?: string
  bizId?: number
  readFlag: boolean | number
  createdAt: string
}

/* ---------------- 需求 ---------------- */

export type RequirementType = 'BUS' | 'PDR' | 'RD'
export type Priority = 'P0' | 'P1' | 'P2' | 'P3'

/**
 * 字段可编辑性三态（r43）。唯一判定源是服务端 `RequirementEditability` 矩阵
 * （`platform-contract`），前端只在 `views/req/editability.ts` 里消费，不本地推断。
 */
export type FieldDecision = 'EDIT' | 'CHANGE_REQUIRED' | 'LOCKED'

/** 详情顶层三数组的元素：字段名 + 服务端 reasonCode（中文文案见 `editability.ts`） */
export interface RequirementFieldRule {
  field: string
  reasonCode: string
}

export interface RequirementRow {
  id: number
  code: string
  type: RequirementType
  status: string
  priority: Priority
  title: string
  description?: string
  domainId?: number
  domainName?: string
  vendorId?: number | null
  vendorName?: string | null
  ownerId?: number | null
  ownerName?: string | null
  parentId?: number | null
  releaseId?: number | null
  releaseName?: string | null
  /**
   * r53：需求直接挂迭代（NULL/缺省 = 未排入迭代）。旧后端不下发这两个字段时
   * 概览区显示「未排入迭代」，「调整」按钮仍可用——归属以服务端 PUT 的结果为准。
   */
  sprintId?: number | null
  sprintName?: string | null
  expectedDeliveryDate?: string | null
  childCount?: number
  doneCount?: number
  estimateDays?: number | null
  actualDays?: number | null
  risk?: boolean
  summary?: boolean
  updatedAt?: string
  createdAt?: string
  /** r47 需求池运营：跟单人数（列表行与详情同源，旧后端缺省 0） */
  followCount?: number
  /** 当前用户是否已跟单 */
  followedByMe?: boolean
  /** 关闭原因：`MERGED` 表示「已并入主需求」 */
  closeReason?: string | null
  /** closeReason=MERGED 时的主需求 id（点击可跳转） */
  mergedIntoId?: number | null
}

/* ---------------- r47 需求池运营（相似 / 跟单 / 合并） ---------------- */

/** `GET /requirements/similar` 与 `GET /requirements/{id}/similar` 的单条命中 */
export interface SimilarRequirementItem {
  id: number
  code: string
  type: string
  title: string
  status: string
  domainId?: number | null
  reporterName?: string | null
  orgName?: string | null
  /** 相似度（0~1 或分制，后端唯一事实源；页面仅展示，不再二次打分） */
  score: number
  followCount: number
}

export interface SimilarRequirementPage {
  items: SimilarRequirementItem[]
  total: number
}

/** `POST /requirements/{id}/follow` 结果 */
export interface RequirementFollowResult {
  id: number
  followCount: number
  followedByMe: boolean
  created: boolean
}

/** `GET /requirements/{id}/followers` 的单条跟单人 */
export interface RequirementFollower {
  userId: number
  userName?: string | null
  orgId?: number | null
  orgName?: string | null
  note?: string | null
  createdAt?: string | null
}

export interface RequirementOrgCount {
  orgId?: number | null
  orgName?: string | null
  count: number
}

export interface RequirementFollowerPage {
  items: RequirementFollower[]
  total: number
  page: number
  size: number
  /** 当前用户是否在跟单之列 */
  mine: boolean
  /** 按组织聚合的人数（后端已排序，页面不再重算） */
  orgs: RequirementOrgCount[]
}

/** `POST /requirements/{id}/merge` 请求体 */
export interface RequirementMergePayload {
  targetId: number
  reason?: string
}

/** 合并结果：被并需求 → 主需求，跟单与子需求迁入数 */
export interface RequirementMergeResult {
  sourceId: number
  targetId: number
  movedFollows: number
  movedChildren: number
  closed: boolean
}

export interface RequirementRollup {
  childCount: number
  doneCount: number
  estimateDays: number
  actualDays: number
}

/**
 * 详情 `view.decomposeGate`：拆解前置门的**服务端唯一事实源**（r23）。
 * 只描述类型/状态前置，不含权限——权限仍由 `can('req:split')` + 403 决定。
 * `allowed=true` 时 `reason=null`；`required` 为所需状态（或状态列表），信息性。
 */
export interface RequirementDecomposeGate {
  allowed: boolean
  reason: string | null
  parentStatus: string
  required: string | string[] | null
}

export interface RequirementDelivery {
  mrUrl?: string | null
  estimateDays?: number | null
  actualDays?: number | null
  owner?: { id: number; name: string } | null
}

/**
 * 工时评估块（r26 · `WBS_ESTIMATE`，后端 `WbsEstimateViews.EstimateView`）。
 * 字段与后端 record 一一对应：改一处必须同步另一处（TECHNICAL §3.2）。
 * `status` 六态：NONE / PENDING / APPROVED / REJECTED / SUPERSEDED / STALE。
 */
export interface EstimateBlock {
  status: string
  instanceId: number | null
  instanceStatus: string | null
  /** 单据人天（提交时的快照值，待审/驳回时它也用于「评估人天」列） */
  proposedDays: number | null
  /** 审批通过时落库的人天；未通过为 null */
  approvedDays: number | null
  note: string | null
  /** 驳回原因；STALE 时为空（原因由前端固定文案说明） */
  reason: string | null
  approverId: number | null
  submittedAt: string | null
  decidedAt: string | null
  /** 门要求的动作码（`ESTIMATE_APPROVED`），仅 409 场景使用；详情里恒 null */
  required: string | null
}

/** `POST /requirements/{id}/estimate` 的 201 响应 */
export interface EstimateCreated {
  instanceId: number
  status: string
  estimate: EstimateBlock | null
}

/**
 * 详情里服务端下发的「写权限袋」。
 *
 * 后端 `RequirementViews.Detail.permissions` 是 `Map<String, Object>`（r40 起键含
 * `changeRequest` / `changeApply` / `editableFields`；更早的响应只有 `fields`）。
 * 键位随迭代增长，所以这里保持开放字典而不是逐个补键——读取方必须自行窄化，
 * 例如 `views/req/change.ts:changePermissionsOf()`。
 */
export type RequirementPermissions = Record<string, unknown>

/**
 * GET/详情类端点里 `RequirementViews.View` 的扁平形状（已归一）。
 * 注意：线上 `GET /requirements/{id}` 外面还包了一层，见 {@link RequirementDetailResponse}；
 * 页面统一通过 `normalizeRequirementDetail` 转成本类型，不要在页面里直接摊平。
 */
export interface RequirementDetail extends RequirementRow {
  domain?: { id: number; name: string } | null
  parent?: { id: number; code: string; title: string } | null
  children: RequirementRow[]
  rollup?: RequirementRollup
  delivery?: RequirementDelivery
  release?: { id: number; name: string; status?: string } | null
  /** 服务端唯一事实源：只渲染这里给出的动作（DESIGN §10 / AC-3） */
  allowedActions: string[]
  permissions?: RequirementPermissions
  attachments?: AttachmentRow[]
  /** 拆解前置门（r23）；仅详情返回，列表行为 null/缺失 */
  decomposeGate?: RequirementDecomposeGate
  /** 工时评估块（r26）；BUS 无评估单时后端给 null，NONE 是完整对象 */
  estimate?: EstimateBlock | null
  /**
   * r43 字段矩阵投影（Detail 顶层下发）。三数组互斥、并集 11 字段、规范序；
   * 任一缺失即按 fail-closed 渲染（见 `views/req/editability.ts:editabilityOf`）。
   */
  editableFields?: RequirementFieldRule[] | null
  changeRequiredFields?: RequirementFieldRule[] | null
  lockedFields?: RequirementFieldRule[] | null
  /** 业务域 id 列表（详情只读展示；列表行仍只有 `domainId`） */
  domainIds?: number[] | null
  /** 需求级 Sonar 项目键（空表示回落版本默认值），只读展示 */
  sonarProjectKey?: string | null
  /**
   * r49：所属项目组（`RequirementViews.View.projectId`）。评审人下拉从项目组成员里选；
   * 为空表示该需求还没挂项目组，发起评审时会回退「提报人 + 域负责人」。
   */
  projectId?: number | null
  /**
   * r49：PDR 评审单（`RequirementViews.Detail.pdrReview`，与 `view` **平级**）。
   * 只有 PDR 类型且发起过才有值；未发起是 `{review: null, opinions: []}`，
   * 非 PDR 类型为 null/缺失 —— 三种情况在 `PdrReviewPanel` 里分成三种渲染。
   */
  pdrReview?: PdrReviewDetail | null
}

/**
 * `GET /api/req/requirements/{id}` 的**真实线上形状**（RequirementViews.Detail）：
 * `{view, children, allowedActions, permissions}`。页面不要声明成扁平；
 * 需要页面形状时走 `normalizeRequirementDetail()`。
 */
export interface RequirementDetailResponse {
  view: RequirementDetail
  children: RequirementRow[]
  allowedActions: string[]
  permissions?: RequirementPermissions
  /** r26：评估块在**顶层**（不在 view 里），`normalizeRequirementDetail` 不搬运它 */
  estimate?: EstimateBlock | null
  /** r43：可编辑性三数组与两个只读展示字段同样在 `Detail` 顶层（不在 view 里） */
  editableFields?: RequirementFieldRule[] | null
  changeRequiredFields?: RequirementFieldRule[] | null
  lockedFields?: RequirementFieldRule[] | null
  domainIds?: number[] | null
  sonarProjectKey?: string | null
  /** r49：PDR 评审单（`RequirementViews.Detail.pdrReview`），与 `view` 平级 */
  pdrReview?: PdrReviewDetail | null
  /** r49：项目组 id（`view.projectId` 的顶层同名兜底；两条分支都认） */
  projectId?: number | null
}

/** 创建/拆解返回 `{id,code,type,status,allowedActions}`（不是详情）。 */
export interface RequirementCreated {
  id: number
  code: string
  type: RequirementType
  status: string
  allowedActions: string[]
}

export interface CreateRequirementPayload {
  type: RequirementType
  title: string
  description: string
  domainIds: number[]
  priority: Priority
  expectedDeliveryDate?: string | null
  parentId?: number | null
  /**
   * 需求级 Sonar 项目键（仅 `updateRequirement` 生效：PUT/PATCH /requirements/{id} 的 extra 字段）。
   * 空串或 null 表示清除自有键、回落到版本默认值；非法字符服务端 400 `SONAR_KEY_INVALID`。
   * 创建接口忽略此字段——新建时还没有 Sonar 快照可对齐，键应在需求详情里补。
   */
  sonarProjectKey?: string | null
  attachments?: number[]
}

export interface ActionPayload {
  action: string
  comment?: string
}

export interface ActionResponse {
  status: string
  allowedActions: string[]
}

export interface AttachmentRow {
  id: number
  fileName: string
  size?: number
  uploadedBy?: string
  createdAt?: string
}

/* ---------------- 审批 ---------------- */

export type ApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN' | 'CANCELLED' | 'SKIPPED'

export interface ApprovalTimelineEvent {
  action: string
  operator: string
  comment?: string | null
  at: string
  origin?: 'SIGN' | 'ADD_SIGN' | 'REMOVE_SIGN' | 'TRANSFER' | 'WITHDRAW' | 'URGE' | null
}

export interface ApprovalTaskRow {
  id: number
  nodeId?: number
  nodeName: string
  assignee: { id: number; name: string }
  status: ApprovalStatus
  comment?: string | null
  handledAt?: string | null
}

export interface ApprovalInstanceDetail {
  instance: {
    id: number
    definitionId?: number
    definitionVersion: number
    status: ApprovalStatus
    currentNode: string | null
    initiator?: { id: number; name: string } | null
    startedAt?: string
  }
  document: {
    bizType: string
    bizId: number
    summary: Record<string, unknown> | string
  }
  nodes: Array<{ id: number; name: string; mode?: string; status?: string }>
  tasks: ApprovalTaskRow[]
  timeline: ApprovalTimelineEvent[]
}

export interface ApprovalTodoRow {
  taskId: number
  instanceId: number
  bizType: string
  bizId: number
  summary: string
  nodeName: string
  arrivedAt: string
  dueAt?: string | null
  initiator?: string
}

/* ---------------- 版本 / 发布单 ---------------- */

export type ReleaseStatus = 'PLAN' | 'LOCKED' | 'PUBLISHED' | 'CANCELLED'

export interface ReleaseRow {
  id: number
  code: string
  name: string
  status: ReleaseStatus
  domainId?: number
  domainName?: string
  startDate?: string
  endDate?: string
  plannedReleaseDate?: string
  gateMode?: 'STRICT' | 'LOOSE'
  /**
   * r52：涉互联互通。打开后生产发版单必须上传联调报告（R4）。
   * 服务端 ReleaseView 目前尚未回传该字段（契约缺口，已在上线汇报中列出）：
   * 缺失时开关按「未开启」渲染并标注字段缺失，避免把 undefined 显示成关闭的既成事实。
   */
  interconnect?: boolean | null
  /** 发布等级（r30）：常规/紧急/回滚决定审批链槽位 */
  releaseLevel?: ReleaseLevel | null
  releaseLevelLabel?: string | null
  emergencyReason?: string | null
  previousDeployOrderCode?: string | null
  lockedAt?: string | null
  releasedAt?: string | null
  /** 服务端给出的可执行动作（release:plan 权限下的 lock/publish/…），页面只渲染这些 */
  allowedActions?: string[]
  requirementCount?: number
  doneCount?: number
  riskCount?: number
}

/* ---------------- 发版多级审批链（r30） ----------------
 * 这里只声明「服务端已经判定好」的字段：段状态、段原因、段 digest、审批级状态全部由后端给定。
 * 前端不推导 PASS/FAIL（不得按签署数自行判门，也不得复述 9 项准入顺序）。
 */

/** NORMAL 常规 / EMERGENCY 紧急 / ROLLBACK 回滚：取值与 ReleaseLevel#normalise 同源 */
export type ReleaseLevel = 'NORMAL' | 'EMERGENCY' | 'ROLLBACK'

/** 段状态：后端给 PASS/FAIL/IN_PROGRESS/MISSING，旧版可能给 OK；未知值按 MISSING 展示 */
export type FlowSegmentStatus = 'PASS' | 'OK' | 'IN_PROGRESS' | 'PENDING' | 'FAIL' | 'MISSING'

export interface FlowPlanLine {
  code: string
  status?: string | null
  conclusion?: string | null
}

export interface FlowTestPlanSegment {
  status?: FlowSegmentStatus | string | null
  reason?: string | null
  total?: number
  approved?: number
  pending?: number
  allApproved?: boolean
  plans?: FlowPlanLine[]
}

export interface FlowSignoffLevel {
  orderNo: number
  signRole?: string | null
  roleName?: string | null
  status?: string | null
  signerName?: string | null
  signedAt?: string | null
}

export interface FlowSignoffSegment {
  status?: FlowSegmentStatus | string | null
  reason?: string | null
  reportId?: number | null
  versionNo?: number | null
  conclusion?: string | null
  levels?: FlowSignoffLevel[]
  approved?: number
  total?: number
  pendingRole?: string | null
}

export interface FlowGateRuleLine {
  code: string
  status?: string | null
  /** 必过规则（后端 RuleLine.required）：仅用于展示“必过/参考”，不参与判定 */
  required?: boolean
  actual?: string | null
  threshold?: string | null
  fixHint?: string | null
}

export interface FlowQualityGateSegment {
  status?: FlowSegmentStatus | string | null
  reason?: string | null
  result?: string | null
  snapshotId?: number | null
  gateId?: number | null
  reportId?: number | null
  computedAt?: string | null
  failedRules?: FlowGateRuleLine[]
  /** r33：SKIPPED 规则单列（旧快照没有该字段，回放按 status 从 failedRules 分桶） */
  skippedRules?: FlowGateRuleLine[]
  /** r33 五计数：旧快照缺字段为 undefined/null，前端只按 status 分桶、不依赖计数 */
  total?: number | null
  passedCount?: number | null
  waivedCount?: number | null
  failedCount?: number | null
  skippedCount?: number | null
  waivers?: Array<Record<string, unknown>>
}

export interface FlowAdmissionItem {
  code?: string
  name?: string
  order?: number
  status?: string
  passed?: boolean
  detail?: string | null
  fixHint?: string | null
  reasonCode?: string | null
  /** 后端 DeployAdmissionSegment.items 是 Map<String,Object>，允许有扩展字段 */
  [key: string]: unknown
}

export interface FlowDeployAdmissionSegment {
  status?: FlowSegmentStatus | string | null
  reason?: string | null
  deployOrderId?: number | null
  code?: string | null
  orderStatus?: string | null
  /** true = 已提交单据读冻结快照；false = DRAFT 实时评估 */
  frozen?: boolean
  items?: FlowAdmissionItem[]
  passedCount?: number
  failedCount?: number
}

/** GET /releases/{id} 的 flowChain：四段同源 + 段级 digest（前端只读展示） */
export interface FlowChain {
  releaseLevel?: ReleaseLevel | string | null
  testPlan?: FlowTestPlanSegment | null
  signoff?: FlowSignoffSegment | null
  qualityGate?: FlowQualityGateSegment | null
  deployAdmission?: FlowDeployAdmissionSegment | null
  digests?: Record<string, string> | null
}

export interface ApprovalLevel {
  index: number
  nodeKey: string
  nodeName: string
  /** ALL 会签 / ANY 或签（后端原值） */
  mode?: string | null
  /** APPROVED / ACTIVE / PENDING / WAITING / REJECTED */
  status?: string | null
  approvers?: number[]
  handledAt?: string | null
  comment?: string | null
}

/** 提交时固化的不可变快照（只插不改，按轮次回放） */
export interface FlowSnapshot {
  round: number
  capturedAt?: string | null
  releaseLevel?: ReleaseLevel | string | null
  definitionId?: number | null
  definitionVersion?: number | null
  nodeKeys?: string[]
  chain?: FlowChain | null
  /** 64 位十六进制 */
  payloadHash: string
  /** 段级是否已变化（后端比较 digest，前端不自行判断） */
  segmentStale?: Record<string, boolean> | null
  changedSinceSubmit?: boolean
}

export interface FlowSnapshotSummary {
  round: number
  capturedAt?: string | null
  payloadHash: string
}

export interface FlowBindingNode {
  key: string
  name: string
  mode?: string | null
}

/** /admin/flow-bindings 的 6 个槽：tenant+bizType+level 唯一 */
export interface FlowBindingSlot {
  bizType: string
  releaseLevel: ReleaseLevel | string
  releaseLevelLabel?: string | null
  definitionId?: number | null
  definitionName?: string | null
  definitionVersion?: number | null
  status?: string | null
  /** true = 未配置绑定、按默认定义解析；reset 后回到 true */
  isDefault: boolean
  nodes?: FlowBindingNode[]
  /** 后端 BindingSlot 末位字段：最近一次绑定变更时间（未绑定时为 null） */
  updatedAt?: string | null
}

export interface ReleaseDetail {
  release: ReleaseRow
  requirements: RequirementRow[]
  stats: { total: number; done: number; estimateDays: number; actualDays: number }
  riskItems: RequirementRow[]
  /** 逐级审批阶梯；长度等于绑定定义节点数 */
  approvalLevels?: ApprovalLevel[]
  activeInstanceId?: number | null
  flowChain?: FlowChain | null
  rejectedNodeKey?: string | null
  rejectedNodeName?: string | null
  rejectedBy?: number | null
  rejectedAt?: string | null
  rejectReason?: string | null
}

export type DeployOrderStatus =
  | 'DRAFT'
  | 'PENDING_APPROVAL'
  | 'APPROVED'
  | 'REJECTED'
  /** r52 R7：用户测试单登记 PASS 后的终态（生产发版单只认这一态） */
  | 'EXECUTED'
  | 'EXECUTING'
  | 'SUCCESS'
  | 'FAILED'
  | 'ROLLED_BACK'

/** r52 单据类型：用户测试申请（准生产）/ 生产发版申请（生产） */
export type DeployOrderType = 'USER_TEST' | 'PROD_RELEASE'

/**
 * r52 R3 提交时间窗（详情页只读提示，真正的闸门在服务端）。
 * 计划日取 release.plannedReleaseDate，为空回退 endDate（契约 §5 R3）。
 */
export interface DeploySubmitWindow {
  plannedDate?: string | null
  mustSubmitBefore?: string | null
  /** 按今天算已经超过最晚提交日 */
  late?: boolean
}

export interface AdmissionSnapshot {
  items: GateItem[]
  checkedAt?: string | null
  stale?: boolean
  /** 9 项事实的签名：任一项证据变化必须变化，否则旧结果会被误判为最新 */
  signature?: string | null
  /** M6 之前生成的 5 项单据：视图补 legacy 标记，不伪造 PASS */
  legacy?: boolean
  passed?: boolean
  /** M7：四态计数（服务端唯一算法；前端不自己数） */
  counts?: AdmissionCounts
  /** 跳过项数；>0 时提交必须回传等值 acknowledgedSkipCount */
  skipCount?: number
  /** 阻断提交的项（有 FAIL 时非空） */
  blocking?: string[]
  /** 有项因超预算/数据不可用而降级为 SKIP 时为 true */
  partial?: boolean
}

export interface DeployOrderRow {
  id: number
  code: string
  releaseId: number
  releaseName?: string
  env: string
  status: DeployOrderStatus
  windowStart?: string
  windowEnd?: string
  artifactVersion?: string
  ownerId?: number
  ownerName?: string
  createdAt?: string
  /** r52：老单（V28 之前）为 null，前端不得猜成某个类型 */
  orderType?: DeployOrderType | null
  /** r52：生产发版单的「目标环境」；服务端行里只有 env，详情才有 targetEnv */
  targetEnv?: string | null
  /** r52 两段式：本单固化的用户测试单 id */
  userTestOrderId?: number | null
  /**
   * r52 两段式：被引用用户测试单的当前状态。
   * 列表接口（契约 §4）目前只回 orderType/userTestOrderId/interopRequired，
   * 该字段缺失时列表按「已关联待确认」展示，不编造「已验证」。
   */
  userTestStatus?: string | null
  /** r52 R4：版本 interconnect=true 且本单为生产发版单时为 true */
  interopRequired?: boolean
}

export interface DeployOrderDetail extends DeployOrderRow {
  steps?: unknown
  rollbackPlan?: string
  impact?: string
  admission?: AdmissionSnapshot
  /** 继承自版本的发布等级（发布单只读，不允许在单据上改） */
  releaseLevel?: ReleaseLevel | null
  approvalLevels?: ApprovalLevel[]
  /** 提交时固化的快照；DRAFT 为 null */
  flowSnapshot?: FlowSnapshot | null
  /** 按轮次升序 */
  flowSnapshotHistory?: FlowSnapshotSummary[]
  forcedRelease?: { reason: string; by: string; at: string } | null
  /** 提交时固化的门禁快照（AC-5/AC-7）：回放只看它，不重算 */
  qualityGateSnapshotId?: number | null
  gateResult?: GateStatus | string | null
  /** NO-GO 已二次确认（AC-10）：再次提交不再重复要确认 */
  noGoConfirmed?: boolean
  review?: ReviewRow | null
  execution?: {
    result: 'SUCCESS' | 'FAILED' | 'ROLLED_BACK'
    startedAt?: string
    endedAt?: string
    note?: string
    defectId?: number | null
  } | null
  /** r52 R4：联调报告附件 id（挂在本单 biz_type='DEPLOY_ORDER' 下） */
  interopReportAttachmentId?: number | null
  /** r52 R3：计划日缺失时为 null（服务端跳过时间窗） */
  submitWindow?: DeploySubmitWindow | null
}

/** POST `/deploy-orders/{id}/submit` 的返回；NO-GO 未确认时抛 409 NO_GO_CONFIRM_REQUIRED */
export interface DeploySubmitResult {
  status: DeployOrderStatus | string
  snapshotId?: number | null
  gateResult?: GateStatus | string | null
}

/** 409 明细里 `failedRules` 的元素：受理门禁失败时逐条给出修复指引 */
export interface AdmissionConflictDetail {
  failedRules?: GateRuleResult[]
  failedCodes?: string[]
  snapshotId?: number | null
  allowedNext?: string[]
  unmet?: Array<{ key: string; label?: string; actual?: string; expected?: string; fixHint?: string }>
  unexecutedCaseIds?: number[]
  reason?: string
}

/* ---------------- 门禁 / 准入 ---------------- */

/**
 * 准入项四态（M7 · DESIGN §5.2）：CLOSED 不阻断也不进分母，SKIP 永不计 PASS。
 * 判定与计数全部由服务端下发，前端只做展示映射。
 */
export type AdmissionStatus = 'PASS' | 'FAIL' | 'SKIP' | 'CLOSED'

export interface GateItem {
  code: string
  name: string
  /** 兼容字段：服务端恒有，且恒等于 status === 'PASS' */
  passed: boolean
  /** M7 四态；M6 历史快照无此字段时回落到 passed ? PASS : FAIL */
  status?: AdmissionStatus
  /** 9 项固定顺序（1 起） */
  order?: number
  /** 跳过/关闭/失败的结构化原因码（见 TECHNICAL §4.6） */
  reasonCode?: string | null
  /** 本地证据摘要：build#1284、sonar 快照 hash、sha256 前 12 位… */
  evidence?: string | null
  detail?: string | null
  fixHint?: string | null
  forced?: boolean
  /** 第 6 项（QUALITY_GATE）展开的 5 条规则结果，形状与 deliver 侧 GateSnapshot 一致 */
  rules?: GateRuleResult[]
  /** 第 6 项引用的快照 id；缺失表示门禁从未求值（fail-closed） */
  snapshotId?: number | null
  /** 该条是否属于阻塞项（历史 5 项为 true） */
  required?: boolean
}

/** 计数条：通过 x · 失败 y · 跳过 z · 关闭 w；active = total - closed */
export interface AdmissionCounts {
  passed: number
  failed: number
  skipped: number
  closed: number
  active: number
  total: number
}

export interface GateBlocker {
  caseId?: number
  caseCode?: string
  caseVersion?: number
  result?: string
  note?: string | null
  name?: string
  detail?: string
}

export interface GateDecision {
  passed: boolean
  mode: 'STRICT' | 'LOOSE' | string
  reason?: string
  blockers?: GateBlocker[]
  items?: GateItem[]
}

/* ---------------- 缺陷 / 任务 / 迭代 ---------------- */

export type DefectStatus = 'NEW' | 'IN_PROGRESS' | 'PENDING_VERIFY' | 'CLOSED'
export type Severity = 'P0' | 'P1' | 'P2' | 'P3'

export interface DefectRow {
  id: number
  code: string
  title: string
  status: DefectStatus
  severity: Severity
  priority?: Priority
  domainId?: number
  vendorId?: number | null
  requirementId?: number | null
  requirementCode?: string
  releaseId?: number | null
  handlerId?: number | null
  handlerName?: string | null
  reporterName?: string
  reopenCount?: number
  foundAt?: string
  closedAt?: string | null
  expectedFixDate?: string | null
  testCaseCode?: string
  testCaseVersion?: number
  summary?: boolean
}

export interface DefectDetail extends DefectRow {
  description?: string
  reproSteps?: string
  attachments?: AttachmentRow[]
  allowedActions?: string[]
}

export interface TaskRow {
  id: number
  code?: string
  requirementId: number
  title: string
  status: string
  assigneeId?: number | null
  assigneeName?: string | null
  estimateHours?: number
  startDate?: string
  dueDate?: string
  sortNo?: number
}

export interface SprintBoard {
  columns: Array<{ key: string; name: string }>
  lanes: Array<{ id: number; name: string }>
  tasks: TaskRow[]
}

/* ---------------- r53 迭代增强（DESIGN-SPRINT-ENHANCE §4 / §5） ---------------- */

/**
 * 迭代行（deliver `SprintViews.SprintView`，DESIGN §4.1）。
 * `releaseName` / `requirementCount` 是 r53 新增字段：旧后端不下发时页面显示「—」，
 * 前端**不本地估算**——版本名取版本下拉的映射，需求数只有服务端能算准。
 */
export interface SprintRow {
  id: number
  releaseId?: number | null
  releaseName?: string | null
  name: string
  goal?: string | null
  startDate?: string | null
  endDate?: string | null
  capacityDays?: number | null
  status: string
  taskCount?: number | null
  doneCount?: number | null
  requirementCount?: number | null
  /** 完成率（服务端 MetricFormulas.passRate，0~1 或 0~100 由 formatPercent 归一） */
  completionRate?: number | null
  updatedAt?: string | null
}

/** `GET /sprints/{id}/requirements` 行（DESIGN §4.1：按 priority, code 排序） */
export interface SprintRequirementRow {
  id: number
  code: string
  title: string
  type: string
  status: string
  priority: string
  estimateDays?: number | null
  sprintId?: number | null
}

/** `GET /sprints/{id}/burndown` 每天一行（DESIGN §5.1） */
export interface BurndownPoint {
  date: string
  idealRemainingHours: number
  remainingHours: number
  doneHours: number
}

/**
 * 燃尽图响应。契约只说「空迭代返回 `[]` 与 `reason`」，没定外层信封，
 * 故 `sprint.ts` 同时接受裸数组与 `{points|days|items, reason}`，见 `fetchBurndown()`。
 */
export interface BurndownResponse {
  points: BurndownPoint[]
  /** `SPRINT_HAS_NO_TASKS` = 空迭代（不是 404，页面显示空态文案） */
  reason?: string | null
}

/** `GET /resources/calendar` 明细行：行 = (人, 日期)（DESIGN §5.2） */
export interface ResourceCalendarRow {
  userId: number
  userName?: string | null
  date: string
  assignedHours: number
  capacityHours?: number | null
}

/** 超容量冲突；`taskIds` 是当天计入的任务 id（抽屉里显示条数） */
export interface ResourceCalendarConflict {
  userId: number
  userName?: string | null
  date: string
  assignedHours: number
  capacityHours: number
  taskIds: number[]
}

/** `GET /resources/calendar` 响应（同样按 `{rows|days|entries, conflicts}` 与裸数组双形态解析） */
export interface ResourceCalendarResponse {
  rows: ResourceCalendarRow[]
  conflicts: ResourceCalendarConflict[]
  /** 缺 start_date/due_date 且无法均摊、被口径跳过的任务（服务端列出，前端只提示条数） */
  skippedTaskIds?: number[]
  /** 服务端当天默认容量（配置项 resource.daily.capacity，缺省 8） */
  capacityHours?: number | null
}

/* ---------------- 用例 / 计划 ---------------- */

export interface TestCaseRow {
  id: number
  code: string
  title: string
  moduleId?: number
  moduleName?: string
  type?: string
  priority?: Priority
  currentVersion?: number
  automated?: boolean
  requirementId?: number | null
  updatedAt?: string
}

export interface CaseStep {
  action: string
  expected: string
}

export interface TestCaseDetail extends TestCaseRow {
  version: number
  precondition?: string
  steps: CaseStep[]
  tags?: string[]
  scriptRef?: string
  readonly?: boolean
}

export interface CaseVersionRow {
  versionNo: number
  createdAt: string
  createdBy?: string
  current?: boolean
  note?: string
}

export type ExecutionResult = 'NOT_RUN' | 'PASS' | 'FAIL' | 'BLOCKED' | 'SKIP'

export interface PlanCaseRow {
  caseId: number
  caseCode: string
  caseVersion: number
  title?: string
  result: ExecutionResult
  executedAt?: string | null
  note?: string | null
  /** MANUAL / AUTO：自动上报的行才带 clientId/runId（后端 TestExecutionEntity） */
  source?: 'MANUAL' | 'AUTO' | string
  clientId?: number | null
  runId?: string | null
}

/** `/test-modules` 模块树节点（≤3 层，level 由服务端算，前端不猜）。 */
export interface TestModuleRow {
  id: number
  parentId?: number | null
  name: string
  path?: string
  level?: number
  domainId?: number | null
  vendorId?: number | null
  sortNo?: number
}

export interface PlanSummary {
  planned: number
  executed: number
  passed: number
  failed: number
  blocked: number
  skip: number
  notRun: number
  passRate: number
  executedPassRate: number
  coverage: number
  complete: boolean
}

export interface TestPlanDetail {
  plan: {
    id: number
    code: string
    name: string
    releaseId?: number
    status?: string
    gateMode?: 'STRICT' | 'LOOSE'
    windowStart?: string
    windowEnd?: string
    ownerName?: string
  }
  cases: PlanCaseRow[]
  summary: PlanSummary
}

/* ---------------- 追溯 ---------------- */

export interface TraceCell {
  state: 'COMPLETE' | 'GAP' | 'NA'
  label?: string
  count?: number
}

export interface TraceRow {
  requirementId: number
  requirementCode: string
  title: string
  type?: RequirementType
  domainName?: string
  vendorName?: string | null
  cells: Record<string, TraceCell>
  gaps: string[]
  complete: boolean
}

/* ---------------- 指标 ---------------- */

export interface MetricDefinition {
  id?: number
  code: string
  name: string
  /** 指标主题（缺陷/测试/交付…），后端 Dictionary 会带上 */
  topic?: string
  formula: string
  /** 数据源与取数口径（展示用，计算只在 MetricFormulas） */
  datasource?: string
  caliberNote?: string
  version?: number
  effectiveAt?: string | null
  ownerName?: string
  updatedAt?: string
}

export interface BoardMetrics {
  metrics: {
    openHigh: number
    density: number | string
    reopenRate: number | string
    mttrMinutes: number | string
  }
  definitions: MetricDefinition[]
  drill?: { path: string; params?: Record<string, string> }
}

export interface TestPassMetrics {
  passRate: number
  executedPassRate: number
  coverage: number
  definition?: MetricDefinition
}

/* ---------------- 管理 ---------------- */

export interface PermissionCell {
  code: string
  allow: string[]
  restricted: string[]
}

export interface PermissionMatrixResponse {
  functions: PermissionCell[]
  roles: Array<string | { code: string; name: string }>
}

/* ---------------- M8 RBAC：三层授权（FUNCTION / MENU / ACTION） ---------------- */

/**
 * 三档语义（与后端 `PermissionMatrix.Access` 同名字同顺序，前端不得再定义第二套）：
 * ALLOW 完整可用；RESTRICTED 入口保留、数据范围收窄；DENY 不可用。
 */
export type AccessLevel = 'ALLOW' | 'RESTRICTED' | 'DENY'

export type SubjectType = 'FUNCTION' | 'MENU' | 'ACTION'

/** 一个角色在某一层上的授权集合（`/auth/me/permissions` 的 restricted 部分） */
export interface LayerSets {
  functionCodes: string[]
  menus: string[]
  actions: string[]
}

/** GET `/auth/me/permissions`：三层集合 + epoch，与后端 PermissionService 同源 */
export interface MyPermissions {
  epoch: number
  functionCodes: string[]
  menus: string[]
  actions: string[]
  restricted: LayerSets
}

/** 角色行（`/admin/roles`） */
export interface RoleRow {
  id: number
  code: string
  name: string
  description?: string | null
  builtin: boolean
  status: string
  userCount: number
  updatedAt?: string | null
}

export interface FunctionGrant {
  code: string
  access: AccessLevel
}

export interface ActionGrant {
  code: string
  name: string
  access: AccessLevel
  highRisk: boolean
  /** 该动作所需功能码（决定动作档位上限的推导输入） */
  functionCodes: string[]
}

export interface PageGrant {
  code: string
  name: string
  routeName?: string | null
  access: AccessLevel
  functionCodes: FunctionGrant[]
  actions: ActionGrant[]
}

export interface ModuleGrant {
  code: string
  name: string
  pages: PageGrant[]
}

/** 保存前的警示（如"动作已授权但页面未授权，配置保留不生效"） */
export interface GrantWarning {
  code: string
  page?: string | null
  actions?: string[]
  message?: string | null
}

/**
 * 未绑定任何页面的功能码分组（r20，`GET /admin/roles/{id}/permissions` 的**顶层**键）。
 *
 * 这 30 个 FUNCTION 码没有页面承载（没有 page.functionCodes 引用它们），却仍能被角色授权，
 * 且 `req.action.approve` / `deploy.action.force_release` / `wiki.action.edit` 等动作正挂在它们上面。
 * 放进 `modules[]` 会伪造页面语义（把 tree/s1/s2 的页面集合撑成 37、168 变 169），所以它是独立分组、
 * 与 `modules` 平级。字段可选：旧后端不带该键时按 0 条处理，避免旧 fixture / 旧桩一起崩。
 */
export interface UnboundFunctionGroup {
  code: string
  name: string
  functions: FunctionGrant[]
}

export interface RoleGrantView {
  role: RoleRow
  epoch: number
  modules: ModuleGrant[]
  unboundFunctions?: UnboundFunctionGroup | null
  warnings: GrantWarning[]
}

export interface GrantInput {
  subjectType: SubjectType
  subjectCode: string
  access: AccessLevel
}

export interface GrantSaveResult {
  epoch: number
  added: number
  removed: number
  changed: number
  highRiskGranted: string[]
  warnings: GrantWarning[]
  effective: { menus?: string[]; actions?: string[] }
}

/** 角色/授权错误码（前端只做映射，不新造码） */
export type RbacErrorCode =
  | 'ADMIN_LOCKOUT_RISK'
  | 'HIGH_RISK_REQUIRES_CONFIRM'
  | 'UNKNOWN_SUBJECT'

export interface AuditRow {
  id: number
  action: string
  bizType?: string
  bizId?: number
  userName?: string
  detail?: unknown
  createdAt: string
}

export interface ApiClientRow {
  id: number
  name: string
  appKey: string
  scopes?: string[]
  ipWhitelist?: string
  rateLimitQps?: number
  status: string
  createdAt?: string
}

/* ================= 质量管理（M6 · TECHNICAL §5.2 / §7.3） =================
 * 唯一口径约定：
 * - 通过率/覆盖率/FPY 等比率由服务端 `MetricFormulas` 算好下发，前端**不再除一次**；
 *   分母为 0 时服务端给 null，页面渲染“—”而不是 0%（AC-8 边界）。
 * - 计划状态机只有 `StateTables.PLAN` 一份，页面渲染动作按钮只读 `allowedNext`
 *   （本文件不复制任何 stepper 顺序）。
 * - 门禁规则结果沿用 platform-contract 的 GateSnapshot 结构（code/status/required/
 *   actual/threshold/fixHint），req 与 deliver 两侧同形，避免两套字段名。
 */

/* ---------------- 测试策略（版本级，可多版本） ---------------- */

export type StrategyStatus = 'DRAFT' | 'ACTIVE' | 'RETIRED'

export interface StrategyScope {
  requirementIds?: number[]
  moduleIds?: number[]
  caseIds?: number[]
  note?: string
}

export interface StrategyRiskRow {
  key: string
  level?: 'HIGH' | 'MEDIUM' | 'LOW' | string
  description?: string
  mitigation?: string
}

export interface StrategyRoundPlan {
  roundNo?: number
  roundType?: string
  name?: string
  scopeMode?: string
  plannedStart?: string
  plannedEnd?: string
  executorIds?: number[]
  note?: string
}

export interface StrategyRow {
  id: number
  releaseId: number
  versionNo: number
  status: StrategyStatus | string
  ownerId?: number | null
  ownerName?: string | null
  resourceNote?: string | null
  updatedAt?: string | null
  updatedBy?: number | null
}

export interface StrategyDetail extends StrategyRow {
  scope?: StrategyScope | null
  risk?: StrategyRiskRow[] | null
  envIds?: number[]
  roundPlan?: StrategyRoundPlan[] | null
  /** 策略引用的环境台账快照（服务端顺带返回，省一次请求） */
  envs?: EnvRow[]
}

/** POST/PUT `/test-strategies` 的请求体 */
export interface StrategyPayload {
  releaseId?: number
  scope?: StrategyScope
  risk?: StrategyRiskRow[]
  envIds?: number[]
  roundPlan?: StrategyRoundPlan[]
  resourceNote?: string
  ownerId?: number
}

/* ---------------- 测试计划生命周期（与 PlanViews.PlanDetail 逐字段对齐） ---------------- */

export interface PlanStrategyRef {
  id: number
  versionNo: number
  status: StrategyStatus | string
}

export interface PlanEnvRef {
  id: number
  name: string
  status: EnvStatus | string
}

export interface PlanCriterionItem {
  key: string
  op: string
  value: number | string
}

export interface PlanCriteria {
  entryCriteriaJson?: string | null
  exitCriteriaJson?: string | null
  entryItems?: PlanCriterionItem[]
  exitItems?: PlanCriterionItem[]
}

export interface PlanRoundsSummary {
  total: number
  activeRoundId?: number | null
  activeRoundNo?: number | null
  conclusion?: string | null
}

export interface PlanAssignmentSummary {
  rows: number
  plannedTotal: number
  caseTotal: number
  /** 计划量与用例总数的差额（服务端算，前端不四舍五入） */
  diff: number
  unassignedCases: number
}

/** PlanViews.Summary：计划、轮次、工作台共用同一组计数 */
export interface PlanCounts {
  total: number
  executed: number
  passed: number
  failed: number
  blocked: number
  notRun: number
  passRate: number | null
  coverage: number | null
}

export interface PlanDetail {
  id: number
  code: string
  name: string
  releaseId: number
  status: PlanStatus | string
  /** 合法动作由服务端状态表给出，stepper 与按钮只读它 */
  allowedNext: string[]
  revision: number
  gateMode: 'STRICT' | 'LOOSE' | string
  windowStart?: string | null
  windowEnd?: string | null
  ownerId?: number | null
  ownerName?: string | null
  strategy?: PlanStrategyRef | null
  env?: PlanEnvRef | null
  criteria?: PlanCriteria | null
  rounds?: PlanRoundsSummary | null
  assignment?: PlanAssignmentSummary | null
  summary?: PlanCounts | null
}

export type PlanStatus =
  | 'DRAFT'
  | 'PENDING_REVIEW'
  | 'APPROVED'
  | 'IN_PROGRESS'
  | 'COMPLETED'
  | 'CLOSED'
  | 'ARCHIVED'

/** PATCH `/test-plans/{id}`（APPROVED 之后必带 reason，服务端校验） */
export interface PlanUpdatePayload {
  name?: string
  windowStart?: string
  windowEnd?: string
  envId?: number | null
  entryCriteria?: unknown
  exitCriteria?: unknown
  approverId?: number | null
  reason?: string
}

/** 提交/批准/驳回/开始/完成/关闭/归档共用的动作体，字段全可选 */
export interface PlanActionPayload {
  reason?: string
  comment?: string
  approverId?: number | null
}

export interface PlanProgressByPerson {
  executorId: number
  executorName: string
  planned: number
  executed: number
  passed: number
  failed: number
  blocked: number
  passRate: number | null
}

export interface PlanProgressByModule {
  moduleId?: number | null
  moduleName?: string | null
  planned: number
  executed: number
  passed: number
  failed: number
  blocked: number
}

export interface PlanOverdueRow {
  caseId: number
  caseCode: string
  title?: string
  executorId: number
  executorName?: string
  dueDate?: string | null
  result?: string | null
}

export interface PlanProgress {
  byPerson: PlanProgressByPerson[]
  byModule: PlanProgressByModule[]
  overdue: PlanOverdueRow[]
  totals: PlanCounts
}

export interface PlanChangeLogRow {
  id: number
  revision: number
  changeType: string
  reason?: string | null
  operatorId?: number | null
  operatorName?: string | null
  approverId?: number | null
  approverName?: string | null
  createdAt?: string | null
  beforeJson?: string | null
  afterJson?: string | null
}

/* ---------------- 轮次 ---------------- */

export type RoundStatus = 'PLANNING' | 'RUNNING' | 'CLOSED'
export type RoundConclusion = 'PASS' | 'FAIL' | 'CONDITIONAL' | 'CANCELLED'

export interface RoundView {
  id: number
  planId: number
  roundNo: number
  roundType: string
  name?: string | null
  status: RoundStatus | string
  conclusion?: RoundConclusion | string | null
  startAt?: string | null
  endAt?: string | null
  caseTotal: number
  executed: number
  passed: number
  failed: number
  blocked: number
  passRate: number | null
  coverage: number | null
  active: boolean
  executorIds?: number[]
  note?: string | null
}

export interface RoundCaseRow {
  caseId: number
  caseCode: string
  title?: string | null
  result?: ExecutionResult | string | null
  executedAt?: string | null
  executorId?: number | null
  note?: string | null
}

export interface RoundDetail {
  round: RoundView
  cases: RoundCaseRow[]
  counts: PlanCounts
}

/** POST `/test-plans/{id}/rounds` */
export interface OpenRoundPayload {
  roundType: string
  name?: string
  /** ALL / RISK / CUSTOM：作用域在开轮时固化 */
  scopeMode?: string
  caseIds?: number[]
  executorIds?: number[]
  note?: string
}

/** POST `/test-plans/{id}/rounds/{roundId}/close`：结论只能下调，服务端判定 */
export interface CloseRoundPayload {
  conclusion: RoundConclusion | string
  note?: string
}

/* ---------------- 执行分配 ---------------- */

export interface AssignmentView {
  id: number
  planId: number
  roundId?: number | null
  executorId: number
  executorName?: string
  moduleId?: number | null
  moduleName?: string | null
  plannedCount: number
  dueDate?: string | null
  executedCount: number
  overdue: boolean
}

export interface AssignmentRow {
  executorId: number
  moduleId?: number | null
  plannedCount: number
  dueDate?: string | null
}

export interface AssignmentReplacePayload {
  roundId?: number | null
  rows: AssignmentRow[]
}

/* ---------------- 测试环境 ---------------- */

export type EnvStatus = 'AVAILABLE' | 'MAINTENANCE' | 'DISABLED'

export interface EnvRow {
  id: number
  name: string
  envType?: string | null
  baseUrl?: string | null
  status: EnvStatus | string
  ownerId?: number | null
  ownerName?: string | null
  note?: string | null
  /** 被进行中计划引用时返回引用计划 id（删除 409 的明细） */
  planIds?: number[]
  createdAt?: string | null
}

export interface EnvPayload {
  name: string
  envType?: string
  baseUrl?: string
  ownerId?: number | null
  note?: string
  status?: EnvStatus | string
}

/* ---------------- 测试报告（不可变版本 + 三级会签） ---------------- */

export type ReportStatus = 'SIGNING' | 'SIGNED' | 'REJECTED' | 'SUPERSEDED'
export type ReportConclusion = 'PASS' | 'FAIL' | 'CONDITIONAL'
export type SignRole = 'TEST_LEAD' | 'PRODUCT' | 'PMO'

export interface ReportRow {
  id: number
  code: string
  scope: 'PLAN' | 'RELEASE' | string
  planId?: number | null
  releaseId?: number | null
  status: ReportStatus | string
  currentVersion: number
  conclusion?: ReportConclusion | string | null
  passRate?: number | null
  coverage?: number | null
  dataCutoff?: string | null
  createdAt?: string | null
}

export interface ReportVersionRow {
  reportId?: number
  versionNo: number
  conclusion: ReportConclusion | string
  passRate: number | null
  coverage: number | null
  status: ReportStatus | string
  resultDigest?: string
  hash?: string
  generatedBy?: number | null
  generatedByName?: string | null
  generatedAt?: string | null
  signedAt?: string | null
}

/** 8 段快照：段名固定，页面按段渲染，未落地的段为 null */
export interface ReportSnapshot {
  conclusion?: ReportConclusion | string
  passRate?: number | null
  coverage?: number | null
  planRevision?: number | null
  resultDigest?: string | null
  sections?: Record<string, unknown>
  [key: string]: unknown
}

export interface ReportVersionDetail extends ReportVersionRow {
  snapshot?: ReportSnapshot | null
}

export interface ReportSignoffRow {
  signRole: SignRole | string
  signerId?: number | null
  signerName?: string | null
  decision?: 'APPROVE' | 'REJECT' | string
  comment?: string | null
  signedAt?: string | null
  orderNo?: number
}

export interface SignoffStep {
  signRole: SignRole | string
  roleName?: string
  status: 'PENDING' | 'SIGNED' | 'REJECTED' | string
  signerName?: string | null
  signedAt?: string | null
  comment?: string | null
  /** 当前轮到谁签（严格顺序，仅一步为 true） */
  current?: boolean
  /** 当前登录人是否有权签这一步 */
  canSign?: boolean
}

export interface SignoffProgress {
  reportId?: number
  versionNo?: number
  status: ReportStatus | string
  conclusion?: ReportConclusion | string | null
  steps: SignoffStep[]
}

export interface ReportDetail {
  report: ReportRow
  currentVersion: ReportVersionDetail
  versions: ReportVersionRow[]
  signoffProgress: SignoffProgress
  /** RELEASE 范围下未被任何已批准计划覆盖的需求（QG-01 的证据） */
  uncoveredRequirements?: Array<{ requirementId: number; code?: string; title?: string }>
  includedPlans?: Array<{ planId: number; code?: string; name?: string }>
}

export interface ReportGeneratePayload {
  scope: 'PLAN' | 'RELEASE'
  planId?: number | null
  releaseId?: number | null
  note?: string
}

export interface ReportSignoffPayload {
  decision: 'APPROVE' | 'REJECT'
  comment?: string
}

export interface ReportDiff {
  from?: number
  to?: number
  passRate?: { before: number | null; after: number | null }
  coverage?: { before: number | null; after: number | null }
  conclusion?: { before: string | null; after: string | null }
  addedFails?: Array<{ caseId?: number; caseCode?: string; title?: string }>
  closedDefects?: Array<{ defectId?: number; code?: string; title?: string }>
}

/* ---------------- 质量门 / 豁免 ---------------- */

export type GateStatus = 'PASS' | 'PASS_WITH_WAIVER' | 'FAIL' | 'NOT_EVALUATED'
export type GateRuleStatus = 'PASS' | 'WAIVED' | 'FAIL' | 'SKIPPED'

/** 与 platform-contract `GateSnapshot.GateRuleResult` 同形（req 准入第 6 项复用） */
export interface GateRuleResult {
  code: string
  status: GateRuleStatus | string
  required: boolean
  /** 实测值，服务端已格式化（“92.1%” / “3”），前端不再换算 */
  actual: string
  threshold: string
  /** 一条可执行的修复指引，页面直接展示 */
  fixHint: string
  /** 规则中文名（规则卡标题），缺省回退到 code */
  name?: string
}

/** 与 platform-contract `GateSnapshot` 同形 */
export interface GateSnapshot {
  snapshotId: number
  releaseId: number
  deployOrderId: number
  reportVersionId?: number | null
  result: GateStatus | string
  /** result_digest：同单同 hash 复用快照（幂等） */
  hash: string
  computedAt?: string | null
  rules: GateRuleResult[]
  openP0P1: number[]
}

export interface GateReplay extends GateSnapshot {
  diff?: { changedRules: GateRuleResult[] }
}

export interface GateRow {
  releaseId: number
  releaseName?: string | null
  gateId?: number | null
  status: GateStatus | string
  evaluatedAt?: string | null
  activeWaiverCount?: number
  reportId?: number | null
  reportVersionId?: number | null
  failedRules?: string[]
}

export interface GateRuleConfig {
  code: string
  enabled: boolean
  threshold?: number | string | null
}

export interface GateRule extends GateRuleConfig {
  name?: string
  /** QG-04 不可豁免（服务端硬判，前端只用于隐藏“申请豁免”） */
  waivable?: boolean
  status?: GateRuleStatus | string
  actual?: string
  thresholdText?: string
  fixHint?: string
  lastEvaluatedAt?: string | null
}

export interface GateDetail {
  releaseId: number
  releaseName?: string | null
  status: GateStatus | string
  rulesetVersion?: number
  evaluatedAt?: string | null
  rules: GateRule[]
  snapshots: GateSnapshot[]
  waivers: WaiverRow[]
}

export type WaiverStatus = 'PENDING' | 'ACTIVE' | 'APPROVED' | 'REJECTED' | 'EXPIRED' | 'REVOKED'

export interface WaiverRow {
  id: number
  gateId?: number | null
  releaseId: number
  ruleCode: string
  ruleName?: string
  reason: string
  impactScope: string
  expiryAt?: string | null
  applicantId?: number | null
  applicantName?: string | null
  approverId?: number | null
  approverName?: string | null
  approvedAt?: string | null
  status: WaiverStatus | string
  revokedBy?: number | null
  revokedAt?: string | null
  revokeReason?: string | null
  createdAt?: string | null
}

export interface WaiverApplyPayload {
  ruleCode: string
  releaseId: number
  reason: string
  impactScope: string
  /** 1–30 天，服务端校验（AC-6 边界） */
  expiryDays: number
}

/* ---------------- 5 项质量指标 ---------------- */

export interface QualityMetricValue {
  code: string
  name: string
  /** 分母为 0 时为 null，页面显示“—” */
  value: number | null
  unit?: string | null
  version?: number | null
  formula?: string | null
  caliberNote?: string | null
  drillQuery?: Record<string, unknown> | null
}

export interface QualityMetrics {
  metrics: QualityMetricValue[]
  fpy?: number | null
  regressionPassRate?: number | null
  escapeRate?: number | null
  postReleaseDefects72h?: number | null
  rollbackRate?: number | null
}

/* ---------------- 工作台 ---------------- */

export interface MyCaseRow {
  caseId: number
  caseCode: string
  title?: string | null
  planId: number
  planCode?: string
  planName?: string
  roundId?: number | null
  roundNo?: number | null
  moduleId?: number | null
  moduleName?: string | null
  executorId?: number | null
  executorName?: string | null
  dueDate?: string | null
  result?: ExecutionResult | string | null
  overdue?: boolean
  /** 未分配给我但我负责的计划里的用例（AC-9.5） */
  unassigned?: boolean
}

/* ---------------- 版本质量 ---------------- */

export interface ReleaseQualityCounts {
  fpy?: number | null
  escape?: number | null
  postRelease?: number | null
  rollback?: number | null
}

export interface ReleaseQuality {
  releaseId: number
  gateHistory: GateSnapshot[]
  reports: ReportRow[]
  openP0P1: Array<{
    defectId?: number
    id?: number
    code?: string
    title?: string
    severity?: string
    status?: string
  }>
  escapeDefects: Array<{
    defectId?: number
    id?: number
    code?: string
    title?: string
    severity?: string
    foundAt?: string | null
  }>
  counts: ReleaseQualityCounts
}

/* ---------------- Go/No-Go 评审（req 域，TECHNICAL §5.3） ---------------- */

export type ReviewDecision = 'GO' | 'CONDITIONAL' | 'NO_GO'
export type ReviewStatus = 'RECORDED' | 'CONFIRMED'

export interface ReviewRow {
  id: number
  releaseId: number
  deployOrderId?: number | null
  gateSnapshotId?: number | null
  reportId?: number | null
  reportVersionNo?: number | null
  meetingAt: string
  decision: ReviewDecision | string
  conditions?: string | null
  gateEvaluated?: boolean
  status: ReviewStatus | string
  createdBy?: number | null
  createdAt?: string | null
  confirmedBy?: number | null
  confirmedAt?: string | null
}

export interface ReviewDetail extends ReviewRow {
  participants?: Array<{ userId?: number; name?: string; role?: string }>
  risks?: Array<{ key?: string; level?: string; note?: string }>
  openDefects?: Array<{ id?: number; code?: string; severity?: string; title?: string }>
  docPath?: string | null
  gateSnapshot?: GateSnapshot | null
}

export interface ReviewCreatePayload {
  meetingAt: string
  decision: ReviewDecision
  deployOrderId?: number | null
  reportId?: number | null
  reportVersionNo?: number | null
  conditions?: string
  participants?: Array<{ userId?: number; name?: string; role?: string }>
  risks?: Array<{ key?: string; level?: string; note?: string }>
  openDefects?: Array<{ id?: number; code?: string; severity?: string; title?: string }>
  docPath?: string
}

/** PATCH `/releases/{id}/quality-settings`：只改未来，不改历史统计 */
export interface ReleaseQualitySettings {
  observationHours?: number
  reportValidityDays?: number
}

/* ---------------- M7 集成域：跨域共享部分 ---------------- */
// 集成域自身 DTO（配置/构建/MR/Sonar/制品/同步日志）集中在 `api/integration.ts`，
// 这里只放"两个以上域都会用到"的三样：提交体、跳过确认明细、功能码（上面已加）。

/**
 * POST `/deploy-orders/{id}/submit` 请求体（TECHNICAL §4.6）。
 * skipCount > 0 时必须回传等值 `acknowledgedSkipCount`，否则 400 `SKIP_NOT_ACKNOWLEDGED`（detail.skipCount）。
 */
export interface DeploySubmitPayload {
  confirmNoGo?: boolean
  acknowledgedSkipCount?: number | null
}

/** 400 `SKIP_NOT_ACKNOWLEDGED` 的 detail：页面照 skipCount 重弹确认框，不吞错 */
export interface SkipAckConflictDetail {
  skipCount?: number
  code?: string
  message?: string
}
