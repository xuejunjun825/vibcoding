<script setup lang="ts">
/**
 * 缺陷详情「遗留处置」卡片（R55 / DESIGN-LEGACY-DEFECT §4.6）。
 *
 * 数据来源只有一个：`GET /defects/{id}/dispositions`（含 ACTIVE / CLOSED / SUPERSEDED）。
 * 当前处置 = 其中 ACTIVE 的那条（服务端保证一缺陷一 ACTIVE，这里不改判，只在缺失时提示）。
 * 接口未就绪（404/405）或越权（403）时整卡片降级成空态，不伪造任何处置记录。
 */
import { computed, ref, watch } from 'vue'
import { ApiError } from '@/api/client'
import {
  DISPOSITION_STATUS_LABEL,
  isDispositionOverdue,
  isEndpointMissing,
  isForbidden,
  listDefectDispositions,
} from '@/api/legacyDefects'
import type { LegacyDefectDisposition, LegacyDefectRef } from '@/api/legacyDefects'
import { usePermission } from '@/composables/usePermission'
import { formatDate, formatDateTime } from '@/utils/format'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import DispositionMeasurePill from '@/components/deliver/DispositionMeasurePill.vue'
import LegacyCloseDialog from '@/components/deliver/LegacyCloseDialog.vue'
import LegacyDispositionDialog from '@/components/deliver/LegacyDispositionDialog.vue'

const props = defineProps<{ defect: LegacyDefectRef }>()

const { canAction } = usePermission()
const canDisposition = computed(() => canAction('defect.action.disposition'))

const items = ref<LegacyDefectDisposition[]>([])
const loading = ref(false)
const error = ref<ApiError | null>(null)

const probeDown = computed(() => isEndpointMissing(error.value))
const probeStatus = computed(() => error.value?.status || 404)
const readDenied = computed(() => isForbidden(error.value))
const current = computed<LegacyDefectDisposition | null>(
  () => items.value.find((item) => item.status === 'ACTIVE') ?? null,
)
/** 历史倒序：新记录在上；同一时间戳按 id 兜底排序 */
const history = computed(() =>
  [...items.value].sort((a, b) => {
    const at = (a.createdAt ?? '').localeCompare(b.createdAt ?? '')
    if (at !== 0) return -at
    return b.id - a.id
  }),
)
const currentOverdue = computed(() =>
  current.value ? isDispositionOverdue(current.value) : false,
)
const defectClosed = computed(() => String(props.defect.status ?? '').toUpperCase() === 'CLOSED')
const writeDenyReason = computed(() => {
  if (!canDisposition.value) return '需要权限：defect.action.disposition'
  if (defectClosed.value) return '缺陷已关闭，不能再登记或修改处置'
  return ''
})

const dialogVisible = ref(false)
const editing = ref<LegacyDefectDisposition | null>(null)

const closeVisible = ref(false)

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    items.value = await listDefectDispositions(props.defect.id)
  } catch (caught) {
    items.value = []
    error.value =
      caught instanceof ApiError ? caught : new ApiError('UNKNOWN', '加载遗留处置失败', 0, caught)
  } finally {
    loading.value = false
  }
}

function openCreate(): void {
  if (writeDenyReason.value) return
  editing.value = null
  dialogVisible.value = true
}

function openEdit(): void {
  if (writeDenyReason.value || !current.value) return
  editing.value = current.value
  dialogVisible.value = true
}

function openClose(): void {
  if (writeDenyReason.value || !current.value) return
  closeVisible.value = true
}

async function onSaved(): Promise<void> {
  await load()
}

watch(() => props.defect.id, () => void load(), { immediate: true })
</script>

