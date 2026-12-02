<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { closeSprint, createSprint } from '@/api/deliver'
import {
  closeSprintAction,
  fetchSprintBoardTasks,
  fetchSprints,
  isMissingEndpoint,
  startSprint,
  updateSprint,
} from '@/api/sprint'
import { listReleases } from '@/api/req'
import type { ReleaseRow, SprintRow, TaskRow } from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import ScopeChip from '@/components/ScopeChip.vue'
import SprintStatusPill from '@/components/deliver/SprintStatusPill.vue'
import {
  SPRINT_LIFECYCLE_ACTION,
  formatCapacityDays,
  formatDateRange,
  sprintProgressPercent,
  sprintProgressText,
  sprintStatusMeta,
} from '@/views/deliver/sprintMeta'
import '@/views/deliver/shared.css'

/**
 * 迭代列表（R53 增强 · DESIGN-SPRINT-ENHANCE §4.1）。
 *
 * 三件事在这一页收口：
 * 1. **状态维度**：全部 / 规划中 / 进行中 / 已关闭，切 Tab 直接带 `status` 重查
 *    （客户端再按 status 过滤一次是防御：旧后端可能还没实现该过滤参数）；
 * 2. **一屏可判断**：版本、日期区间、容量、需求数、进度条同列，不必点进看板才知道规模；
 * 3. **写入口分状态**：启动只出现在规划中、编辑只出现在规划中、关闭只出现在未关闭，
 *    并且统一走 `canAction(SPRINT_LIFECYCLE_ACTION)`——无权限渲染为禁用 + title 说明原因。
 *
 * 后端未就绪的处理：404/405 视为「该能力还没上线」，显示明确文案并禁用写按钮，
 * **不 mock 数据**、不白屏（DESIGN §8 S6）。
 */
const route = useRoute()
const router = useRouter()

const releases = ref<ReleaseRow[]>([])
const releaseId = ref(String(route.query.releaseId ?? ''))
const statusTab = ref<'' | 'PLANNING' | 'ACTIVE' | 'CLOSED'>(
  (['PLANNING', 'ACTIVE', 'CLOSED'] as const).find((value) => value === route.query.status) ?? '',
)
const sprints = ref<SprintRow[]>([])
const loading = ref(false)
const error = ref<{ message: string; code?: string; status?: number } | null>(null)
/** 端点未上线（404/405）：文案常驻，不弹 toast，让后来刷新的人也能看见 */
const capabilityNotice = ref('')

const STATUS_TABS: Array<{ value: '' | 'PLANNING' | 'ACTIVE' | 'CLOSED'; label: string }> = [
  { value: '', label: '全部' },
  { value: 'PLANNING', label: '规划中' },
  { value: 'ACTIVE', label: '进行中' },
  { value: 'CLOSED', label: '已关闭' },
]

/**
 * 写入口准入（r25 AC-1，a6-W14 钉住这四个名字）：原按钮只看 releaseId，vpm1 可点直接吃 403。
 * 现在两个条件合成 canCreateIteration，disabled 与 handler 兜底同源；
 * title 里「前置条件」优先于「权限」——先选版本才知道要建什么。
 */
const perm = usePermission()
const canCreateSprint = computed(() => perm.canAction('sprint.action.create'))
const canCreateIteration = computed(() => canCreateSprint.value && !!releaseId.value)
const createDenyTip = computed(() =>
  !releaseId.value
    ? '请先选择版本'
    : canCreateSprint.value
      ? ''
      : '需要权限：sprint.action.create',
)
const deniedWriteChip = computed(() => (canCreateSprint.value ? '' : '1 个操作需要权限'))

/**
 * 生命周期写动作（启动 / 编辑 / 关闭）。平台只登记了 `sprint.action.close`，
 * 启动没有独立动作码——三者同属「迭代收口」，共用一个判定（详见 sprintMeta 注释）。
 */
