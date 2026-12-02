<script setup lang="ts">
/**
 * 遗留缺陷处置列表（R55 / DESIGN-LEGACY-DEFECT §4.1-4.2、§7、§8）。
 *
 * 口径三条铁律：
 * 1. KPI 与列表**同源于服务端**（summary 接口 + 列表接口），前端不自己统计；
 * 2. 读不到就降级成空态并说明原因，**绝不造本地假数据**（后端与前端并行开发，接口可能 404/405）；
 * 3. 写按钮一律由 `defect.action.disposition` 判定（ACTION 层，服务端缺省即禁用）。
 */
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import { listReleases } from '@/api/req'
import {
  getLegacySummary,
  isEndpointMissing,
  isForbidden,
  isLegacyOverdue,
  listLegacyDefects,
} from '@/api/legacyDefects'
import type {
  DispositionStatus,
  LegacyDefectItem,
  LegacyDefectRef,
  LegacyDefectSummary,
  LegacyDefectDisposition,
  DispositionMeasure,
} from '@/api/legacyDefects'
import { useListQuery } from '@/composables/useListQuery'
import { usePermission } from '@/composables/usePermission'
import { todayIso } from '@/api/retrospectives'
import { formatDate } from '@/utils/format'
import type { ReleaseRow } from '@/api/types'
import ErrorState from '@/components/ErrorState.vue'
import EmptyState from '@/components/EmptyState.vue'
import MetricCard from '@/components/MetricCard.vue'
import PriorityDot from '@/components/PriorityDot.vue'
import ScopeChip from '@/components/ScopeChip.vue'
import StatusPill from '@/components/StatusPill.vue'
import DefectSectionTabs from '@/components/deliver/DefectSectionTabs.vue'
import DispositionMeasurePill from '@/components/deliver/DispositionMeasurePill.vue'
import LegacyCloseDialog from '@/components/deliver/LegacyCloseDialog.vue'
import LegacyDispositionDialog from '@/components/deliver/LegacyDispositionDialog.vue'
import { DISPOSITION_STATUS_LABEL, MEASURE_LABEL } from '@/api/legacyDefects'
import '@/views/deliver/shared.css'

const router = useRouter()
const { canAction } = usePermission()

const canDisposition = computed(() => canAction('defect.action.disposition'))
const writeDenyTip = computed(() =>
  canDisposition.value ? '' : '需要权限：defect.action.disposition',
)

const today = todayIso()

const MEASURES: DispositionMeasure[] = ['FIX_NOW', 'DEFER_TO_RELEASE', 'WAIVE']
const STATUSES: DispositionStatus[] = ['ACTIVE', 'CLOSED']

const defaults = { releaseId: '', measure: '', status: '', overdue: '' }

const { rows, total, loading, error, filters, isEmpty, isFiltered, setFilter, setFilters, refresh } =
  useListQuery<LegacyDefectItem>(
    async (query) => {
      // 契约 §4.1 不分页：把筛选条件透传，page/size 只用于 useListQuery 的 URL 约定
      const result = await listLegacyDefects({
        releaseId: query.filters.releaseId,
        measure: query.filters.measure,
        status: query.filters.status,
        overdue: query.filters.overdue === 'true' ? true : '',
      })
      return {
        items: result.items,
        total: result.total,
        page: 1,
        size: result.items.length || 1,
      }
    },
    defaults,
  )

/* ---------------- 汇总（KPI） ---------------- */

const summary = ref<LegacyDefectSummary | null>(null)
const summaryLoading = ref(false)
const summaryNotice = ref('')

async function loadSummary(): Promise<void> {
  summaryLoading.value = true
  summaryNotice.value = ''
  try {
    summary.value = await getLegacySummary({ releaseId: filters.value.releaseId })
  } catch (caught) {
    summary.value = null
    const apiError = caught instanceof ApiError ? caught : null
    if (isEndpointMissing(apiError)) {
      summaryNotice.value = `汇总接口尚未就绪（GET /defects/legacy/summary，HTTP ${
        apiError?.status ?? 404
      }），KPI 暂不可用；列表与操作不受影响。`
    } else if (isForbidden(apiError)) {
      summaryNotice.value = '没有遗留缺陷汇总的读取权限（需要 defect:report），KPI 暂不可用。'
    } else {
      summaryNotice.value = apiError?.message || '汇总加载失败，KPI 暂不可用。'
    }
  } finally {
    summaryLoading.value = false
  }
}

