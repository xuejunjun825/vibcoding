<script setup lang="ts">
import { computed } from 'vue'
import { sprintStatusMeta } from '@/views/deliver/sprintMeta'

/**
 * 迭代状态 pill（R53）。
 *
 * 复用不了 `StatusPill`：那张表的 kind 必须存在于服务端词典（dict.ts），迭代三态不在词典里。
 * 视觉口径仍与 `StatusPill` 一致（高 20 / padding 0 8 / 12px / 6px 方角浅底 + 同色文字），
 * 文案与 tone 的唯一来源是 `sprintMeta.sprintStatusMeta()`。
 */
const props = withDefaults(
  defineProps<{
    status?: string | null
    size?: 'sm' | 'md'
  }>(),
  { status: '', size: 'md' },
)

const meta = computed(() => sprintStatusMeta(props.status))
</script>

<template>
  <span class="sprint-pill" :class="[`sprint-pill--${meta.tone}`, { 'sprint-pill--sm': props.size === 'sm' }]" :title="meta.hint">
    {{ meta.label }}
  </span>
</template>

<style scoped>
.sprint-pill {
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

.sprint-pill--sm {
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
}

.sprint-pill--primary {
  background: var(--color-primary-light);
  color: var(--color-primary);
}

.sprint-pill--success {
  background: var(--color-success-bg);
  color: var(--success-ink);
}

.sprint-pill--warning {
  background: var(--color-warning-bg);
  color: var(--warning-ink);
}

.sprint-pill--danger {
  background: var(--color-danger-bg);
  color: var(--danger-ink);
}

.sprint-pill--info {
  background: var(--color-info-bg);
  color: var(--info-ink, var(--text-body));
}

.sprint-pill--neutral {
  background: var(--bg-subtle, #f2f3f5);
  color: var(--text-muted-aa);
}
</style>
