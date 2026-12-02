<script setup lang="ts">
/**
 * 逾期中心与工作量视图（R56 / DESIGN-ATTENTION-CENTER §4、§5、§7）。
 *
 * 页面回答两个问题：**现在有哪些东西已经逾期**、**谁/哪个域被压住了多少工时**。
 *
 * 三条铁律：
 * 1. KPI 与清单同源于服务端接口（summary / items / workload），前端只做「缺字段兜底 + 减法」；
 *    服务端没给的量就显示 `—` 并写明原因，绝不编一个 0 让页面看起来「有数」；
 * 2. 读不到就降级成空态并说明（后端与前端并行开发，接口可能 404/405/400 转换失败），
 *    **不 mock 数据**；
 * 3. 唯一的写动作是「立即提醒」，越权时按钮直接禁用并给权限名，不把用户甩到 /403。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import {
  ATTENTION_SEVERITIES,
  ATTENTION_TYPES,
  ATTENTION_TYPE_LABEL,
  SEVERITY_LABEL,
  attentionLink,
  getAttentionSummary,
  getWorkload,
  isEndpointMissing,
  isForbidden,
  isScanForbidden,
  isSevereOverdue,
  listAttentionItems,
  listAttentionItemsByTypes,
  mergeSummaries,
  scanReminders,
} from '@/api/attention'
import type { AttentionItem, AttentionSummary, WorkloadRow } from '@/api/attention'
import { useListQuery } from '@/composables/useListQuery'
import { useAuthStore } from '@/stores/auth'
import { formatDate, formatNumber } from '@/utils/format'
import { formatHours } from '@/views/deliver/sprintMeta'
import ErrorState from '@/components/ErrorState.vue'
import EmptyState from '@/components/EmptyState.vue'
import MetricCard from '@/components/MetricCard.vue'
import '@/views/deliver/shared.css'

const router = useRouter()
const auth = useAuthStore()

/* ---------------- 日期工具（全部按本地日算，避免 UTC 偏移把一天算错） ---------------- */

function pad(value: number): string {
  return value < 10 ? `0${value}` : String(value)
}

function toIso(date: Date): string {
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
}

function addDays(date: Date, days: number): Date {
  const next = new Date(date.getFullYear(), date.getMonth(), date.getDate())
  next.setDate(next.getDate() + days)
  return next
}

/** 周一为一周的第一天（与资源日历 r53 同口径） */
function startOfWeek(date: Date): Date {
  const weekday = (date.getDay() + 6) % 7
  return addDays(date, -weekday)
}

type WorkloadRange = 'week' | 'month'
type WorkloadGroup = 'USER' | 'DOMAIN'

const workloadRange = ref<WorkloadRange>('week')
const workloadGroup = ref<WorkloadGroup>('USER')

const workloadWindow = computed<{ from: string; to: string }>(() => {
  const base = new Date()
  if (workloadRange.value === 'week') {
    const start = startOfWeek(base)
    return { from: toIso(start), to: toIso(addDays(start, 6)) }
  }
  const start = new Date(base.getFullYear(), base.getMonth(), 1)
  const end = new Date(base.getFullYear(), base.getMonth() + 1, 0)
  return { from: toIso(start), to: toIso(end) }
})

const rangeLabel = computed(() =>
  workloadRange.value === 'week' ? '本周（周一 ~ 周日）' : '本月（1 号 ~ 月末）',
)
const groupLabel = computed(() => (workloadGroup.value === 'USER' ? '按人' : '按域'))

/* ---------------- 清单（筛选写进 URL，可分享/刷新保持） ---------------- */

/** URL 里的多选类型是 CSV（type=REQUIREMENT,DEFECT），传输时展开成重复参数；重复项去重（地址栏可手改） */
function parseTypes(raw: string | undefined): string[] {
  const seen = new Set<string>()
  for (const token of String(raw ?? '').split(',')) {
    const type = token.trim().toUpperCase()
    if (type) seen.add(type)
  }
  return [...seen]
}

