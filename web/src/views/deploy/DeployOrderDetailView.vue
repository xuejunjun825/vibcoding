<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  deployStats,
  evaluateAdmission,
  getDeployFlowSnapshot,
  getDeployOrder,
  recordExecution,
  uploadAttachment,
} from '@/api/req'
import { orderTypeLabel, registerUserTestResult, updateDeployOrder } from '@/api/deploy'
import { ApiError, http } from '@/api/client'
import type {
  AdmissionCounts,
  AdmissionSnapshot,
  DeployOrderDetail,
  FlowSnapshot,
  GateItem,
} from '@/api/types'
import {
  bindArtifact,
  getBoundArtifact,
  type ArtifactItem,
  type ArtifactManualRef,
  type ArtifactView,
} from '@/api/integration'
import ErrorState from '@/components/ErrorState.vue'
import StatusPill from '@/components/StatusPill.vue'
import GateChecklist from '@/components/GateChecklist.vue'
import BuildStatusCard from '@/components/integration/BuildStatusCard.vue'
import ArtifactSummaryCard from '@/components/integration/ArtifactSummaryCard.vue'
import ArtifactPickerDrawer from '@/components/integration/ArtifactPickerDrawer.vue'
import PromoteDialog from '@/components/integration/PromoteDialog.vue'
import ConclusionBar from '@/components/quality/ConclusionBar.vue'
import ApprovalLevelList from '@/components/release/ApprovalLevelList.vue'
import FlowSnapshotCard from '@/components/release/FlowSnapshotCard.vue'
import { usePermission } from '@/composables/usePermission'
import { formatDateTime, formatDuration, formatPercent } from '@/utils/format'
import { messageOf } from '@/views/req/platform'

/**
 * P4 发布单详情：9 项准入常驻清单（不折叠、不用 toast），四态 PASS/FAIL/SKIP/CLOSED；
 * 第 6 项质量门可展开规则卡，跳过项提交时须勾选确认并回传 acknowledgedSkipCount；
 * 构建卡 5s 轮询、制品卡只读本地快照，首屏不向 Jenkins/GitLab/Sonar/Nexus 发起任何外呼。
 * 409 原地展示逐条规则差额；强制放行入口已退役，历史记录只读展示，执行结果单独登记。
 */
const ENVS: Record<string, string> = { DEV: '开发', TEST: '测试', UAT: '准生产', STAGING: '预发', PROD: '生产' }
const RESULTS = [
  { value: 'SUCCESS', label: '成功' },
  { value: 'FAILED', label: '失败' },
  { value: 'ROLLED_BACK', label: '回滚' },
] as const

const route = useRoute()
const router = useRouter()
const { can, canAction } = usePermission()

const detail = ref<DeployOrderDetail | null>(null)
const admission = ref<AdmissionSnapshot | null>(null)
const loading = ref(true)
const evaluating = ref(false)
const error = ref('')
const rejected = ref(false)
const rejectedText = ref('')
const actionError = ref('')

const id = computed(() => Number(route.params.id))
const items = computed<GateItem[]>(() => admission.value?.items ?? detail.value?.admission?.items ?? [])

/** 历史快照没有 status 字段，只能由 passed 反推；有 status 时以服务端四态为准 */
function itemStatus(item: GateItem): 'PASS' | 'FAIL' | 'SKIP' | 'CLOSED' {
  return item.status ?? (item.passed ? 'PASS' : 'FAIL')
}

const failedItems = computed(() => items.value.filter((item) => itemStatus(item) === 'FAIL'))
const skippedItems = computed(() => items.value.filter((item) => itemStatus(item) === 'SKIP'))
const skippedCount = computed(
  () => admission.value?.counts?.skipped ?? admission.value?.skipCount ?? skippedItems.value.length,
)
const closedCount = computed(
  () => admission.value?.counts?.closed ?? items.value.filter((item) => itemStatus(item) === 'CLOSED').length,
)
const missingChecklist = computed(() => items.value.length === 0)

/** 服务端 counts 优先（它知道被策略关闭的项），缺省按四态就地统计 */
const counts = computed<AdmissionCounts>(() => {
  if (admission.value?.counts) return admission.value.counts
  return {
    passed: items.value.filter((item) => itemStatus(item) === 'PASS').length,
    failed: failedItems.value.length,
    skipped: skippedItems.value.length,
    closed: closedCount.value,
    active: items.value.filter((item) => itemStatus(item) !== 'CLOSED').length,
    total: items.value.length,
  }
})

// 只有 FAIL 阻断提交：SKIP 永不计通过但可提交（需勾选确认），CLOSED 表示该项未启用
const allPassed = computed(() => items.value.length > 0 && failedItems.value.length === 0)
const submitBlockReason = computed(() => {
  if (!can('deploy:create')) return '需要权限：deploy:create'
  if (missingChecklist.value) return '尚未完成准入校验，请先执行校验'
  if (!allPassed.value) return `准入未通过（${failedItems.value.length} 项），先修复再提交`
  if (detail.value?.status === 'SUCCESS' || detail.value?.status === 'ROLLED_BACK') return '已完成执行，无需再次提交'
  // r52 R3：提交时间窗（服务端硬校验；这里只是把禁用原因说清楚）
  if (submitWindowLate.value) {
    return `已超过提交时间窗（须在 ${detail.value?.submitWindow?.mustSubmitBefore || '规定日期'} 前）`
  }
  // r52 R4：涉互联互通的生产发版单必须先挂上联调报告
  if (interopRequired.value && !interopReportId.value) return '涉互联互通，须上传联调报告'
  return ''
})

/* ---------------- r52 发布单据化：类型 / 时间窗 / 联调报告 ---------------- */
const orderType = computed(() => detail.value?.orderType ?? null)
/** 只有明确是用户测试单才走「用户测试」视角；orderType 缺失（旧数据/旧后端）按生产单展示 */
const isUserTestOrder = computed(() => orderType.value === 'USER_TEST')
const isProdOrder = computed(() => orderType.value === 'PROD_RELEASE')
const userTestStatus = computed(() => detail.value?.userTestStatus ?? null)
const submitWindowLate = computed(() => detail.value?.submitWindow?.late === true)
const interopRequired = computed(() => isProdOrder.value && detail.value?.interopRequired === true)
const interopReportId = computed(() => detail.value?.interopReportAttachmentId ?? null)

