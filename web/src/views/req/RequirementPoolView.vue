<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { actOnRequirement, exportRequirementsCsv, getRequirement, listRequirements, tagsOf } from '@/api/req'
import type { RequirementListQuery } from '@/api/req'
import {
  createPoolView,
  definitionFromFilters,
  flattenViewFilters,
  getPoolView,
  isPoolViewProbeUnavailable,
  listPoolViews,
  normalizeViewDefinition,
  normalizeViewFilters,
  poolViewErrorMessage,
  removePoolView,
  setDefaultPoolView,
  updatePoolView,
  viewDefinitionSummary,
  type PoolView,
  type PoolViewFilters,
  type PoolViewScope,
} from '@/api/poolViews'
import {
  effectiveFields,
  type CustomFieldDef,
  type CustomFieldValue,
  type CustomFieldValueMap,
} from '@/api/customFields'
import type { PageResponse, RequirementDetail, RequirementRow } from '@/api/types'
import { ApiError } from '@/api/client'
import { useListQuery } from '@/composables/useListQuery'
import type { ListQuery } from '@/composables/useListQuery'
import { usePermission } from '@/composables/usePermission'
import { useAuthStore } from '@/stores/auth'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import PriorityDot from '@/components/PriorityDot.vue'
import ScopeChip from '@/components/ScopeChip.vue'
import StatusPill from '@/components/StatusPill.vue'
import TagChips from '@/components/TagChips.vue'
import SaveViewDialog from './SaveViewDialog.vue'
import { useDictStore } from '@/stores/dict'
import { formatDate, formatDays } from '@/utils/format'
import {
  ACTION_IMPACT,
  PRIORITIES,
  childInfo,
  metaOf,
  messageOf,
  normalizeRequirementDetail,
  requirementPath,
  typeLabel,
  usePlatformDict,
} from './platform'

/**
 * P1 需求池（AC-3/AC-5/AC-20）：
 * 左 320 类型 tab + 卡片列表，右详情；聚合/平铺、搜索、筛选、CSV 导出；
 * 筛选与分页写进 URL（useListQuery），刷新与分享都可复现。
 */

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const dict = useDictStore()
const { can, canAny, canAction } = usePermission()
const platform = usePlatformDict()
const { domains, vendors, users, ensure: ensureDict, domainName, vendorName, userName } = platform

const STATUS_TABS = [
  { value: '', key: 'all', label: '全部' },
  { value: 'PENDING_REVIEW', key: 'review', label: '待评审' },
  { value: 'POOLED', key: 'pooled', label: '已入池' },
  { value: 'CLOSED', key: 'closed', label: '已关闭' },
] as const

const TYPE_TABS = [
  { value: '', label: '全部' },
  { value: 'BUS', label: '业务需求' },
  { value: 'PDR', label: '产品需求' },
  { value: 'RD', label: '研发需求' },
] as const

const TYPE_OPTIONS = TYPE_TABS.filter((tab) => tab.value !== '')

/** 状态多选：顺序与词典一致；标签走 stores/dict，避免页面出现第二份中文表 */
const STATUS_CODES = [
  'SUBMITTED',
  'APPROVING',
  'PENDING_REVIEW',
  'POOLED',
  'PENDING_ANALYSIS',
  'SCHEDULED',
  'IN_DEV',
  'DELIVERED',
  'ACCEPTED_CLOSED',
  'TODO',
  'PENDING_TEST',
  'TEST_PASSED',
  'MERGED',
  'DONE',
  'CLOSED',
  'CANCELLED',
] as const

const STATUS_OPTIONS = computed(() =>
  STATUS_CODES.map((code) => ({ value: code as string, label: dict.label('requirement', code) })),
)

function numberOrUndefined(value?: string): number | undefined {
  if (!value) return undefined
  const numeric = Number(value)
  return Number.isFinite(numeric) ? numeric : undefined
}

/**
 * R54：基础筛选与后端参数名**逐字一致**（type/keyword/status/priority/ownerId/domainId/vendorId/
 * parentId/releaseId/projectId/productId/moduleId/sprintId/dateFrom/dateTo/overdue/cf_<code>）。
 * 多值在 URL 里是逗号串（status=POOLED,SCHEDULED），后端按 IN 解析；空串一律不发。
 * 运算符后缀（__in/__ne/__isnull）与自定义字段原样透传，由后端 PoolQueryParser 统一解析。
 */
function baseFilters(): RequirementListQuery {
  const query: RequirementListQuery = {
    type: filters.value.type || undefined,
    keyword: filters.value.keyword || filters.value.q || undefined,
    status: filters.value.status || undefined,
    priority: filters.value.priority || undefined,
    // 多选键按逗号串原样透传（后端 IN 解析）；numberOrUndefined 会把 "5,6" 变成 undefined 丢掉筛选
    ownerId: filters.value.ownerId || undefined,
    domainId: filters.value.domainId || undefined,
    vendorId: filters.value.vendorId || undefined,
    parentId: numberOrUndefined(filters.value.parentId),
    releaseId: numberOrUndefined(filters.value.releaseId),
    projectId: filters.value.projectId || undefined,
    productId: numberOrUndefined(filters.value.productId),
    moduleId: numberOrUndefined(filters.value.moduleId),
    sprintId: numberOrUndefined(filters.value.sprintId),
    dateFrom: filters.value.dateFrom || undefined,
    dateTo: filters.value.dateTo || undefined,
    overdue: filters.value.overdue === 'true' ? true : undefined,
    viewId: numberOrUndefined(filters.value.viewId),
  }
  for (const [key, value] of Object.entries(filters.value)) {
    if (!value) continue
    if (key.startsWith('cf_') || key.includes('__')) query[key] = value
  }
  return query
}

function buildParams(query: ListQuery): RequirementListQuery {
  return {
    ...baseFilters(),
    view: query.filters.view === 'agg' ? 'agg' : 'flat',
    page: query.page,
    size: query.size,
  }
}

function fetchPage(query: ListQuery): Promise<PageResponse<RequirementRow>> {
  return listRequirements(buildParams(query))
}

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
  load,
  setPage,
  setFilter,
  setFilters,
  reset,
} = useListQuery<RequirementRow>(
  fetchPage,
  {
    type: '',
    status: '',
    keyword: '',
    q: '',
    priority: '',
    ownerId: '',
    domainId: '',
    vendorId: '',
    dateFrom: '',
    dateTo: '',
    overdue: '',
    viewId: '',
    view: 'flat',
    summary: '',
  },
  { size: 20 },
)

const initialKeyword =
  typeof route.query.keyword === 'string'
    ? route.query.keyword
    : typeof route.query.q === 'string'
      ? route.query.q
      : ''
const searchText = ref(initialKeyword)
watch(
  () => [filters.value.keyword, filters.value.q],
  () => {
    searchText.value = filters.value.keyword || filters.value.q || ''
  },
)

const viewMode = computed(() => (filters.value.view === 'agg' ? 'agg' : 'flat'))
const summaryMode = computed(() => filters.value.summary === '1')
const summaryToggle = computed<boolean>({
  get: () => summaryMode.value,
  set: (value) => setFilter('summary', value ? '1' : ''),
})

/* ---------------- 多值筛选（R54） ---------------- */

/** URL 里多值是逗号串；空串表示该键不筛选 */
function csvValues(raw?: string): string[] {
  return (raw ?? '')
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean)
}

function joinCsv(value: unknown): string {
  const list = Array.isArray(value) ? value.map(String) : []
  return list
    .map((item) => item.trim())
    .filter(Boolean)
    .join(',')
}

/**
 * 显式改筛选 = 离开已应用视图：同时清掉 viewId，避免「清空某个键后被视图定义复活」。
 * 只改展示态（view/summary）不算偏离，走 setFilter 保留 viewId。
 */
async function updateFilter(key: string, value: string | number | undefined | null): Promise<void> {
  const next = value === undefined || value === null ? '' : String(value)
  if ((filters.value[key] ?? '') === next) return
  const patch: Record<string, string> = { [key]: next }
  if (filters.value.viewId) patch.viewId = ''
  await setFilters(patch)
}

