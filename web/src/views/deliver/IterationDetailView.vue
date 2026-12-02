<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { searchRequirements } from '@/api/req'
import {
  addSprintRequirements,
  assignRequirementSprint,
  fetchBurndown,
  fetchSprint,
  fetchSprintRequirements,
  isMissingEndpoint,
  removeSprintRequirement,
  startSprint,
} from '@/api/sprint'
import type { BurndownPoint, RequirementRow, SprintRequirementRow, SprintRow } from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import PriorityDot from '@/components/PriorityDot.vue'
import StatusPill from '@/components/StatusPill.vue'
import BurndownChart from '@/components/deliver/BurndownChart.vue'
import SprintStatusPill from '@/components/deliver/SprintStatusPill.vue'
import { typeLabel } from '@/views/req/platform'
import { formatDate, formatDays } from '@/utils/format'
import {
  SPRINT_ASSIGN_ACTION,
  SPRINT_LIFECYCLE_ACTION,
  formatCapacityDays,
  formatDateRange,
  sprintProgressPercent,
  sprintProgressText,
} from '@/views/deliver/sprintMeta'
import '@/views/deliver/shared.css'

/**
 * 迭代详情（R53 · DESIGN-SPRINT-ENHANCE §4.1 / §5.1）。
 *
 * 一个迭代要做两件事看得见：**装了什么**（需求 Tab）和**还剩多少**（燃尽 Tab）。
 * 顶部信息卡把版本、窗口、容量、进度放在一起，避免为了判断「这个迭代还行不行」
 * 在列表和看板之间来回跳。
 *
 * 降级口径（后端未就绪时）：404/405 → 区块级空态 + 明确文案 + 禁用写按钮，
 * 不 mock、不白屏；权限未下发（`req.action.sprint_assign`）→ 按钮禁用 + title 说明。
 */
const route = useRoute()
const router = useRouter()
const perm = usePermission()

const sprintId = computed(() => String(route.params.id ?? ''))
const sprint = ref<SprintRow | null>(null)
const loading = ref(false)
const error = ref<{ message: string; code?: string; status?: number } | null>(null)
const capabilityNotice = ref('')

const tab = ref<'requirements' | 'burndown'>('requirements')

const isPlanning = computed(() => String(sprint.value?.status ?? '').toUpperCase() === 'PLANNING')
const isClosed = computed(() => String(sprint.value?.status ?? '').toUpperCase() === 'CLOSED')
const canManageSprint = computed(() => perm.canAction(SPRINT_LIFECYCLE_ACTION))
const canAssign = computed(() => perm.canAction(SPRINT_ASSIGN_ACTION))
const assignDenyTip = computed(() => {
  if (isClosed.value) return '已关闭的迭代为只读，不能再排入或移出需求'
  if (canAssign.value) return ''
  return `需要权限：${SPRINT_ASSIGN_ACTION}（当前角色未下发，可能后端尚未部署 R53 权限种子）`
})
const progressPercent = computed(() => sprintProgressPercent(sprint.value?.completionRate))
const progressText = computed(() => sprintProgressText(sprint.value?.completionRate))

function apiMessage(err: unknown, fallback: string): string {
  const apiError = err as { code?: string; message?: string }
  if (isMissingEndpoint(err)) return '该能力尚未上线（HTTP 404/405），请联系后端确认部署版本'
  if (apiError.code === 'SPRINT_NOT_ASSIGNABLE') {
    return '目标迭代不在「规划中/进行中」，不能排入需求（409 SPRINT_NOT_ASSIGNABLE）'
  }
  if (apiError.code === 'REQUIREMENT_TERMINAL') {
    return '需求已是终态，不能再调整迭代归属（409 REQUIREMENT_TERMINAL）'
  }
  if (apiError.code === 'SPRINT_NOT_PLANNING') {
    return '只有「规划中」的迭代可以编辑（409 SPRINT_NOT_PLANNING）'
  }
  return apiError.message || fallback
}

/* ---------------- 迭代本体 ---------------- */

async function loadSprint(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    sprint.value = await fetchSprint(sprintId.value)
    capabilityNotice.value = ''
  } catch (err) {
    if (isMissingEndpoint(err)) {
      sprint.value = null
      capabilityNotice.value = '迭代详情接口尚未上线（HTTP 404/405），请联系后端确认部署版本'
      return
    }
    error.value = {
      message: (err as Error).message || '迭代详情加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    loading.value = false
  }
}

const starting = ref(false)