/** 生产发版单的前置用户测试未完成：黄条提示 + 指向对应测试单（§5 R2 硬校验，前端不假装通过） */
const showUserTestBanner = computed(
  () => isProdOrder.value && userTestStatus.value !== 'EXECUTED' && !isFinished.value,
)
/** 已完成（成功/回滚）的单子只读：不再提示时间窗/联调报告，免得把历史单据说成待办 */
const isFinished = computed(() => ['SUCCESS', 'ROLLED_BACK'].includes(detail.value?.status ?? ''))
const showWindowBanner = computed(() => submitWindowLate.value && !isFinished.value)
/** 联调报告只能在还能提交的状态下回填（服务端 PUT 仅允许 DRAFT/REJECTED） */
const canEditInterop = computed(() => ['DRAFT', 'REJECTED'].includes(detail.value?.status ?? ''))

function goUserTestOrder(): void {
  const target = detail.value?.userTestOrderId
  if (target == null) {
    void router.push({ name: 'deploy-orders', query: { orderType: 'USER_TEST', releaseId: String(detail.value?.releaseId ?? '') } })
    return
  }
  void router.push({ name: 'deploy-order-detail', params: { id: target } })
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    detail.value = await getDeployOrder(id.value)
    admission.value = detail.value.admission ?? null
    // 重新拉详情后回到最新轮次：回放态只是视图，不跨刷新保留（避免看到旧轮次却以为是现状）
    replaySnapshot.value = null
    replayError.value = ''
    void loadArtifact()
    if (!admission.value) {
      await evaluate(true)
    }
  } catch (err) {
    error.value = detailErrorText(err)
    detail.value = null
  } finally {
    loading.value = false
  }
}

/**
 * 详情加载失败：区分「单子不存在」（业务 404）与「端点还没上线」（HTTP_404/405）。
 * 后者要给可执行的降级文案，而不是只说「请求的资源不存在」。
 */
function detailErrorText(err: unknown): string {
  if (err instanceof ApiError && (err.code === 'HTTP_404' || err.code === 'HTTP_405')) {
    return '发布单接口尚未上线（后端未部署 r52 端点）：无法读取发布单详情。部署后点「重试」即可。'
  }
  return messageOf(err)
}

/* ---------------- 分级审批与提交快照（r30） ---------------- */
const LEVEL_LABELS: Record<string, string> = { NORMAL: '常规', EMERGENCY: '紧急', ROLLBACK: '回滚' }
const approvalLevels = computed(() => detail.value?.approvalLevels ?? [])
const flowSnapshotHistory = computed(() => detail.value?.flowSnapshotHistory ?? [])
const deployLevelLabel = computed(() => LEVEL_LABELS[detail.value?.releaseLevel ?? ''] ?? '常规')

const replaySnapshot = ref<FlowSnapshot | null>(null)
const replayLoading = ref(false)
const replayError = ref('')
/** 回放态优先，其次详情里的最新快照 */
const shownSnapshot = computed<FlowSnapshot | null>(
  () => replaySnapshot.value ?? detail.value?.flowSnapshot ?? null,
)

/** 轮次回放：最新轮次就地读详情快照，其余轮次走只读 /flow-snapshots/{round} */
async function loadSnapshotRound(round: number): Promise<void> {
  if (!round) return
  const latest = detail.value?.flowSnapshot?.round
  if (latest != null && round === latest) {
    replaySnapshot.value = null
    replayError.value = ''
    return
  }
  replayLoading.value = true
  replayError.value = ''
  try {
    replaySnapshot.value = await getDeployFlowSnapshot(id.value, round)
  } catch (err) {
    replayError.value = messageOf(err)
  } finally {
    replayLoading.value = false
  }
}

async function evaluate(silent = false): Promise<void> {
  evaluating.value = true
  rejected.value = false
  actionError.value = ''
  try {
    admission.value = await evaluateAdmission(id.value)
    if (!silent) ElMessage.success('准入校验已刷新')
  } catch (err) {
    if (!silent) actionError.value = messageOf(err)
  } finally {
    evaluating.value = false
  }
}

onMounted(load)
watch(id, load)

const submitting = ref(false)
const ackOpen = ref(false)
const ackChecked = ref(false)
const ackCount = ref(0)
const ackMessage = ref('')

/** 有 SKIP 时先弹确认框：跳过 ≠ 通过，必须显式勾选并回报数量 */
function requestSubmit(): void {
  if (submitBlockReason.value) return
  if (skippedCount.value > 0) {
    ackCount.value = skippedCount.value
    ackChecked.value = false
    ackMessage.value = ''
    ackOpen.value = true
    return
  }
  void doSubmit(0)
}

async function confirmAck(): Promise<void> {
  if (!ackChecked.value) return
  ackOpen.value = false
  await doSubmit(ackCount.value)
}

async function doSubmit(acknowledgedSkipCount: number): Promise<void> {
  submitting.value = true
  rejected.value = false
  rejectedText.value = ''
  actionError.value = ''
  try {
    // req.ts 的 submitDeployOrder 还没带 acknowledgedSkipCount（跨任务边界），
    // 这里按同一 endpoint 直接提交完整 payload，等该 API 补齐后可删掉这段桥接。
    await http.post(`/api/req/deploy-orders/${id.value}/submit`, {
      confirmNoGo: false,
      acknowledgedSkipCount,
    })
    ElMessage.success('发布申请已提交，进入审批')
    await load()
  } catch (err) {
    if (err instanceof ApiError && err.isConflict) {
      // 先重算再置位：evaluate() 会清掉上一次的拒绝条，顺序反了会让 409 一闪而过
      await evaluate(true)
      const code = err.code || ''
      const detail = err.detail as { skipCount?: number; acknowledged?: number } | undefined
      if (code.includes('SKIP') && (detail?.skipCount ?? 0) > 0) {
        // 服务端认为跳过数已变（例如期间新增了未启用项）：用服务端数字重新确认
        ackCount.value = detail?.skipCount ?? skippedCount.value
        ackChecked.value = false
        ackMessage.value = err.message || '跳过项数量已变化，请重新确认'
        ackOpen.value = true
        return
      }
      rejected.value = true
      rejectedText.value = err.message || '准入校验未通过，提交被拒绝'
      gateFailedRules.value = failedRulesOf(err)
    } else {
      actionError.value = messageOf(err)
    }
  } finally {
    submitting.value = false
  }
}