/** 状态/类型 chip 与 tab 的多选切换：再点一次移出 */
function toggleCsv(key: 'status' | 'type', value: string): void {
  if (!value) {
    void updateFilter(key, '')
    return
  }
  const current = csvValues(filters.value[key])
  const next = current.includes(value) ? current.filter((item) => item !== value) : [...current, value]
  void updateFilter(key, next.join(','))
}

function multiActive(key: 'status' | 'type', value: string): boolean {
  if (!value) return !filters.value[key]
  return csvValues(filters.value[key]).includes(value)
}

function onStatusFilter(value: unknown): void {
  void updateFilter('status', joinCsv(value))
}

function onTypeFilter(value: unknown): void {
  void updateFilter('type', joinCsv(value))
}

function onOwner(value: unknown): void {
  void updateFilter('ownerId', joinCsv(value))
}

function onPriority(value: unknown): void {
  void updateFilter('priority', joinCsv(value))
}

function onDateFrom(value: unknown): void {
  void updateFilter('dateFrom', typeof value === 'string' ? value : '')
}

function onDateTo(value: unknown): void {
  void updateFilter('dateTo', typeof value === 'string' ? value : '')
}

const overdueOnly = computed<boolean>({
  get: () => filters.value.overdue === 'true',
  set: (value) => void updateFilter('overdue', value ? 'true' : ''),
})

const activeFilterCount = computed(() => {
  const raw: Record<string, string> = { ...filters.value }
  if (raw.q && !raw.keyword) raw.keyword = raw.q
  return Object.keys(normalizeViewFilters(raw)).length + (summaryMode.value ? 1 : 0)
})

/* ---------------- 自定义字段（R50） ---------------- */

/** 只读探测：没有权限/接口未上线时整块入口隐藏，不影响列表主流程 */
const customFields = ref<CustomFieldDef[]>([])
const visibleFieldCodes = ref<string[]>([])
const cfFieldCode = ref('')
const cfOperator = ref<CfOperator>('eq')
const cfValue = ref('')

type CfOperator = 'eq' | 'ne' | 'gt' | 'lt' | 'contains' | 'in'

interface CfOperatorOption {
  value: CfOperator
  label: string
  /** 契约未定义：选了会拼出后端不认识的参数（400），入口保留但禁用 */
  unsupported?: boolean
  /** __gte / __lte 只对 NUMBER / DATE 生效（CustomFieldRules.requireRangeType） */
  rangeOnly?: boolean
}

const CF_OPERATORS: CfOperatorOption[] = [
  { value: 'eq', label: '等于' },
  { value: 'in', label: '属于' },
  { value: 'gt', label: '大于（≥）', rangeOnly: true },
  { value: 'lt', label: '小于（≤）', rangeOnly: true },
  { value: 'ne', label: '不等于（待后端扩展）', unsupported: true },
  { value: 'contains', label: '包含（待后端扩展）', unsupported: true },
]

const cfRangeable = computed(
  () => cfSelected.value?.valueType === 'NUMBER' || cfSelected.value?.valueType === 'DATE',
)

function cfOperatorDisabled(option: CfOperatorOption): boolean {
  return option.unsupported === true || (option.rangeOnly === true && !cfRangeable.value)
}

const cfSelected = computed(() => customFields.value.find((field) => field.code === cfFieldCode.value) ?? null)
const cfSelectable = computed(
  () => cfSelected.value?.valueType === 'SELECT' || cfSelected.value?.valueType === 'MULTI_SELECT',
)
const cfOptionList = computed(() => cfSelected.value?.options ?? [])
const visibleFields = computed(() =>
  customFields.value.filter((field) => visibleFieldCodes.value.includes(field.code)),
)

/** 契约只定义 =/__in/__gte/__lte；「不等于」「包含」无对应参数，前者用 __ne、后者退化为 =（已在报告里标注） */
function cfKey(operator: CfOperator, code: string): string {
  if (operator === 'in') return `cf_${code}__in`
  if (operator === 'gt') return `cf_${code}__gte`
  if (operator === 'lt') return `cf_${code}__lte`
  if (operator === 'ne') return `cf_${code}__ne`
  return `cf_${code}`
}

function cfOperatorLabel(key: string): string {
  if (key.endsWith('__in')) return '属于'
  if (key.endsWith('__gte')) return '大于'
  if (key.endsWith('__lte')) return '小于'
  if (key.endsWith('__ne')) return '不等于'
  return '等于'
}

function cfFieldName(key: string): string {
  const code = key.replace(/^cf_/, '').replace(/__(in|gte|lte|ne)$/, '')
  return customFields.value.find((field) => field.code === code)?.name ?? code
}

const activeCustomFilters = computed(() =>
  Object.entries(filters.value)
    .filter(([key, value]) => key.startsWith('cf_') && value)
    .map(([key, value]) => ({ key, label: cfFieldName(key), operator: cfOperatorLabel(key), value })),
)

function onCfField(value: unknown): void {
  cfFieldCode.value = value === null || value === undefined ? '' : String(value)
  cfValue.value = ''
  // 换字段后原操作符可能失效（范围操作只对 NUMBER/DATE），回落到「等于」
  const current = CF_OPERATORS.find((item) => item.value === cfOperator.value)
  if (current && cfOperatorDisabled(current)) cfOperator.value = 'eq'
}

function onCfOperator(value: unknown): void {
  cfOperator.value = (value === null || value === undefined ? 'eq' : String(value)) as CfOperator
}

function onCfValue(value: unknown): void {
  if (value === null || value === undefined) {
    cfValue.value = ''
    return
  }
  cfValue.value = Array.isArray(value) ? value.map(String).join(',') : String(value)
}

function onVisibleFieldsChange(value: unknown): void {
  visibleFieldCodes.value = Array.isArray(value) ? value.map(String) : []
}

function applyCustomFilter(): void {
  const field = cfSelected.value
  if (!field) {
    ElMessage.warning('先选择自定义字段')
    return
  }
  const operator = CF_OPERATORS.find((item) => item.value === cfOperator.value)
  if (!operator || cfOperatorDisabled(operator)) {
    ElMessage.warning('该操作符暂不可用：契约只支持 等于 / 属于 / 大于 / 小于')
    return
  }
  const value = cfValue.value.trim()
  if (!value) {
    ElMessage.warning('先填写筛选值')
    return
  }
  void setFilter(cfKey(cfOperator.value, field.code), value)
  cfValue.value = ''
}

function clearCustomFilter(key: string): void {
  void setFilter(key, '')
}

async function loadCustomFields(): Promise<void> {
  try {
    customFields.value = (await effectiveFields('REQUIREMENT')) ?? []
  } catch {
    // 可选探测：拿不到就当作没有自定义字段（不弹错、不阻断列表）
    customFields.value = []
  }
}

function customFieldValue(row: RequirementRow, code: string): CustomFieldValue | undefined {
  return (row as RequirementRow & { customFields?: CustomFieldValueMap }).customFields?.[code]
}

function customFieldText(row: RequirementRow, field: CustomFieldDef): string {
  const value = customFieldValue(row, field.code)
  if (value === null || value === undefined || value === '') return '—'
  if (Array.isArray(value)) return value.length ? value.join(' / ') : '—'
  return String(value)
}

const scopeChip = computed(() => {
  const scope = auth.scope
  if (!scope) return ''
  if (scope.label) return scope.label
  if (scope.type === 'VENDOR') return `范围：${vendorName(scope.vendorId)}`
  if (scope.type === 'DOMAIN' && scope.domainIds?.length) return `范围：${scope.domainIds.length} 个域`
  return ''
})

/**
 * 写入口准入（r25 AC-1）：没有 req:report:bus / req:report:dev 时入口仍然渲染，
 * 但 `disabled` + `title` 说明原因；真正的闸门是路由守卫与服务端 403。
 * 两条新建需求的路由字面量分别留在 goCreate / goCreateFromEmpty 内（a6 计数 === 2），
 * 模板里不得内联 router.push。
 */
const reportCodes = ['req:report:bus', 'req:report:dev'] as const
const canReport = computed(() => can('req:report:bus') || can('req:report:dev'))
const reportDenyTip = computed(() => (canReport.value ? '' : `需要权限：${reportCodes.join(' / ')}`))
const deniedWriteChip = computed(() => (canReport.value ? '' : '1 个操作需要权限'))

