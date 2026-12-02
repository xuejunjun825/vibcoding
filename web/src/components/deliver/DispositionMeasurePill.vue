<script setup lang="ts">
import { computed } from 'vue'
import { MEASURE_LABEL, MEASURE_TONE } from '@/api/legacyDefects'

/**
 * 处置措施 pill（R55）。
 *
 * 复用不了 `StatusPill`：措施枚举不在服务端词典（dict.ts）里；
 * 视觉口径与 StatusPill / SprintStatusPill 一致（高 20 / padding 0 8 / 12px / 6px 方角浅底 + 同色文字），
 * 文案与色调的唯一来源是 `legacyDefects.ts` 的 MEASURE_LABEL / MEASURE_TONE。
 */
const props = withDefaults(
  defineProps<{
    measure?: string | null
    size?: 'sm' | 'md'
  }>(),
  { measure: '', size: 'md' },
)

const label = computed(() => {
  if (!props.measure) return '未登记'
  return MEASURE_LABEL[props.measure] ?? props.measure
})

const tone = computed(() => (props.measure ? MEASURE_TONE[props.measure] ?? 'default' : 'none'))
</script>

<template>
  <span class="ld-pill" :class="[`ld-pill--${tone}`, { 'ld-pill--sm': props.size === 'sm' }]">
    {{ label }}
  </span>
</template>

<style scoped>
.ld-pill {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: var(--r-ctl);
  font-size: 12px;
  font-weight: 500;
  line-height: 18px;
  white-space: nowrap;
}

.ld-pill--sm {
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
}

.ld-pill--none {
  background: var(--bg-table-head);
  color: var(--text-muted-aa);
  border-color: var(--border);
  font-weight: 400;
}

.ld-pill--default {
  background: var(--color-info-bg);
  color: var(--info-ink);
}

.ld-pill--success {
  background: var(--color-success-bg);
  color: var(--success-ink);
}

.ld-pill--warning {
  background: var(--color-warning-bg);
  color: var(--warning-ink);
}

.ld-pill--danger {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}
</style>