/* ---------------- r52 联调报告上传（R4） ---------------- */
const interopUploading = ref(false)
const interopError = ref('')
const interopInput = ref<HTMLInputElement | null>(null)

function pickInteropReport(): void {
  interopInput.value?.click()
}

async function onInteropFilePicked(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !detail.value) return
  interopUploading.value = true
  interopError.value = ''
  try {
    // 附件接口要求 bizType/bizId 与发布单对应（后端 R4 用 biz_type='DEPLOY_ORDER' + biz_id=order.id 校验）
    const form = new FormData()
    form.append('file', file)
    form.append('bizType', 'DEPLOY_ORDER')
    form.append('bizId', String(detail.value.id))
    const attachment = await uploadAttachment(form)
    await updateDeployOrder(detail.value.id, { interopReportAttachmentId: attachment.id })
    ElMessage.success('联调报告已上传并关联到本发布单')
    await load()
  } catch (err) {
    interopError.value = interopErrorText(err)
  } finally {
    interopUploading.value = false
  }
}

/**
 * 上传失败的降级：后端附件白名单还没开通 DEPLOY_ORDER（400 BIZ_TYPE_UNSUPPORTED）时，
 * 不假装成功、也不允许提交——把缺口原样说给用户，提交按钮继续禁用并给出同一原因。
 */
function interopErrorText(err: unknown): string {
  if (err instanceof ApiError) {
    if (err.code === 'BIZ_TYPE_UNSUPPORTED') {
      return '后端附件服务尚未开通 DEPLOY_ORDER 业务类型（BIZ_TYPE_UNSUPPORTED），联调报告暂时无法上传；需后端开通该 bizType 后重试。'
    }
    if (err.code === 'HTTP_404' || err.code === 'HTTP_405') {
      return '联调报告上传/关联接口尚未上线（后端未部署 r52 端点）；提交按钮将保持禁用。'
    }
  }
  return messageOf(err)
}

/* ---------------- r52 用户测试单：登记执行结果（R7） ---------------- */
const userTestOpen = ref(false)
const userTestResult = ref<'PASS' | 'FAIL'>('PASS')
const userTestNote = ref('')
const userTestSaving = ref(false)
const userTestError = ref('')
/** 动作码优先；旧会话没有 actions 时回退到功能码，避免按钮无故消失 */
const canRegisterUserTest = computed(() => canAction('deploy.action.execute') || can('deploy:execute'))
/** R7：只有审批通过（或执行中）的用户测试单能登记结果；DRAFT 阶段按钮禁用并说明原因 */
const userTestApprovable = computed(() => ['APPROVED', 'EXECUTING'].includes(detail.value?.status ?? ''))

function openUserTestDialog(): void {
  userTestResult.value = 'PASS'
  userTestNote.value = ''
  userTestError.value = ''
  userTestOpen.value = true
}

async function submitUserTestResult(): Promise<void> {
  if (!detail.value || userTestSaving.value) return
  if (userTestResult.value === 'FAIL' && !userTestNote.value.trim()) {
    userTestError.value = '登记 FAIL 必须填写备注：说明失败现象与下一步处理'
    return
  }
  userTestSaving.value = true
  userTestError.value = ''
  try {
    await registerUserTestResult(detail.value.id, {
      result: userTestResult.value,
      note: userTestNote.value.trim() || undefined,
    })
    ElMessage.success(userTestResult.value === 'PASS' ? '已登记 PASS，用户测试单置为已执行' : '已登记 FAIL，请修复后重新登记')
    userTestOpen.value = false
    await load()
  } catch (err) {
    userTestError.value = userTestErrorText(err)
  } finally {
    userTestSaving.value = false
  }
}

function userTestErrorText(err: unknown): string {
  if (err instanceof ApiError) {
    if (err.code === 'HTTP_404' || err.code === 'HTTP_405') {
      return '登记用户测试结果接口尚未上线（后端未部署 r52 端点），暂时无法登记。'
    }
    if (err.code === 'USER_TEST_ALREADY_EXECUTED') {
      return '该用户测试单已登记为已执行，不能重复登记。'
    }
  }
  return messageOf(err)
}

/* ---------------- 制品（准入第 9 项） ---------------- */
const artifact = ref<ArtifactView | null>(null)
const artifactLoading = ref(false)
const pickerOpen = ref(false)
const promoteOpen = ref(false)
const artifactError = ref('')

async function loadArtifact(): Promise<void> {
  artifactLoading.value = true
  artifactError.value = ''
  try {
    artifact.value = await getBoundArtifact(id.value)
  } catch (err) {
    // 未绑定时服务端返回 404 / 409，都按「空卡」处理，不影响准入清单渲染
    artifact.value = null
    if (err instanceof ApiError && err.status >= 500) artifactError.value = messageOf(err)
  } finally {
    artifactLoading.value = false
  }
}

async function onPickArtifact(item: ArtifactItem): Promise<void> {
  // 检索结果（ArtifactItem）契约里没有数据库 id，只有坐标；有 id 时按 id 绑定，
  // 否则退化为按坐标登记，避免把 undefined 传给服务端（见 OUT-OF-SCOPE）。
  const artifactId = (item as ArtifactItem & { id?: number }).id
  try {
    artifact.value = artifactId
      ? await bindArtifact(id.value, { artifactId })
      : await bindArtifact(id.value, { manual: toManualRef(item) })
    ElMessage.success('已绑定制品')
    await evaluate(true)
  } catch (err) {
    artifactError.value = messageOf(err)
  }
}

function toManualRef(item: ArtifactItem): ArtifactManualRef {
  return {
    repo: item.repository ?? '',
    groupId: item.groupId ?? '',
    artifactName: item.artifactName,
    version: item.version,
    packaging: item.packaging ?? undefined,
    sha256: item.sha256 ?? '',
  }
}