<template>
  <section class="surface surface--pad ld-card" :aria-busy="loading">
    <div class="ld-card__head">
      <h2 class="t-block-title">遗留处置</h2>
      <div v-if="canDisposition && !probeDown && !readDenied" class="ld-card__actions">
        <el-button
          v-if="!current"
          type="primary"
          size="small"
          :disabled="Boolean(writeDenyReason)"
          :title="writeDenyReason"
          @click="openCreate"
        >
          登记处置
        </el-button>
        <template v-else>
          <el-button size="small" :disabled="Boolean(writeDenyReason)" :title="writeDenyReason" @click="openEdit">
            改处置
          </el-button>
          <el-button size="small" :disabled="Boolean(writeDenyReason)" :title="writeDenyReason" @click="openClose">
            结案
          </el-button>
        </template>
      </div>
      <span v-else-if="!canDisposition" class="ld-card__deny">需要权限：defect.action.disposition</span>
    </div>

    <p v-if="writeDenyReason && canDisposition" class="dl-hint">{{ writeDenyReason }}</p>

    <div v-if="loading" class="ld-card__loading">加载遗留处置…</div>

    <EmptyState
      v-else-if="probeDown"
      variant="forbidden"
      icon="lock"
      compact
      :title="`遗留处置接口尚未就绪（HTTP ${probeStatus}）`"
      description="后端 GET /defects/{id}/dispositions 上线后，这里会自动显示当前处置与历史；当前不使用本地假数据。"
    >
      <template #action>
        <el-button size="small" @click="load">重试</el-button>
      </template>
    </EmptyState>

    <EmptyState
      v-else-if="readDenied"
      variant="forbidden"
      icon="lock"
      compact
      title="没有遗留处置的读取权限"
      description="查看处置记录需要 defect:report 权限。"
    />

    <ErrorState
      v-else-if="error"
      compact
      :message="error.message"
      :code="error.code"
      :status="error.status"
      @retry="load"
    />

    <template v-else>
      <EmptyState
        v-if="!items.length"
        compact
        icon="file"
        title="还没有遗留处置记录"
        description="对已发布版本里未关闭的缺陷登记处置（立刻修复 / 顺延版本 / 豁免放行），记录会出现在这里。"
      >
        <template #action>
          <el-button
            v-if="canDisposition"
            type="primary"
            size="small"
            :disabled="Boolean(writeDenyReason)"
            :title="writeDenyReason"
            @click="openCreate"
          >
            登记处置
          </el-button>
        </template>
      </EmptyState>

      <template v-else>
        <div v-if="current" class="ld-current" :class="{ 'is-overdue': currentOverdue }">
          <div class="ld-current__head">
            <DispositionMeasurePill :measure="current.measure" />
            <span class="ld-status" :class="`is-${current.status.toLowerCase()}`">
              {{ DISPOSITION_STATUS_LABEL[current.status] ?? current.status }}
            </span>
            <span v-if="currentOverdue" class="ld-overdue">逾期</span>
            <span class="ld-current__who">
              {{ current.createdByName || '—' }} 登记于 {{ formatDateTime(current.createdAt) }}
            </span>
          </div>
          <p class="ld-current__reason">{{ current.reason }}</p>
          <div class="ld-field-grid ld-current__grid">
            <div>
              <div class="dl-field__label">关闭条件</div>
              <div class="dl-field__value">{{ current.closingCondition || '—' }}</div>
            </div>
            <div>
              <div class="dl-field__label">期望关闭日期</div>
              <div class="dl-field__value" :class="{ 'ink-danger': currentOverdue }">
                {{ current.dueDate ? formatDate(current.dueDate) : '—' }}
                <span v-if="currentOverdue" class="ld-overdue ld-overdue--inline">逾期</span>
              </div>
            </div>
            <div v-if="current.targetReleaseCode">
              <div class="dl-field__label">目标版本</div>
              <div class="dl-field__value"><span class="t-code">{{ current.targetReleaseCode }}</span></div>
            </div>
            <div v-if="current.closedAt">
              <div class="dl-field__label">结案时间</div>
              <div class="dl-field__value">{{ formatDateTime(current.closedAt) }}</div>
            </div>
          </div>
          <p v-if="current.closeNote" class="ld-current__note">结案说明：{{ current.closeNote }}</p>
        </div>

        <EmptyState
          v-else
          compact
          icon="file"
          title="当前没有在案处置"
          description="历史记录见下方时间线；需要继续跟踪请重新登记一条处置。"
        >
          <template #action>
            <el-button
              v-if="canDisposition"
              type="primary"
              size="small"
              :disabled="Boolean(writeDenyReason)"
              :title="writeDenyReason"
              @click="openCreate"
            >
              登记处置
            </el-button>
          </template>
        </EmptyState>

        <div class="ld-history">
          <div class="ld-history__head">
            <h3 class="ld-history__title">处置历史</h3>
            <span class="dl-hint">倒序；被取代与已结案的记录保留留档。</span>
          </div>
          <ol class="ld-timeline">
            <li
              v-for="item in history"
              :key="item.id"
              class="ld-timeline__item"
              :class="[`is-${item.status.toLowerCase()}`, { 'is-overdue': isDispositionOverdue(item) }]"
            >
              <span class="ld-timeline__dot" aria-hidden="true" />
              <div class="ld-timeline__body">
                <div class="ld-timeline__head">
                  <DispositionMeasurePill :measure="item.measure" size="sm" />
                  <span class="ld-status ld-status--sm" :class="`is-${item.status.toLowerCase()}`">
                    {{ DISPOSITION_STATUS_LABEL[item.status] ?? item.status }}
                  </span>
                  <span v-if="isDispositionOverdue(item)" class="ld-overdue">逾期</span>
                  <span class="ld-timeline__time">{{ formatDateTime(item.createdAt) }}</span>
                </div>
                <p class="ld-timeline__reason">{{ item.reason || '—' }}</p>
                <p class="ld-timeline__meta">
                  关闭条件：{{ item.closingCondition || '—' }}
                  <span> · 截止 {{ item.dueDate ? formatDate(item.dueDate) : '—' }}</span>
                  <span v-if="item.targetReleaseCode"> · 目标版本 {{ item.targetReleaseCode }}</span>
                  <span v-if="item.createdByName"> · 登记人 {{ item.createdByName }}</span>
                </p>
                <p v-if="item.closedAt" class="ld-timeline__meta">
                  结案于 {{ formatDateTime(item.closedAt) }}
                  <span v-if="item.closedByName"> · {{ item.closedByName }}</span>
                  <span v-if="item.closeNote"> · {{ item.closeNote }}</span>
                </p>
              </div>
            </li>
          </ol>
        </div>
      </template>
    </template>

    <LegacyDispositionDialog
      v-model="dialogVisible"
      :defect="props.defect"
      :disposition="editing"
      @saved="onSaved"
    />

    <LegacyCloseDialog
      v-model="closeVisible"
      :disposition="current"
      :defect-code="props.defect.code"
      @saved="onSaved"
    />
  </section>
