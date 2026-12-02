<script setup lang="ts">
/**
 * 登记 / 改处置弹层（R55 / DESIGN-LEGACY-DEFECT §4.3-4.4、§5）。
 *
 * 规则与错误码全部在服务端裁决，这里只做三件前端该做的事：
 * 1. 把「会造成 409 的选项」提前解释清楚（P0/P1 禁 WAIVE、顺延必须选未发布版本）；
 * 2. 提交后把 §5 错误码翻成人话**内联**展示（409 不弹 toast，弹窗不关，用户可原地改）；
 * 3. 成功后交给父级刷新列表与 KPI（`saved`），组件自身不缓存业务数据。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/client'
import { listReleases } from '@/api/req'
import {
  createDisposition,
  DISPOSITION_MEASURES,
  dispositionErrorText,
  isEndpointMissing,
  MEASURE_HINT,
  MEASURE_LABEL,
  updateDisposition,
} from '@/api/legacyDefects'
import type {
  DispositionMeasure,
  DispositionPayload,
  LegacyDefectDisposition,
  LegacyDefectRef,
} from '@/api/legacyDefects'
import type { ReleaseRow } from '@/api/types'
import PriorityDot from '@/components/PriorityDot.vue'
import StatusPill from '@/components/StatusPill.vue'

const MIN_WAIVE_REASON = 10

const props = defineProps<{
  modelValue: boolean
  defect: LegacyDefectRef | null
  /** 非空 = 改处置（PUT /defects/dispositions/{id}）；空 = 登记（POST /defects/{id}/disposition） */
  disposition?: LegacyDefectDisposition | null
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'saved', payload: { mode: 'create' | 'edit' }): void
}>()

const form = reactive({
  measure: '' as DispositionMeasure | '',
  reason: '',
  closingCondition: '',
  dueDate: '',
  targetReleaseId: '',
})

const error = ref('')
const fieldError = ref('')
const submitting = ref(false)

const releases = ref<ReleaseRow[]>([])
const releasesLoading = ref(false)
const releasesError = ref('')
let releasesLoaded = false

const isEdit = computed(() => Boolean(props.disposition))
const title = computed(() => (isEdit.value ? '改处置' : '登记遗留处置'))

/** P0/P1 一律禁豁免：服务端 409 WAIVE_FORBIDDEN_SEVERITY，前端提前把选项关掉并说明原因 */
const waiveBlocked = computed(() => {
  const severity = String(props.defect?.severity ?? '').toUpperCase()
  return severity === 'P0' || severity === 'P1'
})

const reasonLength = computed(() => form.reason.trim().length)
const waiveReasonShort = computed(
  () => form.measure === 'WAIVE' && reasonLength.value < MIN_WAIVE_REASON,
)

/** 顺延目标：未发布、不同于缺陷当前版本；CANCELLED 选了也没意义，一并排除 */
const targetReleaseOptions = computed(() => {
  const currentId = props.defect?.releaseId ?? null
  return releases.value.filter((release) => {
    if (currentId !== null && release.id === currentId) return false
    if (release.status === 'PUBLISHED' || release.status === 'CANCELLED') return false
    return true
  })
})

const submitDisabled = computed(
  () => submitting.value || !props.defect || (form.measure === 'WAIVE' && (waiveBlocked.value || waiveReasonShort.value)),
)

function reset(): void {
  const current = props.disposition
  form.measure = (current?.measure as DispositionMeasure) ?? ''
  form.reason = current?.reason ?? ''
  form.closingCondition = current?.closingCondition ?? ''
  form.dueDate = current?.dueDate ?? ''
  form.targetReleaseId = current?.targetReleaseId ? String(current.targetReleaseId) : ''
  error.value = ''
  fieldError.value = ''
}

function close(): void {
  emit('update:modelValue', false)
}

function pickMeasure(measure: DispositionMeasure): void {
  if (measure === 'WAIVE' && waiveBlocked.value) return
  if (form.measure === measure) return
  form.measure = measure
  fieldError.value = ''
  if (measure !== 'DEFER_TO_RELEASE') form.targetReleaseId = ''
  if (measure === 'DEFER_TO_RELEASE') void loadReleases()
}

async function loadReleases(): Promise<void> {
  if (releasesLoaded || releasesLoading.value) return
  releasesLoading.value = true
  releasesError.value = ''
  try {
    const page = await listReleases({ page: 1, size: 100 })
    releases.value = page.items ?? []
    releasesLoaded = true
  } catch (caught) {
    const apiError = caught instanceof ApiError ? caught : null
    releasesError.value = isEndpointMissing(apiError)
      ? '版本列表接口尚未就绪，暂不能选择目标版本'
      : apiError?.message || '版本列表加载失败，暂不能选择目标版本'
  } finally {
    releasesLoading.value = false
  }
}

