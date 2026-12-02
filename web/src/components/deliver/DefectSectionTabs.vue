<script setup lang="ts">
/**
 * 缺陷域视图切换（R55）：缺陷列表 / 遗留处置。
 *
 * 为什么用 router-link 而不是 el-tabs：
 * 两个视图是**两条独立路由**（各自的筛选条件要能写进 URL 并被复制），
 * el-tabs 切换不会改地址栏，刷新后回不到原视图。
 * 不新增侧栏项——「缺陷」入口保持唯一，避免与 pageCode / tab 冲突。
 */
withDefaults(defineProps<{ active: 'list' | 'legacy' }>(), { active: 'list' })
</script>

<template>
  <nav class="dl-tabs" aria-label="缺陷视图切换">
    <router-link
      :to="{ name: 'defects' }"
      class="dl-tabs__item"
      :class="{ 'is-active': active === 'list' }"
      :aria-current="active === 'list' ? 'page' : undefined"
    >
      缺陷列表
    </router-link>
    <router-link
      :to="{ name: 'defect-legacy' }"
      class="dl-tabs__item"
      :class="{ 'is-active': active === 'legacy' }"
      :aria-current="active === 'legacy' ? 'page' : undefined"
    >
      遗留处置
    </router-link>
  </nav>
</template>

<style scoped>
.dl-tabs {
  display: flex;
  align-items: center;
  gap: 4px;
  border-bottom: 1px solid var(--border);
}

.dl-tabs__item {
  position: relative;
  padding: 0 12px;
  height: 34px;
  display: inline-flex;
  align-items: center;
  font-size: 13px;
  color: var(--text-body);
  text-decoration: none;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  transition: color var(--t-color) var(--ease), border-color var(--t-color) var(--ease);
}

.dl-tabs__item:hover {
  color: var(--color-primary);
}

.dl-tabs__item.is-active {
  color: var(--color-primary);
  font-weight: 500;
  border-bottom-color: var(--color-primary);
}

.dl-tabs__item:focus-visible {
  outline: none;
  box-shadow: var(--focus-ring);
  border-radius: var(--r-ctl) var(--r-ctl) 0 0;
}
</style>
