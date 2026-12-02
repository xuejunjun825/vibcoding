<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createField,
  customFieldMessage,
  deleteField,
  enableField,
  listFields,
  updateField,
  type BizType,
  type CustomFieldDef,
  type CustomFieldOption,
  type ValueType,
} from '@/api/customFields'
import { listProjects, type ProjectRow } from '@/api/projects'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import '@/views/admin/admin-shared.css'

/**
 * 自定义字段（R50，页面码 admin.custom-fields，动作码 custom_field.manage）。
 * 一个字段定义只属于一个 bizType；同 bizType 下 code 唯一，编辑时 code/type/范围不可改。
 */
const BIZ_TABS: Array<{ value: BizType; label: string }> = [
  { value: 'REQUIREMENT', label: '需求' },
  { value: 'DEFECT', label: '缺陷' },
  { value: 'TASK', label: '任务' },
  { value: 'TEST_CASE', label: '用例' },
  { value: 'RELEASE', label: '发布单' },
  { value: 'DEPLOY_ORDER', label: '上线单' },
  { value: 'RETROSPECTIVE', label: '复盘' },
]

const TYPE_OPTIONS: Array<{ value: ValueType; label: string; hint: string }> = [
  { value: 'TEXT', label: '单行文本', hint: '最长 200 字符' },
  { value: 'TEXTAREA', label: '多行文本', hint: '最长 2000 字符' },
  { value: 'NUMBER', label: '数字', hint: '整数或小数，可做区间筛选' },
  { value: 'DATE', label: '日期', hint: 'YYYY-MM-DD' },
  { value: 'SELECT', label: '单选', hint: '从固定选项里选一个' },
  { value: 'MULTI_SELECT', label: '多选', hint: '可多选，筛选用「属于」' },
  { value: 'USER', label: '人员', hint: '选本租户内的一位成员' },
]

const CODE_RE = /^[a-z][a-z0-9_]{1,47}$/

const bizType = ref<BizType>('REQUIREMENT')
const rows = ref<CustomFieldDef[]>([])
const projects = ref<ProjectRow[]>([])
const loading = ref(false)
const error = ref<{ message: string; code?: string; status?: number } | null>(null)
const switchingId = ref<number | null>(null)

const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const form = reactive({
  code: '',
  name: '',
  valueType: 'TEXT' as ValueType,
  required: false,
  defaultValue: '',
  options: [] as CustomFieldOption[],
  scopeProjectId: null as number | null,
  sortNo: 10,
})

function typeLabel(type: ValueType): string {
  return TYPE_OPTIONS.find((item) => item.value === type)?.label ?? type
}

function needsOptions(type: ValueType): boolean {
  return type === 'SELECT' || type === 'MULTI_SELECT'
}

function scopeLabel(row: CustomFieldDef): string {
  if (!row.scopeProjectId) return '全租户'
  const project = projects.value.find((item) => item.id === row.scopeProjectId)
  return project ? project.name : `项目 #${row.scopeProjectId}`
}

function optionCountText(row: CustomFieldDef): string {
  if (!needsOptions(row.valueType)) return '—'
  return String(row.options?.length ?? 0)
}

function defaultText(row: CustomFieldDef): string {
  const value = row.defaultValue
  return value === null || value === undefined || value === '' ? '—' : String(value)
}

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    rows.value = (await listFields({ bizType: bizType.value })) ?? []
  } catch (err) {
    error.value = {
      message: (err as Error).message || '自定义字段加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
    rows.value = []
  } finally {
    loading.value = false
  }
}

async function loadProjects(): Promise<void> {
  try {
    projects.value = (await listProjects()) ?? []
  } catch {
    // 项目列表只用于「项目范围」下拉与展示名，取不到时退化为按 ID 显示
    projects.value = []
  }
}

function emptyForm(): void {
  const maxSort = rows.value.reduce((max, row) => Math.max(max, row.sortNo ?? 0), 0)
  form.code = ''
  form.name = ''
  form.valueType = 'TEXT'
  form.required = false
  form.defaultValue = ''
  form.options = []
  form.scopeProjectId = null
  form.sortNo = maxSort + 10
}

function openCreate(): void {
  editingId.value = null
  emptyForm()
  dialog.value = true
}

function openEdit(row: CustomFieldDef): void {
  editingId.value = row.id
  form.code = row.code
  form.name = row.name
  form.valueType = row.valueType
  form.required = row.required
  form.defaultValue = row.defaultValue ?? ''
  form.options = (row.options ?? []).map((option) => ({ value: option.value, label: option.label }))
  form.scopeProjectId = row.scopeProjectId ?? null
  form.sortNo = row.sortNo ?? 0
  dialog.value = true
}

function addOption(): void {
  form.options.push({ value: '', label: '' })
}

function removeOption(index: number): void {
  form.options.splice(index, 1)
}