function validate(): string {
  if (!props.defect) return '未选择缺陷'
  if (!form.measure) return '请先选择一种处置措施（立刻修复 / 顺延版本 / 豁免放行）'
  if (form.measure === 'WAIVE' && waiveBlocked.value) {
    return 'P0/P1 缺陷不允许豁免放行，请改选「立刻修复」或「顺延版本」'
  }
  if (form.measure === 'DEFER_TO_RELEASE') {
    if (!form.targetReleaseId) return '顺延版本必须选择目标版本（未发布且不同于当前版本）'
  }
  if (!form.reason.trim()) return '请填写处置原因'
  if (form.measure === 'WAIVE' && reasonLength.value < MIN_WAIVE_REASON) {
    return `豁免原因至少 ${MIN_WAIVE_REASON} 个字（当前 ${reasonLength.value} 个字）`
  }
  if (!form.closingCondition.trim()) return '请填写关闭条件（满足什么条件算处置完成）'
  if (!form.dueDate) return '请选择期望关闭日期'
  return ''
}

async function submit(): Promise<void> {
  if (submitDisabled.value) return
  const message = validate()
  if (message) {
    fieldError.value = message
    error.value = ''
    return
  }
  const payload: DispositionPayload = {
    measure: form.measure,
    reason: form.reason.trim(),
    closingCondition: form.closingCondition.trim(),
    dueDate: form.dueDate,
    targetReleaseId: form.measure === 'DEFER_TO_RELEASE' ? Number(form.targetReleaseId) : null,
  }
  submitting.value = true
  fieldError.value = ''
  error.value = ''
  try {
    if (props.disposition) {
      await updateDisposition(props.disposition.id, payload)
      ElMessage.success('处置已更新')
      emit('saved', { mode: 'edit' })
    } else {
      await createDisposition(props.defect!.id, payload)
      ElMessage.success('处置已登记')
      emit('saved', { mode: 'create' })
    }
    close()
  } catch (caught) {
    // 409/400/404 全部内联：弹窗保持打开，用户可原地修正；不弹 toast（会随弹窗关闭丢失上下文）
    error.value = dispositionErrorText(caught)
  } finally {
    submitting.value = false
  }
}

watch(
  () => [props.modelValue, props.defect?.id, props.disposition?.id] as const,
  ([open]) => {
    if (!open) return
    reset()
    // 只有顺延才需要目标版本，避免为其它措施白拉一次版本列表
    if (props.disposition?.measure === 'DEFER_TO_RELEASE') void loadReleases()
  },
)
</script>