async function onStart(): Promise<void> {
  if (!sprint.value || !canManageSprint.value || !isPlanning.value) return
  try {
    await ElMessageBox.confirm(
      '启动后迭代进入进行中：范围锁定、不可再改日期与容量，同版本下同时只能有一个进行中的迭代。',
      '启动迭代',
      { confirmButtonText: '启动', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  starting.value = true
  try {
    await startSprint(sprint.value.id)
    ElMessage.success('迭代已启动')
    await loadSprint()
  } catch (err) {
    ElMessage.error(apiMessage(err, '启动失败'))
  } finally {
    starting.value = false
  }
}

/* ---------------- 需求 Tab ---------------- */

const requirements = ref<SprintRequirementRow[]>([])
const reqLoading = ref(false)
const reqError = ref<{ message: string; code?: string; status?: number } | null>(null)
const reqMissing = ref(false)

async function loadRequirements(): Promise<void> {
  reqLoading.value = true
  reqError.value = null
  reqMissing.value = false
  try {
    requirements.value = await fetchSprintRequirements(sprintId.value)
  } catch (err) {
    requirements.value = []
    if (isMissingEndpoint(err)) {
      reqMissing.value = true
      return
    }
    reqError.value = {
      message: (err as Error).message || '迭代需求加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    reqLoading.value = false
  }
}

/* ---- 加入需求 ---- */

const addVisible = ref(false)
const addKeyword = ref('')
const addSearching = ref(false)
const addResults = ref<RequirementRow[]>([])
const addSelected = ref<number[]>([])
const addSaving = ref(false)
const addMissing = ref(false)
const addError = ref('')

/** 已在本迭代的需求从候选里剔除——否则「加入」点了也没变化，像是坏了 */
const addCandidates = computed(() => {
  const joined = new Set(requirements.value.map((row) => row.id))
  return addResults.value.filter((row) => !joined.has(row.id))
})

function openAdd(): void {
  if (!canAssign.value || isClosed.value) return
  addKeyword.value = ''
  addResults.value = []
  addSelected.value = []
  addError.value = ''
  addMissing.value = false
  addVisible.value = true
}

let searchTimer: ReturnType<typeof setTimeout> | null = null

function onKeywordInput(): void {
  if (searchTimer) clearTimeout(searchTimer)
  // 300ms 防抖：搜索接口按 q 走全表，逐键触发会把后端点爆
  searchTimer = setTimeout(() => void runSearch(), 300)
}

async function runSearch(): Promise<void> {
  const keyword = addKeyword.value.trim()
  if (!keyword) {
    addResults.value = []
    return
  }
  addSearching.value = true
  addError.value = ''
  addMissing.value = false
  try {
    addResults.value = await searchRequirements(keyword)
  } catch (err) {
    addResults.value = []
    if (isMissingEndpoint(err)) {
      addMissing.value = true
      return
    }
    // searchRequirements 已声明 silentForbidden：403 只降级为空选项，这里给人话
    addError.value =
      (err as { status?: number }).status === 403
        ? '没有需求检索权限，无法在这里加入需求（可让有权限的同学在需求详情里调整迭代）'
        : ((err as Error).message || '需求检索失败')
  } finally {
    addSearching.value = false
  }
}

function toggleSelected(id: number): void {
  const index = addSelected.value.indexOf(id)
  if (index >= 0) addSelected.value.splice(index, 1)
  else addSelected.value.push(id)
}

async function submitAdd(): Promise<void> {
  if (!addSelected.value.length) {
    ElMessage.warning('请先勾选要加入的需求')
    return
  }
  const ids = [...addSelected.value]
  addSaving.value = true
  try {
    try {
      await addSprintRequirements(sprintId.value, ids)
    } catch (err) {
      // 批量端点未上线时退回契约里的单条接口（PUT /requirements/{id}/sprint），语义相同
      if (!isMissingEndpoint(err)) throw err
      const results = await Promise.allSettled(
        ids.map((id) => assignRequirementSprint(id, sprint.value?.id ?? Number(sprintId.value))),
      )
      const failures = results.filter(
        (item): item is PromiseRejectedResult => item.status === 'rejected',
      )
      if (failures.length === results.length) throw failures[0]?.reason ?? new Error('加入失败')
      if (failures.length > 0) {
        ElMessage.warning(
          `已加入 ${results.length - failures.length} 个需求，${failures.length} 个失败（可能已是终态）`,
        )
      }
    }
    addVisible.value = false
    ElMessage.success('需求已加入迭代')
    await Promise.all([loadRequirements(), loadSprint()])
  } catch (err) {
    ElMessage.error(apiMessage(err, '加入失败'))
  } finally {
    addSaving.value = false
  }
}

async function removeOne(row: SprintRequirementRow): Promise<void> {
  if (!canAssign.value || isClosed.value) return
  try {
    await ElMessageBox.confirm(
      `「${row.code} ${row.title}」将退回未排入迭代，需求本身与任务不受影响。`,
      '移出迭代',
      { confirmButtonText: '移出', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    try {
      await removeSprintRequirement(sprintId.value, row.id)
    } catch (err) {
      if (!isMissingEndpoint(err)) throw err
      await assignRequirementSprint(row.id, null)
    }
    ElMessage.success('已移出迭代')
    await Promise.all([loadRequirements(), loadSprint()])
  } catch (err) {
    ElMessage.error(apiMessage(err, '移出失败'))
  }
}

/* ---------------- 燃尽 Tab ---------------- */

const burndown = ref<BurndownPoint[]>([])
const burndownReason = ref<string>('')
const burndownLoading = ref(false)
const burndownError = ref<{ message: string; code?: string; status?: number } | null>(null)
const burndownMissing = ref(false)

/** 空迭代的 reason 统一翻成人话（后端只给码，界面不露裸码） */
const EMPTY_REASON: Record<string, string> = {
  SPRINT_HAS_NO_TASKS: '这个迭代还没有任务：先把需求排进迭代并拆出任务，燃尽曲线才会有数据',
  SPRINT_WINDOW_EMPTY: '这个迭代还没有起止日期：补上日期后才有理想线与实际线的对比',
  // 旧契约/后端写法（DESIGN 早期稿）保留别名，避免换部署版本就掉成裸码
  SPRINT_HAS_NO_WINDOW: '这个迭代还没有起止日期：补上日期后才有理想线与实际线的对比',
  NO_DATA: '窗口内没有任务数据，检查迭代日期与任务起止日',
}

const burndownEmptyText = computed(() => {
  if (!burndownReason.value) return '窗口内没有可绘制的燃尽数据'
  return EMPTY_REASON[burndownReason.value] ?? `暂无可绘制的燃尽数据（${burndownReason.value}）`
})

async function loadBurndown(): Promise<void> {
  burndownLoading.value = true
  burndownError.value = null
  burndownMissing.value = false
  try {
    const response = await fetchBurndown(sprintId.value)
    burndown.value = response.points
    burndownReason.value = response.reason ?? ''
  } catch (err) {
    burndown.value = []
    burndownReason.value = ''
    if (isMissingEndpoint(err)) {
      burndownMissing.value = true
      return
    }
    burndownError.value = {
      message: (err as Error).message || '燃尽图加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    burndownLoading.value = false
  }
}

function switchTab(next: 'requirements' | 'burndown'): void {
  tab.value = next
  if (next === 'burndown' && !burndown.value.length && !burndownLoading.value) void loadBurndown()
}

onMounted(async () => {
  await loadSprint()
  await loadRequirements()
})

function backToList(): void {
  void router.push({ name: 'iterations', query: sprint.value?.releaseId ? { releaseId: String(sprint.value.releaseId) } : {} })
}

function openBoard(): void {
  void router.push({ name: 'iteration-board', params: { id: sprintId.value } })
}
</script>

<template>
  <div class="dl-page">
    <header class="dl-head">
      <div class="dl-head__title">
        <button class="dl-head__back" type="button" @click="backToList">← 迭代列表</button>
        <h1 class="t-page-title">{{ sprint?.name ?? `迭代 #${sprintId}` }}</h1>
        <SprintStatusPill v-if="sprint" :status="sprint.status" />
      </div>
      <div class="dl-head__actions">
        <el-button link :loading="loading" @click="loadSprint">刷新</el-button>
        <el-button v-if="sprint" @click="openBoard">打开看板</el-button>
        <el-button
          v-if="isPlanning"
          type="primary"
          :loading="starting"
          :disabled="!canManageSprint || Boolean(capabilityNotice)"
          :title="
            capabilityNotice || (canManageSprint ? '' : `需要权限：${SPRINT_LIFECYCLE_ACTION}`)
          "
          @click="onStart"
        >
          启动迭代
        </el-button>
      </div>
    </header>

    <div v-if="capabilityNotice" class="dl-summary-note" role="status">{{ capabilityNotice }}</div>

    <section v-if="error" class="surface">
      <ErrorState
        :message="error.message"
        :code="error.code"
        :status="error.status"
        @retry="loadSprint"
      />
    </section>

    <template v-else>
      <section v-loading="loading" class="surface surface--pad info-card">
        <div class="info-card__goal">
          <span class="dl-meta">目标</span>
          <p class="info-card__goal-text">{{ sprint?.goal || '未填写迭代目标' }}</p>
        </div>
        <dl class="dl-field-grid">
          <div>
            <dt class="dl-field__label">版本</dt>
            <dd class="dl-field__value">
              {{ sprint?.releaseName || (sprint?.releaseId ? `版本 #${sprint.releaseId}` : '未挂版本') }}
            </dd>
          </div>
          <div>
            <dt class="dl-field__label">日期区间</dt>
            <dd class="dl-field__value t-code">
              {{ formatDateRange(sprint?.startDate, sprint?.endDate) }}
            </dd>
          </div>
          <div>
            <dt class="dl-field__label">容量</dt>
            <dd class="dl-field__value num">{{ formatCapacityDays(sprint?.capacityDays) }}</dd>
          </div>
          <div>
            <dt class="dl-field__label">需求数</dt>
            <dd class="dl-field__value num">{{ sprint?.requirementCount ?? requirements.length }}</dd>
          </div>
          <div>
            <dt class="dl-field__label">任务</dt>
            <dd class="dl-field__value num">
              {{ sprint?.doneCount ?? 0 }} / {{ sprint?.taskCount ?? 0 }} 已完成
            </dd>
          </div>
          <div>
            <dt class="dl-field__label">进度</dt>
            <dd class="dl-field__value">
              <el-progress
                v-if="progressPercent !== null"
                :percentage="progressPercent"
                :stroke-width="6"
                :show-text="false"
              />
              <span class="dl-meta">{{ progressText }}</span>
            </dd>
          </div>
          <div>
            <dt class="dl-field__label">最近更新</dt>
            <dd class="dl-field__value">{{ formatDate(sprint?.updatedAt) }}</dd>
          </div>
        </dl>
      </section>

      <el-tabs :model-value="tab" class="detail-tabs" @update:model-value="(value: string | number) => switchTab(value as 'requirements' | 'burndown')">
        <el-tab-pane label="需求" name="requirements">
          <section class="surface">
            <div class="dl-toolbar tab-toolbar">
              <span class="dl-toolbar__title">迭代内需求</span>
              <span class="dl-meta">{{ requirements.length }} 个</span>
              <div class="dl-filters__spacer" />
              <el-button link :loading="reqLoading" @click="loadRequirements">刷新</el-button>
              <el-button
                type="primary"
                :disabled="!canAssign || isClosed || reqMissing"
                :title="reqMissing ? '迭代需求接口尚未上线（404/405）' : assignDenyTip"
                @click="openAdd"
              >
                加入需求
              </el-button>
            </div>

            <ErrorState
              v-if="reqError"
              compact
              :message="reqError.message"
              :code="reqError.code"
              :status="reqError.status"
              @retry="loadRequirements"
            />
            <EmptyState
              v-else-if="!reqLoading && !requirements.length"
              compact
              :variant="reqMissing ? 'error' : 'empty'"
              :title="reqMissing ? '迭代需求接口尚未上线' : '这个迭代还没有需求'"
              :description="
                reqMissing
                  ? '后端 404/405：等 GET /sprints/{id}/requirements 部署后再刷新'
                  : '点右上「加入需求」把已评估的需求排进这个迭代'
              "
              :action-text="reqMissing || !canAssign || isClosed ? '' : '加入需求'"
              icon="inbox"
              @action="openAdd"
            />
            <el-table v-else v-loading="reqLoading" :data="requirements" row-key="id">
              <el-table-column prop="code" label="编号" width="130">
                <template #default="{ row }">
                  <span class="t-code">{{ row.code }}</span>
                </template>
              </el-table-column>
              <el-table-column label="标题" min-width="240">
                <template #default="{ row }">
                  <span class="t-block-title">{{ row.title }}</span>
                </template>
              </el-table-column>
              <el-table-column label="类型" width="120">
                <template #default="{ row }">{{ typeLabel(row.type) }}</template>
              </el-table-column>
              <el-table-column label="状态" width="120">
                <template #default="{ row }">
                  <StatusPill kind="requirement" :value="row.status" size="sm" />
                </template>
              </el-table-column>
              <el-table-column label="优先级" width="100">
                <template #default="{ row }">
                  <PriorityDot :value="row.priority" />
                </template>
              </el-table-column>
              <el-table-column label="预估人天" width="110">
                <template #default="{ row }">
                  <span class="num">{{ formatDays(row.estimateDays) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="110" fixed="right">
                <template #default="{ row }">
                  <el-button
                    link
                    type="danger"
                    :disabled="!canAssign || isClosed"
                    :title="assignDenyTip"
                    @click="removeOne(row)"
                  >
                    移出
                  </el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <el-tab-pane label="燃尽图" name="burndown">
          <section class="surface surface--pad">
            <div class="dl-toolbar">
              <span class="dl-toolbar__title">燃尽</span>
              <span class="dl-meta">
                窗口默认取迭代起止日；理想线首日为剩余总量、末日为 0，实际线是每天未完成量
              </span>
              <div class="dl-filters__spacer" />
              <el-button link :loading="burndownLoading" @click="loadBurndown">刷新</el-button>
            </div>

            <ErrorState
              v-if="burndownError"
              compact
              :message="burndownError.message"
              :code="burndownError.code"
              :status="burndownError.status"
              @retry="loadBurndown"
            />
            <EmptyState
              v-else-if="burndownMissing"
              compact
              variant="error"
              title="燃尽图接口尚未上线"
              description="后端 404/405：等 GET /sprints/{id}/burndown 部署后再刷新"
              icon="chart"
            />
            <EmptyState
              v-else-if="!burndownLoading && !burndown.length"
              compact
              :title="burndownEmptyText"
              description="燃尽只统计已完成与剩余工时；没有任务时没有曲线，不是加载失败"
              icon="chart"
            />
            <BurndownChart v-else :points="burndown" :height="340" />
          </section>
        </el-tab-pane>
      </el-tabs>
    </template>

    <el-dialog
      v-model="addVisible"
      title="加入需求"
      width="720px"
      :close-on-click-modal="false"
    >
      <div class="dl-filters">
        <el-input
          v-model="addKeyword"
          placeholder="按编号或标题搜索需求"
          clearable
          style="width: 320px"
          @input="onKeywordInput"
          @keyup.enter="runSearch"
        />
        <el-button :loading="addSearching" @click="runSearch">搜索</el-button>
        <div class="dl-filters__spacer" />
        <span class="dl-meta">已选 {{ addSelected.length }} 个</span>
      </div>

      <p v-if="addMissing" class="dl-hint">需求检索接口不可用（HTTP 404/405），请稍后重试。</p>
      <p v-else-if="addError" class="dl-hint">{{ addError }}</p>
      <EmptyState
        v-else-if="!addSearching && !addCandidates.length"
        compact
        :variant="addKeyword ? 'filtered' : 'empty'"
        :title="addKeyword ? '没有匹配的需求' : '输入编号或标题开始搜索'"
        :description="addKeyword ? '换个关键词，或确认需求是否已在当前迭代内' : '已在当前迭代的需求不会出现在候选里'"
        icon="search"
      />
      <el-table
        v-else
        v-loading="addSearching"
        :data="addCandidates"
        row-key="id"
        max-height="360"
        @row-click="(row: RequirementRow) => toggleSelected(row.id)"
      >
        <el-table-column width="48">
          <template #default="{ row }">
            <el-checkbox
              :model-value="addSelected.includes(row.id)"
              @click.stop
              @change="toggleSelected(row.id)"
            />
          </template>
        </el-table-column>
        <el-table-column prop="code" label="编号" width="130">
          <template #default="{ row }">
            <span class="t-code">{{ row.code }}</span>
          </template>
        </el-table-column>
        <el-table-column label="标题" min-width="220">
          <template #default="{ row }">{{ row.title }}</template>
        </el-table-column>
        <el-table-column label="类型" width="110">
          <template #default="{ row }">{{ typeLabel(row.type) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <StatusPill kind="requirement" :value="row.status" size="sm" />
          </template>
        </el-table-column>
        <el-table-column label="优先级" width="90">
          <template #default="{ row }">
            <PriorityDot :value="row.priority" />
          </template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-button @click="addVisible = false">取消</el-button>
        <el-button type="primary" :loading="addSaving" @click="submitAdd">
          加入（{{ addSelected.length }}）
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.info-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.info-card__goal {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.info-card__goal-text {
  margin: 0;
  color: var(--text-body);
  font-size: 13px;
  line-height: 20px;
}

.detail-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}

.tab-toolbar {
  padding: 4px 4px 12px;
}

.detail-tabs :deep(.el-tabs__content) {
  overflow: visible;
}
</style>
