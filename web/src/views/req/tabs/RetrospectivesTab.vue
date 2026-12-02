<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError } from '@/api/client'
import {
  isForbiddenError,
  isServiceMissing,
  listReleaseRetrospectives,
  listRequirementRetrospectives,
  retroMessage,
  type RetroRow,
} from '@/api/retrospectives'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import RetroPill from '@/components/retro/RetroPill.vue'
import { formatDateTime } from '@/utils/format'

/**
 * 需求详情 / 版本详情里的「复盘」tab（R51）。
 *
 * 只读反查列表：数据来自 `GET /requirements/{id}/retrospectives` 与
 * `GET /release/{id}/retrospectives`（后端也可能用 /releases/...，由 api 层兼容）。
 * 403 → 无权限空态；404 → 接口未上线空态，都不白屏。
 */
const props = defineProps<{
  mode: 'requirement' | 'release'
  targetId: number
}>()

const router = useRouter()
const rows = ref<RetroRow[]>([])
const loading = ref(false)
const error = ref<{ message: string; code: string; status: number } | null>(null)
const forbidden = ref(false)
/** 404 = 后端复盘接口还没上线，与「真的没有关联复盘」分开呈现 */
const serviceMissing = ref(false)

const scopeText =
  props.mode === 'requirement' ? '这个需求被哪些复盘引用' : '这个版本相关的复盘'

async function load(): Promise<void> {
  rows.value = []
  error.value = null
  forbidden.value = false
  serviceMissing.value = false
  if (!props.targetId) return
  loading.value = true
  try {
    rows.value =
      props.mode === 'requirement'
        ? await listRequirementRetrospectives(props.targetId)
        : await listReleaseRetrospectives(props.targetId)
  } catch (caught) {
    rows.value = []
    const apiError = caught instanceof ApiError ? caught : null
    forbidden.value = isForbiddenError(caught)
    serviceMissing.value = isServiceMissing(caught)
    error.value = {
      message: retroMessage(caught),
      code: apiError?.code ?? 'UNKNOWN',
      status: apiError?.status ?? 0,
    }
  } finally {
    loading.value = false
  }
}

watch(() => [props.mode, props.targetId], load, { immediate: true })

function open(row: RetroRow): void {
  void router.push({ name: 'retrospective-detail', params: { id: row.id } })
}

function openList(): void {
  void router.push({ name: 'retrospective-list' })
}

function ownerText(row: RetroRow): string {
  if (row.ownerName) return row.ownerName
  if (row.ownerUserId) return `#${row.ownerUserId}`
  return '未指定'
}
</script>

<template>
  <section class="surface surface--pad retro-tab">
    <header class="retro-tab__head">
      <div class="retro-tab__title">
        <h2 class="t-block-title">复盘</h2>
        <span class="t-aux">{{ scopeText }}；点编号进入复盘详情</span>
      </div>
      <el-button link type="primary" @click="openList">打开复盘列表 →</el-button>
    </header>

    <div v-if="loading" class="retro-tab__skeleton" aria-hidden="true">
      <div v-for="index in 4" :key="index" class="skeleton skeleton__row" />
    </div>

    <EmptyState
      v-else-if="serviceMissing"
      variant="empty"
      title="复盘接口尚未上线"
      description="后端复盘接口还没就绪（404），这里先显示为空；接口上线后刷新即可看到关联复盘。"
      icon="inbox"
      compact
    />

    <EmptyState
      v-else-if="forbidden && error"
      variant="forbidden"
      title="你没有查看复盘的权限"
      :description="error.message"
      icon="lock"
      compact
    />

    <ErrorState
      v-else-if="error"
      title="关联复盘加载失败"
      :message="error.message"
      :code="error.code"
      :status="error.status"
      compact
      @retry="load"
    />

    <EmptyState
      v-else-if="rows.length === 0"
      title="还没有关联复盘"
      :description="
        mode === 'requirement'
          ? '复盘创建时勾选这个需求，或阶段复盘关联了这个需求所在的版本，就会出现在这里。'
          : '这个版本还没有阶段复盘；发布后可以在复盘列表新建，触发原因选「大版本发布」。'
      "
      icon="inbox"
      compact
    />

    <el-table v-else :data="rows" border row-key="id" size="small">
      <el-table-column label="编号" width="150">
        <template #default="{ row }">
          <button type="button" class="retro-tab__code" @click="open(row)">{{ row.code }}</button>
        </template>
      </el-table-column>
      <el-table-column label="标题" min-width="260">
        <template #default="{ row }">
          <button type="button" class="retro-tab__title-link" @click="open(row)">
            {{ row.title }}
          </button>
        </template>
      </el-table-column>
      <el-table-column label="类型" width="110">
        <template #default="{ row }">
          <RetroPill kind="type" :value="row.type" size="sm" />
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <RetroPill kind="status" :value="row.status" size="sm" />
        </template>
      </el-table-column>
      <el-table-column label="负责人" width="110">
        <template #default="{ row }">{{ ownerText(row) }}</template>
      </el-table-column>
      <el-table-column label="措施（未完成/逾期）" width="150">
        <template #default="{ row }">
          <span class="retro-tab__stats">
            {{ row.actionStats.total }} / {{ row.actionStats.open }} / {{ row.actionStats.overdue }}
          </span>
          <RetroPill v-if="row.actionStats.overdue > 0" kind="overdue" size="sm" />
        </template>
      </el-table-column>
      <el-table-column label="更新时间" width="150">
        <template #default="{ row }">{{ formatDateTime(row.updatedAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="90" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="open(row)">查看</el-button>
        </template>
      </el-table-column>
    </el-table>
  </section>
</template>

<style scoped>
.retro-tab {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.retro-tab__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--divider);
}
.retro-tab__title {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}
.retro-tab__skeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.retro-tab__code {
  border: 0;
  background: none;
  padding: 0;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--color-primary);
  cursor: pointer;
}
.retro-tab__title-link {
  border: 0;
  background: none;
  padding: 0;
  font-size: 13px;
  color: var(--text-title);
  text-align: left;
  cursor: pointer;
}
.retro-tab__code:hover,
.retro-tab__title-link:hover {
  text-decoration: underline;
}
.retro-tab__code:focus-visible,
.retro-tab__title-link:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 2px;
}
.retro-tab__stats {
  font-variant-numeric: tabular-nums;
  margin-right: 6px;
}
</style>