const defaults = { type: '', severity: '', ownerId: '', domainId: '', minOverdueDays: '' }

const {
  rows,
  total,
  loading,
  error,
  page,
  size,
  filters,
  isEmpty,
  isFiltered,
  setFilter,
  setFilters,
  setPage,
  refresh,
} = useListQuery<AttentionItem>(
  async (query) => {
    const types = parseTypes(query.filters.type)
    const base = {
      severity: query.filters.severity,
      ownerId: query.filters.ownerId,
      domainId: query.filters.domainId,
      // 契约 §4 没有这个参数：服务端忽略它，页面在下方按同一条件过滤本页
      minOverdueDays: query.filters.minOverdueDays,
      page: query.page,
      size: query.size,
    }
    // 服务端 type 是单值参数（AttentionController），多选时按类型分取再合并（见 api/attention.ts）
    const result =
      types.length > 1
        ? await listAttentionItemsByTypes(types, base)
        : await listAttentionItems({ ...base, type: types })
    return { items: result.items, total: result.total, page: query.page, size: query.size }
  },
  defaults,
)

const probeDown = computed(() => isEndpointMissing(error.value))
const probeStatus = computed(() => error.value?.status || 404)
const readDenied = computed(() => isForbidden(error.value))

/** 多选的当前值（勾选框回显用；与需求池/可追溯性页同一套 CSV 写法） */
const selectedTypes = computed<string[]>(() => parseTypes(filters.value.type))

async function applyTypes(value: string[] | string | null | undefined): Promise<void> {
  const list = Array.isArray(value) ? value : value ? [value] : []
  await setFilter('type', list.join(','))
}

const minOverdueDays = computed(() => {
  const parsed = Number(filters.value.minOverdueDays)
  return Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : 0
})

async function applyMinOverdueDays(value: number | undefined | null): Promise<void> {
  await setFilter('minOverdueDays', value && value > 0 ? String(Math.floor(value)) : '')
}

/**
 * 服务端若还没实现 minOverdueDays，返回的行里会混入不满足条件的条目。
 * 本页兜底隐藏它们（不静默：页脚会说明「本页已过滤」），翻页总数仍以服务端为准。
 */
const visibleRows = computed<AttentionItem[]>(() => {
  const min = minOverdueDays.value
  if (!min) return rows.value
  return rows.value.filter((row) => row.overdueDays === null || row.overdueDays >= min)
})

/** 多类型合并时的取数上限说明（服务端 type 单值，只能逐类取一页再合并） */
const multiTypeNote = computed(() => selectedTypes.value.length > 1)

/* ---------------- 筛选下拉的数据源（不越权调 /admin/*） ---------------- */

interface FacetOption {
  value: string
  label: string
}

const ownerOptions = ref<FacetOption[]>([])
const domainOptions = ref<FacetOption[]>([])

/**
 * 负责人/所属域选项来自「不带筛选的 items 探测」（page=1,size=100）。
 * 不调 /admin/users、/admin/domains：那两个接口受 admin.* 页面码保护，普通角色 403，
 * 而这里的筛选是只读页的本地能力，不该要求管理员权限。
 */
async function loadFacets(): Promise<void> {
  try {
    const probe = await listAttentionItems({ page: 1, size: 100 })
    const owners = new Map<string, string>()
    const domains = new Map<string, string>()
    for (const item of probe.items) {
      if (item.ownerId !== null) owners.set(String(item.ownerId), item.ownerName || `#${item.ownerId}`)
      if (item.domainId !== null) domains.set(String(item.domainId), item.domainName || `#${item.domainId}`)
    }
    ownerOptions.value = [...owners].map(([value, label]) => ({ value, label }))
    domainOptions.value = [...domains].map(([value, label]) => ({ value, label }))
  } catch {
    // 选项只影响筛选体验；失败时保留空列表，select 的 empty 文案会说明原因
    ownerOptions.value = []
    domainOptions.value = []
  }
}

