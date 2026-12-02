<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import { listDictionaryUsers, type DictionaryUser } from '@/api/dictionaries'
import { listProjects, type ProjectRow } from '@/api/projects'
import { listReleases, searchRequirements } from '@/api/req'
import type { ReleaseRow, RequirementRow } from '@/api/types'
import {
  RETRO_STATUSES,
  RETRO_STATUS_TEXT,
  RETRO_TYPES,
  RETRO_TYPE_TEXT,
  INCIDENT_TRIGGER_REASONS,
  PHASE_TRIGGER_REASONS,
  RETRO_TRIGGER_REASON_TEXT,
  createRetrospective,
  getRetrospective,
  listRetrospectives,
  retroMessage,
  updateRetrospective,
  type RetroDetail,
  type RetroListQuery,
  type RetroRow,
  type RetroTriggerReason,
  type RetroType,
} from '@/api/retrospectives'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import RetroPill from '@/components/retro/RetroPill.vue'
import { useListQuery, type ListQuery } from '@/composables/useListQuery'
import { usePermission } from '@/composables/usePermission'
import { RETRO_SECTIONS } from '@/views/retro/retroFlow'
import { formatDateTime, formatNumber } from '@/utils/format'

/**
 * 项目复盘列表（R51，页面码 retrospectives / 功能码 retro:view）。
 *
 * 双栏：左侧卡片列表（筛选条件全部走 URL），右侧选中项预览；
 * 五段正文的编辑在详情页，列表只读，避免两处各写一套保存逻辑。
 */
const router = useRouter()
const { canAction, denyActionReason } = usePermission()

const canCreate = computed(() => canAction('retro.action.create'))
const createDenyTip = computed(() => denyActionReason('retro.action.create', '新建复盘'))

const TYPE_TABS: Array<{ value: string; label: string }> = [
  { value: '', label: '全部' },
  { value: 'PHASE', label: RETRO_TYPE_TEXT.PHASE },
  { value: 'INCIDENT', label: RETRO_TYPE_TEXT.INCIDENT },
]

const STATUS_OPTIONS = RETRO_STATUSES.map((value) => ({ value, label: RETRO_STATUS_TEXT[value] }))
const OVERDUE_OPTIONS = [
  { value: '', label: '不限' },
  { value: 'true', label: '只看有逾期措施的' },
  { value: 'false', label: '不含逾期措施' },
]

const DEFAULTS = { type: '', status: '', overdue: '', projectId: '' }

function toParams(query: ListQuery): RetroListQuery {
  const filters = query.filters
  return {
    page: query.page,
    size: query.size,
    type: filters.type || undefined,
    status: filters.status || undefined,
    projectId: filters.projectId || undefined,
    overdue: filters.overdue === 'true' ? true : filters.overdue === 'false' ? false : undefined,
  }
}

const list = useListQuery<RetroRow>(
  (query) => listRetrospectives(toParams(query)),
  DEFAULTS,
  { size: 10 },
)
const {
  rows,
  total,
  loading,
  error,
  filters,
  page,
  size,
  isEmpty,
  isFiltered,
  load,
  refresh,
  setPage,
  setFilter,
  setFilters,
  reset,
} = list

const activeFilterCount = computed(
  () =>
    ['type', 'status', 'overdue', 'projectId'].filter((key) => Boolean(filters.value[key])).length,
)

const listErrorTitle = computed(() =>
  error.value?.status === 404 ? '复盘服务尚未上线' : '复盘列表加载失败',
)
const listErrorHint = computed(() =>
  error.value?.status === 404
    ? '后端复盘接口还没就绪（404），页面已按空列表降级；接口上线后刷新即可看到数据。'
    : '',
)

/* ---------------- KPI ---------------- */

const kpi = reactive<{
  total: number | null
  active: number | null
  overdue: number | null
  overdueExact: boolean
  loading: boolean
}>({ total: null, active: null, overdue: null, overdueExact: true, loading: true })

