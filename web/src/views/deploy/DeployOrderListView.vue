<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import {
  ORDER_TYPE_CARDS,
  ORDER_TYPE_TARGET_ENV,
  createDeployOrder,
  listDeployOrders,
  orderTypeLabel,
  plannedDateOf,
  submitWindowHint,
} from '@/api/deploy'
import { deployStats, listReleases } from '@/api/req'
import type { DeployOrderRow, DeployOrderType, ReleaseRow } from '@/api/types'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import StatusPill from '@/components/StatusPill.vue'
import { useListQuery } from '@/composables/useListQuery'
import { usePermission } from '@/composables/usePermission'
import { formatDateTime, formatDuration, formatPercent } from '@/utils/format'
import { messageOf, releasePath } from '@/views/req/platform'

/**
 * 发布单列表：类型/环境/状态/版本筛选 + 发布统计 + 新建发布单。
 * r52 起单据分两类（用户测试申请 / 发版申请），列表用「类型」列区分，
 * 生产发版单额外展示两段式状态（前置用户测试：已验证 / 待验证 / 无）。
 * 统计与列表共用同一组筛选（releaseId/env），点击统计卡回到本页同筛选，不换口径。
 */
const ENVS = [
  { value: 'DEV', label: '开发' },
  { value: 'TEST', label: '测试' },
  { value: 'UAT', label: '准生产' },
  { value: 'STAGING', label: '预发' },
  { value: 'PROD', label: '生产' },
] as const

const router = useRouter()
const { can } = usePermission()

const list = useListQuery<DeployOrderRow>(
  (query) =>
    listDeployOrders({
      releaseId: (query.filters.releaseId as string) || undefined,
      orderType: (query.filters.orderType as DeployOrderType) || '',
      env: (query.filters.env as string) || undefined,
      status: (query.filters.status as string) || undefined,
      page: query.page,
      size: query.size,
    }),
  { releaseId: '', env: '', status: '', orderType: '' },
)

/**
 * 「接口还没上线」的降级判据：后端未部署 r52 端点时网关回 404/405。
 * 此时不画错误页的红条，而是空态 + 禁用新建，并说清「是服务端没上线，不是你没有数据」。
 */
const apiMissing = computed(() => {
  const error = list.error.value
  return Boolean(error && (error.status === 404 || error.status === 405 || error.code === 'HTTP_404' || error.code === 'HTTP_405'))
})

const releases = ref<ReleaseRow[]>([])
const releasesError = ref('')
const stats = ref<{ successRate?: number; avgDurationMinutes?: number; failReasons?: Array<{ reason: string; count: number }> } | null>(null)
const statsError = ref('')

async function loadStats(): Promise<void> {
  statsError.value = ''
  try {
    stats.value = await deployStats({
      releaseId: (list.filters.value.releaseId as string) || undefined,
      env: (list.filters.value.env as string) || undefined,
    })
  } catch (error) {
    stats.value = null
    statsError.value = messageOf(error)
  }
}

onMounted(async () => {
  void loadStats()
  try {
    const page = await listReleases({ page: 1, size: 100 })
    releases.value = page.items ?? []
  } catch (err) {
    releases.value = []
    releasesError.value = messageOf(err)
  }
})

const createOpen = ref(false)
const releaseId = ref<number | undefined>()
const orderType = ref<DeployOrderType>('PROD_RELEASE')
const windowStart = ref('')
const windowEnd = ref('')
const artifactVersion = ref('')
const steps = ref('')
const rollbackPlan = ref('')
const impact = ref('')
const saving = ref(false)
const formError = ref('')

/** 目标环境由类型决定，选定后不可改（契约 §5 R1） */
const targetEnv = computed(() => ORDER_TYPE_TARGET_ENV[orderType.value])
const targetEnvLabel = computed(() => (targetEnv.value === 'UAT' ? '准生产（UAT）' : '生产（PROD）'))
const selectedRelease = computed(() => releases.value.find((item) => item.id === releaseId.value) ?? null)
const plannedDate = computed(() => plannedDateOf(selectedRelease.value))
/** 纯提示：T-3 / T-1 由版本计划日算出；服务端在提交时仍会硬校验（409 SUBMIT_WINDOW_EXCEEDED） */
const windowHint = computed(() => submitWindowHint(orderType.value, plannedDate.value))