/* ---------------- 汇总（KPI） ---------------- */

const summary = ref<AttentionSummary | null>(null)
const summaryLoading = ref(false)
const summaryNotice = ref('')

/** 上次 summary 请求用的筛选签名（避免挂载时 URL 恢复与 watch 各发一次） */
let summarySignature = ''

function currentSummarySignature(): string {
  return JSON.stringify([
    filters.value.type ?? '',
    filters.value.severity ?? '',
    filters.value.ownerId ?? '',
    filters.value.domainId ?? '',
  ])
}

/**
 * KPI 与清单吃同一组筛选（§5 R1「只算一次」）：type 单值参数，所以多选时按类型分别汇总再相加，
 * 与 items 的多类型合并完全同源。
 */
async function loadSummary(): Promise<void> {
  const signature = currentSummarySignature()
  summarySignature = signature
  summaryLoading.value = true
  summaryNotice.value = ''
  try {
    const types = parseTypes(filters.value.type)
    const shared = {
      severity: filters.value.severity,
      ownerId: filters.value.ownerId,
      domainId: filters.value.domainId,
    }
    summary.value =
      types.length > 1
        ? mergeSummaries(await Promise.all(types.map((type) => getAttentionSummary({ ...shared, type }))))
        : await getAttentionSummary({ ...shared, type: types[0] })
  } catch (caught) {
    summary.value = null
    const apiError = caught instanceof ApiError ? caught : null
    if (isEndpointMissing(apiError)) {
      summaryNotice.value = `汇总接口尚未就绪（GET /attention/summary，HTTP ${
        apiError?.status ?? 404
      }），KPI 数据不可用；清单与工作量视图各自独立降级。`
    } else if (isForbidden(apiError)) {
      summaryNotice.value = '没有逾期汇总的读取权限（需要 attention:view），KPI 数据不可用。'
    } else {
      summaryNotice.value = `${apiError?.message || '汇总加载失败'}，KPI 数据不可用。`
    }
  } finally {
    summaryLoading.value = false
  }
}

/**
 * 「最久逾期天数」：契约 §4 的 summary 没有这个字段（见报告的缺口清单），
 * 兜底取清单首行——服务端按 `overdueDays DESC` 排序，当前筛选下的第一条就是最大值。
 * summary 整块失败时两条路都没有数据，返回 null → 卡片显示 `—`。
 */
const maxOverdueDays = computed<number | null>(() => {
  if (summary.value?.maxOverdueDays != null) return summary.value.maxOverdueDays
  if (!summary.value) return null
  return rows.value[0]?.overdueDays ?? 0
})

/* ---------------- 工作量视图 ---------------- */

const workloadRows = ref<WorkloadRow[]>([])
const workloadLoading = ref(false)
const workloadError = ref<ApiError | null>(null)

const workloadProbeDown = computed(() => isEndpointMissing(workloadError.value))
const workloadDenied = computed(() => isForbidden(workloadError.value))

/** 未完成 = 分配 − 已完成（页面自己算，契约不要求后端给） */
function remainingHours(row: WorkloadRow): number {
  return Math.max(0, (row.totalHours ?? 0) - (row.doneHours ?? 0))
}

const workloadTotals = computed(() => {
  const totals = { total: 0, done: 0, remaining: 0, overdue: 0 }
  for (const row of workloadRows.value) {
    totals.total += row.totalHours ?? 0
    totals.done += row.doneHours ?? 0
    totals.remaining += remainingHours(row)
    totals.overdue += row.overdueCount ?? 0
  }
  return totals
})

async function loadWorkload(): Promise<void> {
  workloadLoading.value = true
  workloadError.value = null
  try {
    const view = await getWorkload({
      from: workloadWindow.value.from,
      to: workloadWindow.value.to,
      groupBy: workloadGroup.value,
    })
    workloadRows.value = view.rows
  } catch (caught) {
    workloadRows.value = []
    workloadError.value =
      caught instanceof ApiError
        ? caught
        : new ApiError('UNKNOWN', '工作量加载失败，请重试', 0, caught)
  } finally {
    workloadLoading.value = false
  }
}

