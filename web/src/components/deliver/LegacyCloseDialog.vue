<script setup lang="ts">
/**
 * 处置结案弹层（R55）。
 *
 * 为什么不用全局 `ConfirmDialog`：结案会撞服务端 409（如已被联动结案 / 状态不符），
 * 而 ConfirmDialog 只在组件内部校验，父级拿到的错误无法回显；这里自建 el-dialog，
 * 把错误码文案**内联**在弹窗里（409 不弹 toast 的约定同样适用）。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { closeDisposition, dispositionErrorText } from '@/api/legacyDefects'
import type { LegacyDefectDisposition } from '@/api/legacyDefects'
import { formatDate } from '@/utils/format'
import DispositionMeasurePill from '@/components/deliver/DispositionMeasurePill.vue'

const props = defineProps<{
  modelValue: boolean
  disposition: LegacyDefectDisposition | null
  /** 缺陷编号，仅用于标题里定位（可空） */
  defectCode?: string
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'saved'): void
}>()

const note = ref('')
const error = ref('')
const submitting = ref(false)

const title = computed(() =>
  props.defectCode ? `结案处置 · ${props.defectCode}` : '结案遗留处置',
)

function close(): void {
  emit('update:modelValue', false)
}

async function submit(): Promise<void> {
  if (!props.disposition) return
  submitting.value = true
  error.value = ''
  try {
    await closeDisposition(props.disposition.id, note.value.trim() || undefined)
    ElMessage.success('处置已结案')
    emit('saved')
    close()
  } catch (caught) {
    error.value = dispositionErrorText(caught)
  } finally {
    submitting.value = false
  }
}

watch(
  () => [props.modelValue, props.disposition?.id] as const,
  ([open]) => {
    if (!open) return
    note.value = ''
    error.value = ''
  },
)
</script>

<template>
  <el-dialog
    :model-value="props.modelValue"
    :title="title"
    width="460px"
    :close-on-click-modal="false"
    append-to-body
    @update:model-value="close"
  >
    <div v-if="props.disposition" class="lcd-target">
      <DispositionMeasurePill :measure="props.disposition.measure" />
      <span class="lcd-target__due">截止 {{ formatDate(props.disposition.dueDate) || '—' }}</span>
    </div>

    <p class="dl-hint">
      结案后该处置不再计入逾期；缺陷本身的状态不变，仍由缺陷流转决定是否关闭。
    </p>

    <div v-if="error" class="dl-conflict lcd-error" role="alert">
      <span aria-hidden="true">✕</span>
      <span>{{ error }}</span>
    </div>

    <el-input
      v-model="note"
      type="textarea"
      :rows="3"
      maxlength="300"
      show-word-limit
      :disabled="submitting"
      placeholder="结案说明（可选）：如「目标版本回归通过，随版本关闭」"
    />

    <template #footer>
      <el-button :disabled="submitting" @click="close">取消</el-button>
      <el-button type="primary" :loading="submitting" :disabled="!props.disposition" @click="submit">
        确认结案
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.lcd-target {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  margin-bottom: 8px;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  background: var(--bg-table-head);
}

.lcd-target__due {
  font-size: 12px;
  color: var(--text-muted-aa);
}

.lcd-error {
  margin: 10px 0;
}
</style>