function goCreate(): void {
  if (!canReport.value) return
  router.push('/requirements/new')
}

function goCreateFromEmpty(): void {
  // 筛选态的主动作是「清空筛选」，不受写权限限制（只有非筛选态受权限约束）
  if (isFiltered.value) {
    resetFilters()
    return
  }
  if (!canReport.value) return
  router.push('/requirements/new')
}

const counts = reactive<Record<string, number>>({ all: 0, review: 0, pooled: 0, closed: 0 })

async function loadCounts(): Promise<void> {
  const base = baseFilters()
  const results = await Promise.all(
    [
      ['all', undefined],
      ['review', 'PENDING_REVIEW'],
      ['pooled', 'POOLED'],
      ['closed', 'CLOSED'],
    ].map(([key, status]) =>
      listRequirements({ ...base, status: status as string | undefined, page: 1, size: 1 })
        .then((result) => [key as string, result.total] as const)
        .catch(() => [key as string, counts[key as string] ?? 0] as const),
    ),
  )
  for (const [key, value] of results) counts[key] = value
}

const countSignature = computed(() => JSON.stringify(baseFilters()))

watch(countSignature, () => {
  void loadCounts()
})

onMounted(() => {
  void ensureDict()
  void loadCounts()
  void loadCustomFields()
})

/* ---------------- 可保存视图（R54） ---------------- */

/** URL 里非筛选键：不带 viewId 的显式参数才需要把视图定义摊平 */
const VIEW_QUERY_KEYS = new Set(['page', 'size', 'sort', 'view', 'summary', 'viewId'])

const poolViews = ref<PoolView[]>([])
const viewsLoading = ref(false)
const viewsError = ref<ApiError | null>(null)
const viewFeatureAvailable = ref(true)
const viewMenuOpen = ref(false)
const appliedView = ref<PoolView | null>(null)
const viewBaseline = ref<PoolViewFilters>({})
const viewMissing = ref(false)
const saveViewOpen = ref(false)
const saveViewSaving = ref(false)
const saveViewError = ref('')
const saveViewInitialName = ref('')
const viewBusyId = ref<number | null>(null)

const isAdminRole = computed(() =>
  (auth.user?.roles ?? []).some((role) => role === 'PLATFORM_ADMIN' || role === 'PMO'),
)
const viewManageAllowed = computed(() => canAction('req.action.pool_view_manage'))
const canSaveViews = computed(() => viewManageAllowed.value && viewFeatureAvailable.value)
const viewSaveDenyTip = computed(() => {
  if (!viewFeatureAvailable.value) return '视图功能未上线（/requirements/views 未注册：404/405/400）'
  if (!viewManageAllowed.value) return '需要权限：req.action.pool_view_manage'
  return ''
})
const saveViewSummary = computed(() => viewDefinitionSummary(definitionFromFilters(filters.value)))

const myViews = computed(() => poolViews.value.filter((view) => view.ownerId === auth.user?.id))
const sharedViews = computed(() =>
  poolViews.value.filter((view) => view.scope === 'SHARED' && view.ownerId !== auth.user?.id),
)

/** 显式改筛选后 viewId 被清掉，或 URL 参数与视图定义不同 → 已偏离视图 */
const viewDrifted = computed(() => {
  if (!appliedView.value) return false
  // 显式改筛选会清掉 viewId（不复原视图定义），因此「URL 里没有 viewId」也算偏离
  if (!filters.value.viewId) return true
  return JSON.stringify(normalizeViewFilters(filters.value)) !== JSON.stringify(viewBaseline.value)
})

function isViewOwner(view: PoolView): boolean {
  return view.ownerId === auth.user?.id
}

/** 非属主且非管理员：不渲染重命名 / 设为默认 / 删除 */
function canManageView(view: PoolView): boolean {
  if (!viewManageAllowed.value) return false
  if (isViewOwner(view)) return true
  return view.scope === 'SHARED' && isAdminRole.value
}

/** 列表探测：未注册（404/405，旧部署 400）→「视图功能未上线」；其它错误原地重试，不阻断需求列表 */
async function loadViews(): Promise<void> {
  viewsLoading.value = true
  try {
    poolViews.value = await listPoolViews('ALL')
    viewFeatureAvailable.value = true
    viewsError.value = null
  } catch (err) {
    if (isPoolViewProbeUnavailable(err)) {
      viewFeatureAvailable.value = false
      poolViews.value = []
      viewsError.value = null
    } else {
      viewsError.value =
        err instanceof ApiError ? err : new ApiError('VIEWS_LOAD_FAILED', '视图列表加载失败', 0, err)
    }
  } finally {
    viewsLoading.value = false
  }
}

/** 应用视图：把 definition 摊平成显式参数（S4），同时保留 viewId 便于分享/复原 */
async function applyPoolView(view: PoolView, silent = false): Promise<void> {
  const definition = normalizeViewDefinition(view.definition)
  const target = flattenViewFilters(definition.filters)
  const patch: Record<string, string> = { viewId: String(view.id), summary: '' }
  for (const key of Object.keys(filters.value)) {
    if (VIEW_QUERY_KEYS.has(key) || key in target) continue
    patch[key] = ''
  }
  Object.assign(patch, target)
  viewMenuOpen.value = false
  await setFilters(patch)
  appliedView.value = view
  viewBaseline.value = definition.filters
  viewMissing.value = false
  if (!silent) ElMessage.success(`已应用视图：${view.name}`)
}

function reapplyView(): void {
  if (appliedView.value) void applyPoolView(appliedView.value)
}

function hasExplicitViewFilters(): boolean {
  return Object.entries(filters.value).some(([key, value]) => value !== '' && !VIEW_QUERY_KEYS.has(key))
}

/** 刷新/分享链接复原：只带 viewId 时用定义摊平；定义已被删 → 提示「视图不存在」 */
async function restoreAppliedView(): Promise<void> {
  const id = numberOrUndefined(filters.value.viewId)
  if (!id || !viewFeatureAvailable.value) return
  try {
    const view = await getPoolView(id)
    const definition = normalizeViewDefinition(view.definition)
    appliedView.value = view
    viewBaseline.value = definition.filters
    viewMissing.value = false
    if (!hasExplicitViewFilters()) await applyPoolView(view)
  } catch (err) {
    appliedView.value = null
    viewBaseline.value = {}
    if (err instanceof ApiError && err.status === 404) {
      viewMissing.value = true
      await setFilters({ viewId: '' })
    }
  }
}

function defaultViewName(): string {
  const now = new Date()
  const pad = (value: number) => String(value).padStart(2, '0')
  return `我的筛选 ${now.getMonth() + 1}-${pad(now.getDate())} ${pad(now.getHours())}:${pad(now.getMinutes())}`
}

function openSaveView(): void {
  if (!canSaveViews.value) {
    ElMessage.warning(viewSaveDenyTip.value || '暂不能保存视图')
    return
  }
  saveViewError.value = ''
  saveViewInitialName.value = appliedView.value
    ? `${appliedView.value.name} 副本`.slice(0, 64)
    : defaultViewName()
  saveViewOpen.value = true
}

async function submitSaveView(payload: {
  name: string
  scope: PoolViewScope
  isDefault: boolean
}): Promise<void> {
  saveViewSaving.value = true
  saveViewError.value = ''
  try {
    const definition = definitionFromFilters(filters.value)
    const view = await createPoolView({
      name: payload.name,
      scope: payload.scope,
      definition,
      isDefault: payload.isDefault,
    })
    saveViewOpen.value = false
    const savedName = view?.name || payload.name
    ElMessage.success(payload.scope === 'SHARED' ? `共享视图「${savedName}」已保存` : `视图「${savedName}」已保存`)
    await loadViews()
    // 服务端没回实体（异常实现）时只刷新下拉，不要把空定义摊平成「清空筛选」
    if (view?.id) await applyPoolView(view, true)
  } catch (err) {
    // 409 重名 / 403 非属主或共享越权 / 400 INVALID_VIEW_DEFINITION：留在弹层改，不关窗
    saveViewError.value = poolViewErrorMessage(err)
  } finally {
    saveViewSaving.value = false
  }
}