function openCreate(): void {
  createOpen.value = true
  releaseId.value = releases.value[0]?.id
  orderType.value = 'PROD_RELEASE'
  windowStart.value = ''
  windowEnd.value = ''
  artifactVersion.value = ''
  steps.value = ''
  rollbackPlan.value = ''
  impact.value = ''
  formError.value = ''
}

function pickType(value: DeployOrderType): void {
  orderType.value = value
  formError.value = ''
}

/**
 * 服务端 create 要求 steps 至少一步，且是 [{name}] 结构（字符串会被 400）。
 * 弹层里用多行文本框，这里按行拆分，去掉「1. / 2、」这类序号，空行忽略。
 */
function stepsPayload(text: string): Array<{ name: string }> {
  return text
    .split('\n')
    .map((line) => line.replace(/^\s*\d+\s*[.、)）]\s*/, '').trim())
    .filter((line) => line.length > 0)
    .slice(0, 50)
    .map((name) => ({ name }))
}

const stepsValid = computed(() => stepsPayload(steps.value).length > 0)

const canSubmit = computed(
  () =>
    releaseId.value != null &&
    artifactVersion.value.trim().length > 0 &&
    stepsValid.value &&
    Boolean(windowStart.value) &&
    Boolean(windowEnd.value) &&
    !saving.value,
)

async function submitCreate(): Promise<void> {
  if (!canSubmit.value || releaseId.value == null) return
  if (windowStart.value >= windowEnd.value) {
    formError.value = '发布窗口的结束时间必须晚于开始时间'
    return
  }
  saving.value = true
  formError.value = ''
  try {
    const created = await createDeployOrder({
      releaseId: releaseId.value,
      orderType: orderType.value,
      targetEnv: targetEnv.value,
      windowStart: windowStart.value,
      windowEnd: windowEnd.value,
      artifactVersion: artifactVersion.value.trim(),
      // 服务端 normalizeSteps 只接受 [{name}]，至少一步；纯文本会被反序列化成 400
      steps: stepsPayload(steps.value),
      rollbackPlan: rollbackPlan.value.trim() || undefined,
      impact: impact.value.trim() || undefined,
    })
    ElMessage.success(`${orderTypeLabel(orderType.value)} ${created.code} 已创建`)
    createOpen.value = false
    await router.push({ name: 'deploy-order-detail', params: { id: created.id } })
  } catch (error) {
    formError.value = planErrorText(error)
  } finally {
    saving.value = false
  }
}

/**
 * 409 PLAN_NOT_APPROVED：不弹 toast（既有约定），在弹窗内就地列出未批准的测试计划号。
 * 503 PLAN_CHECK_UNAVAILABLE 走 messageOf（后端已给「稍后重试」文案）。
 * r52：类型/环境校验错误与端点缺失单独给可执行的文案，避免只看到「请求的资源不存在」。
 */
function planErrorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code === 'PLAN_NOT_APPROVED') {
      const ids = (error.detail as { planIds?: number[] } | undefined)?.planIds ?? []
      return `发布单引用了未批准的测试计划${ids.length ? `（#${ids.join('、#')}）` : ''}：请先完成计划评审批准，或移除对应需求后重试。`
    }
    if (error.code === 'HTTP_404' || error.code === 'HTTP_405') {
      return '发布单接口尚未上线（后端未部署 r52 端点）；已保留你填写的内容，部署后重试即可。'
    }
    if (error.code === 'INVALID_ORDER_TYPE' || error.code === 'INVALID_TARGET_ENV') {
      return error.message
    }
  }
  return messageOf(error)
}

function envLabel(value?: string): string {
  return ENVS.find((item) => item.value === value)?.label ?? value ?? '—'
}

function typeTone(value?: string | null): string {
  return value === 'USER_TEST' ? 'type-pill--neutral' : 'type-pill--primary'
}