/* ---------------- 版本下拉 ---------------- */

const releases = ref<ReleaseRow[]>([])
const loadingOptions = ref(false)

async function loadOptions(): Promise<void> {
  loadingOptions.value = true
  try {
    const page = await listReleases({ page: 1, size: 100 })
    releases.value = page.items ?? []
  } catch {
    // 版本列表只影响筛选与顺延下拉；失败不阻断列表，也不弹 toast
    releases.value = []
  } finally {
    loadingOptions.value = false
  }
}

/* ---------------- 降级判定 ---------------- */

const probeDown = computed(() => isEndpointMissing(error.value))
const probeStatus = computed(() => error.value?.status || 404)
const readDenied = computed(() => isForbidden(error.value))

/* ---------------- 弹层 ---------------- */

const dialogVisible = ref(false)
const dialogDefect = ref<LegacyDefectRef | null>(null)
const dialogDisposition = ref<LegacyDefectDisposition | null>(null)

const closeVisible = ref(false)
const closeTarget = ref<LegacyDefectDisposition | null>(null)
const closeDefectCode = ref('')

function toRef(item: LegacyDefectItem): LegacyDefectRef {
  return {
    id: item.defectId,
    code: item.code,
    title: item.title,
    severity: String(item.severity ?? ''),
    status: item.status,
    releaseId: item.releaseId ?? null,
    releaseCode: item.releaseCode ?? null,
  }
}

function openCreate(row: LegacyDefectItem): void {
  if (!canDisposition.value) return
  dialogDefect.value = toRef(row)
  dialogDisposition.value = null
  dialogVisible.value = true
}

function openEdit(row: LegacyDefectItem): void {
  if (!canDisposition.value || !row.disposition) return
  dialogDefect.value = toRef(row)
  dialogDisposition.value = row.disposition
  dialogVisible.value = true
}

function openClose(row: LegacyDefectItem): void {
  if (!canDisposition.value || !row.disposition) return
  closeTarget.value = row.disposition
  closeDefectCode.value = row.code
  closeVisible.value = true
}

function openDetail(row: LegacyDefectItem): void {
  void router.push({ name: 'defect-detail', params: { id: String(row.defectId) } })
}

async function reloadAll(): Promise<void> {
  await Promise.all([refresh(), loadSummary()])
}

async function onSaved(): Promise<void> {
  ElMessage.info('处置已保存，正在刷新列表与 KPI')
  await reloadAll()
}

async function applyRelease(value: string | number | undefined | null): Promise<void> {
  await setFilter('releaseId', value)
  await loadSummary()
}

async function resetFilters(): Promise<void> {
  await setFilters({ ...defaults })
  await loadSummary()
}

async function drillOverdue(): Promise<void> {
  await setFilter('overdue', 'true')
}

async function drillWaive(): Promise<void> {
  await setFilter('measure', 'WAIVE')
}

onMounted(() => {
  // useListQuery 的 onMounted 已先把 URL 里的筛选恢复进 filters，这里读到的就是深链后的 releaseId
  void loadOptions()
  void loadSummary()
})
</script>