async function renameView(view: PoolView): Promise<void> {
  let name = ''
  try {
    const result = await ElMessageBox.prompt('视图名称（同一账号下不能重名）', '重命名视图', {
      inputValue: view.name,
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: (value: string) => {
        const text = (value ?? '').trim()
        if (!text) return '视图名称不能为空'
        if (text.length > 64) return '视图名称最长 64 字'
        return true
      },
    })
    name = String(result.value ?? '').trim()
  } catch {
    return
  }
  if (!name || name === view.name) return
  viewBusyId.value = view.id
  try {
    const updated = await updatePoolView(view.id, { name })
    if (appliedView.value?.id === view.id) {
      appliedView.value = { ...appliedView.value, name: updated?.name || name }
    }
    ElMessage.success('视图已重命名')
    await loadViews()
  } catch (err) {
    ElMessage.error(poolViewErrorMessage(err))
  } finally {
    viewBusyId.value = null
  }
}

async function makeDefaultView(view: PoolView): Promise<void> {
  if (view.scope !== 'PRIVATE') {
    ElMessage.warning('仅私有视图可设为默认')
    return
  }
  viewBusyId.value = view.id
  try {
    await setDefaultPoolView(view.id)
    ElMessage.success(`已将「${view.name}」设为默认视图`)
    await loadViews()
  } catch (err) {
    ElMessage.error(poolViewErrorMessage(err))
  } finally {
    viewBusyId.value = null
  }
}

async function deleteView(view: PoolView): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `删除视图「${view.name}」？只删除保存的筛选条件，不影响任何需求数据。`,
      '删除视图',
      { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  viewBusyId.value = view.id
  try {
    await removePoolView(view.id)
    ElMessage.success('视图已删除')
    if (appliedView.value?.id === view.id) {
      appliedView.value = null
      viewBaseline.value = {}
      await setFilters({ viewId: '' })
    }
    await loadViews()
  } catch (err) {
    ElMessage.error(poolViewErrorMessage(err))
  } finally {
    viewBusyId.value = null
  }
}

/** 清空筛选 = 离开视图 + 回默认（自定义字段/日期/多值一并清掉） */
function resetFilters(): void {
  appliedView.value = null
  viewBaseline.value = {}
  viewMissing.value = false
  void reset()
}

onMounted(() => {
  void ensureDict()
  void loadCustomFields()
  void loadCounts()
  // 旧链接用 q= 搜索，迁移到后端参数名 keyword（刷新后仍可复原）
  const legacyKeyword = filters.value.q && !filters.value.keyword ? filters.value.q : ''
  const prepared = legacyKeyword ? setFilters({ keyword: legacyKeyword, q: '' }) : Promise.resolve()
  void prepared.then(() => loadViews()).then(() => restoreAppliedView())
})

/* ---------------- 选中需求 ---------------- */

const selectedId = ref<number | null>(null)
const selected = ref<RequirementDetail | null>(null)
const selectedLoading = ref(false)
const selectedError = ref<{ message: string; code?: string; status?: number } | null>(null)
const actionError = ref<{ message: string; code?: string; status?: number } | null>(null)
const actionLoading = ref('')
const confirmOpen = ref(false)
const pendingAction = ref<ReturnType<typeof metaOf> | null>(null)

async function loadSelected(): Promise<void> {
  const id = selectedId.value
  if (!id) {
    selected.value = null
    return
  }
  selectedLoading.value = true
  selectedError.value = null
  try {
    selected.value = normalizeRequirementDetail(await getRequirement(id))
  } catch (err) {
    selected.value = null
    selectedError.value =
      err instanceof ApiError
        ? { message: err.message, code: err.code, status: err.status }
        : { message: messageOf(err) }
  } finally {
    selectedLoading.value = false
  }
}

async function selectRow(row: RequirementRow): Promise<void> {
  if (selectedId.value === row.id) return
  selectedId.value = row.id
  actionError.value = null
  await loadSelected()
}

const allowedActions = computed(() => selected.value?.allowedActions ?? [])

function actionUsable(action: string): boolean {
  const meta = metaOf(action)
  return !meta.permissions || canAny(meta.permissions)
}

function actionDisabledReason(action: string): string {
  const meta = metaOf(action)
  return meta.permissions?.length ? `需要权限：${meta.permissions.join(' 或 ')}` : ''
}

function triggerAction(action: string): void {
  const meta = metaOf(action)
  if (meta.danger) {
    pendingAction.value = meta
    confirmOpen.value = true
    return
  }
  void runAction(action, '')
}

async function runAction(action: string, comment: string): Promise<void> {
  const id = selectedId.value
  if (!id) return
  actionLoading.value = action
  actionError.value = null
  try {
    await actOnRequirement(id, { action, comment: comment || undefined })
    ElMessage.success(`${metaOf(action).label}成功`)
    await Promise.all([load(), loadCounts(), loadSelected()])
  } catch (err) {
    if (err instanceof ApiError && err.isConflict) {
      actionError.value = { message: err.message, code: err.code, status: err.status }
      await loadSelected()
    } else {
      ElMessage.error(messageOf(err))
    }
  } finally {
    actionLoading.value = ''
  }
}

async function confirmAction(payload: { reason: string; acknowledged: boolean }): Promise<void> {
  const meta = pendingAction.value
  confirmOpen.value = false
  if (!meta) return
  await runAction(meta.action, payload.reason)
  pendingAction.value = null
}

const confirmImpact = computed(() => (pendingAction.value ? ACTION_IMPACT[pendingAction.value.action] ?? [] : []))

/* ---------------- 工具行 ---------------- */

function applySearch(): void {
  void updateFilter('keyword', searchText.value.trim())
}

function switchStatus(status: string): void {
  toggleCsv('status', status)
}

function switchType(type: string): void {
  toggleCsv('type', type)
}

function switchView(view: 'agg' | 'flat'): void {
  setFilter('view', view)
}

function onDomain(value: unknown): void {
  void updateFilter('domainId', joinCsv(value))
}

function onVendor(value: unknown): void {
  void updateFilter('vendorId', joinCsv(value))
}

const exporting = ref(false)
async function exportCsv(): Promise<void> {
  exporting.value = true
  try {
    // R1 同源：带当前筛选（或 viewId）调同一个 export.csv，后端与列表共用 PoolFilter
    const expected = total.value
    await exportRequirementsCsv({ ...baseFilters(), view: viewMode.value })
    const viewPart = appliedView.value ? `，与视图「${appliedView.value.name}」一致` : ''
    const customPart = customFields.value.length ? '；已包含当前启用的自定义字段' : ''
    ElMessage.success(
      `CSV 已开始下载：导出行数与当前筛选一致（共 ${expected} 条${viewPart}${customPart}；首行含导出人与筛选条件）`,
    )
  } catch (err) {
    ElMessage.error(`导出失败：${messageOf(err)}`)
  } finally {
    exporting.value = false
  }
}

function openDetail(): void {
  if (selectedId.value) void router.push(requirementPath(selectedId.value))
}

function openMerged(row: RequirementRow): void {
  if (row.mergedIntoId != null) void router.push(requirementPath(row.mergedIntoId))
}

async function openRowMore(command: string, row: RequirementRow): Promise<void> {
  if (command === 'open') {
    await router.push(requirementPath(row.id))
    return
  }
  if (command === 'merged' && row.mergedIntoId != null) {
    await router.push(requirementPath(row.mergedIntoId))
    return
  }
  try {
    await navigator.clipboard.writeText(`${row.code} ${row.title}`)
    ElMessage.success('已复制编号与标题')
  } catch {
    ElMessage.info('当前浏览器不允许复制')
  }
}
</script>