async function switchRange(value: WorkloadRange): Promise<void> {
  if (value === workloadRange.value) return
  workloadRange.value = value
  await loadWorkload()
}

async function switchGroup(value: WorkloadGroup): Promise<void> {
  if (value === workloadGroup.value) return
  workloadGroup.value = value
  await loadWorkload()
}

/* ---------------- 指标（KPI 四张） ---------------- */

const summaryHint = computed(() => {
  const current = summary.value
  if (!current) return '口径：五类对象中承诺日期已过且未终态'
  const parts = ATTENTION_TYPES.filter((type) => (current.byType[type] ?? 0) > 0).map(
    (type) => `${ATTENTION_TYPE_LABEL[type]} ${current.byType[type]}`,
  )
  return parts.length ? `构成：${parts.join(' · ')}` : '当前没有逾期对象'
})

const pendingHours = computed<number | null>(() => {
  if (summary.value?.pendingHours != null) return summary.value.pendingHours
  if (workloadError.value || workloadLoading.value) return null
  return workloadTotals.value.remaining
})

const pendingHoursHint = computed(() => {
  if (summary.value?.pendingHours != null) return '服务端 summary 直接给出'
  if (workloadError.value) return '工作量接口不可用，无法计算待处理工时'
  return `${rangeLabel.value} · ${groupLabel.value}：分配 − 已完成（来自 workload 接口）`
})

const newThisWeekHint = computed(() => {
  if (!summary.value && summaryLoading.value) return '加载中'
  return summary.value?.newThisWeek != null
    ? '承诺日期落在本周、且本周才开始逾期的对象'
    : '服务端 summary 未提供「本周新增」字段（契约 §4 缺口），暂显示 —'
})

/* ---------------- 立即提醒 ---------------- */

const scanDenied = ref(false)
const scanning = ref(false)

const roleCanRemind = computed(() => {
  const roles = auth.user?.roles ?? []
  return roles.includes('PLATFORM_ADMIN') || roles.includes('PMO')
})

const canRemind = computed(() => roleCanRemind.value && !scanDenied.value && !probeDown.value)

const remindTip = computed(() => {
  if (probeDown.value) return '逾期接口尚未就绪，暂不能提醒'
  if (scanDenied.value) return '需要权限：ADMIN / PMO'
  if (!roleCanRemind.value) return '需要权限：ADMIN / PMO（POST /attention/reminder-scan）'
  return '对各人的逾期对象立即提醒一次（每人每天最多一条汇总通知）'
})

async function remind(): Promise<void> {
  if (!canRemind.value || scanning.value) return
  scanning.value = true
  try {
    const result = await scanReminders()
    if (result.reminded > 0) {
      ElMessage.success(`已提醒 ${result.reminded} 人（扫描 ${result.scanned} 条逾期对象）`)
    } else {
      ElMessage.info(`今日已提醒，无新增（扫描 ${result.scanned} 条逾期对象）`)
    }
  } catch (caught) {
    const apiError = caught instanceof ApiError ? caught : null
    if (isScanForbidden(apiError)) {
      scanDenied.value = true
      ElMessage.warning('没有提醒权限：需要 ADMIN / PMO')
    } else if (isEndpointMissing(apiError)) {
      ElMessage.warning('提醒接口尚未就绪（POST /attention/reminder-scan）')
    } else {
      ElMessage.error(apiError?.message || '提醒失败，请稍后重试')
    }
  } finally {
    scanning.value = false
  }
}

/* ---------------- 交互 ---------------- */

function openItem(row: AttentionItem): void {
  const link = attentionLink(row)
  if (!link) return
  void router.push(link)
}

