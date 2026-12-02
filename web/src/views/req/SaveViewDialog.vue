<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { PoolViewScope } from '@/api/poolViews'

/**
 * r54 · 保存需求池视图。
 *
 * 交互约定：
 * - 范围默认 PRIVATE（仅自己可见）；SHARED 只对 PLATFORM_ADMIN / PMO 开放，
 *   非管理员看到的是**禁用说明**而不是消失，避免「为什么别人有共享」的疑问。
 * - 服务端错误由父组件映射成中文后经 `errorText` 传入（重名 409 / 非属主 403 /
 *   INVALID_VIEW_DEFINITION 400），弹层不关闭、不清空输入，用户改完直接重试。
 * - 仅 PRIVATE 可设默认（DESIGN §3.1 不变式）：切到 SHARED 时自动取消并禁用。
 */
const props = withDefaults(
  defineProps<{
    modelValue: boolean
    /** PLATFORM_ADMIN / PMO 才可选 SHARED */
    canShare?: boolean
    saving?: boolean
    /** 父组件已翻译好的中文错误 */
    errorText?: string
    /** 「保存为新视图」时预填的名称 */
    initialName?: string
    /** 将保存的筛选条件摘要，例如「3 个筛选条件」 */
    summary?: string
  }>(),
  {
    canShare: false,
    saving: false,
    errorText: '',
    initialName: '',
    summary: '',
  },
)

const emit = defineEmits<{
  (event: 'update:modelValue', value: boolean): void
  (event: 'submit', payload: { name: string; scope: PoolViewScope; isDefault: boolean }): void
}>()

const name = ref('')
const scope = ref<PoolViewScope>('PRIVATE')
const isDefault = ref(false)

const open = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const trimmedName = computed(() => name.value.trim())
const nameError = computed(() => {
  if (!trimmedName.value) return ''
  if (trimmedName.value.length > 64) return '视图名称最长 64 字（服务端列 VARCHAR(64)）'
  return ''
})
const canSubmit = computed(
  () => Boolean(trimmedName.value) && trimmedName.value.length <= 64 && !props.saving,
)
const submitHint = computed(() => {
  if (!trimmedName.value) return '先填写视图名称'
  if (trimmedName.value.length > 64) return '视图名称最长 64 字'
  return ''
})
const shareHint = computed(() =>
  props.canShare ? '' : '共享视图仅平台管理员 / PMO 可创建；你仍可保存为私有视图',
)
const defaultHint = computed(() =>
  scope.value === 'SHARED' ? '仅私有视图可设为默认（DESIGN §3.1）' : '',
)

watch(
  () => [props.modelValue, props.initialName] as const,
  ([visible, initialName]) => {
    if (!visible) return
    name.value = initialName || ''
    scope.value = 'PRIVATE'
    isDefault.value = false
  },
  { immediate: true },
)

function onScopeChange(value: unknown): void {
  scope.value = value === 'SHARED' ? 'SHARED' : 'PRIVATE'
  if (scope.value === 'SHARED') isDefault.value = false
}

function submit(): void {
  if (!canSubmit.value) return
  emit('submit', {
    name: trimmedName.value,
    scope: scope.value,
    isDefault: scope.value === 'PRIVATE' && isDefault.value,
  })
}
</script>

<template>
  <el-dialog v-model="open" title="保存为视图" :width="460" append-to-body>
    <div class="save-view">
      <p class="save-view__lead">
        把当前筛选条件保存成视图，下次从「视图」下拉一键应用；筛选条件只保存在视图定义里，不改动任何需求。
      </p>

      <label class="save-view__field">
        <span class="save-view__label">视图名称</span>
        <el-input
          v-model="name"
          maxlength="64"
          show-word-limit
          placeholder="例如：我的待评审"
          @keyup.enter="submit"
        />
        <span v-if="nameError" class="save-view__error">{{ nameError }}</span>
      </label>

      <div class="save-view__field">
        <span class="save-view__label">范围</span>
        <el-radio-group :model-value="scope" @change="onScopeChange">
          <el-radio value="PRIVATE">私有（仅自己可见）</el-radio>
          <el-radio value="SHARED" :disabled="!canShare">共享（同租户可见）</el-radio>
        </el-radio-group>
        <span v-if="shareHint" class="save-view__hint">{{ shareHint }}</span>
      </div>

      <div class="save-view__field">
        <el-checkbox
          v-model="isDefault"
          :disabled="scope === 'SHARED'"
          label="设为我的默认视图"
        />
        <span v-if="defaultHint" class="save-view__hint">{{ defaultHint }}</span>
      </div>

      <p v-if="summary" class="save-view__hint">将保存：{{ summary }}（排序与列沿用页面默认）</p>

      <el-alert
        v-if="errorText"
        type="error"
        :title="errorText"
        :closable="false"
        show-icon
        class="save-view__alert"
      />
    </div>

    <template #footer>
      <el-button @click="open = false">取消</el-button>
      <el-button
        type="primary"
        :disabled="!canSubmit"
        :loading="saving"
        :title="submitHint"
        @click="submit"
      >
        保存视图
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.save-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.save-view__lead {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-body);
}
.save-view__field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.save-view__label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-title);
}
.save-view__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-muted-aa);
}
.save-view__error {
  font-size: 12px;
  color: var(--color-danger);
}
.save-view__alert {
  margin-top: 2px;
}
</style>