</template>

<style scoped>
.ld-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.ld-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.ld-card__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ld-card__deny {
  font-size: 12px;
  color: var(--text-muted-aa);
}

.ld-card__loading {
  font-size: 12px;
  color: var(--text-muted-aa);
  padding: 8px 0;
}

.ld-current {
  border: 1px solid var(--border);
  border-left: 3px solid var(--color-primary);
  border-radius: var(--r-ctl);
  padding: 10px 12px;
  background: var(--bg-table-head);
}

.ld-current.is-overdue {
  border-left-color: var(--color-danger);
}

.ld-current__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ld-current__who {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-muted-aa);
}

.ld-current__reason {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--text-body);
  line-height: 20px;
  overflow-wrap: anywhere;
}

.ld-current__grid {
  margin-top: 10px;
}

.ld-current__note {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--text-muted-aa);
}

.ld-status {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: var(--r-ctl);
  background: var(--color-info-bg);
  color: var(--info-ink);
  font-size: 12px;
  font-weight: 500;
}

.ld-status--sm {
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
}

.ld-status.is-active {
  background: var(--color-primary-light);
  color: var(--color-primary);
}

.ld-status.is-closed {
  background: var(--color-success-bg);
  color: var(--success-ink);
}

.ld-status.is-superseded {
  background: var(--bg-hover);
  color: var(--text-muted-aa);
}

.ld-overdue {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: var(--r-pill);
  background: var(--color-danger-bg);
  color: var(--danger-ink);
  font-size: 12px;
  font-weight: 500;
}

.ld-overdue--inline {
  height: 18px;
  padding: 0 6px;
  margin-left: 6px;
  font-size: 11px;
}

.ld-history {
  border-top: 1px solid var(--divider);
  padding-top: 10px;
}

.ld-history__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
}

.ld-history__title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-title);
}

.ld-timeline {
  list-style: none;
  margin: 0;
  padding: 0 0 0 12px;
  border-left: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.ld-timeline__item {
  position: relative;
}

.ld-timeline__dot {
  position: absolute;
  top: 6px;
  left: -17px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  border: 2px solid var(--border-strong);
  background: var(--bg-card);
}

.ld-timeline__item.is-active .ld-timeline__dot {
  border-color: var(--color-primary);
}

.ld-timeline__item.is-closed .ld-timeline__dot {
  border-color: var(--color-success);
  background: var(--color-success);
}

.ld-timeline__item.is-overdue .ld-timeline__dot {
  border-color: var(--color-danger);
}

.ld-timeline__head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.ld-timeline__time {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-muted-aa);
  font-variant-numeric: tabular-nums;
}

.ld-timeline__reason {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--text-body);
  line-height: 20px;
  overflow-wrap: anywhere;
}

.ld-timeline__meta {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 18px;
  overflow-wrap: anywhere;
}
</style>
