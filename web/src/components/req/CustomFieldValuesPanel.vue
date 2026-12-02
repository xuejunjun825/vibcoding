<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import { listDictionaryUsers, type DictionaryUser } from '@/api/dictionaries'
import {
  customFieldMessage,
  effectiveFields,
  getValues,
  putValues,
  type BizType,
  type CustomFieldDef,
  type CustomFieldValueMap,
} from '@/api/customFields'
import ErrorState from '@/components/ErrorState.vue'

/**
 * 扩展信息（R50）：按 `effectiveFields(bizType, projectId)` 渲染租户自定义字段，
 * 保存走 `putValues` 全量替换（缺的 code 视为清空）。
 *
 * 可选探测：effective/values 都是 silentForbidden，403/404 时整区隐藏；
 * 其它错误在区内联 ErrorState，不整页跳。
 */
const props = withDefaults(
  defineProps<{
    bizType: BizType
    bizId: number | string
    projectId?: number | null
    /** 只读态（如复盘关闭后）：隐藏保存按钮、控件禁用，值仍然展示 */
    readonly?: boolean
  }>(),
  { projectId: null, readonly: false },
)

type Draft = string | number | string[] | null

const fields = ref<CustomFieldDef[]>([])
const users = ref<DictionaryUser[]>([])
const draft = reactive<Record<string, Draft>>({})
const loading = ref(false)
const saving = ref(false)
const hideAll = ref(false)
const loadError = ref<{ message: string; code?: string; status?: number } | null>(null)

const visible = computed(() => !hideAll.value && fields.value.length > 0)

function isSilent(error: unknown): boolean {
  if (error instanceof ApiError) {
    return error.isForbidden || error.status === 403 || error.status === 404
  }
  const status = (error as { status?: number } | null)?.status
  return status === 403 || status === 404
}

function fillDraft(field: CustomFieldDef, raw: unknown): void {
  const fallback = raw === null || raw === undefined || raw === '' ? field.defaultValue : raw
  if (field.valueType === 'MULTI_SELECT') {
    if (Array.isArray(fallback)) {
      draft[field.code] = fallback.map((item) => String(item))
      return
    }
    if (typeof fallback === 'string' && fallback.trim()) {
      draft[field.code] = fallback
        .split(',')
        .map((item) => item.trim())
        .filter(Boolean)
      return
    }
    draft[field.code] = []
    return
  }
  if (field.valueType === 'NUMBER') {
    if (fallback === null || fallback === undefined || fallback === '') {
      draft[field.code] = null
      return
    }
    const parsed = Number(fallback)
    draft[field.code] = Number.isFinite(parsed) ? parsed : null
    return
  }
  draft[field.code] = fallback === null || fallback === undefined ? '' : String(fallback)
}

function applyValues(values: CustomFieldValueMap | undefined): void {
  for (const field of fields.value) {
    fillDraft(field, values?.[field.code])
  }
}

function asText(code: string): string {
  const value = draft[code]
  if (typeof value === 'string') return value
  if (value === null || value === undefined) return ''
  return Array.isArray(value) ? value.join(',') : String(value)
}

function asNumber(code: string): number | null {
  const value = draft[code]
  return typeof value === 'number' ? value : null
}

function asList(code: string): string[] {
  const value = draft[code]
  return Array.isArray(value) ? value : []
}

function setDraft(code: string, value: Draft): void {
  draft[code] = value
}

function optionsOf(field: CustomFieldDef): Array<{ value: string; label: string }> {
  return (field.options ?? []).map((option) => ({ value: option.value, label: option.label }))
}

function isEmpty(field: CustomFieldDef): boolean {
  const value = draft[field.code]
  if (field.valueType === 'MULTI_SELECT') return !Array.isArray(value) || value.length === 0
  if (field.valueType === 'NUMBER') return value === null || value === undefined
  return typeof value !== 'string' || value.trim() === ''
}

function buildPayload(): CustomFieldValueMap {
  const payload: CustomFieldValueMap = {}
  for (const field of fields.value) {
    const value = draft[field.code]
    if (field.valueType === 'MULTI_SELECT') {
      const list = Array.isArray(value) ? value.filter(Boolean) : []
      payload[field.code] = list.length ? list : null
      continue
    }
    if (field.valueType === 'NUMBER') {
      payload[field.code] = typeof value === 'number' && Number.isFinite(value) ? value : null
      continue
    }
    const text = typeof value === 'string' ? value.trim() : value === null || value === undefined ? '' : String(value)
    payload[field.code] = text === '' ? null : text
  }
  return payload
}

async function load(): Promise<void> {
  loading.value = true
  loadError.value = null
  hideAll.value = false
  try {
    const [defs, values] = await Promise.all([
      effectiveFields(props.bizType, props.projectId),
      getValues(props.bizType, props.bizId).catch((error: unknown) => {
        if (isSilent(error)) return undefined
        throw error
      }),
    ])
    fields.value = defs
    applyValues(values)
    if (defs.some((field) => field.valueType === 'USER') && !users.value.length) {
      try {
        users.value = (await listDictionaryUsers()) ?? []
      } catch {
        // 人员字段降级：下拉为空，仍可保存为空值；不因字典不可用而隐藏整区
        users.value = []
      }
    }
  } catch (error) {
    fields.value = []
    if (isSilent(error)) {
      hideAll.value = true
      return
    }
    loadError.value = {
      message: (error as Error).message || '扩展信息加载失败',
      code: (error as { code?: string }).code,
      status: (error as { status?: number }).status,
    }
  } finally {
    loading.value = false
  }
}