async function onManualArtifact(item: ArtifactManualRef): Promise<void> {
  try {
    artifact.value = await bindArtifact(id.value, { manual: item })
    ElMessage.success('已登记手工制品（准入第 9 项跳过）')
    await evaluate(true)
  } catch (err) {
    artifactError.value = messageOf(err)
  }
}

async function onPromoted(): Promise<void> {
  promoteOpen.value = false
  await loadArtifact()
  await evaluate(true)
}

const canBuild = computed(() => can('deploy:create') || can('deploy:execute'))
const canBindArtifact = computed(() => can('deploy:create'))
const canPromoteArtifact = computed(() => can('deploy:create'))

interface FailedRuleDetail {
  code: string
  name?: string
  actual?: string
  threshold?: string
  fixHint?: string
}

const gateFailedRules = ref<FailedRuleDetail[]>([])

function failedRulesOf(err: ApiError): FailedRuleDetail[] {
  const detail = err.detail as { failedRules?: FailedRuleDetail[]; rules?: FailedRuleDetail[] } | undefined
  const list = detail?.failedRules ?? detail?.rules ?? []
  return list.map((rule) => ({ ...rule, code: rule.code ?? 'QG' }))
}

const executionOpen = ref(false)
const execResult = ref<'SUCCESS' | 'FAILED' | 'ROLLED_BACK'>('SUCCESS')
const execStart = ref('')
const execEnd = ref('')
const execNote = ref('')
const execDefectId = ref<string>('')
const execSaving = ref(false)
const execError = ref('')

function openExecution(): void {
  const execution = detail.value?.execution
  execResult.value = execution?.result ?? 'SUCCESS'
  execStart.value = execution?.startedAt ?? ''
  execEnd.value = execution?.endedAt ?? ''
  execNote.value = execution?.note ?? ''
  execDefectId.value = execution?.defectId ? String(execution.defectId) : ''
  execError.value = ''
  executionOpen.value = true
}

const execDuration = computed(() => {
  if (!execStart.value || !execEnd.value) return ''
  const start = new Date(execStart.value).getTime()
  const end = new Date(execEnd.value).getTime()
  if (Number.isNaN(start) || Number.isNaN(end) || end < start) return ''
  return formatDuration((end - start) / 60000)
})

async function submitExecution(): Promise<void> {
  if (!execStart.value || !execEnd.value) {
    execError.value = '请填写实际开始与结束时间'
    return
  }
  if (execEnd.value < execStart.value) {
    execError.value = '结束时间不能早于开始时间'
    return
  }
  if (execResult.value !== 'SUCCESS' && execNote.value.trim().length < 2) {
    execError.value = '失败或回滚必须填写备注，说明现象与处理'
    return
  }
  execSaving.value = true
  execError.value = ''
  try {
    await recordExecution(id.value, {
      result: execResult.value,
      startedAt: execStart.value,
      endedAt: execEnd.value,
      note: execNote.value.trim() || undefined,
      defectId: execDefectId.value ? Number(execDefectId.value) : undefined,
    })
    executionOpen.value = false
    ElMessage.success('执行结果已登记')
    await load()
  } catch (err) {
    execError.value = messageOf(err)
  } finally {
    execSaving.value = false
  }
}

const stats = ref<{ successRate?: number; avgDurationMinutes?: number; failReasons?: Array<{ reason: string; count: number }> } | null>(null)

async function loadStats(): Promise<void> {
  if (!detail.value) return
  try {
    stats.value = await deployStats({ releaseId: detail.value.releaseId })
  } catch {
    stats.value = null
  }
}

watch(detail, () => {
  void loadStats()
})

function envLabel(value?: string): string {
  return value ? (ENVS[value] ?? value) : '—'
}

function stepsText(value: unknown): string {
  if (value == null || value === '') return '未填写'
  if (typeof value === 'string') return value
  if (Array.isArray(value)) return value.map((step, index) => `${index + 1}. ${String(step)}`).join('\n')
  return JSON.stringify(value)
}

function goBack(): void {
  void router.push({ name: 'deploy-orders' })
}

const goNoGoTone = computed<'success' | 'warning' | 'danger' | 'neutral'>(() => {
  const decision = detail.value?.review?.decision
  if (decision === 'GO') return 'success'
  if (decision === 'CONDITIONAL') return 'warning'
  if (decision === 'NO_GO') return 'danger'
  return 'neutral'
})
const goNoGoLabel = computed(() => {
  const decision = detail.value?.review?.decision
  if (decision === 'GO') return 'GO · 允许发布'
  if (decision === 'CONDITIONAL') return 'CONDITIONAL · 附条件发布'
  if (decision === 'NO_GO') return 'NO-GO · 禁止发布'
  return '尚未生成 Go/No-Go 评审'
})
const goNoGoHint = computed(() => {
  const review = detail.value?.review
  if (!review) return '质量门通过后由 PMO 在发布评审页生成决策记录'
  return `评审时间 ${formatDateTime(review.meetingAt)}${review.conditions ? ` · ${review.conditions}` : ''}`
})
const legacyAdmission = computed(() => Boolean(admission.value?.legacy))
</script>