<template>
  <div class="pool">
    <header class="page-head">
      <div class="page-head__left">
        <h1 class="t-page-title">需求池</h1>
        <span class="count-badge">{{ total }}</span>
        <ScopeChip v-if="scopeChip" :label="scopeChip" />
        <ScopeChip
          v-if="deniedWriteChip"
          :label="deniedWriteChip"
          :scope="reportCodes.join(' / ')"
          tone="info"
        />
      </div>
      <div class="page-head__actions">
        <el-popover v-model:visible="viewMenuOpen" placement="bottom-end" :width="360" trigger="click">
          <template #reference>
            <el-button
              :type="appliedView && !viewDrifted ? 'primary' : 'default'"
              plain
              :loading="viewsLoading"
            >
              视图<span v-if="appliedView" class="count-badge">1</span>
            </el-button>
          </template>
          <div class="pool__views">
            <div class="pool__views-head">
              <div>
                <p class="pool__views-headline">需求池视图</p>
                <p class="pool__cf-hint">
                  <template v-if="appliedView">
                    已应用：{{ appliedView.name }}<template v-if="viewDrifted">（已偏离）</template>
                  </template>
                  <template v-else>把当前筛选保存成视图，一键复用</template>
                </p>
              </div>
              <el-button
                size="small"
                type="primary"
                plain
                :disabled="!canSaveViews"
                :title="viewSaveDenyTip"
                @click="openSaveView"
              >
                保存为新视图
              </el-button>
            </div>

            <EmptyState
              v-if="!viewFeatureAvailable"
              variant="empty"
              title="视图功能未上线"
              description="后端未提供 /requirements/views（404/405 / 旧部署 400）。当前筛选仍可正常使用，暂不能保存视图。"
              icon="lock"
              compact
            />

            <div v-else-if="viewsError" class="pool__views-error">
              <p class="pool__cf-hint">视图列表加载失败：{{ viewsError.message }}</p>
              <el-button size="small" @click="loadViews">重试</el-button>
            </div>

            <template v-else>
              <section v-if="myViews.length" class="pool__views-section">
                <p class="pool__views-title">我的视图</p>
                <div
                  v-for="view in myViews"
                  :key="view.id"
                  class="pool__view-row"
                  :class="{ 'is-active': appliedView?.id === view.id }"
                >
                  <button type="button" class="pool__view-name" @click="applyPoolView(view)">
                    <span class="pool__view-label">{{ view.name }}</span>
                    <span v-if="view.isDefault" class="pool__view-tag">默认</span>
                    <span v-if="view.scope === 'SHARED'" class="pool__view-tag">共享</span>
                  </button>
                  <div v-if="canManageView(view)" class="pool__view-actions">
                    <button
                      type="button"
                      class="pool__view-action"
                      :disabled="viewBusyId === view.id"
                      @click="renameView(view)"
                    >
                      重命名
                    </button>
                    <button
                      v-if="view.scope === 'PRIVATE' && !view.isDefault"
                      type="button"
                      class="pool__view-action"
                      :disabled="viewBusyId === view.id"
                      @click="makeDefaultView(view)"
                    >
                      设为默认
                    </button>
                    <button
                      type="button"
                      class="pool__view-action pool__view-action--danger"
                      :disabled="viewBusyId === view.id"
                      @click="deleteView(view)"
                    >
                      删除
                    </button>
                  </div>
                  <p class="pool__view-meta">{{ viewDefinitionSummary(view.definition) }}</p>
                </div>
              </section>

              <section v-if="sharedViews.length" class="pool__views-section">
                <p class="pool__views-title">共享视图</p>
                <div
                  v-for="view in sharedViews"
                  :key="view.id"
                  class="pool__view-row"
                  :class="{ 'is-active': appliedView?.id === view.id }"
                >
                  <button type="button" class="pool__view-name" @click="applyPoolView(view)">
                    <span class="pool__view-label">{{ view.name }}</span>
                    <span class="pool__view-tag">共享</span>
                  </button>
                  <div v-if="canManageView(view)" class="pool__view-actions">
                    <button
                      type="button"
                      class="pool__view-action"
                      :disabled="viewBusyId === view.id"
                      @click="renameView(view)"
                    >
                      重命名
                    </button>
                    <button
                      type="button"
                      class="pool__view-action pool__view-action--danger"
                      :disabled="viewBusyId === view.id"
                      @click="deleteView(view)"
                    >
                      删除
                    </button>
                  </div>
                  <p class="pool__view-meta">
                    {{ viewDefinitionSummary(view.definition) }} · 创建人 {{ view.ownerName || '—' }}
                  </p>
                </div>
              </section>

              <p v-if="!poolViews.length" class="pool__views-empty">
                还没有保存的视图：设置筛选后点「保存为新视图」。
              </p>
              <p class="pool__cf-hint">视图只保存筛选条件（不含分页）；共享视图同租户可见。</p>
            </template>
          </div>
        </el-popover>
        <el-button :loading="exporting" @click="exportCsv">导出 CSV</el-button>
        <el-button
          :type="canReport ? 'primary' : 'default'"
          :disabled="!canReport"
          :title="reportDenyTip"
          @click="goCreate"
        >
          提报需求
        </el-button>
      </div>
    </header>

    <div v-if="appliedView" class="pool__view-state" role="status">
      <template v-if="!viewDrifted">
        <span class="pool__view-state-text">已应用：{{ appliedView.name }}</span>
        <span class="pool__view-state-hint">改任意筛选会离开该视图，可另存为新视图。</span>
      </template>
      <template v-else>
        <span class="pool__view-state-text pool__view-state-text--drift">
          已偏离视图：{{ appliedView.name }}
        </span>
        <el-button
          size="small"
          text
          type="primary"
          :disabled="!canSaveViews"
          :title="viewSaveDenyTip"
          @click="openSaveView"
        >
          保存为新视图
        </el-button>
        <el-button size="small" text @click="reapplyView">重新应用</el-button>
      </template>
    </div>

    <div v-if="viewMissing" class="pool__view-missing" role="alert">
      视图不存在或已被删除，已按当前筛选展示。
      <el-button size="small" text @click="viewMissing = false">知道了</el-button>
    </div>

    <section class="surface pool__stats" aria-label="需求统计">
      <button
        v-for="tab in STATUS_TABS"
        :key="tab.key"
        type="button"
        class="chip-count"
        :class="{ 'is-active': multiActive('status', tab.value) }"
        @click="switchStatus(tab.value)"
      >
        {{ tab.label }}
        <span class="count-badge">{{ counts[tab.key] }}</span>
      </button>
      <span class="filter-bar__spacer" />
      <span class="pool__hint">统计随筛选联动；状态/类型可多选，再点一次取消</span>
    </section>

    <div v-if="summaryMode" class="summary-chip summary-chip--bar" role="status">
      摘要视图 · 仅显示标题 / 摘要 / 域 / 状态，人天与研发细节不渲染
    </div>

    <div class="pool__body">
      <section class="surface pool__list">
        <div class="pool__type-tabs" role="tablist" aria-label="需求类型">
          <button
            v-for="tab in TYPE_TABS"
            :key="tab.value || 'all'"
            type="button"
            role="tab"
            class="pool__type-tab"
            :class="{ 'pool__type-tab--active': multiActive('type', tab.value) }"
            :aria-selected="multiActive('type', tab.value)"
            @click="switchType(tab.value)"
          >
            {{ tab.label }}
          </button>
        </div>

        <div class="filter-bar">
          <el-input
            v-model="searchText"
            placeholder="搜索编号 / 标题，回车确认"
            clearable
            style="width: 180px"
            aria-label="搜索需求"
            @keyup.enter="applySearch"
            @clear="applySearch"
          />
          <el-popover placement="bottom-start" :width="320" trigger="click">
            <template #reference>
              <el-button :type="activeFilterCount ? 'primary' : 'default'" plain>
                筛选<span v-if="activeFilterCount" class="count-badge">{{ activeFilterCount }}</span>
              </el-button>
            </template>
            <div class="pool__filters">
              <label class="pool__field">
                <span>类型</span>
                <el-select
                  :model-value="csvValues(filters.type)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  placeholder="全部类型"
                  @change="onTypeFilter"
                >
                  <el-option v-for="item in TYPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
              </label>
              <label class="pool__field">
                <span>状态</span>
                <el-select
                  :model-value="csvValues(filters.status)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  filterable
                  placeholder="全部状态"
                  @change="onStatusFilter"
                >
                  <el-option
                    v-for="item in STATUS_OPTIONS"
                    :key="item.value"
                    :label="item.label"
                    :value="item.value"
                  />
                </el-select>
              </label>
              <label class="pool__field">
                <span>优先级</span>
                <el-select
                  :model-value="csvValues(filters.priority)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  placeholder="全部优先级"
                  @change="onPriority"
                >
                  <el-option v-for="item in PRIORITIES" :key="item" :label="item" :value="item" />
                </el-select>
              </label>
              <label class="pool__field">
                <span>负责人</span>
                <el-select
                  :model-value="csvValues(filters.ownerId)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  filterable
                  placeholder="全部负责人"
                  @change="onOwner"
                >
                  <el-option
                    v-for="item in users"
                    :key="item.id"
                    :label="item.name || item.username"
                    :value="String(item.id)"
                  />
                </el-select>
              </label>
              <label class="pool__field">
                <span>业务域</span>
                <el-select
                  :model-value="csvValues(filters.domainId)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  placeholder="全部域"
                  @change="onDomain"
                >
                  <el-option v-for="item in domains" :key="item.id" :label="item.name" :value="String(item.id)" />
                </el-select>
              </label>
              <label class="pool__field">
                <span>厂商</span>
                <el-select
                  :model-value="csvValues(filters.vendorId)"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  clearable
                  placeholder="全部厂商"
                  @change="onVendor"
                >
                  <el-option v-for="item in vendors" :key="item.id" :label="item.name" :value="String(item.id)" />
                </el-select>
              </label>
              <div class="pool__field">
                <span>日期区间（期望交付）</span>
                <div class="pool__cf-row">
                  <el-date-picker
                    :model-value="filters.dateFrom || null"
                    type="date"
                    value-format="YYYY-MM-DD"
                    placeholder="开始日期"
                    clearable
                    style="flex: 1"
                    @update:model-value="onDateFrom"
                  />
                  <el-date-picker
                    :model-value="filters.dateTo || null"
                    type="date"
                    value-format="YYYY-MM-DD"
                    placeholder="结束日期"
                    clearable
                    style="flex: 1"
                    @update:model-value="onDateTo"
                  />
                </div>
              </div>
              <el-checkbox v-model="overdueOnly" label="仅看逾期" />
              <el-checkbox v-model="summaryToggle" label="摘要视图（受限账号）" />
              <div v-if="customFields.length" class="pool__cf-block">
                <p class="pool__cf-title">自定义字段</p>
                <el-select :model-value="cfFieldCode" placeholder="选择字段" clearable @change="onCfField">
                  <el-option v-for="field in customFields" :key="field.id" :label="field.name" :value="field.code" />
                </el-select>
                <div class="pool__cf-row">
                  <el-select :model-value="cfOperator" style="width: 104px" @change="onCfOperator">
                    <el-option
                      v-for="item in CF_OPERATORS"
                      :key="item.value"
                      :label="item.label"
                      :value="item.value"
                      :disabled="cfOperatorDisabled(item)"
                    />
                  </el-select>
                  <el-select
                    v-if="cfSelectable"
                    :model-value="cfValue"
                    clearable
                    filterable
                    placeholder="选项值"
                    style="flex: 1"
                    @change="onCfValue"
                  >
                    <el-option
                      v-for="option in cfOptionList"
                      :key="option.value"
                      :label="option.label"
                      :value="option.value"
                    />
                  </el-select>
                  <el-date-picker
                    v-else-if="cfSelected?.valueType === 'DATE'"
                    :model-value="cfValue || null"
                    type="date"
                    value-format="YYYY-MM-DD"
                    placeholder="日期"
                    style="flex: 1"
                    @update:model-value="onCfValue"
                  />
                  <el-input
                    v-else
                    :model-value="cfValue"
                    placeholder="值（属于可填 a,b）"
                    style="flex: 1"
                    @update:model-value="onCfValue"
                  />
                </div>
                <div class="pool__cf-row">
                  <el-button size="small" type="primary" plain @click="applyCustomFilter">加入筛选</el-button>
                </div>
                <p class="pool__cf-hint">
                  等于 → cf_x，属于 → cf_x__in，大于 → cf_x__gte（≥），小于 → cf_x__lte（≤）。不等于、包含需后端扩展 __ne / contains，暂不可选。
                </p>
                <div v-if="activeCustomFilters.length" class="pool__cf-active">
                  <span v-for="item in activeCustomFilters" :key="item.key" class="pool__cf-chip">
                    {{ item.label }} {{ item.operator }} {{ item.value }}
                    <button
                      type="button"
                      class="pool__cf-chip-close"
                      :aria-label="`移除筛选 ${item.label}`"
                      @click="clearCustomFilter(item.key)"
                    >
                      ×
                    </button>
                  </span>
                </div>
              </div>
              <div class="pool__filters-foot">
                <el-button size="small" @click="resetFilters">清空筛选</el-button>
              </div>
            </div>
          </el-popover>

          <div class="pool__switch" role="group" aria-label="视图切换">
            <button
              type="button"
              class="pool__switch-btn"
              :class="{ 'is-active': viewMode === 'agg' }"
              @click="switchView('agg')"
            >
              父需求聚合
            </button>
            <button
              type="button"
              class="pool__switch-btn"
              :class="{ 'is-active': viewMode === 'flat' }"
              @click="switchView('flat')"
            >
              平铺
            </button>
          </div>
          <el-popover v-if="customFields.length" placement="bottom-start" :width="240" trigger="click">
            <template #reference>
              <el-button :type="visibleFields.length ? 'primary' : 'default'" plain>
                显示字段<span v-if="visibleFields.length" class="count-badge">{{ visibleFields.length }}</span>
              </el-button>
            </template>
            <div class="pool__show-fields">
              <p class="pool__cf-title">在卡片上追加自定义字段</p>
              <el-checkbox-group :model-value="visibleFieldCodes" @change="onVisibleFieldsChange">
                <el-checkbox v-for="field in customFields" :key="field.id" :value="field.code">
                  {{ field.name }}
                </el-checkbox>
              </el-checkbox-group>
              <p class="pool__cf-hint">勾选后追加为卡片标签；值来自列表行的 customFields，未填显示 —</p>
            </div>
          </el-popover>
          <span class="filter-bar__spacer" />
          <span v-if="isFiltered" class="pool__filtered">筛选后 {{ total }} 条</span>
        </div>

        <div class="scroll-y pool__cards" aria-live="polite">
          <div v-if="loading && rows.length === 0" class="pool__skeleton" aria-hidden="true">
            <div v-for="index in 8" :key="index" class="skeleton skeleton__row" />
          </div>

          <ErrorState
            v-else-if="error"
            :message="error.message"
            :code="error.code"
            :status="error.status"
            @retry="load()"
          />

          <EmptyState
            v-else-if="isEmpty"
            :variant="isFiltered ? 'filtered' : 'empty'"
            :title="isFiltered ? '当前筛选没有需求' : '需求池还是空的'"
            :description="
              isFiltered ? '清空筛选或换个类型再看。' : '从「提报需求」开始，业务、产品、研发三类需求都会进入这里。'
            "
            icon="inbox"
          >
            <template #action>
              <el-button v-if="isFiltered" type="primary" @click="resetFilters">清空筛选</el-button>
              <el-button
                v-else
                :type="canReport ? 'primary' : 'default'"
                :disabled="!canReport"
                :title="reportDenyTip"
                @click="goCreateFromEmpty"
              >
                提报需求
              </el-button>
            </template>
          </EmptyState>

          <ul v-else class="req-cards">
            <li v-for="row in rows" :key="row.id">
              <button
                type="button"
                class="req-card"
                :class="{ 'req-card--active': selectedId === row.id }"
                @click="selectRow(row)"
              >
                <span class="req-card__top">
                  <span class="req-card__code">{{ row.code }}</span>
                  <span class="req-card__type">{{ typeLabel(row.type) }}</span>
                  <StatusPill kind="requirement" :value="row.status" size="sm" />
                  <!-- r47：closeReason=MERGED 的源需求标出主需求，点击直达（stop 防止同时选中本行） -->
                  <span
                    v-if="row.mergedIntoId != null"
                    class="req-card__merged"
                    :title="`打开主需求 #${row.mergedIntoId}`"
                    @click.stop="openMerged(row)"
                  >已并入 #{{ row.mergedIntoId }}</span>
                  <span v-if="(row.followCount ?? 0) > 0" class="req-card__follow">{{ row.followCount }} 人需要</span>
                </span>
                <span class="req-card__title" :title="row.title">{{ row.title }}</span>
                <span class="req-card__meta">
                  <PriorityDot :value="row.priority" />
                  <span v-if="row.domainName || row.domainId" class="req-card__tag">
                    {{ row.domainName ?? domainName(row.domainId) }}
                  </span>
                  <span v-if="!summaryMode && (row.vendorName || row.vendorId)" class="req-card__tag">
                    {{ row.vendorName ?? vendorName(row.vendorId) }}
                  </span>
                  <span
                    v-for="field in visibleFields"
                    :key="`cf-${field.code}`"
                    class="req-card__tag req-card__cf"
                    :title="`${field.name}：${customFieldText(row, field)}`"
                  >
                    {{ field.name }}：{{ customFieldText(row, field) }}
                  </span>
                  <TagChips v-if="tagsOf(row).length" :tags="tagsOf(row)" :max="3" />
                </span>
                <span class="req-card__foot">
                  <span v-if="childInfo(row).childCount">
                    子 {{ childInfo(row).doneCount }}/{{ childInfo(row).childCount }}
                  </span>
                  <span v-if="!summaryMode && row.estimateDays != null">{{ formatDays(row.estimateDays) }}</span>
                  <span class="req-card__time">{{ formatDate(row.updatedAt ?? row.createdAt) }}</span>
                </span>
              </button>
              <el-dropdown class="req-card__more" trigger="click" @command="(cmd: string) => openRowMore(cmd, row)">
                <button type="button" class="req-card__more-btn" :aria-label="`更多操作 ${row.code}`" @click.stop>
                  ⋯
                </button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="open">打开详情</el-dropdown-item>
                    <el-dropdown-item v-if="row.mergedIntoId != null" command="merged">查看主需求</el-dropdown-item>
                    <el-dropdown-item command="copy">复制编号与标题</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </li>
          </ul>
        </div>

        <div v-if="total > size" class="pool__pager">
          <el-pagination
            background
            layout="prev, pager, next"
            :total="total"
            :page-size="size"
            :current-page="page"
            @current-change="setPage"
          />
        </div>
      </section>

      <section class="surface pool__detail" aria-label="需求详情预览">
        <div v-if="!selectedId" class="pool__placeholder">
          <EmptyState
            title="从左侧选择一条需求"
            description="选中后在这里预览字段、子需求进度与可执行动作，不离开列表即可推进。"
            icon="search"
            compact
          />
        </div>

        <div v-else-if="selectedLoading && !selected" class="pool__detail-skeleton" aria-hidden="true">
          <div v-for="index in 6" :key="index" class="skeleton skeleton__row" />
        </div>

        <ErrorState
          v-else-if="selectedError"
          :message="selectedError.message"
          :code="selectedError.code"
          :status="selectedError.status"
          @retry="loadSelected()"
        />

        <article v-else-if="selected" class="pool__preview">
          <header class="pool__preview-head">
            <div class="pool__preview-titleline">
              <span class="mono">{{ selected.code }}</span>
              <StatusPill kind="requirement" :value="selected.status" />
              <PriorityDot :value="selected.priority" />
              <span class="pool__preview-type">{{ typeLabel(selected.type) }}</span>
              <button
                v-if="selected.mergedIntoId != null"
                type="button"
                class="pool__merged"
                :title="`打开主需求 #${selected.mergedIntoId}`"
                @click="openMerged(selected)"
              >已并入 #{{ selected.mergedIntoId }}</button>
            </div>
            <h2 class="pool__preview-title">{{ selected.title }}</h2>
            <p v-if="selected.description" class="pool__preview-desc">{{ selected.description }}</p>
          </header>

          <div v-if="actionError" class="action-banner" role="alert">
            <strong>操作被拒绝（{{ actionError.status }}）：{{ actionError.message }}</strong>
            <span>清单已刷新为当前可执行动作；若仍失败请联系管理员。</span>
            <el-button text size="small" @click="actionError = null">知道了</el-button>
          </div>

          <dl class="pool__facts">
            <div>
              <dt>业务域</dt>
              <dd>{{ selected.domainName ?? domainName(selected.domainId) }}</dd>
            </div>
            <div v-if="!summaryMode">
              <dt>厂商</dt>
              <dd>{{ selected.vendorName ?? vendorName(selected.vendorId) }}</dd>
            </div>
            <div v-if="!summaryMode">
              <dt>负责人</dt>
              <dd>{{ selected.ownerName ?? userName(selected.ownerId) }}</dd>
            </div>
            <div>
              <dt>优先级</dt>
              <dd>{{ selected.priority }}</dd>
            </div>
            <div>
              <dt>跟单</dt>
              <dd>{{ selected.followCount ?? 0 }} 人需要{{ selected.followedByMe ? '（含我）' : '' }}</dd>
            </div>
            <div v-if="!summaryMode">
              <dt>期望交付</dt>
              <dd>{{ formatDate(selected.expectedDeliveryDate) }}</dd>
            </div>
            <div v-if="!summaryMode">
              <dt>时间</dt>
              <dd>{{ formatDate(selected.updatedAt ?? selected.createdAt) }}</dd>
            </div>
          </dl>

          <div v-if="!summaryMode" class="pool__rollup">
            <span>
              子需求完成
              <strong>{{ childInfo(selected).doneCount }}/{{ childInfo(selected).childCount }}</strong>
            </span>
            <span v-if="selected.estimateDays != null">预估 {{ formatDays(selected.estimateDays) }}</span>
            <span v-if="selected.actualDays != null">实际 {{ formatDays(selected.actualDays) }}</span>
          </div>

          <footer class="pool__preview-foot">
            <div class="pool__actions">
              <el-button
                v-for="action in allowedActions"
                :key="action"
                size="small"
                :type="metaOf(action).danger ? 'danger' : 'default'"
                plain
                :disabled="!actionUsable(action)"
                :title="actionUsable(action) ? '' : actionDisabledReason(action)"
                :loading="actionLoading === action"
                @click="triggerAction(action)"
              >
                {{ metaOf(action).label }}
              </el-button>
              <span v-if="allowedActions.length === 0" class="pool__no-action">当前状态无流转动作</span>
            </div>
            <el-button text type="primary" @click="openDetail">打开完整详情 →</el-button>
          </footer>
        </article>
      </section>
    </div>

    <ConfirmDialog
      v-model="confirmOpen"
      :title="`${pendingAction?.label ?? '确认'} · ${selected?.code ?? ''}`"
      :description="`对需求「${selected?.title ?? ''}」执行${pendingAction?.label ?? ''}，请填写原因。`"
      :impact="confirmImpact"
      :confirm-text="pendingAction?.label ?? '确认'"
      tone="danger"
      :loading="!!actionLoading"
      @confirm="confirmAction"
    />

    <SaveViewDialog
      v-model="saveViewOpen"
      :can-share="isAdminRole && viewManageAllowed"
      :saving="saveViewSaving"
      :error-text="saveViewError"
      :initial-name="saveViewInitialName"
      :summary="saveViewSummary"
      @submit="submitSaveView"
    />
  </div>