function normalizedOptions(): CustomFieldOption[] {
  return form.options
    .map((option) => {
      const value = option.value.trim()
      return { value, label: option.label.trim() || value }
    })
    .filter((option) => option.value !== '')
}

/** 返回空串 = 通过；否则是给用户看的原因。选项值允许大写（如 ERP/WMS），只要求非空且不重复。 */
function optionError(): string {
  if (!needsOptions(form.valueType)) return ''
  const options = normalizedOptions()
  if (!options.length) return '单选/多选至少要配置一个选项'
  const seen = new Set<string>()
  for (const option of options) {
    if (option.value.length > 64) return `选项值「${option.value}」过长（最多 64 字符）`
    if (seen.has(option.value)) return `选项值「${option.value}」重复`
    seen.add(option.value)
  }
  return ''
}

async function submit(): Promise<void> {
  const name = form.name.trim()
  if (!name) {
    ElMessage.warning('字段名称必填')
    return
  }
  if (!editingId.value && !CODE_RE.test(form.code.trim())) {
    ElMessage.warning('字段编码需以小写字母开头，只含小写字母、数字和下划线（2–48 位）')
    return
  }
  const invalidOption = optionError()
  if (invalidOption) {
    ElMessage.warning(invalidOption)
    return
  }
  const options = needsOptions(form.valueType) ? normalizedOptions() : null
  const defaultValue = form.defaultValue.trim() ? form.defaultValue.trim() : null
  // el-select 清空时可能给 ''：契约要 Long / null，别把空串发给后端
  const scopeProjectId =
    typeof form.scopeProjectId === 'number' && Number.isFinite(form.scopeProjectId)
      ? form.scopeProjectId
      : null
  saving.value = true
  try {
    if (editingId.value) {
      await updateField(editingId.value, {
        name,
        required: form.required,
        defaultValue,
        options,
        sortNo: form.sortNo,
      })
      ElMessage.success('字段已更新')
    } else {
      await createField({
        bizType: bizType.value,
        code: form.code.trim(),
        name,
        valueType: form.valueType,
        required: form.required,
        defaultValue,
        options,
        scopeProjectId,
        sortNo: form.sortNo,
      })
      ElMessage.success('字段已创建')
    }
    dialog.value = false
    await load()
  } catch (err) {
    ElMessage.error(customFieldMessage(err))
  } finally {
    saving.value = false
  }
}

async function toggleEnabled(row: CustomFieldDef, value: boolean | string | number): Promise<void> {
  const next = Boolean(value)
  switchingId.value = row.id
  try {
    await enableField(row.id, next)
    row.enabled = next
    ElMessage.success(next ? '字段已启用' : '字段已停用')
  } catch (err) {
    ElMessage.error(customFieldMessage(err))
  } finally {
    switchingId.value = null
  }
}

async function remove(row: CustomFieldDef): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `删除「${row.name}」会同时清空所有对象上该字段已填的值，且不可恢复。`,
      '删除自定义字段',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    const result = await deleteField(row.id)
    const cleared = result.deletedValues ?? 0
    ElMessage.success(cleared > 0 ? `字段已删除，同时清理 ${cleared} 条字段值` : '字段已删除')
    await load()
  } catch (err) {
    ElMessage.error(customFieldMessage(err))
  }
}

watch(bizType, () => {
  void load()
})

onMounted(() => {
  void load()
  void loadProjects()
})
</script>