/**
 * 两段式状态（列表行）：只有生产发版单才有前置用户测试段。
 * 列表行契约（§4）只保证 userTestOrderId，没有 userTestStatus —— 因此：
 *   - 有 status 且为 EXECUTED → 「已验证」；
 *   - 有 status 但未执行   → 「待验证」（说明卡在用户测试环节）；
 *   - 无 status 且无链接   → 「无」；
 *   - 无 status 但有链接   → 「待验证（状态未返回）」，不臆造「已验证」。
 */
interface UserTestChip {
  label: string
  tone: 'success' | 'warning' | 'danger'
  hint: string
}

function userTestChip(row: DeployOrderRow): UserTestChip | null {
  if (row.orderType !== 'PROD_RELEASE') return null
  const status = row.userTestStatus
  if (status === 'EXECUTED') {
    return { label: '已验证', tone: 'success', hint: '前置用户测试已执行并通过' }
  }
  if (status) {
    return { label: '待验证', tone: 'warning', hint: `前置用户测试状态：${status}；提交生产发版前需登记 PASS` }
  }
  if (row.userTestOrderId != null) {
    return { label: '待验证', tone: 'warning', hint: '已关联用户测试单，但列表接口未返回其执行状态；打开详情可确认' }
  }
  return { label: '无', tone: 'danger', hint: '未关联用户测试单：提交生产发版前必须先完成用户测试申请并登记 PASS' }
}

function releaseName(id?: number): string {
  return releases.value.find((item) => item.id === id)?.name ?? (id != null ? `版本 #${id}` : '—')
}

function goDetail(row: DeployOrderRow): void {
  void router.push({ name: 'deploy-order-detail', params: { id: row.id } })
}

function successRateOf(): string {
  const value = stats.value?.successRate
  if (value == null) return '—'
  return formatPercent(value)
}
</script>