</template>

<style scoped>
.pool {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.pool__stats {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
}
.pool__hint {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__body {
  display: grid;
  grid-template-columns: 340px minmax(0, 1fr);
  gap: 12px;
  align-items: stretch;
  min-height: 520px;
}
.pool__list {
  display: flex;
  flex-direction: column;
  min-height: 520px;
  overflow: hidden;
}
.pool__type-tabs {
  display: flex;
  gap: 2px;
  padding: 8px 12px 0;
  border-bottom: 1px solid var(--divider);
}
.pool__type-tab {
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
.pool__type-tab:hover {
  color: var(--color-primary);
}
.pool__type-tab--active {
  color: var(--color-primary);
  border-bottom-color: var(--color-primary);
  font-weight: 500;
}
.pool__type-tab:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: -2px;
}
.filter-bar {
  padding: 8px 12px;
}
.pool__switch {
  display: inline-flex;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  overflow: hidden;
}
.pool__switch-btn {
  height: 30px;
  padding: 0 10px;
  border: 0;
  background: var(--bg-card);
  color: var(--text-body);
  font-size: 12px;
  cursor: pointer;
  transition: background var(--t-color) var(--ease), color var(--t-color) var(--ease);
}
.pool__switch-btn + .pool__switch-btn {
  border-left: 1px solid var(--border);
}
.pool__switch-btn:hover {
  background: var(--bg-hover);
}
.pool__switch-btn.is-active {
  background: var(--color-primary-light);
  color: var(--color-primary);
  font-weight: 500;
}
.pool__switch-btn:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: -2px;
}
.pool__filtered {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__cards {
  flex: 1;
  min-height: 0;
  padding: 4px 8px 8px;
}
.pool__skeleton,
.pool__detail-skeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px;
}
.req-cards {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.req-cards li {
  position: relative;
}
.req-card {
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
.req-card:hover {
  border-color: var(--border-strong);
  background: var(--bg-hover);
}
.req-card:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 1px;
}
.req-card--active {
  border-color: var(--color-primary);
  background: var(--bg-selected);
  box-shadow: inset 2px 0 0 var(--color-primary);
}
.req-card__top {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.req-card__code {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 500;
  color: var(--text-body);
}
.req-card__type {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.req-card__merged {
  flex: 0 0 auto;
  height: 18px;
  padding: 0 6px;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  background: var(--color-info-bg);
  color: var(--info-ink);
  font-size: 11px;
  line-height: 16px;
  white-space: nowrap;
  cursor: pointer;
}
.req-card__merged:hover,
.req-card__merged:focus-visible {
  border-color: var(--color-primary);
  color: var(--color-primary);
  outline: none;
}
.req-card__follow {
  margin-left: auto;
  flex: 0 0 auto;
  font-size: 12px;
  color: var(--text-muted-aa);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.req-card__title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-title);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.req-card__meta,
.req-card__foot {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.req-card__tag {
  padding: 0 6px;
  border: 1px solid var(--border);
  border-radius: var(--r-cell);
  color: var(--text-body);
  line-height: 18px;
}
.req-card__time {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}
.req-card__more {
  position: absolute;
  top: 6px;
  right: 6px;
  opacity: 0;
  transition: opacity var(--t-color) var(--ease);
}
.req-cards li:hover .req-card__more,
.req-card__more:focus-within {
  opacity: 1;
}
.req-card__more-btn {
  width: 24px;
  height: 24px;
  border: 1px solid var(--border);
  border-radius: var(--r-cell);
  background: var(--bg-card);
  color: var(--text-body);
  cursor: pointer;
  line-height: 1;
}
.req-card__more-btn:hover {
  background: var(--bg-hover);
}
.pool__pager {
  padding: 8px 12px;
  border-top: 1px solid var(--divider);
  display: flex;
  justify-content: flex-end;
}
.pool__detail {
  min-height: 520px;
  padding: 16px;
  overflow: hidden;
}
.pool__placeholder {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
}
.pool__preview {
  display: flex;
  flex-direction: column;
  gap: 14px;
  height: 100%;
}
.pool__preview-titleline {
  display: flex;
  align-items: center;
  gap: 8px;
}
.mono {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--text-body);
}
.pool__preview-type {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__merged {
  height: 20px;
  padding: 0 8px;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  background: var(--color-info-bg);
  color: var(--info-ink);
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}
.pool__merged:hover {
  border-color: var(--color-primary);
  color: var(--color-primary);
}
.pool__preview-title {
  margin: 8px 0 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-title);
}
.pool__preview-desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--text-body);
  line-height: 1.6;
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.pool__facts {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
  gap: 10px 16px;
  margin: 0;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  background: var(--bg-page);
}
.pool__facts div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.pool__facts dt {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__facts dd {
  margin: 0;
  font-size: 13px;
  color: var(--text-title);
}
.pool__rollup {
  display: flex;
  gap: 16px;
  font-size: 12px;
  color: var(--text-body);
}
.pool__rollup strong {
  color: var(--text-title);
  font-variant-numeric: tabular-nums;
}
.pool__preview-foot {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--divider);
}
.pool__actions {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.pool__no-action {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__filters {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pool__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__filters-foot {
  display: flex;
  justify-content: flex-end;
}
.action-banner {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border: 1px solid var(--color-danger);
  border-left: 3px solid var(--color-danger);
  border-radius: var(--r-cell);
  background: var(--color-danger-bg);
  font-size: 12px;
  color: var(--danger-ink);
}
.pool__show-fields {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pool__cf-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--divider);
}
.pool__cf-title {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__cf-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.pool__cf-hint {
  margin: 0;
  font-size: 11px;
  color: var(--text-muted-aa);
  line-height: 1.5;
}
.pool__cf-active {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.pool__cf-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 6px;
  border: 1px solid var(--border);
  border-radius: var(--r-cell);
  background: var(--bg-hover);
  font-size: 11px;
  color: var(--text-body);
}
.pool__cf-chip-close {
  padding: 0;
  border: 0;
  background: none;
  color: var(--text-muted-aa);
  font-size: 12px;
  line-height: 1;
  cursor: pointer;
}
.pool__cf-chip-close:hover {
  color: var(--color-danger);
}
.req-card__cf {
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ---------- R54 可保存视图 ---------- */
.pool__views {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pool__views-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}
.pool__views-headline {
  margin: 0 0 2px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-title);
}
.pool__views-section {
  border-top: 1px solid var(--divider);
  padding-top: 6px;
}
.pool__views-title {
  margin: 0 0 4px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-muted-aa);
}
.pool__view-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  padding: 4px 6px;
  border-radius: var(--r-cell);
}
.pool__view-row:hover {
  background: var(--bg-subtle, rgba(0, 0, 0, 0.03));
}
.pool__view-row.is-active {
  background: var(--color-primary-bg, rgba(64, 128, 255, 0.08));
}
.pool__view-name {
  flex: 1;
  min-width: 120px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: 0;
  background: none;
  font-size: 13px;
  color: var(--text-body);
  text-align: left;
  cursor: pointer;
}
.pool__view-name:hover .pool__view-label {
  color: var(--color-primary);
}
.pool__view-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pool__view-tag {
  flex: none;
  padding: 0 4px;
  border: 1px solid var(--border);
  border-radius: var(--r-chip, 4px);
  font-size: 11px;
  color: var(--text-muted-aa);
}
.pool__view-actions {
  display: inline-flex;
  gap: 2px;
}
.pool__view-action {
  padding: 0 4px;
  border: 0;
  background: none;
  font-size: 12px;
  color: var(--text-muted-aa);
  cursor: pointer;
}
.pool__view-action:hover {
  color: var(--color-primary);
}
.pool__view-action--danger:hover {
  color: var(--color-danger);
}
.pool__view-action:disabled {
  color: var(--text-muted-aa);
  cursor: not-allowed;
  opacity: 0.6;
}
.pool__view-meta {
  flex-basis: 100%;
  margin: 0;
  font-size: 11px;
  color: var(--text-muted-aa);
}
.pool__views-empty {
  margin: 0;
  padding: 8px 0;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.pool__views-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.pool__view-state {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 6px 12px;
  border: 1px solid var(--color-primary);
  border-left: 3px solid var(--color-primary);
  border-radius: var(--r-cell);
  background: var(--color-primary-bg, rgba(64, 128, 255, 0.06));
  font-size: 12px;
  color: var(--text-body);
}
.pool__view-state-text {
  font-weight: 500;
  color: var(--text-title);
}
.pool__view-state-text--drift {
  color: var(--color-warning, #b26a00);
}
.pool__view-state-hint {
  color: var(--text-muted-aa);
}
.pool__view-missing {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border: 1px solid var(--color-danger);
  border-left: 3px solid var(--color-danger);
  border-radius: var(--r-cell);
  background: var(--color-danger-bg);
  font-size: 12px;
  color: var(--danger-ink);
}
</style>