const canManageSprint = computed(() => perm.canAction(SPRINT_LIFECYCLE_ACTION))
const manageDenyTip = computed(() =>
  canManageSprint.value ? '' : `需要权限：${SPRINT_LIFECYCLE_ACTION}`,
)

/** 服务端若已按 status 过滤，这里再过滤一次是幂等；若没实现过滤，这里兜住正确子集 */
const visibleSprints = computed(() =>
  sprints.value.filter((sprint) => {
    if (statusTab.value && String(sprint.status ?? '').toUpperCase() !== statusTab.value) return false
    if (releaseId.value && sprint.releaseId != null && String(sprint.releaseId) !== releaseId.value) return false
    return true
  }),
)

function releaseNameOf(sprint: SprintRow): string {
  if (sprint.releaseName) return sprint.releaseName
  const matched = releases.value.find((release) => String(release.id) === String(sprint.releaseId))
  if (matched) return matched.name
  return sprint.releaseId != null ? `版本 #${sprint.releaseId}` : '未挂版本'
}

function isPlanning(sprint: SprintRow): boolean {
  return String(sprint.status ?? '').toUpperCase() === 'PLANNING'
}

function isClosed(sprint: SprintRow): boolean {
  return String(sprint.status ?? '').toUpperCase() === 'CLOSED'
}

function percentOf(sprint: SprintRow): number | null {
  return sprintProgressPercent(sprint.completionRate)
}

async function loadReleases(): Promise<void> {
  try {
    const page = await listReleases({ page: 1, size: 100 })
    releases.value = page.items ?? []
    if (!releaseId.value && releases.value.length) {
      // 迭代挂在版本下（sprint.release_id）：「新建迭代」需要版本上下文，默认选第一个版本
      releaseId.value = String(releases.value[0].id)
      void router.replace({ query: { ...route.query, releaseId: releaseId.value } })
    }
  } catch (err) {
    error.value = { message: (err as Error).message || '版本列表加载失败' }
  }
}

async function loadSprints(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    sprints.value = await fetchSprints({
      releaseId: releaseId.value || undefined,
      status: statusTab.value || undefined,
    })
    capabilityNotice.value = ''
  } catch (err) {
    if (isMissingEndpoint(err)) {
      // 端点未上线：空表 + 明确文案，写按钮随后按 hasCapability 禁用
      sprints.value = []
      capabilityNotice.value = '迭代接口尚未上线（HTTP 404/405），请联系后端确认部署版本'
      return
    }
    error.value = {
      message: (err as Error).message || '迭代列表加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    loading.value = false
  }
}

/** 端点缺失时禁用所有写入口（不猜权限、不 mock） */
const writeBlocked = computed(() => Boolean(capabilityNotice.value))

function changeRelease(value: string): void {
  releaseId.value = value
  void router.replace({ query: { ...route.query, releaseId: value || undefined } })
  void loadSprints()
}

/** el-radio-group 的 update 值来自元素，这里收窄成四个合法值（未知值退回「全部」） */
function changeStatus(value: unknown): void {
  const next = String(value ?? '')
  statusTab.value =
    next === 'PLANNING' || next === 'ACTIVE' || next === 'CLOSED' ? next : ''
  void router.replace({ query: { ...route.query, status: statusTab.value || undefined } })
  void loadSprints()
}

function apiMessage(err: unknown, fallback: string): string {
  const apiError = err as { status?: number; code?: string; message?: string }
  if (isMissingEndpoint(err)) {
    return '该能力尚未上线（HTTP 404/405），请联系后端确认部署版本'
  }
  if (apiError.code === 'SPRINT_ALREADY_ACTIVE') {
    return '同版本下已有进行中的迭代，请先关闭它再启动（409 SPRINT_ALREADY_ACTIVE）'
  }
  if (apiError.code === 'SPRINT_NOT_PLANNING') {
    return '只有「规划中」的迭代可以编辑（409 SPRINT_NOT_PLANNING）'
  }
  if (apiError.code === 'SPRINT_HAS_OPEN_TASKS') {
    return apiError.message || '仍有未完成任务，请先迁移或退回待办（409 SPRINT_HAS_OPEN_TASKS）'
  }
  return apiError.message || fallback
}