<template>
  <el-dialog
    :model-value="props.modelValue"
    :title="title"
    width="620px"
    :close-on-click-modal="false"
    append-to-body
    @update:model-value="close"
  >
    <div v-if="props.defect" class="ld-target">
      <span class="t-code">{{ props.defect.code }}</span>
      <span class="ld-target__title">{{ props.defect.title }}</span>
      <PriorityDot :value="props.defect.severity" />
      <StatusPill kind="defect" :value="props.defect.status" size="sm" />
    </div>

    <div v-if="error" class="dl-conflict ld-banner" role="alert">
      <span aria-hidden="true">✕</span>
      <span>{{ error }}</span>
    </div>
    <p v-else-if="fieldError" class="ld-field-error" role="alert">{{ fieldError }}</p>

    <div class="ld-section">
      <div class="ld-label">处置措施 <span class="ld-required">*</span></div>
      <div class="ld-segs" role="radiogroup" aria-label="处置措施">
        <button
          v-for="measure in DISPOSITION_MEASURES"
          :key="measure"
          type="button"
          class="ld-seg"
          :class="[
            `is-${measure.toLowerCase()}`,
            { 'is-active': form.measure === measure, 'is-blocked': measure === 'WAIVE' && waiveBlocked },
          ]"
          :aria-pressed="form.measure === measure"
          :disabled="submitting || (measure === 'WAIVE' && waiveBlocked)"
          :title="measure === 'WAIVE' && waiveBlocked ? 'P0/P1 缺陷不允许豁免放行' : MEASURE_HINT[measure]"
          @click="pickMeasure(measure)"
        >
          {{ MEASURE_LABEL[measure] }}
        </button>
      </div>
      <p v-if="form.measure" class="ld-hint">{{ MEASURE_HINT[form.measure] }}</p>
      <p v-if="waiveBlocked" class="ld-block-note">
        P0/P1 缺陷不允许豁免放行（服务端会以 409 <span class="t-code">WAIVE_FORBIDDEN_SEVERITY</span> 拒绝）。
      </p>
    </div>

    <div v-if="form.measure === 'DEFER_TO_RELEASE'" class="ld-section">
      <div class="ld-label">目标版本 <span class="ld-required">*</span></div>
      <el-select
        v-model="form.targetReleaseId"
        filterable
        clearable
        class="ld-full"
        :loading="releasesLoading"
        :disabled="submitting"
        placeholder="选择未发布的目标版本"
      >
        <el-option
          v-for="release in targetReleaseOptions"
          :key="release.id"
          :label="`${release.name}（${release.status}）`"
          :value="String(release.id)"
        />
      </el-select>
      <p v-if="releasesError" class="ld-block-note">{{ releasesError }}</p>
      <p v-else-if="!releasesLoading && !targetReleaseOptions.length" class="ld-block-note">
        当前没有可选目标版本：只能顺延到未发布、且不同于缺陷所属版本的版本。
      </p>
      <p v-else class="ld-hint">目标版本必须是未发布版本，服务端会再按 TARGET_RELEASE_INVALID 复核。</p>
    </div>

    <div class="ld-section">
      <div class="ld-label">
        原因 <span class="ld-required">*</span>
        <span v-if="form.measure === 'WAIVE'" class="ld-label__extra">豁免需至少 {{ MIN_WAIVE_REASON }} 字</span>
      </div>
      <el-input
        v-model="form.reason"
        type="textarea"
        :rows="3"
        maxlength="500"
        show-word-limit
        :disabled="submitting"
        :placeholder="
          form.measure === 'WAIVE'
            ? '写清为什么可以带条件放行（至少 10 个字，会随处置记录留档）'
            : '写清判断依据：影响面、临时规避手段或修复计划'
        "
      />
      <p v-if="waiveReasonShort" class="ld-need">
        还需 {{ MIN_WAIVE_REASON - reasonLength }} 字（当前 {{ reasonLength }} 字）
      </p>
    </div>

    <div class="ld-section">
      <div class="ld-label">关闭条件 <span class="ld-required">*</span></div>
      <el-input
        v-model="form.closingCondition"
        type="textarea"
        :rows="2"
        maxlength="300"
        show-word-limit
        :disabled="submitting"
        placeholder="满足什么条件可以认为这条处置完成（如「目标版本回归通过」）"
      />
    </div>

    <div class="ld-section">
      <div class="ld-label">期望关闭日期 <span class="ld-required">*</span></div>
      <el-date-picker
        v-model="form.dueDate"
        type="date"
        value-format="YYYY-MM-DD"
        class="ld-full"
        :disabled="submitting"
        placeholder="选择日期"
      />
      <p class="ld-hint">截止日早于今天且仍在案 → 该处置计入「逾期」。</p>
    </div>

    <template #footer>
      <el-button :disabled="submitting" @click="close">取消</el-button>
      <el-button type="primary" :loading="submitting" :disabled="submitDisabled" @click="submit">
        {{ isEdit ? '保存处置' : '登记处置' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.ld-target {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  background: var(--bg-table-head);
  font-size: 13px;
}

.ld-target__title {
  color: var(--text-title);
  font-weight: 500;
  overflow-wrap: anywhere;
}

.ld-banner {
  margin-top: 10px;
}

.ld-field-error {
  margin: 10px 0 0;
  padding: 8px 10px;
  border-left: 2px solid var(--color-danger);
  border-radius: var(--r-ctl);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 12px;
  line-height: 18px;
}

.ld-section {
  margin-top: 14px;
}

.ld-label {
  display: flex;
  align-items: baseline;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 13px;
  color: var(--text-title);
}

.ld-label__extra {
  font-size: 12px;
  color: var(--text-muted-aa);
}

.ld-required {
  color: var(--color-danger);
}

.ld-full {
  width: 100%;
}

.ld-segs {
  display: inline-flex;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  overflow: hidden;
  width: fit-content;
  max-width: 100%;
}

.ld-seg {
  border: none;
  border-right: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--text-body);
  font-size: 12px;
  padding: 6px 16px;
  cursor: pointer;
  transition: background var(--t-color) var(--ease), color var(--t-color) var(--ease);
}

.ld-seg:last-child {
  border-right: none;
}

.ld-seg:hover:not(:disabled) {
  background: var(--bg-hover);
}

.ld-seg.is-active.is-fix_now {
  background: var(--color-success-bg);
  color: var(--success-ink);
  font-weight: 600;
}

.ld-seg.is-active.is-defer_to_release {
  background: var(--color-warning-bg);
  color: var(--warning-ink);
  font-weight: 600;
}

.ld-seg.is-active.is-waive {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-weight: 600;
}

.ld-seg:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.ld-seg.is-blocked {
  text-decoration: line-through;
}

.ld-hint {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 18px;
}

.ld-block-note {
  margin: 6px 0 0;
  padding: 6px 8px;
  border-left: 2px solid var(--color-danger);
  border-radius: var(--r-ctl);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 12px;
  line-height: 18px;
}

.ld-need {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--danger-ink);
}
</style>