<template>
  <div class="dl-page">
    <header class="dl-head">
      <div class="dl-head__title">
        <button class="dl-head__back" type="button" @click="router.push({ name: 'defects' })">
          ← 缺陷
        </button>
        <h1 class="t-page-title">遗留处置</h1>
        <span v-if="!probeDown && !readDenied" class="count-badge">{{ total }}</span>
        <ScopeChip
          v-if="!canDisposition"
          label="1 个操作需要权限"
          scope="defect.action.disposition"
          tone="info"
        />
      </div>
      <div class="dl-head__actions">
        <el-button @click="router.push({ name: 'defect-board' })">质量看板</el-button>
        <el-button :loading="loading || summaryLoading" @click="reloadAll">刷新</el-button>
      </div>
    </header>

    <DefectSectionTabs active="legacy" />

    <div v-if="summaryNotice" class="dl-summary-note" role="status">
      <span aria-hidden="true">!</span>
      <span>{{ summaryNotice }}</span>
      <el-button link type="primary" @click="loadSummary">重试</el-button>
    </div>

    <section class="ld-kpis">
      <MetricCard
        label="遗留总数"
        :value="summary ? summary.total : null"
        :loading="summaryLoading"
        :hint="summary ? `立刻修复 ${summary.fixNow} · 顺延 ${summary.defer}` : '口径见服务端汇总接口'"
      />
      <MetricCard
        label="待登记"
        :value="summary ? summary.pending : null"
        :loading="summaryLoading"
        tone="warning"
        hint="尚未选择处置措施"
      />
      <MetricCard
        label="逾期"
        :value="summary ? summary.overdue : null"
        :loading="summaryLoading"
        tone="danger"
        hint="在案且已过期望关闭日期"
        drillable
        @drill="drillOverdue"
      />
      <MetricCard
        label="已豁免"
        :value="summary ? summary.waive : null"
        :loading="summaryLoading"
        hint="带条件放行（原因 ≥10 字）"
        drillable
        @drill="drillWaive"
      />
    </section>

    <section class="surface surface--pad">
      <div class="dl-filters">
        <el-select
          :model-value="filters.releaseId"
          placeholder="版本"
          clearable
          :loading="loadingOptions"
          @update:model-value="applyRelease"
        >
          <el-option
            v-for="release in releases"
            :key="release.id"
            :label="release.name"
            :value="String(release.id)"
          />
        </el-select>
        <el-select
          :model-value="filters.measure"
          placeholder="处置措施"
          clearable
          @update:model-value="setFilter('measure', $event)"
        >
          <el-option v-for="item in MEASURES" :key="item" :label="MEASURE_LABEL[item]" :value="item" />
        </el-select>
        <el-select
          :model-value="filters.status"
          placeholder="处置状态"
          clearable
          @update:model-value="setFilter('status', $event)"
        >
          <el-option v-for="item in STATUSES" :key="item" :label="DISPOSITION_STATUS_LABEL[item]" :value="item" />
        </el-select>
        <el-checkbox
          :model-value="filters.overdue === 'true'"
          @update:model-value="setFilter('overdue', $event ? 'true' : '')"
        >
          仅看逾期
        </el-checkbox>
        <div class="dl-filters__spacer" />
        <el-button link :disabled="!isFiltered" @click="resetFilters">重置筛选</el-button>
      </div>
    </section>

    <section class="surface">
      <EmptyState
        v-if="probeDown"
        variant="forbidden"
        icon="lock"
        :title="`遗留处置接口尚未就绪（HTTP ${probeStatus}）`"
        description="后端 GET /defects/legacy 上线后本页自动可用；当前展示空态，不使用任何本地假数据，写操作也已禁用。"
      >
        <template #action>
          <el-button @click="reloadAll">重试</el-button>
        </template>
      </EmptyState>

      <EmptyState
        v-else-if="readDenied"
        variant="forbidden"
        icon="lock"
        title="没有遗留缺陷的读取权限"
        description="查看遗留缺陷与处置记录需要 defect:report 权限，请联系管理员开通。"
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
        :title="isFiltered ? '当前筛选下没有遗留缺陷' : '还没有遗留缺陷'"
        :description="
          isFiltered
            ? '放宽版本 / 处置措施 / 处置状态条件，或取消「仅看逾期」'
            : '对已发布版本里未关闭的缺陷登记处置后，这里会列出当前处置、截止日与逾期情况'
        "
      >
        <template #action>
          <el-button v-if="isFiltered" type="primary" @click="resetFilters">重置筛选</el-button>
          <el-button v-else @click="router.push({ name: 'defects' })">去缺陷列表</el-button>
        </template>
      </EmptyState>

      <template v-else>
        <el-table
          v-loading="loading"
          :data="rows"
          row-key="defectId"
          class="dl-table"
          @row-click="openDetail"
        >
          <el-table-column label="缺陷编号" width="116">
            <template #default="{ row }">
              <span class="t-code">{{ row.code }}</span>
            </template>
          </el-table-column>
          <el-table-column label="标题" min-width="220">
            <template #default="{ row }">
              <span class="ld-title" :title="row.title">{{ row.title }}</span>
            </template>
          </el-table-column>
          <el-table-column label="严重级" width="88">
            <template #default="{ row }">
              <PriorityDot :value="row.severity" />
            </template>
          </el-table-column>
          <el-table-column label="缺陷状态" width="104">
            <template #default="{ row }">
              <StatusPill kind="defect" :value="row.status" />
            </template>
          </el-table-column>
          <el-table-column label="处置措施" width="148">
            <template #default="{ row }">
              <div class="ld-measure-cell">
                <DispositionMeasurePill :measure="row.disposition?.measure ?? ''" />
                <span v-if="row.disposition?.targetReleaseCode" class="ld-measure-cell__target">
                  → {{ row.disposition.targetReleaseCode }}
                </span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="处置状态" width="100">
            <template #default="{ row }">
              <span v-if="row.disposition" :class="`ld-status ld-status--${row.disposition.status.toLowerCase()}`">
                {{ DISPOSITION_STATUS_LABEL[row.disposition.status] ?? row.disposition.status }}
              </span>
              <span v-else class="ink-muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="截止日" width="132">
            <template #default="{ row }">
              <span v-if="row.disposition" :class="{ 'ink-danger': isLegacyOverdue(row, today) }">
                {{ formatDate(row.disposition.dueDate) }}
              </span>
              <span v-else class="ink-muted">—</span>
              <span v-if="isLegacyOverdue(row, today)" class="ld-overdue">逾期</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="196" fixed="right">
            <template #default="{ row }">
              <div class="row-actions" @click.stop>
                <el-button
                  v-if="!row.disposition || row.disposition.status !== 'ACTIVE'"
                  link
                  type="primary"
                  :disabled="!canDisposition"
                  :title="writeDenyTip"
                  @click="openCreate(row)"
                >
                  登记
                </el-button>
                <template v-else>
                  <el-button
                    link
                    type="primary"
                    :disabled="!canDisposition"
                    :title="writeDenyTip"
                    @click="openEdit(row)"
                  >
                    改处置
                  </el-button>
                  <el-button
                    link
                    :disabled="!canDisposition"
                    :title="writeDenyTip"
                    @click="openClose(row)"
                  >
                    结案
                  </el-button>
                </template>
              </div>
            </template>
          </el-table-column>
        </el-table>
        <div class="table-foot">
          <span class="dl-hint">
            共 {{ total }} 条 · 契约 §4.1 不分页，筛选条件已写入地址栏
            <template v-if="!canDisposition"> · 当前账号仅可查看（缺 defect.action.disposition）</template>
          </span>
        </div>
      </template>
    </section>

    <LegacyDispositionDialog
      v-model="dialogVisible"
      :defect="dialogDefect"
      :disposition="dialogDisposition"
      @saved="onSaved"
    />

    <LegacyCloseDialog
      v-model="closeVisible"
      :disposition="closeTarget"
      :defect-code="closeDefectCode"
      @saved="onSaved"
    />
  </div>
</template>

<style scoped>
.ld-kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

@media (max-width: 1180px) {
  .ld-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.ld-title {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}

.ld-measure-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.ld-measure-cell__target {
  font-size: 12px;
  color: var(--text-muted-aa);
}

.ld-status {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  border-radius: var(--r-ctl);
  background: var(--bg-hover);
  color: var(--text-muted-aa);
  font-size: 11px;
  font-weight: 500;
}

.ld-status--active {
  background: var(--color-primary-light);
  color: var(--color-primary);
}

.ld-status--closed {
  background: var(--color-success-bg);
  color: var(--success-ink);
}

.ld-overdue {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  margin-left: 4px;
  border-radius: var(--r-pill);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 11px;
  font-weight: 500;
}
</style>