async function loadKpi(): Promise<void> {
  kpi.loading = true
  const [all, active, overdue] = await Promise.allSettled([
    listRetrospectives({ page: 1, size: 1 }, { silentForbidden: true }),
    listRetrospectives({ page: 1, size: 1, status: 'IN_PROGRESS' }, { silentForbidden: true }),
    listRetrospectives({ page: 1, size: 100, overdue: true }, { silentForbidden: true }),
  ])
  kpi.total = all.status === 'fulfilled' ? all.value.total : null
  kpi.active = active.status === 'fulfilled' ? active.value.total : null
  if (overdue.status === 'fulfilled') {
    const statsKnown = overdue.value.items.some((row) => row.actionStats.total > 0)
    const fullyLoaded = overdue.value.items.length >= overdue.value.total
    const sum = overdue.value.items.reduce((acc, row) => acc + row.actionStats.overdue, 0)
    // 列表行可能不带 actionStats，或逾期复盘超过 100 条被截断：此时只能给「至少有这么多」的下界
    kpi.overdueExact = statsKnown && fullyLoaded
    kpi.overdue = statsKnown ? sum : Math.max(sum, overdue.value.items.length)
  } else {
    kpi.overdue = null
    kpi.overdueExact = true
  }
  kpi.loading = false
}

/** lowerBound=true 只用于「逾期措施」：列表不带统计时只能给下界 */
function kpiText(value: number | null, lowerBound = false): string {
  if (kpi.loading) return '…'
  if (value === null) return '—'
  return `${lowerBound && !kpi.overdueExact ? '≥ ' : ''}${formatNumber(value)}`
}

/* ---------------- 预览 ---------------- */

const selectedId = ref<number | null>(null)
const preview = ref<RetroDetail | null>(null)
const previewLoading = ref(false)
const previewError = ref<{ message: string; code: string; status: number } | null>(null)

async function selectRow(row: RetroRow): Promise<void> {
  selectedId.value = row.id
  await loadPreview(row.id)
}

async function loadPreview(id: number): Promise<void> {
  previewLoading.value = true
  previewError.value = null
  try {
    preview.value = await getRetrospective(id)
  } catch (caught) {
    preview.value = null
    const apiError = caught instanceof ApiError ? caught : null
    previewError.value = {
      message: retroMessage(caught),
      code: apiError?.code ?? 'UNKNOWN',
      status: apiError?.status ?? 0,
    }
  } finally {
    previewLoading.value = false
  }
}

function sectionText(key: (typeof RETRO_SECTIONS)[number]['key']): string {
  return (preview.value?.[key] ?? '').trim()
}

function openDetail(id?: number): void {
  const target = id ?? selectedId.value
  if (!target) return
  void router.push({ name: 'retrospective-detail', params: { id: target } })
}

/* ---------------- 新建 ---------------- */

const dialogOpen = ref(false)
const saving = ref(false)
const projects = ref<ProjectRow[]>([])
const releases = ref<ReleaseRow[]>([])
const users = ref<DictionaryUser[]>([])
const lookupsLoaded = ref(false)
const lookupsFailed = ref(false)
const requirementOptions = ref<RequirementRow[]>([])
const requirementLabels = reactive(new Map<number, string>())
const searchingRequirements = ref(false)

const form = reactive({
  type: 'PHASE' as RetroType,
  title: '',
  projectId: null as number | null,
  releaseId: null as number | null,
  triggerReason: 'BIG_RELEASE' as RetroTriggerReason,
  ownerUserId: null as number | null,
  requirementIds: [] as number[],
  incidentScope: '',
})

const triggerOptions = computed(() =>
  (form.type === 'PHASE' ? PHASE_TRIGGER_REASONS : INCIDENT_TRIGGER_REASONS).map((value) => ({
    value,
    label: RETRO_TRIGGER_REASON_TEXT[value],
  })),
)