/* ---------------- 新建 / 编辑迭代 ---------------- */

const editorVisible = ref(false)
const editorSaving = ref(false)
const editingId = ref<number | null>(null)
const form = reactive({
  name: '',
  goal: '',
  startDate: '',
  endDate: '',
  capacityDays: undefined as number | undefined,
})

const editorTitle = computed(() => (editingId.value === null ? '新建迭代' : '编辑迭代'))

function openCreate(): void {
  if (!canCreateIteration.value) return
  editingId.value = null
  Object.assign(form, { name: '', goal: '', startDate: '', endDate: '', capacityDays: undefined })
  editorVisible.value = true
}

function openEdit(sprint: SprintRow): void {
  if (!canManageSprint.value || !isPlanning(sprint)) return
  editingId.value = sprint.id
  Object.assign(form, {
    name: sprint.name ?? '',
    goal: sprint.goal ?? '',
    startDate: sprint.startDate ?? '',
    endDate: sprint.endDate ?? '',
    capacityDays: sprint.capacityDays ?? undefined,
  })
  editorVisible.value = true
}

function validateForm(): boolean {
  if (!form.name.trim()) {
    ElMessage.warning('请填写迭代名称')
    return false
  }
  if (form.startDate && form.endDate && form.endDate < form.startDate) {
    ElMessage.warning('结束日期不能早于开始日期')
    return false
  }
  return true
}

async function submitEditor(): Promise<void> {
  if (!validateForm()) return
  if (editingId.value === null && !releaseId.value) {
    ElMessage.warning('请先选择版本')
    return
  }
  editorSaving.value = true
  try {
    if (editingId.value === null) {
      await createSprint({
        releaseId: Number(releaseId.value),
        name: form.name.trim(),
        goal: form.goal || undefined,
        startDate: form.startDate || undefined,
        endDate: form.endDate || undefined,
        capacityDays: form.capacityDays,
      })
      ElMessage.success('迭代已创建')
    } else {
      await updateSprint(editingId.value, {
        name: form.name.trim(),
        goal: form.goal || null,
        startDate: form.startDate || null,
        endDate: form.endDate || null,
        capacityDays: form.capacityDays ?? null,
      })
      ElMessage.success('迭代已更新')
    }
    editorVisible.value = false
    await loadSprints()
  } catch (err) {
    ElMessage.error(apiMessage(err, editingId.value === null ? '创建失败' : '保存失败'))
  } finally {
    editorSaving.value = false
  }
}

/* ---------------- 启动迭代 ---------------- */

const startingId = ref<number | null>(null)