<template>
  <div class="admin-page">
    <div class="page-head">
      <div>
        <h2>自定义字段</h2>
        <p class="muted">
          给需求、缺陷、任务、用例、发布单、上线单、复盘补充租户自定义属性；字段停用后不再出现在业务表单与筛选中，已填的值保留。
        </p>
      </div>
      <el-button type="primary" @click="openCreate">新建字段</el-button>
    </div>

    <el-tabs v-model="bizType" class="cf-tabs">
      <el-tab-pane v-for="item in BIZ_TABS" :key="item.value" :label="item.label" :name="item.value" />
    </el-tabs>

    <p class="adm-hint cf-summary">
      当前业务对象共 {{ rows.length }} 个字段（启停只影响表单与筛选，不删除历史值）；同一业务对象下字段编码唯一。
    </p>

    <ErrorState v-if="error" :message="error.message" :code="error.code" :status="error.status" @retry="load" />

    <template v-else>
      <el-table v-loading="loading" :data="rows" border row-key="id">
        <el-table-column prop="code" label="编码" width="170">
          <template #default="{ row }">
            <span class="cf-code">{{ row.code }}</span>
          </template>
        </el-table-column>
        <el-table-column label="名称" min-width="200">
          <template #default="{ row }">
            <div class="cf-name">{{ row.name }}</div>
            <div class="adm-hint">{{ scopeLabel(row) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="110">
          <template #default="{ row }">{{ typeLabel(row.valueType) }}</template>
        </el-table-column>
        <el-table-column label="必填" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.required" type="warning" size="small">必填</el-tag>
            <span v-else class="adm-hint">否</span>
          </template>
        </el-table-column>
        <el-table-column label="默认值" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ defaultText(row) }}</template>
        </el-table-column>
        <el-table-column label="选项数" width="90">
          <template #default="{ row }">{{ optionCountText(row) }}</template>
        </el-table-column>
        <el-table-column prop="sortNo" label="排序" width="80" />
        <el-table-column label="启用" width="90">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled"
              :loading="switchingId === row.id"
              @change="toggleEnabled(row, $event)"
            />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <EmptyState
        v-if="!loading && !rows.length"
        title="该业务对象还没有自定义字段"
        description="点右上「新建字段」加第一个；编码建好后不可修改，请先想清楚含义"
      />
    </template>

    <el-dialog v-model="dialog" :title="editingId ? '编辑字段' : '新建字段'" width="640px">
      <el-form label-width="96px">
        <el-form-item label="字段编码" :required="!editingId">
          <el-input
            v-model="form.code"
            :disabled="editingId !== null"
            placeholder="cost_center"
            maxlength="48"
          />
          <p class="adm-hint cf-field-hint">
            {{ editingId ? '编码创建后不可修改（列表筛选参数用 cf_ 前缀 + 编码拼接）' : '小写字母开头，只含小写字母、数字和下划线，如 cost_center' }}
          </p>
        </el-form-item>
        <el-form-item label="字段名称" required>
          <el-input v-model="form.name" placeholder="成本中心" maxlength="64" />
        </el-form-item>
        <el-form-item label="字段类型" :required="!editingId">
          <el-select v-model="form.valueType" :disabled="editingId !== null" style="width: 100%">
            <el-option v-for="item in TYPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value">
              <span>{{ item.label }}</span>
              <span class="adm-hint cf-option-hint">{{ item.hint }}</span>
            </el-option>
          </el-select>
        </el-form-item>
        <el-form-item label="必填">
          <el-switch v-model="form.required" />
          <span class="adm-hint cf-inline-hint">开启后业务保存时缺失会被后端拦下（FIELD_REQUIRED）</span>
        </el-form-item>
        <el-form-item label="默认值">
          <el-select
            v-if="form.valueType === 'SELECT'"
            v-model="form.defaultValue"
            clearable
            placeholder="不设默认值"
            style="width: 100%"
          >
            <el-option
              v-for="option in normalizedOptions()"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <el-input
            v-else
            v-model="form.defaultValue"
            :placeholder="form.valueType === 'MULTI_SELECT' ? '多个用逗号分隔，如 ERP,WMS' : '不设默认值'"
          />
        </el-form-item>
        <el-form-item v-if="needsOptions(form.valueType)" label="选项">
          <div class="cf-options">
            <div v-for="(option, index) in form.options" :key="`opt-${index}`" class="cf-option-row">
              <el-input v-model="option.value" placeholder="选项值（如 ERP / WMS）" class="cf-option-row__value" />
              <el-input v-model="option.label" placeholder="显示名（留空同选项值）" class="cf-option-row__label" />
              <el-button link type="danger" size="small" @click="removeOption(index)">删除</el-button>
            </div>
            <el-button size="small" @click="addOption">+ 添加选项</el-button>
            <p class="adm-hint">选项值创建后不建议改动：已填的值按选项值匹配（FIELD_OPTION_INVALID）。</p>
          </div>
        </el-form-item>
        <el-form-item label="项目范围">
          <el-select
            v-model="form.scopeProjectId"
            :disabled="editingId !== null"
            clearable
            placeholder="留空 = 全租户生效"
            style="width: 100%"
          >
            <el-option v-for="project in projects" :key="project.id" :label="`${project.code} · ${project.name}`" :value="project.id" />
          </el-select>
          <p class="adm-hint cf-field-hint">
            {{ editingId ? '项目范围创建后不可修改' : '选具体项目时只在该项目生效，并覆盖同编码的租户级字段' }}
          </p>
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sortNo" :min="0" :max="9999" :step="10" />
          <span class="adm-hint cf-inline-hint">数字小的排前面</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">{{ editingId ? '保存' : '创建' }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.cf-tabs :deep(.el-tabs__content) {
  display: none;
}

.cf-summary {
  margin: 0 0 8px;
}

.cf-code {
  font-family: var(--font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 12px;
}

.cf-name + .adm-hint {
  font-size: 12px;
}

.cf-field-hint {
  margin: 4px 0 0;
}

.cf-inline-hint {
  margin-left: 8px;
}

.cf-option-hint {
  float: right;
  margin-left: 12px;
}

.cf-options {
  width: 100%;
}

.cf-option-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.cf-option-row__value {
  flex: 0 0 40%;
}

.cf-option-row__label {
  flex: 1;
}
</style>