const requirementSelectOptions = computed(() => {
  const map = new Map<number, string>()
  for (const row of requirementOptions.value) {
    map.set(row.id, `${row.code} · ${row.title}`)
  }
  for (const id of form.requirementIds) {
    if (!map.has(id)) map.set(id, requirementLabels.get(id) ?? `需求 #${id}`)
  }
  const options: Array<{ id: number; label: string }> = []
  for (const [id, label] of map) options.push({ id, label })
  return options
})

const releaseRequired = computed(() => form.type === 'PHASE')
const incidentScopeRequired = computed(() => form.type === 'INCIDENT')

watch(
  () => form.type,
  (type) => {
    const allowed = type === 'PHASE' ? PHASE_TRIGGER_REASONS : INCIDENT_TRIGGER_REASONS
    if (!allowed.includes(form.triggerReason)) form.triggerReason = allowed[0]
  },
)

async function ensureLookups(): Promise<void> {
  if (lookupsLoaded.value) return
  lookupsLoaded.value = true
  const [projectResult, releaseResult, userResult] = await Promise.allSettled([
    listProjects(),
    listReleases({ page: 1, size: 100 }),
    listDictionaryUsers(),
  ])
  projects.value = projectResult.status === 'fulfilled' ? projectResult.value ?? [] : []
  releases.value = releaseResult.status === 'fulfilled' ? releaseResult.value.items ?? [] : []
  users.value = userResult.status === 'fulfilled' ? userResult.value ?? [] : []
  // 项目/版本/人员是可选辅助：取不到时不阻断创建，只把对应下拉降级成空并给一句提示
  lookupsFailed.value =
    projectResult.status !== 'fulfilled' &&
    releaseResult.status !== 'fulfilled' &&
    userResult.status !== 'fulfilled'
}

function openCreate(): void {
  if (!canCreate.value) {
    ElMessage.warning(createDenyTip.value)
    return
  }
  form.type = 'PHASE'
  form.title = ''
  form.projectId = null
  form.releaseId = null
  form.triggerReason = 'BIG_RELEASE'
  form.ownerUserId = null
  form.requirementIds = []
  form.incidentScope = ''
  requirementOptions.value = []
  requirementLabels.clear()
  dialogOpen.value = true
  void ensureLookups()
}

async function searchRequirementOptions(keyword: string): Promise<void> {
  const query = keyword.trim()
  if (!query) return
  searchingRequirements.value = true
  try {
    requirementOptions.value = (await searchRequirements(query)) ?? []
    for (const row of requirementOptions.value) requirementLabels.set(row.id, row.title)
  } catch {
    requirementOptions.value = []
  } finally {
    searchingRequirements.value = false
  }
}

function releaseLabel(row: ReleaseRow): string {
  return row.code ? `${row.code} · ${row.name}` : row.name
}

function projectLabel(row: ProjectRow): string {
  return `${row.code} · ${row.name}`
}