async function reloadAll(): Promise<void> {
  await Promise.all([refresh(), loadSummary(), loadWorkload()])
}

async function resetFilters(): Promise<void> {
  await setFilters({ ...defaults })
}

function typeLabel(value: string): string {
  return ATTENTION_TYPE_LABEL[value] ?? value ?? '—'
}

function severityText(value: string): string {
  return SEVERITY_LABEL[value] ?? value ?? '—'
}

function severityClass(value: string): string {
  const severity = (value ?? '').toUpperCase()
  if (severity === 'P0' || severity === 'P1') return 'at-sev at-sev--danger'
  if (severity === 'P2') return 'at-sev at-sev--warning'
  return 'at-sev'
}

// 筛选变化时 KPI 与清单一同变（签名比对：挂载时 URL 恢复与 watch 不会各发一次）
watch(
  () => currentSummarySignature(),
  (signature) => {
    if (signature === summarySignature) return
    void loadSummary()
  },
)

onMounted(() => {
  // useListQuery 的 onMounted 已把 URL 里的筛选恢复进 filters，这里补另外两块数据
  void loadFacets()
  void loadSummary()
  void loadWorkload()
})
</script>

<template>
  <div class="dl-page">
    <header class="dl-head">
      <div class="dl-head__title">
        <h1 class="t-page-title">逾期中心</h1>
        <span v-if="!probeDown && !readDenied" class="count-badge">{{ total }}</span>
      </div>
      <div class="dl-head__actions">
        <el-button :loading="loading || summaryLoading || workloadLoading" @click="reloadAll">
          刷新
        </el-button>
        <el-button
          type="primary"
          :loading="scanning"
          :disabled="!canRemind"
          :title="remindTip"
          @click="remind"
        >
          立即提醒
        </el-button>
      </div>
    </header>

    <p class="dl-meta">
      五类对象（需求 · 迭代 · 缺陷 · 发布单 · 复盘措施）按承诺日期与今天比较：已过期且未到终态即列入逾期；
      排序为逾期天数降序、严重级升序。逾期天数超过 7 天加粗显示。
    </p>

    <div v-if="summaryNotice" class="dl-summary-note" role="status">
      <span aria-hidden="true">!</span>
      <span>{{ summaryNotice }}</span>
      <el-button link type="primary" @click="loadSummary">重试</el-button>
    </div>

    <section class="at-kpis">
      <MetricCard
        label="逾期总数"
        :value="summary ? summary.total : null"
        :loading="summaryLoading"
        tone="danger"
        :hint="summaryHint"
      />
      <MetricCard
        label="最久逾期天数"
        :value="maxOverdueDays"
        unit="天"
        :loading="summaryLoading"
        tone="warning"
        :hint="
          summary && summary.maxOverdueDays == null
            ? '摘要未提供该值，取清单首行（服务端按逾期天数降序）'
            : '清单中逾期天数最大的对象'
        "
      />
      <MetricCard
        label="本周新增逾期"
        :value="summary ? summary.newThisWeek : null"
        :loading="summaryLoading"
        :hint="newThisWeekHint"
      />
      <MetricCard
        label="待处理工作量"
        :value="pendingHours"
        unit="小时"
        :digits="1"
        :loading="summaryLoading || workloadLoading"
        :hint="pendingHoursHint"
      />
    </section>

    <section class="surface surface--pad">
      <div class="dl-filters">
        <el-select
          :model-value="selectedTypes"
          placeholder="类型（可多选）"
          multiple
          collapse-tags
          collapse-tags-tooltip
          clearable
          class="at-filter at-filter--type"
          @update:model-value="applyTypes"
        >
          <el-option
            v-for="type in ATTENTION_TYPES"
            :key="type"
            :label="ATTENTION_TYPE_LABEL[type]"
            :value="type"
          />
        </el-select>
        <el-select
          :model-value="filters.severity"
          placeholder="严重级"
          clearable
          class="at-filter"
          @update:model-value="setFilter('severity', $event)"
        >
          <el-option
            v-for="severity in ATTENTION_SEVERITIES"
            :key="severity"
            :label="SEVERITY_LABEL[severity]"
            :value="severity"
          />
        </el-select>
        <el-select
          :model-value="filters.ownerId"
          placeholder="负责人"
          clearable
          filterable
          class="at-filter"
          @update:model-value="setFilter('ownerId', $event)"
        >
          <el-option v-for="option in ownerOptions" :key="option.value" :label="option.label" :value="option.value" />
          <template #empty>
            <span class="at-select-empty">暂无可选负责人（清单为空或接口未就绪）</span>
          </template>
        </el-select>
        <el-select
          :model-value="filters.domainId"
          placeholder="所属域"
          clearable
          filterable
          class="at-filter"
          @update:model-value="setFilter('domainId', $event)"
        >
          <el-option v-for="option in domainOptions" :key="option.value" :label="option.label" :value="option.value" />
          <template #empty>
            <span class="at-select-empty">暂无可选域（清单为空或接口未就绪）</span>
          </template>
        </el-select>
        <div class="at-min-days">
          <span class="at-min-days__label">只看超期</span>
          <el-input-number
            :model-value="minOverdueDays || undefined"
            :min="1"
            :max="365"
            :step="1"
            controls-position="right"
            placeholder="N"
            class="at-min-days__input"
            @change="applyMinOverdueDays"
          />
          <span class="at-min-days__label">天以上</span>
        </div>
        <div class="dl-filters__spacer" />
        <el-button link :disabled="!isFiltered" @click="resetFilters">重置筛选</el-button>
      </div>
      <p class="dl-hint at-filter-hint">
        筛选条件写进地址栏（type / severity / ownerId / domainId / minOverdueDays），刷新与分享后保持同一屏。
      </p>
    </section>

    <section class="surface">
      <EmptyState
        v-if="probeDown"
        variant="forbidden"
        icon="lock"
        title="逾期中心尚未就绪"
        :description="`后端 GET /attention/items 尚未就绪（HTTP ${probeStatus}），本页展示空态、不使用任何本地假数据，「立即提醒」也已禁用。接口上线后本页自动可用。`"
      >
        <template #action>
          <el-button @click="reloadAll">重试</el-button>
        </template>
      </EmptyState>

      <EmptyState
        v-else-if="readDenied"
        variant="forbidden"
        icon="lock"
        title="没有逾期中心的读取权限"
        description="查看逾期清单需要 attention:view 权限，请联系管理员开通。"
      />

      <ErrorState
        v-else-if="error"
        :message="error.message"
        :code="error.code"
        :status="error.status"
        @retry="reloadAll"
      />

      <EmptyState
        v-else-if="isEmpty"
        :variant="isFiltered ? 'filtered' : 'empty'"
        icon="inbox"
        :title="isFiltered ? '当前筛选下没有逾期对象' : '当前没有逾期对象'"
        :description="
          isFiltered
            ? '放宽类型 / 严重级 / 负责人 / 所属域条件，或调小「只看超期 N 天以上」'
            : '需求、迭代、缺陷、发布单与复盘措施都按承诺日期看；一旦有对象过了承诺日期且未到终态，就会出现在这里'
        "
      >
        <template #action>
          <el-button v-if="isFiltered" type="primary" @click="resetFilters">重置筛选</el-button>
        </template>
      </EmptyState>

      <template v-else>
        <el-table
          v-loading="loading"
          :data="visibleRows"
          row-key="id"
          class="dl-table at-table"
          :empty-text="`本页没有满足「超期 ≥ ${minOverdueDays} 天」的对象，可翻页或调小天数`"
          @row-click="openItem"
        >
          <el-table-column label="类型" width="96">
            <template #default="{ row }">
              <span class="at-type">{{ typeLabel(row.type) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="编号 / 标题" min-width="300">
            <template #default="{ row }">
              <div class="at-ref">
                <span class="t-code">{{ row.code }}</span>
                <button class="at-ref__title" type="button" :title="row.title" @click.stop="openItem(row)">
                  {{ row.title || '（无标题）' }}
                </button>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="负责人" width="110">
            <template #default="{ row }">
              <span :class="{ 'ink-muted': !row.ownerName }">{{ row.ownerName || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="截止日" width="112">
            <template #default="{ row }">
              <span class="num" :class="{ 'ink-danger': (row.overdueDays ?? 0) > 0 }">
                {{ formatDate(row.dueDate) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="逾期天数" width="104">
            <template #default="{ row }">
              <span v-if="(row.overdueDays ?? 0) > 0" class="at-days" :class="{ 'at-days--severe': isSevereOverdue(row) }">
                {{ row.overdueDays }} 天
              </span>
              <span v-else class="ink-muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="严重级" width="104">
            <template #default="{ row }">
              <span :class="severityClass(row.severity)">{{ severityText(row.severity) }}</span>
            </template>
          </el-table-column>
        </el-table>
        <div class="table-foot">
          <span class="dl-hint">
            共 {{ total }} 条 · 本页 {{ visibleRows.length }} 条
            <template v-if="minOverdueDays > 0">
              · 「超期 ≥ {{ minOverdueDays }} 天」由本页过滤（服务端 items 未提供该参数，总数仍是服务端口径）
            </template>
            <template v-if="multiTypeNote">
              · 多类型合并：每类最多 100 条，排序与分页在本页完成（服务端 type 为单值参数）
            </template>
          </span>
        </div>
        <div v-if="total > size" class="pager">
          <el-pagination
            layout="prev, pager, next"
            :current-page="page"
            :page-size="size"
            :total="total"
            @current-change="setPage"
          />
        </div>
      </template>
    </section>

    <section class="surface surface--pad">
      <div class="at-workload-head">
        <h2 class="at-workload-title">工作量视图</h2>
        <el-radio-group
          :model-value="workloadGroup"
          size="small"
          @update:model-value="(value: string | number | boolean | undefined) => switchGroup(value as WorkloadGroup)"
        >
          <el-radio-button value="USER">按人</el-radio-button>
          <el-radio-button value="DOMAIN">按域</el-radio-button>
        </el-radio-group>
        <el-radio-group
          :model-value="workloadRange"
          size="small"
          @update:model-value="(value: string | number | boolean | undefined) => switchRange(value as WorkloadRange)"
        >
          <el-radio-button value="week">本周</el-radio-button>
          <el-radio-button value="month">本月</el-radio-button>
        </el-radio-group>
        <div class="dl-filters__spacer" />
        <span class="dl-hint">{{ workloadWindow.from }} ~ {{ workloadWindow.to }}</span>
      </div>

      <p class="dl-meta at-workload-meta">
        分配工时 = 区间内任务估算工时之和；已完成工时 = 其中状态为 DONE 的部分；未完成 = 分配 − 已完成（本页计算）；
        逾期条数 = 该{{ workloadGroup === 'USER' ? '人' : '域' }}当前名下的逾期对象数。
      </p>

      <div v-if="workloadProbeDown" class="at-workload-empty">
        <EmptyState
          variant="forbidden"
          icon="lock"
          compact
          :title="`工作量接口尚未就绪（HTTP ${workloadError?.status ?? 404}）`"
          description="后端 GET /attention/workload 上线后这里自动可用；不带任何本地估算值。"
        >
          <template #action>
            <el-button @click="loadWorkload">重试</el-button>
          </template>
        </EmptyState>
      </div>

      <div v-else-if="workloadDenied" class="at-workload-empty">
        <EmptyState
          variant="forbidden"
          icon="lock"
          compact
          title="没有工作量视图的读取权限"
          description="需要 attention:view 权限，请联系管理员开通。"
        />
      </div>

      <div v-else-if="workloadError" class="at-workload-empty">
        <ErrorState
          class="at-workload-error"
          :message="workloadError.message"
          :code="workloadError.code"
          :status="workloadError.status"
          compact
          @retry="loadWorkload"
        />
      </div>

      <EmptyState
        v-else-if="!workloadLoading && workloadRows.length === 0"
        variant="empty"
        icon="chart"
        compact
        :title="`${rangeLabel}没有可统计的工时`"
        description="工作量按任务的估算工时归集；区间内没有任务时为空，这不是加载失败。"
      />

      <template v-else>
        <el-table v-loading="workloadLoading" :data="workloadRows" row-key="key" class="dl-table at-table">
          <el-table-column :label="workloadGroup === 'USER' ? '负责人' : '所属域'" min-width="200">
            <template #default="{ row }">
              <span>{{ row.name || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="分配工时" width="120" align="right">
            <template #default="{ row }">
              <span class="num">{{ formatHours(row.totalHours) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="已完成工时" width="120" align="right">
            <template #default="{ row }">
              <span class="num">{{ formatHours(row.doneHours) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="未完成" width="120" align="right">
            <template #default="{ row }">
              <span class="num" :class="{ 'ink-danger': remainingHours(row) > 0 }">
                {{ formatHours(remainingHours(row)) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="逾期条数" width="104" align="right">
            <template #default="{ row }">
              <span v-if="(row.overdueCount ?? 0) > 0" class="at-days">{{ row.overdueCount }}</span>
              <span v-else class="ink-muted">0</span>
            </template>
          </el-table-column>
        </el-table>
        <div class="table-foot">
          <span class="dl-hint">
            共 {{ workloadRows.length }} {{ workloadGroup === 'USER' ? '人' : '个域' }} · 分配
            {{ formatHours(workloadTotals.total) }} 小时 · 已完成
            {{ formatHours(workloadTotals.done) }} 小时 · 未完成
            {{ formatHours(workloadTotals.remaining) }} 小时 · 逾期
            {{ formatNumber(workloadTotals.overdue) }} 条
          </span>
        </div>
      </template>
    </section>
  </div>
</template>

<style scoped>
.at-kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

@media (max-width: 1180px) {
  .at-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.at-filter {
  width: 150px;
}

.at-filter--type {
  width: 220px;
}

.at-select-empty {
  display: block;
  padding: 8px 12px;
  color: var(--text-muted-aa);
  font-size: 12px;
}

.at-min-days {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--text-muted-aa);
  font-size: 12px;
}

.at-min-days__input {
  width: 92px;
}

.at-filter-hint {
  margin-top: 8px;
}

.at-table {
  border-radius: var(--r-ctl);
}

.at-type {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: var(--r-pill);
  background: var(--bg-hover);
  color: var(--text-muted-aa);
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.at-ref {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
}

.at-ref__title {
  min-width: 0;
  padding: 0;
  border: 0;
  background: none;
  color: var(--text-body);
  font: inherit;
  text-align: left;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.at-ref__title:hover {
  color: var(--color-primary);
  text-decoration: underline;
}

.at-days {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  border-radius: var(--r-pill);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 11px;
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

/* >7 天：加粗（一眼分出「刚逾期」和「逾期很久」） */
.at-days--severe {
  font-weight: 700;
}

.at-sev {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  border-radius: var(--r-ctl);
  background: var(--bg-hover);
  color: var(--text-muted-aa);
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
}

.at-sev--warning {
  background: var(--warning-bg);
  color: var(--warning-ink);
}

.at-sev--danger {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}

.at-workload-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.at-workload-title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-strong);
}

.at-workload-meta {
  margin: 8px 0 12px;
}

.at-workload-empty {
  padding: 8px 0;
}

.at-workload-error {
  margin: 0;
}

.pager {
  display: flex;
  justify-content: flex-end;
  padding-top: 8px;
}

.table-foot {
  padding-top: 8px;
}

.num {
  font-variant-numeric: tabular-nums;
}
</style>
