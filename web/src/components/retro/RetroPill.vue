<script setup lang="ts">
import { computed } from 'vue'
import {
  retroActionStatusText,
  retroActionTone,
  retroStatusText,
  retroStatusTone,
  retroTriggerText,
  retroTriggerTone,
  retroTypeText,
  retroTypeTone,
  type RetroTone,
} from '@/api/retrospectives'

/**
 * 复盘 pill（DESIGN §7.3 / UI-STYLE）：浅底 + 同色文字 + 6px 方角，高度 20。
 *
 * 不复用 `StatusPill`：那套走字典的 `StatusKind`，不认识复盘枚举，
 * 未知值会把 `IN_PROGRESS` 去下划线显示成英文；这里四类枚举各自有中文表。
 */
const props = withDefaults(
  defineProps<{
    kind: 'status' | 'type' | 'trigger' | 'action' | 'overdue'
    value?: string | null
    label?: string
    size?: 'sm' | 'md'
  }>(),
  { value: '', label: '', size: 'md' },
)

const text = computed(() => {
  if (props.label) return props.label
  switch (props.kind) {
    case 'status':
      return retroStatusText(props.value)
    case 'type':
      return retroTypeText(props.value)
    case 'trigger':
      return retroTriggerText(props.value)
    case 'action':
      return retroActionStatusText(props.value)
    default:
      return '逾期'
  }
})

const tone = computed<RetroTone>(() => {
  switch (props.kind) {
    case 'status':
      return retroStatusTone(props.value ?? '')
    case 'type':
      return retroTypeTone(props.value ?? '')
    case 'trigger':
      return retroTriggerTone(props.value ?? '')
    case 'action':
      return retroActionTone(props.value ?? '')
    default:
      return 'danger'
  }
})
</script>

<template>
  <span class="retro-pill" :class="[`retro-pill--${tone}`, { 'retro-pill--sm': size === 'sm' }]">
    {{ text }}
  </span>
</template>

<style scoped>
.retro-pill {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: var(--r-ctl, 6px);
  font-size: 12px;
  font-weight: 500;
  line-height: 18px;
  white-space: nowrap;
}
.retro-pill--sm {
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
}
.retro-pill--primary {
  background: var(--color-primary-light, #eaf1fd);
  color: var(--color-primary, #2b6fe5);
}
.retro-pill--success {
  background: var(--color-success-bg, #e8f7ec);
  color: var(--success-ink, #1f9d45);
}
.retro-pill--warning {
  background: var(--color-warning-bg, #fff7e6);
  color: var(--warning-ink, #c77700);
}
.retro-pill--danger {
  background: var(--color-danger-bg, #fdecec);
  color: var(--danger-ink, #d9363e);
}
.retro-pill--info {
  background: var(--color-info-bg, #f2f3f5);
  color: var(--info-ink, #4e5969);
}
.retro-pill--neutral {
  background: var(--color-info-bg, #f2f3f5);
  color: var(--text-muted-aa, #86909c);
}
</style>