async function submit(): Promise<void> {
  const title = form.title.trim()
  if (!title) {
    ElMessage.warning('复盘标题必填')
    return
  }
  if (releaseRequired.value && !form.releaseId) {
    ElMessage.warning('阶段复盘必须选择关联版本（PHASE 的触发依据来自版本）')
    return
  }
  if (incidentScopeRequired.value && !form.incidentScope.trim()) {
    ElMessage.warning('故障复盘必须填写影响范围')
    return
  }
  saving.value = true
  try {
    const created = await createRetrospective({
      type: form.type,
      title,
      projectId: form.projectId,
      releaseId: form.releaseId,
      triggerReason: form.triggerReason,
      ownerUserId: form.ownerUserId,
      requirementIds: form.requirementIds.length ? [...form.requirementIds] : undefined,
    })
    // 契约 §4 的 POST 不含 incidentScope，但它是 INCIDENT 的必填正文段：
    // 创建后立刻补一次 PUT，失败不回滚创建（详情页仍可补填），只提示。
    let scopeSaved = true
    if (form.type === 'INCIDENT' && form.incidentScope.trim() && created.id) {
      try {
        await updateRetrospective(created.id, { incidentScope: form.incidentScope.trim() })
      } catch (caught) {
        scopeSaved = false
        ElMessage.warning(`复盘已创建，但影响范围没保存成功：${retroMessage(caught)}`)
      }
    }
    if (scopeSaved) ElMessage.success(`复盘 ${created.code || `#${created.id}`} 已创建`)
    dialogOpen.value = false
    await Promise.all([refresh(), loadKpi()])
    if (created.id) openDetail(created.id)
  } catch (caught) {
    ElMessage.error(retroMessage(caught))
  } finally {
    saving.value = false
  }
}

function refreshAll(): void {
  void Promise.all([refresh(), loadKpi()])
}

onMounted(() => {
  void loadKpi()
})

</script>

<template>
  <div class="retro">
    <header class="page-head">
      <div class="page-head__left">
        <h1 class="t-page-title">项目复盘</h1>
        <span class="count-badge">{{ total }}</span>
      </div>
      <div class="page-head__actions">
        <el-button @click="refreshAll">刷新</el-button>
        <el-button
          type="primary"
          :disabled="!canCreate"
          :title="canCreate ? '新建阶段复盘或故障复盘' : createDenyTip"
          @click="openCreate"
        >
          新建复盘
        </el-button>
      </div>
    </header>

    <section class="retro__kpi" aria-label="复盘统计">
      <article class="kpi-card">
        <span class="kpi-card__label">复盘单总数</span>
        <strong class="kpi-card__value" :class="{ 'is-muted': kpi.total === null }">
          {{ kpiText(kpi.total) }}
        </strong>
        <span class="kpi-card__hint">当前租户内可见的复盘单</span>
      </article>
      <article class="kpi-card">
        <span class="kpi-card__label">进行中</span>
        <strong class="kpi-card__value" :class="{ 'is-muted': kpi.active === null }">
          {{ kpiText(kpi.active) }}
        </strong>
        <span class="kpi-card__hint">状态为进行中；待评审需先关闭未完成措施</span>
      </article>
      <article class="kpi-card">
        <span class="kpi-card__label">逾期措施</span>
        <strong class="kpi-card__value" :class="{ 'is-muted': kpi.overdue === null }">
          {{ kpiText(kpi.overdue, true) }}
        </strong>
        <span class="kpi-card__hint">
          {{ kpi.overdueExact ? '未完成且已过截止日的改进措施' : '列表未返回措施统计，只能给出下界' }}
        </span>
      </article>
    </section>

    <div class="retro__body">
      <section class="surface retro__list">
        <div class="retro__type-tabs" role="tablist" aria-label="复盘类型">
          <button
            v-for="tab in TYPE_TABS"
            :key="tab.value || 'all'"
            type="button"
            role="tab"
            class="retro__type-tab"
            :class="{ 'retro__type-tab--active': (filters.type || '') === tab.value }"
            :aria-selected="(filters.type || '') === tab.value"
            @click="setFilter('type', tab.value)"
          >
            {{ tab.label }}
          </button>
        </div>

        <div class="filter-bar">
          <el-popover placement="bottom-start" :width="300" trigger="click">
            <template #reference>
              <el-button :type="activeFilterCount ? 'primary' : 'default'" plain>
                筛选<span v-if="activeFilterCount" class="count-badge">{{ activeFilterCount }}</span>
              </el-button>
            </template>
            <div class="retro__filters">
              <label class="retro__field">
                <span>类型</span>
                <el-select
                  :model-value="filters.type"
                  placeholder="全部类型"
                  style="width: 100%"
                  @update:model-value="setFilter('type', $event)"
                >
                  <el-option
                    v-for="option in RETRO_TYPES"
                    :key="option"
                    :label="RETRO_TYPE_TEXT[option]"
                    :value="option"
                  />
                </el-select>
              </label>
              <label class="retro__field">
                <span>状态</span>
                <el-select
                  :model-value="filters.status"
                  placeholder="全部状态"
                  style="width: 100%"
                  @update:model-value="setFilter('status', $event)"
                >
                  <el-option
                    v-for="option in STATUS_OPTIONS"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
              </label>
              <label class="retro__field">
                <span>是否逾期</span>
                <el-select
                  :model-value="filters.overdue"
                  placeholder="不限"
                  style="width: 100%"
                  @update:model-value="setFilter('overdue', $event)"
                >
                  <el-option
                    v-for="option in OVERDUE_OPTIONS"
                    :key="option.value || 'any'"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
              </label>
              <label class="retro__field">
                <span>项目</span>
                <el-select
                  :model-value="filters.projectId"
                  placeholder="全部项目"
                  clearable
                  style="width: 100%"
                  @update:model-value="setFilter('projectId', $event)"
                >
                  <el-option
                    v-for="project in projects"
                    :key="project.id"
                    :label="projectLabel(project)"
                    :value="String(project.id)"
                  />
                </el-select>
              </label>
              <div class="retro__filters-foot">
                <el-button link type="primary" @click="setFilters(DEFAULTS)">清空筛选</el-button>
              </div>
            </div>
          </el-popover>
          <span class="filter-bar__spacer" />
          <span v-if="isFiltered" class="retro__filtered">筛选后 {{ total }} 条</span>
        </div>

        <div class="scroll-y retro__cards" aria-live="polite">
          <div v-if="loading && rows.length === 0" class="retro__skeleton" aria-hidden="true">
            <div v-for="index in 6" :key="index" class="skeleton skeleton__row" />
          </div>

          <ErrorState
            v-else-if="error"
            :title="listErrorTitle"
            :message="listErrorHint || error.message"
            :code="error.code"
            :status="error.status"
            @retry="load()"
          />

          <EmptyState
            v-else-if="isEmpty"
            :variant="isFiltered ? 'filtered' : 'empty'"
            :title="isFiltered ? '当前筛选没有复盘单' : '还没有复盘单'"
            :description="
              isFiltered
                ? '清空筛选，或换个类型/状态再看。'
                : '阶段复盘在版本发布后写，故障复盘在回滚或 P0/P1 缺陷后写；两者都会沉淀改进措施。'
            "
            icon="inbox"
          >
            <template #action>
              <el-button v-if="isFiltered" type="primary" @click="reset()">清空筛选</el-button>
              <el-button
                v-else
                type="primary"
                :disabled="!canCreate"
                :title="canCreate ? '' : createDenyTip"
                @click="openCreate"
              >
                新建复盘
              </el-button>
            </template>
          </EmptyState>

          <ul v-else class="retro-cards">
            <li v-for="row in rows" :key="row.id">
              <button
                type="button"
                class="retro-card"
                :class="{ 'retro-card--active': selectedId === row.id }"
                @click="selectRow(row)"
              >
                <span class="retro-card__top">
                  <span class="retro-card__code">{{ row.code }}</span>
                  <RetroPill kind="type" :value="row.type" size="sm" />
                  <RetroPill kind="status" :value="row.status" size="sm" />
                  <RetroPill v-if="row.actionStats.overdue > 0" kind="overdue" size="sm" />
                </span>
                <span class="retro-card__title" :title="row.title">{{ row.title }}</span>
                <span class="retro-card__meta">
                  <span v-if="row.projectName">{{ row.projectName }}</span>
                  <span v-if="row.releaseName" class="retro-card__tag">{{ row.releaseName }}</span>
                  <span v-if="row.ownerName">{{ row.ownerName }}</span>
                  <span class="retro-card__time">{{ formatDateTime(row.updatedAt) }}</span>
                </span>
                <span class="retro-card__foot">
                  措施 {{ row.actionStats.total }} · 未完成 {{ row.actionStats.open }} · 逾期
                  {{ row.actionStats.overdue }}
                </span>
              </button>
            </li>
          </ul>
        </div>

        <div v-if="total > size" class="retro__pager">
          <el-pagination
            layout="prev, pager, next"
            :total="total"
            :page-size="size"
            :current-page="page"
            small
            background
            @current-change="setPage"
          />
        </div>
      </section>

      <section class="surface retro__preview" aria-label="复盘详情预览">
        <div v-if="!selectedId" class="retro__placeholder">
          <EmptyState
            title="从左侧选择一条复盘"
            description="选中后在这里预览五段正文摘要与措施统计；完整编辑与状态流转在详情页。"
            icon="search"
            compact
          />
        </div>

        <div v-else-if="previewLoading && !preview" class="retro__detail-skeleton" aria-hidden="true">
          <div v-for="index in 8" :key="index" class="skeleton skeleton__row" />
        </div>

        <ErrorState
          v-else-if="previewError"
          title="复盘详情加载失败"
          :message="previewError.message"
          :code="previewError.code"
          :status="previewError.status"
          @retry="loadPreview(selectedId as number)"
        />

        <article v-else-if="preview" class="retro__preview-body">
          <header class="retro__preview-head">
            <div class="retro__preview-titleline">
              <span class="t-code">{{ preview.code }}</span>
              <RetroPill kind="type" :value="preview.type" />
              <RetroPill kind="status" :value="preview.status" />
              <RetroPill v-if="preview.actionStats.overdue > 0" kind="overdue">
                {{ preview.actionStats.overdue }} 条措施逾期
              </RetroPill>
            </div>
            <h2 class="retro__preview-title">{{ preview.title }}</h2>
          </header>

          <dl class="retro__facts">
            <div>
              <dt>触发原因</dt>
              <dd><RetroPill kind="trigger" :value="preview.triggerReason" size="sm" /></dd>
            </div>
            <div>
              <dt>项目</dt>
              <dd>{{ preview.projectName ?? '未关联' }}</dd>
            </div>
            <div>
              <dt>版本</dt>
              <dd>{{ preview.releaseName ?? (preview.releaseId ? `#${preview.releaseId}` : '未关联') }}</dd>
            </div>
            <div>
              <dt>负责人</dt>
              <dd>{{ preview.ownerName ?? (preview.ownerUserId ? `#${preview.ownerUserId}` : '未指定') }}</dd>
            </div>
            <div>
              <dt>创建</dt>
              <dd>{{ formatDateTime(preview.createdAt) }}</dd>
            </div>
            <div>
              <dt>更新</dt>
              <dd>{{ formatDateTime(preview.updatedAt) }}</dd>
            </div>
          </dl>

          <div class="retro__stats-line">
            <span>改进措施 <strong>{{ preview.actionStats.total }}</strong></span>
            <span>未完成 <strong>{{ preview.actionStats.open }}</strong></span>
            <span>已完成 <strong>{{ preview.actionStats.done }}</strong></span>
            <span>已逾期 <strong class="is-danger">{{ preview.actionStats.overdue }}</strong></span>
            <span>关联需求 <strong>{{ preview.requirements.length }}</strong></span>
          </div>

          <div class="retro__sections">
            <section v-for="section in RETRO_SECTIONS" :key="section.key" class="retro__section">
              <h3 class="retro__section-title">{{ section.label }}</h3>
              <p v-if="sectionText(section.key)" class="retro__section-text">
                {{ sectionText(section.key) }}
              </p>
              <p v-else class="retro__section-empty">未填写</p>
            </section>
          </div>

          <footer class="retro__preview-foot">
            <span class="retro__preview-hint">
              措施与正文在详情页编辑；关闭前必须把措施改成已完成/已验证/已取消。
            </span>
            <el-button type="primary" plain @click="openDetail()">打开完整详情 →</el-button>
          </footer>
        </article>
      </section>
    </div>

    <el-dialog v-model="dialogOpen" title="新建复盘" width="640px">
      <el-form label-width="96px">
        <el-form-item label="复盘类型" required>
          <el-radio-group v-model="form.type">
            <el-radio-button value="PHASE">阶段复盘</el-radio-button>
            <el-radio-button value="INCIDENT">故障复盘</el-radio-button>
          </el-radio-group>
          <p class="retro__field-hint">
            阶段复盘对应一次版本发布；故障复盘对应回滚或 P0/P1 缺陷，提交评审前须上传事故报告。
          </p>
        </el-form-item>
        <el-form-item label="标题" required>
          <el-input v-model="form.title" maxlength="200" placeholder="例如：DEMO-REL-1 发布复盘" show-word-limit />
        </el-form-item>
        <el-form-item label="触发原因" required>
          <el-select v-model="form.triggerReason" style="width: 100%">
            <el-option
              v-for="option in triggerOptions"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <p class="retro__field-hint">
            阶段复盘只能选「大版本发布 / 手动发起」；故障复盘只能选「回滚 / P0 / P1 / 手动」，否则服务端拒绝（RETRO_TRIGGER_NOT_MET）。
          </p>
        </el-form-item>
        <el-form-item label="关联版本" :required="releaseRequired">
          <el-select
            v-model="form.releaseId"
            clearable
            filterable
            :placeholder="releaseRequired ? '阶段复盘必选版本' : '可选'"
            style="width: 100%"
          >
            <el-option
              v-for="release in releases"
              :key="release.id"
              :label="releaseLabel(release)"
              :value="release.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="关联项目">
          <el-select v-model="form.projectId" clearable filterable placeholder="可选" style="width: 100%">
            <el-option
              v-for="project in projects"
              :key="project.id"
              :label="projectLabel(project)"
              :value="project.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="负责人">
          <el-select v-model="form.ownerUserId" clearable filterable placeholder="默认由创建人负责" style="width: 100%">
            <el-option
              v-for="user in users"
              :key="user.id"
              :label="`${user.name}（${user.username}）`"
              :value="user.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="关联需求">
          <el-select
            v-model="form.requirementIds"
            multiple
            filterable
            remote
            reserve-keyword
            :remote-method="searchRequirementOptions"
            :loading="searchingRequirements"
            placeholder="输入编号或标题搜索"
            style="width: 100%"
          >
            <el-option
              v-for="option in requirementSelectOptions"
              :key="option.id"
              :label="option.label"
              :value="option.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="incidentScopeRequired" label="影响范围" required>
          <el-input
            v-model="form.incidentScope"
            type="textarea"
            :rows="3"
            maxlength="1000"
            placeholder="受影响的版本、用户/租户、业务与时间窗口"
          />
          <p class="retro__field-hint">创建后仍可在详情页「故障影响范围」里补充。</p>
        </el-form-item>
        <el-form-item v-if="lookupsFailed" label=" ">
          <span class="retro__field-hint">
            项目/版本/人员字典暂不可用，这几项可以先留空；复盘本身仍可创建。
          </span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.retro {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.retro__kpi {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.kpi-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px 14px;
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
}
.kpi-card__label {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.kpi-card__value {
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
  color: var(--text-title);
  font-variant-numeric: tabular-nums;
}
.kpi-card__value.is-muted {
  color: var(--text-weak);
}
.kpi-card__hint {
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 1.5;
}
.retro__body {
  display: grid;
  grid-template-columns: 380px minmax(0, 1fr);
  gap: 12px;
  align-items: stretch;
  min-height: 520px;
}
.retro__list {
  display: flex;
  flex-direction: column;
  min-height: 520px;
  overflow: hidden;
}
.retro__type-tabs {
  display: flex;
  gap: 2px;
  padding: 8px 12px 0;
  border-bottom: 1px solid var(--divider);
}
.retro__type-tab {
  height: 32px;
  padding: 0 10px;
  border: 0;
  background: none;
  font-size: 13px;
  color: var(--text-body);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  transition: color var(--t-color) var(--ease), border-color var(--t-color) var(--ease);
}
.retro__type-tab:hover {
  color: var(--color-primary);
}
.retro__type-tab--active {
  color: var(--color-primary);
  border-bottom-color: var(--color-primary);
  font-weight: 500;
}
.retro__type-tab:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: -2px;
}
.filter-bar {
  padding: 8px 12px;
}
.retro__filters {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.retro__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.retro__filters-foot {
  display: flex;
  justify-content: flex-end;
  border-top: 1px solid var(--divider);
  padding-top: 8px;
}
.retro__filtered {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.retro__cards {
  flex: 1;
  min-height: 0;
  padding: 4px 8px 8px;
}
.retro__skeleton,
.retro__detail-skeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px;
}
.retro-cards {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.retro-card {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg-card);
  text-align: left;
  cursor: pointer;
  transition: border-color var(--t-color) var(--ease), background var(--t-color) var(--ease);
}
.retro-card:hover {
  border-color: var(--border-strong);
  background: var(--bg-hover);
}
.retro-card:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 1px;
}
.retro-card--active {
  border-color: var(--color-primary);
  background: var(--bg-selected);
  box-shadow: inset 2px 0 0 var(--color-primary);
}
.retro-card__top,
.retro-card__meta {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.retro-card__code {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 500;
  color: var(--text-body);
}
.retro-card__title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-title);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.retro-card__meta {
  font-size: 12px;
  color: var(--text-muted-aa);
  flex-wrap: wrap;
}
.retro-card__tag {
  padding: 0 6px;
  border: 1px solid var(--border);
  border-radius: var(--r-cell);
  color: var(--text-body);
  line-height: 18px;
}
.retro-card__time {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}
.retro-card__foot {
  font-size: 12px;
  color: var(--text-muted-aa);
  font-variant-numeric: tabular-nums;
}
.retro__pager {
  display: flex;
  justify-content: center;
  padding: 8px;
  border-top: 1px solid var(--divider);
}
.retro__preview {
  min-height: 520px;
  padding: 16px;
  overflow: auto;
}
.retro__placeholder {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100%;
  min-height: 420px;
}
.retro__preview-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.retro__preview-head {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--divider);
}
.retro__preview-titleline {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.retro__preview-title {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
  color: var(--text-title);
  line-height: 1.4;
}
.retro__facts {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px 16px;
  margin: 0;
}
.retro__facts dt {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.retro__facts dd {
  margin: 2px 0 0;
  font-size: 13px;
  color: var(--text-body);
}
.retro__stats-line {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  padding: 10px 12px;
  background: var(--color-info-bg);
  border-radius: var(--r-ctl);
  font-size: 12px;
  color: var(--text-body);
}
.retro__stats-line strong {
  font-variant-numeric: tabular-nums;
  color: var(--text-title);
}
.retro__stats-line .is-danger {
  color: var(--color-danger);
}
.retro__sections {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.retro__section {
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
}
.retro__section:first-child {
  grid-column: 1 / -1;
}
.retro__section-title {
  margin: 0 0 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted-aa);
}
.retro__section-text {
  margin: 0;
  font-size: 13px;
  color: var(--text-body);
  line-height: 1.7;
  white-space: pre-wrap;
  display: -webkit-box;
  -webkit-line-clamp: 6;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.retro__section-empty {
  margin: 0;
  font-size: 13px;
  color: var(--text-weak);
}
.retro__preview-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--divider);
}
.retro__preview-hint {
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 1.6;
}
.retro__field-hint {
  margin: 4px 0 0;
  width: 100%;
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 1.6;
}
@media (max-width: 1200px) {
  .retro__body {
    grid-template-columns: minmax(0, 1fr);
  }
  .retro__kpi {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