<template>
  <div class="deploy-orders">
    <header class="page-head">
      <div class="page-head__left">
        <h1 class="page-head__title">发布单</h1>
        <span class="count-badge">{{ list.total.value }}</span>
      </div>
      <div class="page-head__actions">
        <el-select
          :model-value="(list.filters.value.releaseId as string) || ''"
          size="small"
          placeholder="全部版本"
          clearable
          filterable
          style="width: 168px"
          @update:model-value="(value: string) => (list.setFilter('releaseId', value ?? ''), loadStats())"
        >
          <el-option v-for="release in releases" :key="release.id" :label="`${release.code} · ${release.name}`" :value="String(release.id)" />
        </el-select>
        <el-select
          :model-value="(list.filters.value.orderType as string) || ''"
          size="small"
          placeholder="全部类型"
          clearable
          style="width: 140px"
          @update:model-value="(value: string) => list.setFilter('orderType', value ?? '')"
        >
          <el-option label="用户测试申请" value="USER_TEST" />
          <el-option label="发版申请" value="PROD_RELEASE" />
        </el-select>
        <el-select
          :model-value="(list.filters.value.env as string) || ''"
          size="small"
          placeholder="全部环境"
          clearable
          style="width: 110px"
          @update:model-value="(value: string) => (list.setFilter('env', value ?? ''), loadStats())"
        >
          <el-option v-for="item in ENVS" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <el-select
          :model-value="(list.filters.value.status as string) || ''"
          size="small"
          placeholder="全部状态"
          clearable
          style="width: 130px"
          @update:model-value="(value: string) => list.setFilter('status', value ?? '')"
        >
          <el-option label="草稿" value="DRAFT" />
          <el-option label="待审批" value="PENDING_APPROVAL" />
          <el-option label="已批准" value="APPROVED" />
          <el-option label="已驳回" value="REJECTED" />
          <el-option label="执行中" value="EXECUTING" />
          <el-option label="成功" value="SUCCESS" />
          <el-option label="失败" value="FAILED" />
          <el-option label="已回滚" value="ROLLED_BACK" />
        </el-select>
        <el-button
          type="primary"
          size="small"
          :disabled="!can('deploy:create') || apiMissing"
          :title="apiMissing ? '发布单接口尚未上线（后端未部署 r52 端点）' : can('deploy:create') ? '' : '需要权限：deploy:create'"
          @click="openCreate"
        >
          新建发布单
        </el-button>
      </div>
    </header>

    <div class="stats" aria-label="发布统计">
      <div class="stat">
        <span class="stat__label">发布成功率</span>
        <span class="stat__value">{{ successRateOf() }}</span>
      </div>
      <div class="stat">
        <span class="stat__label">平均耗时</span>
        <span class="stat__value">{{ stats?.avgDurationMinutes != null ? formatDuration(stats.avgDurationMinutes) : '—' }}</span>
      </div>
      <div class="stat stat--wide">
        <span class="stat__label">失败原因分布</span>
        <div v-if="stats?.failReasons?.length" class="reasons">
          <span v-for="reason in stats.failReasons.slice(0, 3)" :key="reason.reason" class="reason">
            {{ reason.reason }} <b>{{ reason.count }}</b>
          </span>
        </div>
        <span v-else class="muted small">{{ statsError ? '统计暂不可用' : '暂无失败记录' }}</span>
      </div>
    </div>

    <section class="surface surface--flush">
      <div v-if="list.loading.value && list.rows.value.length === 0" class="skeleton-list">
        <div v-for="index in 6" :key="index" class="skeleton skeleton__row" />
      </div>
      <!-- 后端 r52 端点未部署：空态 + 禁用新建，说清是「服务端没上线」而不是「你没有数据」 -->
      <EmptyState
        v-else-if="apiMissing"
        title="发布单接口尚未上线"
        description="后端未部署 r52 发布单端点（列表请求返回 404/405）。本页已降级为空态：不展示任何假数据，也不允许新建；端点上线后刷新即可恢复。"
        icon="file"
      />
      <ErrorState v-else-if="list.error.value" title="发布单加载失败" :message="list.error.value?.message ?? '加载失败'" @retry="list.load" />
      <EmptyState
        v-else-if="list.isEmpty.value"
        :variant="list.isFiltered.value ? 'filtered' : 'empty'"
        :title="list.isFiltered.value ? '当前筛选没有发布单' : '还没有发布单'"
        :description="list.isFiltered.value ? '清空筛选或换一个版本/环境。' : '发布单把版本、准入门禁与执行结果串起来；先建一张发布单。'"
        :action-text="list.isFiltered.value ? '清空筛选' : '新建发布单'"
        icon="file"
        @action="list.isFiltered.value ? list.reset() : openCreate()"
      />
      <el-table v-else :data="list.rows.value" size="small" row-key="id" @row-click="goDetail">
        <el-table-column label="发布单" width="170">
          <template #default="{ row }">
            <span class="mono code-link">{{ row.code }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="120">
          <template #default="{ row }">
            <span v-if="row.orderType" class="type-pill" :class="typeTone(row.orderType)">
              {{ orderTypeLabel(row.orderType) }}
            </span>
            <span v-else class="muted" title="服务端未返回单据类型（旧单或后端未升级）">—</span>
          </template>
        </el-table-column>
        <el-table-column label="版本" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <button type="button" class="link" @click.stop="router.push(releasePath(row.releaseId))">
              {{ row.releaseName || releaseName(row.releaseId) }}
            </button>
          </template>
        </el-table-column>
        <el-table-column label="环境" width="82">
          <template #default="{ row }">
            <span class="env-tag" :class="`env-${String(row.targetEnv || row.env).toLowerCase()}`">
              {{ envLabel(row.targetEnv || row.env) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="116">
          <template #default="{ row }">
            <StatusPill kind="deploy" :value="row.status" size="sm" />
          </template>
        </el-table-column>
        <el-table-column label="两段式" width="188">
          <template #default="{ row }">
            <span v-if="userTestChip(row)" class="two-stage" :title="userTestChip(row)?.hint">
              <span class="two-stage__label">前置用户测试：</span>
              <span class="two-stage__value" :class="`two-stage__value--${userTestChip(row)?.tone}`">
                {{ userTestChip(row)?.label }}
              </span>
            </span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="发布窗口" width="230">
          <template #default="{ row }">
            <span class="num muted">{{ formatDateTime(row.windowStart) }} → {{ formatDateTime(row.windowEnd) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="制品版本" min-width="130" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.artifactVersion || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="负责人" width="96">
          <template #default="{ row }">{{ row.ownerName || '—' }}</template>
        </el-table-column>
      </el-table>
    </section>

    <div v-if="list.total.value > list.size.value" class="pager">
      <el-pagination
        layout="prev, pager, next"
        :current-page="list.page.value"
        :page-size="list.size.value"
        :total="list.total.value"
        @current-change="list.setPage"
      />
    </div>

    <el-dialog v-model="createOpen" title="新建发布单" width="620px" append-to-body>
      <el-form label-position="top" size="small">
        <el-form-item label="版本" required>
          <el-select v-model="releaseId" filterable placeholder="选择版本" style="width: 100%">
            <el-option v-for="release in releases" :key="release.id" :label="`${release.code} · ${release.name}`" :value="release.id" />
          </el-select>
          <p v-if="releasesError" class="field-hint field-hint--inline is-warn">
            版本列表加载失败（{{ releasesError }}），暂时无法新建发布单；刷新后重试。
          </p>
          <p v-else-if="releases.length === 0" class="field-hint field-hint--inline is-warn">
            没有可选版本：需要先创建版本，发布单必须挂在版本下。
          </p>
        </el-form-item>

        <!-- 第一步：先选类型。类型决定目标环境与审批链，选定后不可逆（服务端 409 IMMUTABLE_ORDER_TYPE） -->
        <el-form-item label="单据类型" required>
          <div class="type-cards" role="radiogroup" aria-label="单据类型">
            <button
              v-for="card in ORDER_TYPE_CARDS"
              :key="card.value"
              type="button"
              class="type-card"
              :class="{ 'is-active': orderType === card.value }"
              role="radio"
              :aria-checked="orderType === card.value"
              @click="pickType(card.value)"
            >
              <span class="type-card__head">
                <span class="type-card__title">{{ card.label }}</span>
                <span class="type-pill" :class="typeTone(card.value)">{{ card.envLabel }}</span>
              </span>
              <span class="type-card__desc">{{ card.desc }}</span>
              <span class="type-card__meta">审批：{{ card.approver }}</span>
            </button>
          </div>
        </el-form-item>

        <div class="form-row">
          <el-form-item label="目标环境" required>
            <el-input :model-value="targetEnvLabel" disabled style="width: 180px" />
          </el-form-item>
          <el-form-item label="计划发布日" class="grow">
            <span class="num muted">{{ plannedDate || '版本未设置计划发布日期 / 结束日' }}</span>
          </el-form-item>
        </div>

        <div class="form-row">
          <el-form-item label="窗口开始" required>
            <el-date-picker v-model="windowStart" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="开始时间" />
          </el-form-item>
          <el-form-item label="窗口结束" required>
            <el-date-picker v-model="windowEnd" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="结束时间" />
          </el-form-item>
        </div>

        <!-- 纯提示：目标环境由类型决定，不可手改 -->
        <p class="field-hint">目标环境由单据类型决定，创建后不可更改。</p>
        <p v-if="windowHint" class="field-hint" :class="{ 'is-late': windowHint.late }">
          需在计划日 T-{{ windowHint.leadDays }} 天前（{{ windowHint.mustSubmitBefore }}）提交。
          <template v-if="windowHint.late">今天已超过该日期，提交时服务端会以 409 拒绝（SUBMIT_WINDOW_EXCEEDED）。</template>
          此处仅提示，真正校验在提交时由服务端完成。
        </p>
        <p v-else class="field-hint is-warn">该版本没有计划发布日期（也没有结束日），无法计算建议提交日期；服务端仍会按规则校验。</p>

        <el-form-item label="制品版本" required>
          <el-input v-model="artifactVersion" maxlength="80" placeholder="如：order-service:2.4.0-20261109" />
        </el-form-item>
        <el-form-item label="发布步骤" required>
          <el-input
            v-model="steps"
            type="textarea"
            :rows="3"
            maxlength="500"
            placeholder="每行一步，如：停流量 → 部署新版本 → 冒烟验证"
          />
          <p class="field-hint field-hint--inline">至少填写一步；服务端按行存为步骤清单。</p>
        </el-form-item>
        <el-form-item label="回滚方案">
          <el-input v-model="rollbackPlan" type="textarea" :rows="2" maxlength="300" placeholder="失败时如何回滚到上一个可用版本" />
        </el-form-item>
        <el-form-item label="影响范围">
          <el-input v-model="impact" type="textarea" :rows="2" maxlength="300" placeholder="受影响的服务、用户或业务域" />
        </el-form-item>
      </el-form>
      <p v-if="formError" class="dialog-error">{{ formError }}</p>
      <template #footer>
        <el-button @click="createOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canSubmit" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page-head__title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  line-height: 24px;
  color: var(--text-title);
}
.deploy-orders {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.stats {
  display: grid;
  grid-template-columns: 180px 180px minmax(0, 1fr);
  gap: 8px;
}
.stat {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg-card);
}
.stat__label {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.stat__value {
  font-size: 20px;
  font-weight: 600;
  color: var(--text-title);
  font-variant-numeric: tabular-nums;
}
.reasons {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.reason {
  font-size: 12px;
  color: var(--warning-ink);
  background: var(--color-warning-bg);
  border-radius: var(--r-pill);
  padding: 2px 8px;
}
.reason b {
  font-variant-numeric: tabular-nums;
}
.skeleton-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
}
.env-tag {
  display: inline-block;
  font-size: 11px;
  padding: 1px 7px;
  border-radius: var(--r-pill);
  background: var(--color-info-bg);
  color: var(--info-ink);
}
.env-prod {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}
.env-staging {
  background: var(--color-warning-bg);
  color: var(--warning-ink);
}
.env-uat {
  background: var(--color-primary-light);
  color: var(--color-primary);
}
/* 类型 pill：用户测试申请走中性色，发版申请走主色（与「谁审批」的轻重一致） */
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
.two-stage {
  display: inline-flex;
  align-items: baseline;
  gap: 2px;
  white-space: nowrap;
}
.two-stage__label {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.two-stage__value {
  font-size: 12px;
  font-weight: 500;
}
.two-stage__value--success {
  color: var(--success-ink);
}
.two-stage__value--warning {
  color: var(--warning-ink);
}
.two-stage__value--danger {
  color: var(--danger-ink);
}
.type-cards {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  width: 100%;
}
.type-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  text-align: left;
  font: inherit;
  color: var(--text-body);
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  cursor: pointer;
  transition:
    border-color var(--t-color) var(--ease),
    background var(--t-color) var(--ease);
}
.type-card:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
}
.type-card.is-active {
  background: var(--color-primary-light);
  border-color: var(--color-primary);
}
.type-card:focus-visible {
  outline: none;
  box-shadow: var(--focus-ring);
}
.type-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.type-card__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-title);
}
.type-card__desc {
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-muted-aa);
}
.type-card__meta {
  font-size: 12px;
  color: var(--text-secondary);
}
.field-hint {
  margin: -2px 0 10px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-muted-aa);
}
.field-hint.is-late {
  color: var(--danger-ink);
}
.field-hint.is-warn {
  color: var(--warning-ink);
}
.field-hint--inline {
  margin: 4px 0 0;
}
.pager {
  display: flex;
  justify-content: flex-end;
}
.form-row {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.grow {
  flex: 1;
  min-width: 240px;
}
.mono {
  font-family: var(--font-mono);
}
.num {
  font-variant-numeric: tabular-nums;
}
.muted {
  color: var(--text-muted-aa);
}
.small {
  font-size: 12px;
}
.code-link {
  color: var(--color-primary);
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
.dialog-error {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--danger-ink);
}
:deep(.el-table__row) {
  cursor: pointer;
}
</style>