<template>
  <div class="deploy-detail">
    <ErrorState v-if="error" title="发布单加载失败" :message="error" @retry="load" />

    <template v-else-if="detail">
      <header class="page-head">
        <div class="page-head__left">
          <div class="head-stack">
            <div class="crumbs">
            <button type="button" class="link" @click="goBack">发布单</button>
            <span class="crumbs__sep">/</span>
            <span>{{ detail.code }}</span>
          </div>
          <div class="title-row">
            <h1 class="page-head__title mono">{{ detail.code }}</h1>
            <StatusPill kind="deploy" :value="detail.status" />
            <span v-if="detail.orderType" class="type-pill" :class="detail.orderType === 'USER_TEST' ? 'type-pill--neutral' : 'type-pill--primary'">
              {{ orderTypeLabel(detail.orderType) }}
            </span>
            <span class="env-tag" :class="`env-${String(detail.targetEnv || detail.env).toLowerCase()}`">
              {{ envLabel(detail.targetEnv || detail.env) }}环境
            </span>
            <span class="level-tag" title="等级继承自版本，发布单内不可修改">等级 {{ deployLevelLabel }}</span>
            <span class="artifact">制品 {{ detail.artifactVersion || '—' }}</span>
          </div>
          <p class="meta-line">
            <span>版本 {{ detail.releaseName || `#${detail.releaseId}` }}</span>
            <span>窗口 {{ formatDateTime(detail.windowStart) }} → {{ formatDateTime(detail.windowEnd) }}</span>
            <span v-if="detail.ownerName">负责人 {{ detail.ownerName }}</span>
          </p>
          </div>
        </div>
        <div class="page-head__actions">
          <el-button size="small" :loading="evaluating" @click="evaluate(false)">重新校验</el-button>
          <!-- 用户测试单登记的是 PASS/FAIL（R7），不是发布执行结果，因此两条入口互斥 -->
          <el-button
            v-if="isUserTestOrder"
            type="primary"
            size="small"
            :disabled="detail.status === 'EXECUTED' || !canRegisterUserTest || !userTestApprovable"
            :title="
              detail.status === 'EXECUTED'
                ? '已登记 PASS，不能重复登记'
                : !canRegisterUserTest
                  ? '需要权限：deploy.action.execute'
                  : userTestApprovable
                    ? ''
                    : '用户测试单审批通过后才能登记执行结果'
            "
            @click="openUserTestDialog"
          >
            {{ detail.status === 'EXECUTED' ? '已登记通过' : '登记执行结果' }}
          </el-button>
          <el-button
            v-else
            size="small"
            :disabled="!can('deploy:execute')"
            :title="can('deploy:execute') ? '' : '需要权限：deploy:execute'"
            @click="openExecution"
          >
            登记执行结果
          </el-button>
          <!-- 外层 span 承载 title：禁用的 button 在部分浏览器不显示原生 tooltip -->
          <span class="submit-wrap" :title="submitBlockReason">
            <el-button
              type="primary"
              size="small"
              :loading="submitting"
              :disabled="Boolean(submitBlockReason)"
              @click="requestSubmit"
            >
              {{ detail.status === 'FAILED' ? '重新发起' : skippedCount > 0 ? `提交发布申请（跳过 ${skippedCount} 项）` : '提交发布申请' }}
            </el-button>
          </span>
        </div>
      </header>

      <el-tooltip
        v-if="detail.forcedRelease"
        content="历史强制放行，规则级豁免已替代"
        placement="bottom"
      >
        <div class="legacy-force" role="status">
          <span class="legacy-force__badge">历史强制放行</span>
          <span class="legacy-force__reason">{{ detail.forcedRelease.reason }}</span>
          <span class="muted small">
            {{ detail.forcedRelease.by }} · {{ formatDateTime(detail.forcedRelease.at) }}
          </span>
        </div>
      </el-tooltip>

      <!-- 两段式：生产发版单的前置用户测试未完成（R2）。这里只提示 + 给入口，不假装已通过 -->
      <div v-if="showUserTestBanner" class="user-test-banner" role="status">
        <span class="user-test-banner__badge">前置用户测试</span>
        <span class="user-test-banner__text">
          需要先完成用户测试申请并登记 PASS。当前：
          <b v-if="detail.userTestOrderId != null">
            {{ userTestStatus ? `用户测试状态 ${userTestStatus}` : `已关联用户测试单 #${detail.userTestOrderId}（状态未返回）` }}
          </b>
          <b v-else>未关联用户测试单</b>
          —— 未完成时提交生产发版会被服务端拒绝（409 USER_TEST_REQUIRED）。
        </span>
        <el-button v-if="detail.userTestOrderId != null" link type="primary" size="small" @click="goUserTestOrder">
          查看用户测试单 #{{ detail.userTestOrderId }}
        </el-button>
        <el-button v-else link type="primary" size="small" @click="goUserTestOrder">本版本的用户测试单</el-button>
      </div>

      <!-- 提交时间窗（R3）：late 时提交按钮禁用，原因是服务端硬校验，不是前端拦截 -->
      <div v-if="showWindowBanner" class="window-banner" role="alert">
        <span class="window-banner__badge">已超过提交时间窗</span>
        <span class="window-banner__text">
          须在 {{ detail.submitWindow?.mustSubmitBefore || '规定日期' }} 前提交（计划发布日 {{ detail.submitWindow?.plannedDate || '—' }}）。
          提交按钮已禁用；如仍需发布，请调整版本计划日期。
        </span>
      </div>

      <!-- 联调报告（R4）：interopRequired 的生产发版单必须先挂附件，否则不让提交 -->
      <section v-if="interopRequired && !isFinished" class="surface surface--pad interop-card">
        <header class="interop-card__head">
          <h2 class="section-title">联调报告</h2>
          <span v-if="interopReportId" class="interop-card__ok">已上传（附件 #{{ interopReportId }}）</span>
          <span v-else class="interop-card__missing">未上传：提交按钮保持禁用</span>
        </header>
        <p class="muted small interop-card__hint">
          本版本已开启「涉互联互通」，生产发版单必须上传联调报告；附件须挂在当前发布单下（bizType=DEPLOY_ORDER）。
        </p>
        <div class="interop-card__actions">
          <input ref="interopInput" type="file" class="interop-card__file" accept=".pdf,.doc,.docx,.md,.txt,.png,.jpg,.jpeg,.xlsx" @change="onInteropFilePicked" />
          <el-button
            size="small"
            :loading="interopUploading"
            :disabled="!canEditInterop"
            :title="canEditInterop ? '' : '只有草稿/已驳回的发布单可以上传或更换联调报告'"
            @click="pickInteropReport"
          >
            {{ interopReportId ? '重新上传联调报告' : '上传联调报告' }}
          </el-button>
          <el-button v-if="detail.releaseId" link type="primary" size="small" @click="router.push({ name: 'release-detail', params: { id: detail.releaseId } })">
            查看版本互联互通设置
          </el-button>
        </div>
        <p v-if="interopError" class="dialog-error" role="alert">{{ interopError }}</p>
      </section>

      <ConclusionBar :tone="goNoGoTone" :title="goNoGoLabel" :hint="goNoGoHint" dense>
        <el-button
          v-if="detail.releaseId"
          size="small"
          @click="router.push({ name: 'release-go-no-go', params: { id: detail.releaseId } })"
        >
          查看发布评审
        </el-button>
      </ConclusionBar>

      <div v-if="actionError" class="action-banner" role="alert">
        <span>{{ actionError }}</span>
        <button type="button" class="link" @click="actionError = ''">关闭</button>
      </div>

      <div class="columns">
        <section class="surface surface--flush column-main">
          <div v-if="rejected && gateFailedRules.length > 0" class="gate-conflict" role="alert">
            <header class="gate-conflict__head">
              <strong>质量门未通过，发布申请被拒绝</strong>
              <span class="muted small">{{ rejectedText }}</span>
            </header>
            <ul class="gate-conflict__list">
              <li v-for="rule in gateFailedRules" :key="rule.code" class="gate-conflict__row">
                <span class="mono gate-conflict__code">{{ rule.code }}</span>
                <span class="gate-conflict__name">{{ rule.name || '门禁规则' }}</span>
                <span class="gate-conflict__diff">
                  <span class="ink-danger">{{ rule.actual || '未通过' }}</span>
                  <span class="muted"> / 要求 {{ rule.threshold || '—' }}</span>
                </span>
                <span v-if="rule.fixHint" class="muted small gate-conflict__fix">{{ rule.fixHint }}</span>
                <el-button
                  v-if="detail.releaseId"
                  link
                  type="primary"
                  size="small"
                  @click="router.push({ name: 'quality-gate-detail', params: { releaseId: detail.releaseId } })"
                >
                  去修复
                </el-button>
              </li>
            </ul>
          </div>

          <GateChecklist
            mode="admission"
            title="发布准入检查（9 项）"
            :items="items"
            :counts="counts"
            :partial="Boolean(admission?.partial)"
            :rejected="rejected"
            :rejected-text="rejectedText"
            :checked-at="admission?.checkedAt ?? null"
            :stale="Boolean(admission?.stale)"
          />

          <ArtifactSummaryCard
            :order-id="id"
            :artifact="artifact"
            :loading="artifactLoading"
            :can-bind="canBindArtifact"
            :can-promote="canPromoteArtifact"
            class="artifact-block"
            @pick="pickerOpen = true"
            @promote="promoteOpen = true"
          />
          <p v-if="artifactError" class="muted small artifact-error">{{ artifactError }}</p>

          <div class="checklist-foot">
            <span class="muted small">
              准入由服务端按本地事实实时计算（零外呼），首屏不向 Jenkins / GitLab / Sonar / Nexus 发起请求；第 6 项质量门只透传 deliver 的规则结果。
            </span>
            <span v-if="skippedCount > 0" class="skip-note">
              本次提交有 {{ skippedCount }} 项未校验（跳过 ≠ 通过），提交时需勾选确认。
            </span>
            <span v-if="legacyAdmission" class="muted small">历史快照：仅记录通过/失败两态。</span>
            <span v-if="missingChecklist" class="muted small">尚未拿到校验结果，请点「重新校验」。</span>
          </div>
        </section>

        <aside class="column-side">
          <BuildStatusCard
            :order-id="id"
            :can-trigger="canBuild"
            :trigger-disabled-reason="canBuild ? '' : '需要权限：deploy:create'"
            @settled="evaluate(true)"
          />
          <section class="surface surface--pad side-block">
            <h2 class="section-title">审批进度</h2>
            <ApprovalLevelList :levels="approvalLevels" />
          </section>

          <section class="surface surface--pad side-block">
            <h2 class="section-title">发布基本信息</h2>
            <dl class="fields">
              <dt>单据类型</dt>
              <dd>
                <span v-if="detail.orderType" class="type-pill" :class="detail.orderType === 'USER_TEST' ? 'type-pill--neutral' : 'type-pill--primary'">
                  {{ orderTypeLabel(detail.orderType) }}
                </span>
                <span v-else class="muted">—（旧单或后端未返回）</span>
              </dd>
              <dt>目标环境</dt>
              <dd>{{ envLabel(detail.targetEnv || detail.env) }}</dd>
              <template v-if="isProdOrder">
                <dt>前置用户测试</dt>
                <dd>
                  <template v-if="detail.userTestOrderId != null">
                    <button type="button" class="link" @click="goUserTestOrder">#{{ detail.userTestOrderId }}</button>
                    <span class="muted"> · {{ userTestStatus || '状态未返回' }}</span>
                  </template>
                  <span v-else class="ink-danger">未关联（提交前须完成用户测试）</span>
                </dd>
              </template>
              <template v-if="detail.submitWindow">
                <dt>提交时间窗</dt>
                <dd>
                  计划日 {{ detail.submitWindow.plannedDate || '—' }} · 须在 {{ detail.submitWindow.mustSubmitBefore || '—' }} 前
                  <span v-if="detail.submitWindow.late" class="ink-danger">（已超期）</span>
                </dd>
              </template>
              <dt>发布等级</dt>
              <dd>{{ deployLevelLabel }}（继承版本）</dd>
              <dt>发布步骤</dt>
              <dd>{{ stepsText(detail.steps) }}</dd>
              <dt>回滚方案</dt>
              <dd>{{ detail.rollbackPlan || '未填写' }}</dd>
              <dt>影响范围</dt>
              <dd>{{ detail.impact || '未填写' }}</dd>
            </dl>
          </section>

          <section class="surface surface--pad side-block">
            <h2 class="section-title">执行记录</h2>
            <template v-if="detail.execution">
              <div class="exec-row">
                <span class="muted small">结果</span>
                <StatusPill kind="deploy" :value="detail.execution.result" size="sm" />
              </div>
              <div class="exec-row">
                <span class="muted small">开始</span>
                <span class="num">{{ formatDateTime(detail.execution.startedAt) }}</span>
              </div>
              <div class="exec-row">
                <span class="muted small">结束</span>
                <span class="num">{{ formatDateTime(detail.execution.endedAt) }}</span>
              </div>
              <div v-if="detail.execution.note" class="exec-note">{{ detail.execution.note }}</div>
              <p v-if="detail.execution.defectId" class="muted small">关联缺陷 #{{ detail.execution.defectId }}</p>
            </template>
            <p v-else class="muted small">还没有登记执行结果；发布完成后回填，统计才会准确。</p>
          </section>

          <FlowSnapshotCard
            :snapshot="shownSnapshot"
            :history="flowSnapshotHistory"
            :loading="replayLoading"
            :error="replayError"
            :latest-round="detail.flowSnapshot?.round ?? null"
            @replay="loadSnapshotRound"
            @retry="loadSnapshotRound(shownSnapshot?.round ?? 0)"
          />

          <section class="surface surface--pad side-block">
            <h2 class="section-title">本版本发布统计</h2>
            <div class="mini-stats">
              <div>
                <span class="muted small">成功率</span>
                <b>{{ stats?.successRate != null ? formatPercent(stats.successRate) : '—' }}</b>
              </div>
              <div>
                <span class="muted small">平均耗时</span>
                <b>{{ stats?.avgDurationMinutes != null ? formatDuration(stats.avgDurationMinutes) : '—' }}</b>
              </div>
            </div>
            <ul v-if="stats?.failReasons?.length" class="reasons">
              <li v-for="reason in stats.failReasons" :key="reason.reason">
                <span>{{ reason.reason }}</span>
                <b>{{ reason.count }}</b>
              </li>
            </ul>
            <p v-else class="muted small">暂无失败原因统计。</p>
          </section>
        </aside>
      </div>
    </template>

    <el-dialog v-model="executionOpen" title="登记执行结果" width="520px" append-to-body>
      <el-form label-position="top" size="small">
        <el-form-item label="执行结果" required>
          <el-radio-group v-model="execResult">
            <el-radio-button v-for="item in RESULTS" :key="item.value" :value="item.value">{{ item.label }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <div class="form-row">
          <el-form-item label="实际开始" required>
            <el-date-picker v-model="execStart" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="开始时间" />
          </el-form-item>
          <el-form-item label="实际结束" required>
            <el-date-picker v-model="execEnd" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="结束时间" />
          </el-form-item>
        </div>
        <p v-if="execDuration" class="duration">耗时 {{ execDuration }}（自动计算）</p>
        <el-form-item :label="execResult === 'SUCCESS' ? '备注（可选）' : '备注（必填）'">
          <el-input v-model="execNote" type="textarea" :rows="3" maxlength="300" :placeholder="execResult === 'SUCCESS' ? '补充说明' : '说明现象、影响与处理'" />
        </el-form-item>
        <el-form-item v-if="execResult !== 'SUCCESS'" label="关联缺陷（可选）">
          <el-input v-model="execDefectId" placeholder="缺陷 ID，如 1024" />
        </el-form-item>
      </el-form>
      <p v-if="execError" class="dialog-error">{{ execError }}</p>
      <template #footer>
        <el-button @click="executionOpen = false">取消</el-button>
        <el-button type="primary" :loading="execSaving" @click="submitExecution">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="userTestOpen" title="登记用户测试结果" width="520px" append-to-body>
      <el-form label-position="top" size="small">
        <el-form-item label="执行结果" required>
          <el-radio-group v-model="userTestResult">
            <el-radio-button value="PASS">PASS（通过）</el-radio-button>
            <el-radio-button value="FAIL">FAIL（未通过）</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <p class="muted small user-test-dialog__hint">
          登记 PASS 后用户测试单置为「已执行」，生产发版单才允许提交（R2）；登记 FAIL 可修复后重新登记。
        </p>
        <el-form-item :label="userTestResult === 'FAIL' ? '备注（必填）' : '备注（可选）'">
          <el-input
            v-model="userTestNote"
            type="textarea"
            :rows="3"
            maxlength="300"
            :placeholder="userTestResult === 'FAIL' ? '说明失败现象、影响与下一步处理' : '补充测试范围或结论'"
          />
        </el-form-item>
      </el-form>
      <p v-if="userTestError" class="dialog-error" role="alert">{{ userTestError }}</p>
      <template #footer>
        <el-button @click="userTestOpen = false">取消</el-button>
        <el-button type="primary" :loading="userTestSaving" @click="submitUserTestResult">确认登记</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="ackOpen" title="确认跳过项" width="520px" append-to-body>
      <p v-if="ackMessage" class="dialog-error" role="alert">{{ ackMessage }}</p>
      <p class="ack-lead">
        本次提交有 <b>{{ ackCount }}</b> 项准入未校验（跳过 ≠ 通过）。发布后它们不会补算，责任由提交人承担。
      </p>
      <ul v-if="skippedItems.length" class="ack-list">
        <li v-for="item in skippedItems" :key="item.code">
          <span class="mono ack-list__code">{{ item.code }}</span>
          <span class="ack-list__name">{{ item.name }}</span>
          <span class="ack-list__reason">{{ item.detail || item.reasonCode || '未启用或证据缺失' }}</span>
        </li>
      </ul>
      <el-checkbox v-model="ackChecked" class="ack-check">
        我已知晓 {{ ackCount }} 项未校验
      </el-checkbox>
      <template #footer>
        <el-button @click="ackOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!ackChecked" :loading="submitting" @click="confirmAck">
          仍要提交（跳过 {{ ackCount }} 项）
        </el-button>
      </template>
    </el-dialog>

    <ArtifactPickerDrawer
      v-model="pickerOpen"
      :order-id="id"
      @select="onPickArtifact"
      @manual="onManualArtifact"
    />
    <PromoteDialog v-model="promoteOpen" :artifact="artifact" @promoted="onPromoted" />
  </div>
</template>

<style scoped>
.deploy-detail {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
/* 头部左侧是“面包屑/标题/元信息”的纵向堆栈；全局 .page-head__left 是横排 */
.head-stack {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  min-width: 0;
  max-width: 100%;
}
.page-head__title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  line-height: 24px;
  color: var(--text-title);
}
.crumbs {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-muted-aa);
  margin-bottom: 4px;
  white-space: nowrap;
}
.crumbs__sep {
  color: var(--text-weak);
}
.link {
  border: none;
  background: none;
  padding: 0;
  font-size: inherit;
  color: var(--color-primary);
  cursor: pointer;
}
.link:hover {
  text-decoration: underline;
}
.link:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 2px;
}
.title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.env-tag {
  font-size: 11px;
  padding: 1px 8px;
  border-radius: var(--r-pill);
  background: var(--color-info-bg);
  color: var(--info-ink);
}
/* r30：等级继承自版本，只读展示（不在单据上提供修改入口） */
.level-tag {
  font-size: 11px;
  padding: 1px 8px;
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
  color: var(--text-body);
}
.env-prod {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}
.env-staging {
  background: var(--color-warning-bg);
  color: var(--warning-ink);
}
.artifact {
  font-size: 12px;
  color: var(--text-muted-aa);
  font-family: var(--font-mono);
}
.meta-line {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.legacy-force {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border: 1px solid #e9c989;
  border-left: 3px solid var(--color-warning);
  border-radius: var(--r-ctl);
  background: repeating-linear-gradient(
    45deg,
    #ffefc9,
    #ffefc9 8px,
    #fff7e6 8px,
    #fff7e6 16px
  );
  color: var(--warning-ink);
  font-size: 12px;
}
.legacy-force__badge {
  flex: none;
  padding: 1px 8px;
  border: 1px solid #e9c989;
  border-radius: var(--r-pill);
  background: #fff;
  font-weight: 600;
}
.legacy-force__reason {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.gate-conflict {
  margin: 12px;
  border: 1px solid var(--color-danger);
  border-left: 3px solid var(--color-danger);
  border-radius: var(--r-ctl);
  background: var(--color-danger-bg);
}
.gate-conflict__head {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 12px;
  border-bottom: 1px solid rgba(217, 54, 62, 0.18);
  color: var(--danger-ink);
  font-size: 13px;
}
.gate-conflict__list {
  margin: 0;
  padding: 4px 0;
  list-style: none;
}
.gate-conflict__row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 12px;
  font-size: 12px;
  color: var(--text-body);
}
.gate-conflict__code {
  flex: none;
  width: 64px;
  color: var(--danger-ink);
  font-weight: 600;
}
.gate-conflict__name {
  flex: none;
  min-width: 120px;
  color: var(--text-title);
}
.gate-conflict__diff {
  flex: none;
}
.gate-conflict__fix {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.forced-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border: 1px solid var(--color-warning);
  border-left: 3px solid var(--color-warning);
  border-radius: var(--r-ctl);
  background: var(--color-warning-bg);
  color: var(--warning-ink);
  font-size: 12px;
}
.action-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 12px;
  border: 1px solid var(--color-danger);
  border-left: 3px solid var(--color-danger);
  border-radius: var(--r-ctl);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 13px;
}
.columns {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  gap: 12px;
  align-items: start;
}
.column-main {
  min-width: 0;
  overflow: hidden;
}
.checklist-foot {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 14px;
  border-top: 1px solid var(--divider);
}
.skip-note {
  color: var(--warning-ink);
  font-size: 12px;
}
.artifact-block {
  margin: 12px 12px 0;
}
.artifact-error {
  margin: 6px 14px 0;
  color: var(--danger-ink);
}
.ack-lead {
  margin: 0 0 10px;
  color: var(--text-body);
  font-size: 13px;
  line-height: 20px;
}
.ack-list {
  margin: 0 0 12px;
  padding: 8px 10px;
  max-height: 200px;
  overflow: auto;
  list-style: none;
  border: 1px solid var(--divider);
  border-radius: var(--r-ctl);
  background: var(--bg-sunken);
}
.ack-list li {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 3px 0;
  font-size: 12px;
}
.ack-list__code {
  flex: none;
  color: var(--text-weak);
}
.ack-list__name {
  flex: none;
  color: var(--text-title);
}
.ack-list__reason {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-muted-aa);
}
.ack-check :deep(.el-checkbox__label) {
  font-size: 12px;
  color: var(--text-body);
}
.column-side {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.side-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.section-title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-title);
}
.fields {
  display: grid;
  grid-template-columns: 68px minmax(0, 1fr);
  gap: 6px 10px;
  margin: 0;
  font-size: 12px;
}
.fields dt {
  color: var(--text-muted-aa);
}
.fields dd {
  margin: 0;
  color: var(--text-body);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.exec-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.exec-note {
  padding: 8px;
  border-radius: var(--r-cell);
  background: var(--bg-hover);
  font-size: 12px;
  color: var(--text-body);
  line-height: 1.6;
  white-space: pre-wrap;
}
.mini-stats {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.mini-stats div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.mini-stats b {
  font-size: 16px;
  color: var(--text-title);
  font-variant-numeric: tabular-nums;
}
.reasons {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-body);
}
.reasons li {
  display: flex;
  justify-content: space-between;
  gap: 8px;
}
.form-row {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.duration {
  margin: -4px 0 10px;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.muted {
  color: var(--text-muted-aa);
}
.small {
  font-size: 12px;
}
.mono {
  font-family: var(--font-mono);
}
.num {
  font-variant-numeric: tabular-nums;
}
.dialog-error {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--danger-ink);
}
.type-pill {
  display: inline-block;
  font-size: 11px;
  line-height: 16px;
  padding: 1px 8px;
  border-radius: var(--r-pill);
  white-space: nowrap;
}
.type-pill--neutral {
  background: var(--color-info-bg);
  color: var(--info-ink);
}
.type-pill--primary {
  background: var(--color-primary-light);
  color: var(--color-primary);
}
.user-test-banner,
.window-banner {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border-radius: var(--r-card);
  font-size: 12px;
  line-height: 1.6;
}
.user-test-banner {
  background: var(--color-warning-bg);
  border: 1px solid var(--color-warning-bg);
  color: var(--warning-ink);
}
.window-banner {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}
.user-test-banner__badge,
.window-banner__badge {
  flex: none;
  font-weight: 600;
  padding: 1px 8px;
  border-radius: var(--r-pill);
  background: var(--bg-card);
}
.user-test-banner__text,
.window-banner__text {
  flex: 1;
  min-width: 240px;
}
.interop-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.interop-card__head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.interop-card__head .section-title {
  margin: 0;
}
.interop-card__ok {
  font-size: 12px;
  color: var(--success-ink);
}
.interop-card__missing {
  font-size: 12px;
  color: var(--danger-ink);
}
.interop-card__hint {
  margin: 0;
}
.interop-card__actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
/* 原生 file input 只作为触发入口，视觉上隐藏但保留可访问性 */
.interop-card__file {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}
.submit-wrap {
  display: inline-flex;
}

.user-test-dialog__hint {
  margin: -4px 0 12px;
}
@media (max-width: 1180px) {
  .columns {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