async function save(): Promise<void> {
  const missing = fields.value.find((field) => field.required && isEmpty(field))
  if (missing) {
    ElMessage.warning(`「${missing.name}」为必填`)
    return
  }
  saving.value = true
  try {
    const saved = await putValues(props.bizType, props.bizId, buildPayload())
    if (Object.keys(saved).length) applyValues(saved)
    ElMessage.success('扩展信息已保存')
  } catch (error) {
    ElMessage.error(customFieldMessage(error))
  } finally {
    saving.value = false
  }
}

watch(
  () => [props.bizType, props.bizId, props.projectId] as const,
  () => {
    void load()
  },
)

onMounted(() => {
  void load()
})
</script>

<template>
  <section v-if="visible" class="surface surface--pad cf-panel" data-test="custom-fields-panel">
    <div class="cf-panel__head">
      <div>
        <h3 class="cf-panel__title">扩展信息</h3>
        <p class="cf-panel__hint">
          本租户为本业务对象配置的自定义属性；带 <em class="cf-req">*</em> 的必填。保存时整体提交，清空的字段会被移除。
          <template v-if="props.readonly">当前对象已关闭或你没有编辑权限，本区只读。</template>
        </p>
      </div>
      <el-button
        v-if="!props.readonly"
        type="primary"
        size="small"
        :loading="saving"
        :disabled="loading"
        @click="save"
      >
        保存扩展信息
      </el-button>
    </div>

    <ErrorState
      v-if="loadError"
      compact
      :message="loadError.message"
      :code="loadError.code"
      :status="loadError.status"
      @retry="load"
    />

    <div v-else v-loading="loading" class="cf-grid">
      <div v-for="field in fields" :key="field.id" class="cf-item">
        <label class="cf-item__label" :for="`cf-${field.code}`">
          {{ field.name }}
          <em v-if="field.required" class="cf-req">*</em>
          <span class="cf-item__type">{{ field.valueType }}</span>
        </label>

        <el-input
          v-if="field.valueType === 'TEXT'"
          :id="`cf-${field.code}`"
          :model-value="asText(field.code)"
          :disabled="props.readonly"
          maxlength="200"
          @update:model-value="setDraft(field.code, $event)"
        />

        <el-input
          v-else-if="field.valueType === 'TEXTAREA'"
          :id="`cf-${field.code}`"
          :model-value="asText(field.code)"
          type="textarea"
          :rows="3"
          :disabled="props.readonly"
          maxlength="2000"
          @update:model-value="setDraft(field.code, $event)"
        />

        <el-input-number
          v-else-if="field.valueType === 'NUMBER'"
          :id="`cf-${field.code}`"
          :model-value="asNumber(field.code)"
          :disabled="props.readonly"
          controls-position="right"
          style="width: 100%"
          @update:model-value="setDraft(field.code, $event as number | null)"
        />

        <el-date-picker
          v-else-if="field.valueType === 'DATE'"
          :id="`cf-${field.code}`"
          :model-value="asText(field.code)"
          type="date"
          :disabled="props.readonly"
          value-format="YYYY-MM-DD"
          placeholder="选择日期"
          style="width: 100%"
          @update:model-value="setDraft(field.code, $event as string | null)"
        />

        <el-select
          v-else-if="field.valueType === 'SELECT'"
          :id="`cf-${field.code}`"
          :model-value="asText(field.code)"
          :disabled="props.readonly"
          clearable
          placeholder="请选择"
          style="width: 100%"
          @update:model-value="setDraft(field.code, $event as string | null)"
        >
          <el-option v-for="option in optionsOf(field)" :key="option.value" :label="option.label" :value="option.value" />
        </el-select>

        <el-select
          v-else-if="field.valueType === 'MULTI_SELECT'"
          :id="`cf-${field.code}`"
          :model-value="asList(field.code)"
          :disabled="props.readonly"
          multiple
          clearable
          collapse-tags
          placeholder="可多选"
          style="width: 100%"
          @update:model-value="setDraft(field.code, $event as string[])"
        >
          <el-option v-for="option in optionsOf(field)" :key="option.value" :label="option.label" :value="option.value" />
        </el-select>

        <el-select
          v-else-if="field.valueType === 'USER'"
          :id="`cf-${field.code}`"
          :model-value="asText(field.code)"
          :disabled="props.readonly"
          clearable
          filterable
          placeholder="选择人员"
          style="width: 100%"
          @update:model-value="setDraft(field.code, $event as string | null)"
        >
          <el-option
            v-for="user in users"
            :key="user.id"
            :label="`${user.name}（${user.username}）`"
            :value="String(user.id)"
          />
        </el-select>

        <el-input v-else :id="`cf-${field.code}`" :model-value="asText(field.code)" disabled placeholder="不支持的字段类型" />

        <p v-if="field.valueType === 'USER' && !users.length" class="cf-item__hint">
          人员字典暂不可用，可直接留空保存；恢复后重新打开本页再填。
        </p>
      </div>
    </div>
  </section>
</template>

<style scoped>
.cf-panel {
  margin-top: 12px;
}

.cf-panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.cf-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.cf-panel__hint {
  margin: 4px 0 0;
  color: var(--text-muted-aa, #6b7280);
  font-size: 12px;
  line-height: 1.6;
}

.cf-req {
  color: var(--danger, #d14343);
  font-style: normal;
}

.cf-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 12px 16px;
}

.cf-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.cf-item__label {
  font-size: 12px;
  color: var(--text-muted-aa, #6b7280);
}

.cf-item__type {
  margin-left: 6px;
  font-size: 10px;
  letter-spacing: 0.04em;
  opacity: 0.7;
}

.cf-item__hint {
  margin: 0;
  font-size: 11px;
  color: var(--text-muted-aa, #6b7280);
}
</style>