async function start(row: SprintRow): Promise<void> {
  if (!canManageSprint.value || !isPlanning(row) || writeBlocked.value) return
  try {
    await ElMessageBox.confirm(
      `启动后「${row.name}」进入进行中：范围锁定、不可再改日期与容量，同版本下同时只能有一个进行中的迭代。`,
      '启动迭代',
      { confirmButtonText: '启动', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  startingId.value = row.id
  try {
    await startSprint(row.id)
    ElMessage.success('迭代已启动')
    await loadSprints()
  } catch (err) {
    ElMessage.error(apiMessage(err, '启动失败'))
  } finally {
    startingId.value = null
  }
}

/* ---------------- 关闭迭代 ---------------- */

const closeVisible = ref(false)
const closing = ref(false)
const closeTarget = ref<SprintRow | null>(null)
const closeTasks = ref<TaskRow[]>([])
const closeMode = ref<'migrate' | 'backlog'>('backlog')
const migrateTo = ref<number | undefined>(undefined)

const unfinished = computed(() => closeTasks.value.filter((task) => task.status !== 'DONE'))
const doneCount = computed(() => closeTasks.value.length - unfinished.value.length)
const migrateOptions = computed(() =>
  sprints.value.filter(
    (sprint) => sprint.id !== closeTarget.value?.id && String(sprint.status ?? '').toUpperCase() !== 'CLOSED',
  ),
)

async function openClose(sprint: SprintRow): Promise<void> {
  if (!canManageSprint.value || isClosed(sprint) || writeBlocked.value) return
  closeTarget.value = sprint
  closeMode.value = 'backlog'
  migrateTo.value = undefined
  closeTasks.value = []
  closeVisible.value = true
  try {
    // 板形状在后端是 `{columns:{STATUS:[task]}}`，api/sprint.ts 已展平成任务数组
    closeTasks.value = await fetchSprintBoardTasks(sprint.id)
  } catch {
    // 拿不到任务不阻断关闭：服务端仍会以 409 SPRINT_HAS_OPEN_TASKS 兜底
    closeTasks.value = []
  }
  migrateTo.value = migrateOptions.value[0]?.id
}

async function submitClose(): Promise<void> {
  const target = closeTarget.value
  if (!target) return
  if (unfinished.value.length && closeMode.value === 'migrate' && !migrateTo.value) {
    ElMessage.warning('请选择要迁移到的迭代')
    return
  }
  closing.value = true
  try {
    // 有未完成任务且选了「迁移」时必须走旧的 close 端点：`/actions` 载荷只有 action，
    // 带上 migrateToSprintId 会被丢弃——那会让「迁移」看起来执行了、其实任务还挂在旧迭代。
    const migrating = unfinished.value.length > 0 && closeMode.value === 'migrate'
    try {
      if (migrating) await closeSprint(target.id, { migrateToSprintId: migrateTo.value })
      else await closeSprintAction(target.id)
    } catch (err) {
      // 新端点（POST /sprints/{id}/actions）未上线时退回既有 close 端点，语义相同
      if (migrating || !isMissingEndpoint(err)) throw err
      await closeSprint(target.id, {})
    }
    closeVisible.value = false
    ElMessage.success('迭代已关闭')
    await loadSprints()
  } catch (err) {
    ElMessage.error(apiMessage(err, '仍有未完成任务，请选择迁移或退回待办（409）'))
  } finally {
    closing.value = false
  }
}

function openBoard(sprint: SprintRow): void {
  void router.push({ name: 'iteration-board', params: { id: sprint.id } })
}

function openDetail(sprint: SprintRow): void {
  void router.push({ name: 'iteration-detail', params: { id: sprint.id } })
}

onMounted(async () => {
  await loadReleases()
  await loadSprints()
})
</script>

<template>
  <div class="dl-page">
    <header class="dl-head">
      <div class="dl-head__title">
        <h1 class="t-page-title">迭代</h1>
        <span class="dl-meta">按版本组织的冲刺：状态、容量、需求数与进度一屏判断，看板按人泳道</span>
      </div>
      <div class="dl-head__actions">
        <ScopeChip
          v-if="deniedWriteChip"
          :label="deniedWriteChip"
          scope="sprint.action.create"
          tone="info"
        />
        <el-button
          :type="canCreateIteration ? 'primary' : 'default'"
          :disabled="!canCreateIteration"
          :title="createDenyTip"
          @click="openCreate"
        >
          新建迭代
        </el-button>
      </div>
    </header>

    <section class="surface surface--pad">
      <div class="dl-filters">
        <el-select
          :model-value="releaseId"
          placeholder="全部版本"
          filterable
          style="width: 240px"
          @update:model-value="changeRelease"
        >
          <el-option label="全部版本" value="" />
          <el-option
            v-for="release in releases"
            :key="release.id"
            :label="release.name"
            :value="String(release.id)"
          />
        </el-select>
        <el-radio-group :model-value="statusTab" @update:model-value="changeStatus">
          <el-radio-button v-for="tab in STATUS_TABS" :key="tab.value || 'all'" :value="tab.value">
            {{ tab.label }}
          </el-radio-button>
        </el-radio-group>
        <div class="dl-filters__spacer" />
        <span v-if="!loading" class="dl-meta">{{ visibleSprints.length }} 个迭代</span>
        <el-button link :loading="loading" @click="loadSprints">刷新</el-button>
      </div>
    </section>

    <section class="surface">
      <div v-if="capabilityNotice" class="dl-summary-note" role="status">{{ capabilityNotice }}</div>
      <ErrorState
        v-if="error"
        :message="error.message"
        :code="error.code"
        :status="error.status"
        @retry="loadSprints"
      />
      <EmptyState
        v-else-if="!loading && !visibleSprints.length"
        :variant="statusTab ? 'filtered' : 'empty'"
        :title="statusTab ? '当前状态下没有迭代' : releaseId ? '这个版本还没有迭代' : '还没有迭代'"
        :description="
          statusTab
            ? '切到「全部」看看其他状态的迭代，或新建一个'
            : '新建迭代后即可把需求排进来、在看板上按人分泳道'
        "
        icon="inbox"
      >
        <template #action>
          <el-button
            type="primary"
            :disabled="!canCreateIteration || writeBlocked"
            :title="createDenyTip"
            @click="openCreate"
          >
            新建迭代
          </el-button>
        </template>
      </EmptyState>
      <el-table v-else v-loading="loading" :data="visibleSprints" row-key="id">
        <el-table-column label="迭代" min-width="240">
          <template #default="{ row }">
            <div class="name-cell">
              <button class="name-link" type="button" @click="openDetail(row)">{{ row.name }}</button>
              <span class="dl-meta">{{ row.goal || `SPRINT-${row.id}` }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="版本" min-width="150">
          <template #default="{ row }">
            <span>{{ releaseNameOf(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="日期区间" width="200">
          <template #default="{ row }">
            <span class="t-code">{{ formatDateRange(row.startDate, row.endDate) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="容量" width="100">
          <template #default="{ row }">
            <span class="num">{{ formatCapacityDays(row.capacityDays) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="需求数" width="95">
          <template #default="{ row }">
            <!-- 后端 SprintView 暂未下发 requirementCount（R53 D1）：显示 — 而不是 0，
                 0 会让人以为「这个迭代真的没有需求」 -->
            <span
              class="num"
              :title="row.requirementCount == null ? '列表接口未下发需求数（SprintView 缺 requirementCount），可进详情看需求清单' : ''"
            >
              {{ row.requirementCount ?? '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="进度" width="190">
          <template #default="{ row }">
            <div class="progress-cell">
              <el-progress
                v-if="percentOf(row) !== null"
                :percentage="percentOf(row) ?? 0"
                :show-text="false"
                :stroke-width="6"
                class="progress-cell__bar"
              />
              <span class="dl-meta">
                {{ sprintProgressText(row.completionRate) }} · 任务
                {{ row.doneCount ?? 0 }}/{{ row.taskCount ?? 0 }}
              </span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <SprintStatusPill :status="row.status" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="280" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button link type="primary" @click="openDetail(row)">详情</el-button>
              <el-button link @click="openBoard(row)">看板</el-button>
              <el-button
                v-if="isPlanning(row)"
                link
                :loading="startingId === row.id"
                :disabled="!canManageSprint || writeBlocked"
                :title="writeBlocked ? capabilityNotice : manageDenyTip"
                @click="start(row)"
              >
                启动
              </el-button>
              <el-button
                v-if="isPlanning(row)"
                link
                :disabled="!canManageSprint || writeBlocked"
                :title="writeBlocked ? capabilityNotice : manageDenyTip || '只有规划中的迭代可以编辑'"
                @click="openEdit(row)"
              >
                编辑
              </el-button>
              <el-button
                v-if="!isClosed(row)"
                link
                type="danger"
                :disabled="!canManageSprint || writeBlocked"
                :title="writeBlocked ? capabilityNotice : manageDenyTip"
                @click="openClose(row)"
              >
                关闭
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <el-dialog
      v-model="editorVisible"
      :title="editorTitle"
      width="520px"
      :close-on-click-modal="false"
    >
      <el-form label-position="top">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" maxlength="60" placeholder="如：支付域 2026Q4 迭代 2" />
        </el-form-item>
        <el-form-item label="目标">
          <el-input v-model="form.goal" type="textarea" :rows="2" maxlength="300" />
        </el-form-item>
        <div class="date-grid">
          <el-form-item label="开始">
            <el-date-picker v-model="form.startDate" type="date" value-format="YYYY-MM-DD" />
          </el-form-item>
          <el-form-item label="结束">
            <el-date-picker v-model="form.endDate" type="date" value-format="YYYY-MM-DD" />
          </el-form-item>
        </div>
        <el-form-item label="容量（天）">
          <el-input-number v-model="form.capacityDays" :min="0" :max="999" :controls="false" />
        </el-form-item>
        <p v-if="editingId !== null" class="dl-hint">
          {{ sprintStatusMeta('PLANNING').hint }}；已启动的迭代不可再改这些字段（409 SPRINT_NOT_PLANNING）。
        </p>
      </el-form>
      <template #footer>
        <el-button @click="editorVisible = false">取消</el-button>
        <el-button type="primary" :loading="editorSaving" @click="submitEditor">
          {{ editingId === null ? '创建' : '保存' }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="closeVisible" title="关闭迭代" width="560px" :close-on-click-modal="false">
      <p class="close-desc">
        迭代 <strong>{{ closeTarget?.name }}</strong> 共 {{ closeTasks.length }} 个任务，已完成
        {{ doneCount }} 个，未完成 {{ unfinished.length }} 个。
      </p>
      <div v-if="unfinished.length" class="close-panel">
        <p class="dl-hint">关闭前必须处理未完成任务：迁移到其他迭代，或退回待办（保持当前状态）。</p>
        <el-radio-group v-model="closeMode" class="close-modes">
          <el-radio value="migrate">迁移到其他迭代</el-radio>
          <el-radio value="backlog">退回待办（不迁移）</el-radio>
        </el-radio-group>
        <el-select
          v-if="closeMode === 'migrate'"
          v-model="migrateTo"
          placeholder="选择目标迭代"
          filterable
          style="width: 100%"
        >
          <el-option
            v-for="sprint in migrateOptions"
            :key="sprint.id"
            :label="sprint.name"
            :value="sprint.id"
          />
        </el-select>
        <ul class="unfinished-list">
          <li v-for="task in unfinished.slice(0, 8)" :key="task.id">
            <span class="t-code">{{ task.code || `TASK-${task.id}` }}</span>
            <span>{{ task.title }}</span>
          </li>
          <li v-if="unfinished.length > 8" class="ink-muted">
            另有 {{ unfinished.length - 8 }} 个未完成任务
          </li>
        </ul>
      </div>
      <p v-else class="dl-hint">所有任务已完成，关闭后迭代归档、不可再写入。</p>
      <template #footer>
        <el-button @click="closeVisible = false">取消</el-button>
        <el-button type="danger" :loading="closing" @click="submitClose">确认关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.date-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.date-grid :deep(.el-date-editor) {
  width: 100%;
}

.name-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.name-link {
  padding: 0;
  border: 0;
  background: none;
  color: var(--text-title);
  font-size: 13px;
  font-weight: 600;
  text-align: left;
  cursor: pointer;
}

.name-link:hover {
  color: var(--color-primary);
}

.progress-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.progress-cell__bar {
  margin: 0;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.close-desc {
  margin: 0 0 10px;
  color: var(--text-body);
  font-size: 13px;
}

.close-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg-table-head);
}

.close-modes {
  display: flex;
  gap: 16px;
}

.unfinished-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-body);
}

.unfinished-list li {
  display: flex;
  gap: 8px;
  align-items: center;
}
</style>
