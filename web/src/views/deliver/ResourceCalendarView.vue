<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { fetchResourceCalendar, isMissingEndpoint } from '@/api/sprint'
import type { ResourceCalendarConflict, ResourceCalendarRow } from '@/api/types'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import { formatNumber } from '@/utils/format'
import { formatHours } from '@/views/deliver/sprintMeta'
import '@/views/deliver/shared.css'

/**
 * 资源日历（R53 · DESIGN-SPRINT-ENHANCE §4.1 / §5.2）。
 *
 * 回答的是「谁这周被排爆了」：一行一个人、一列一天，格子是当天已分配工时。
 * 口径由后端算（未完成任务按起止日均摊、DONE 不计），前端只负责**把超容量的格子染红**
 * 并把 `conflicts[]` 摊开给排期的人看，不在这里重算一遍工时——两套算法一定会对不上。
 *
 * 降级：404/405 或后端未部署 → 页面级空态 + 明确文案，不 mock、不白屏。
 */
const DEFAULT_CAPACITY_HOURS = 8

type CalendarMode = 'week' | 'month'

const WEEKDAY_LABELS = ['一', '二', '三', '四', '五', '六', '日']

const mode = ref<CalendarMode>('week')
const anchor = ref<string>(todayIso())
const rows = ref<ResourceCalendarRow[]>([])
const conflicts = ref<ResourceCalendarConflict[]>([])
const skippedTaskIds = ref<number[]>([])
const capacityFallback = ref<number>(DEFAULT_CAPACITY_HOURS)
const loading = ref(false)
const errorMessage = ref('')
const errorMeta = ref<{ code?: string; status?: number } | null>(null)
const capabilityNotice = ref('')
const drawerVisible = ref(false)

/* ---------------- 日期工具（全部按本地日算，避免 UTC 偏移把一天算错） ---------------- */

function pad(value: number): string {
  return value < 10 ? `0${value}` : String(value)
}

function todayIso(): string {
  return toIso(new Date())
}

function toIso(date: Date): string {
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
}

function parseIso(value: string): Date {
  const [year, month, day] = value.split('-').map(Number)
  return new Date(year, (month ?? 1) - 1, day ?? 1)
}

function addDays(date: Date, days: number): Date {
  const next = new Date(date.getFullYear(), date.getMonth(), date.getDate())
  next.setDate(next.getDate() + days)
  return next
}

/** 周一为一周的第一天（与团队排期习惯一致） */
function startOfWeek(date: Date): Date {
  const weekday = (date.getDay() + 6) % 7
  return addDays(date, -weekday)
}

const windowRange = computed<{ from: string; to: string }>(() => {
  const base = parseIso(anchor.value)
  if (mode.value === 'week') {
    const start = startOfWeek(base)
    return { from: toIso(start), to: toIso(addDays(start, 6)) }
  }
  const start = new Date(base.getFullYear(), base.getMonth(), 1)
  const end = new Date(base.getFullYear(), base.getMonth() + 1, 0)
  return { from: toIso(start), to: toIso(end) }
})

const dates = computed<string[]>(() => {
  const start = parseIso(windowRange.value.from)
  const end = parseIso(windowRange.value.to)
  const list: string[] = []
  let cursor = start
  // 窗口上限 31 天（月视图），循环有界
  while (cursor <= end && list.length < 62) {
    list.push(toIso(cursor))
    cursor = addDays(cursor, 1)
  }
  return list
})

const windowLabel = computed(() => {
  if (mode.value === 'week') {
    return `${windowRange.value.from} ~ ${windowRange.value.to}`
  }
  const base = parseIso(anchor.value)
  return `${base.getFullYear()} 年 ${base.getMonth() + 1} 月`
})

function isWeekend(iso: string): boolean {
  const weekday = parseIso(iso).getDay()
  return weekday === 0 || weekday === 6
}

function dayCellLabel(iso: string): { day: string; weekday: string } {
  const date = parseIso(iso)
  return { day: String(date.getDate()), weekday: WEEKDAY_LABELS[(date.getDay() + 6) % 7] }
}

const today = computed(() => todayIso())

/* ---------------- 数据 ---------------- */

interface PersonRow {
  userId: number
  userName: string
  cells: Map<string, { hours: number; capacity: number; conflict: boolean }>
  totalHours: number
  conflictCount: number
}

const cells = computed(() => {
  const map = new Map<string, { hours: number; capacity: number; conflict: boolean }>()
  for (const row of rows.value) {
    const capacity = row.capacityHours ?? capacityFallback.value
    map.set(`${row.userId}|${row.date}`, {
      hours: row.assignedHours ?? 0,
      capacity,
      conflict: (row.assignedHours ?? 0) > capacity + 1e-9,
    })
  }
  // 后端只回有任务的日期；conflicts[] 是权威判据，先按它把格子标红再补工时
  for (const conflict of conflicts.value) {
    const key = `${conflict.userId}|${conflict.date}`
    const existing = map.get(key)
    map.set(key, {
      hours: existing?.hours ?? conflict.assignedHours ?? 0,
      capacity: existing?.capacity ?? conflict.capacityHours ?? capacityFallback.value,
      conflict: true,
    })
  }
  return map
})

const people = computed<PersonRow[]>(() => {
  const byUser = new Map<number, PersonRow>()
  const ensure = (userId: number, userName: string): PersonRow => {
    const found = byUser.get(userId)
    if (found) {
      if (!found.userName && userName) found.userName = userName
      return found
    }
    const created: PersonRow = {
      userId,
      userName,
      cells: new Map(),
      totalHours: 0,
      conflictCount: 0,
    }
    byUser.set(userId, created)
    return created
  }

  for (const row of rows.value) {
    const person = ensure(row.userId, row.userName ?? '')
    const cell = cells.value.get(`${row.userId}|${row.date}`)
    if (!cell) continue
    person.cells.set(row.date, cell)
    person.totalHours += cell.hours
    if (cell.conflict) person.conflictCount += 1
  }
  for (const conflict of conflicts.value) {
    const person = ensure(conflict.userId, conflict.userName ?? '')
    const cell = cells.value.get(`${conflict.userId}|${conflict.date}`)
    if (cell) person.cells.set(conflict.date, cell)
    person.conflictCount = Math.max(person.conflictCount, 0)
  }

  return [...byUser.values()].sort((a, b) => {
    const left = a.userName || `用户 ${a.userId}`
    const right = b.userName || `用户 ${b.userId}`
    return left.localeCompare(right, 'zh-CN')
  })
})

const conflictCount = computed(() => conflicts.value.length)

const totalAssigned = computed(() =>
  rows.value.reduce((sum, row) => sum + (row.assignedHours ?? 0), 0),
)

const hasData = computed(() => people.value.length > 0)

const emptyHint = computed(() => {
  if (capabilityNotice.value) return ''
  if (errorMessage.value) return ''
  return '这个窗口内没有已排期的工作：任务缺起止日或全部已完成时不会出现在日历上'
})

let loadSeq = 0

async function load(): Promise<void> {
  const seq = ++loadSeq
  loading.value = true
  errorMessage.value = ''
  errorMeta.value = null
  try {
    const response = await fetchResourceCalendar({
      from: windowRange.value.from,
      to: windowRange.value.to,
    })
    if (seq !== loadSeq) return
    rows.value = response.rows ?? []
    conflicts.value = response.conflicts ?? []
    skippedTaskIds.value = response.skippedTaskIds ?? []
    if (typeof response.capacityHours === 'number' && response.capacityHours > 0) {
      capacityFallback.value = response.capacityHours
    }
    capabilityNotice.value = ''
  } catch (err) {
    if (seq !== loadSeq) return
    rows.value = []
    conflicts.value = []
    skippedTaskIds.value = []
    if (isMissingEndpoint(err)) {
      capabilityNotice.value = '资源日历接口尚未上线（HTTP 404/405），请联系后端确认部署版本'
      return
    }
    errorMessage.value = (err as Error).message || '资源日历加载失败'
    errorMeta.value = {
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

/* ---------------- 交互 ---------------- */

function shiftWindow(step: number): void {
  const base = parseIso(anchor.value)
  if (mode.value === 'week') {
    anchor.value = toIso(addDays(base, step * 7))
  } else {
    anchor.value = toIso(new Date(base.getFullYear(), base.getMonth() + step, 1))
  }
  void load()
}

function goToday(): void {
  anchor.value = todayIso()
  void load()
}

function changeMode(next: CalendarMode): void {
  if (next === mode.value) return
  mode.value = next
  void load()
}

function personLabel(person: PersonRow): string {
  return person.userName || `用户 ${person.userId}`
}

function cellText(hours: number | undefined): string {
  if (!hours) return ''
  return formatNumber(hours, 1)
}

onMounted(() => {
  void load()
})
</script>

<template>
  <div class="dl-page">
    <header class="dl-head">
      <div class="dl-head__title">
        <h1 class="t-page-title">资源日历</h1>
        <span class="dl-meta">{{ windowLabel }}</span>
      </div>
      <div class="dl-head__actions">
        <el-radio-group :model-value="mode" size="small" @update:model-value="(value: string | number) => changeMode(value as CalendarMode)">
          <el-radio-button value="week">周</el-radio-button>
          <el-radio-button value="month">月</el-radio-button>
        </el-radio-group>
        <el-button @click="shiftWindow(-1)">上一{{ mode === 'week' ? '周' : '月' }}</el-button>
        <el-button @click="goToday">今天</el-button>
        <el-button @click="shiftWindow(1)">下一{{ mode === 'week' ? '周' : '月' }}</el-button>
        <el-button link :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <div class="dl-filters rc-bar">
      <span class="dl-meta">
        共 {{ people.length }} 人 · 已分配 {{ formatHours(totalAssigned) }} 小时 ·
        单日容量 {{ formatHours(capacityFallback) }} 小时
      </span>
      <div class="dl-filters__spacer" />
      <button
        class="rc-conflict-btn"
        type="button"
        :disabled="!conflictCount"
        :title="conflictCount ? '查看超容量明细' : '当前窗口没有超容量的排期'"
        @click="drawerVisible = true"
      >
        冲突 {{ conflictCount }} 条
      </button>
    </div>

    <div v-if="capabilityNotice" class="dl-summary-note" role="status">{{ capabilityNotice }}</div>

    <section v-loading="loading" class="surface rc-surface">
      <ErrorState
        v-if="errorMessage"
        compact
        :message="errorMessage"
        :code="errorMeta?.code"
        :status="errorMeta?.status"
        @retry="load"
      />
      <EmptyState
        v-else-if="!loading && !hasData"
        compact
        variant="filtered"
        title="这个窗口没有排期"
        :description="emptyHint || capabilityNotice"
        icon="chart"
      />
      <div v-else class="rc-scroll">
        <table class="rc-table">
          <thead>
            <tr>
              <th class="rc-sticky rc-person-col">成员</th>
              <th
                v-for="iso in dates"
                :key="iso"
                class="rc-day-col"
                :class="{ 'is-weekend': isWeekend(iso), 'is-today': iso === today }"
              >
                <span class="rc-day-col__day">{{ dayCellLabel(iso).day }}</span>
                <span class="rc-day-col__weekday">{{ dayCellLabel(iso).weekday }}</span>
              </th>
              <th class="rc-total-col">合计</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="person in people" :key="person.userId">
              <th class="rc-sticky rc-person-col">
                <span class="rc-person">{{ personLabel(person) }}</span>
                <span v-if="person.conflictCount" class="rc-person__flag">{{ person.conflictCount }} 天超量</span>
              </th>
              <td
                v-for="iso in dates"
                :key="`${person.userId}-${iso}`"
                class="rc-cell"
                :class="{
                  'is-weekend': isWeekend(iso),
                  'is-today': iso === today,
                  'is-conflict': person.cells.get(iso)?.conflict,
                }"
                :title="
                  person.cells.get(iso)
                    ? `${personLabel(person)} ${iso}：已分配 ${formatHours(person.cells.get(iso)!.hours)} / 容量 ${formatHours(person.cells.get(iso)!.capacity)} 小时`
                    : `${personLabel(person)} ${iso}：无排期`
                "
              >
                <span v-if="person.cells.get(iso)" class="rc-cell__hours num">
                  {{ cellText(person.cells.get(iso)?.hours) }}
                </span>
                <span v-else class="rc-cell__empty">·</span>
              </td>
              <td class="rc-total-col num">{{ formatHours(person.totalHours) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <p v-if="skippedTaskIds.length" class="dl-hint">
      有 {{ skippedTaskIds.length }} 个任务既没有开始日也没有截止日，无法计入日历（任务
      {{ skippedTaskIds.slice(0, 5).join('、') }}{{ skippedTaskIds.length > 5 ? '…' : '' }}）——补齐日期后会出现在这里。
    </p>

    <el-drawer v-model="drawerVisible" title="超容量冲突" size="520px">
      <p class="dl-meta rc-drawer__hint">
        同一天已分配工时大于单日容量即记为冲突；工时由未完成任务按起止日均摊，已完成任务不计。
      </p>
      <EmptyState
        v-if="!conflicts.length"
        compact
        title="没有冲突"
        description="当前窗口内所有人的每日排期都在容量之内"
        icon="inbox"
      />
      <el-table v-else :data="conflicts" size="small" max-height="520">
        <el-table-column label="人" min-width="120">
          <template #default="{ row }">{{ row.userName || `用户 ${row.userId}` }}</template>
        </el-table-column>
        <el-table-column prop="date" label="日期" width="110">
          <template #default="{ row }">
            <span class="t-code">{{ row.date }}</span>
          </template>
        </el-table-column>
        <el-table-column label="已分配" width="94" align="right">
          <template #default="{ row }">
            <span class="num is-over">{{ formatHours(row.assignedHours) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="容量" width="80" align="right">
          <template #default="{ row }">
            <span class="num">{{ formatHours(row.capacityHours) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="任务数" width="80" align="right">
          <template #default="{ row }">
            <span class="num">{{ row.taskIds?.length ?? 0 }}</span>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<style scoped>
.rc-bar {
  align-items: center;
}

.rc-conflict-btn {
  border: 1px solid var(--border-3, #e5e6eb);
  background: var(--surface-1, #fff);
  color: var(--text-body, #4e5969);
  border-radius: 4px;
  padding: 4px 12px;
  font-size: 12px;
  line-height: 20px;
  cursor: pointer;
}

.rc-conflict-btn:not(:disabled):hover {
  border-color: var(--danger-6, #f53f3f);
  color: var(--danger-6, #f53f3f);
}

.rc-conflict-btn:disabled {
  cursor: not-allowed;
  color: var(--text-3, #86909c);
}

.rc-surface {
  overflow: hidden;
}

.rc-scroll {
  overflow-x: auto;
}

.rc-table {
  border-collapse: collapse;
  width: 100%;
  font-size: 12px;
}

.rc-table th,
.rc-table td {
  border-bottom: 1px solid var(--border-2, #f2f3f5);
  border-right: 1px solid var(--border-2, #f2f3f5);
  padding: 6px 4px;
  text-align: center;
  white-space: nowrap;
}

.rc-sticky {
  position: sticky;
  left: 0;
  z-index: 1;
  background: var(--surface-1, #fff);
  text-align: left;
  padding-left: 12px;
}

.rc-person-col {
  min-width: 148px;
  font-weight: 500;
  color: var(--text-body, #4e5969);
}

.rc-person {
  display: block;
}

.rc-person__flag {
  display: inline-block;
  margin-top: 2px;
  font-size: 11px;
  color: var(--danger-6, #f53f3f);
}

.rc-day-col {
  min-width: 52px;
  color: var(--text-3, #86909c);
  font-weight: 500;
}

.rc-day-col__day {
  display: block;
  color: var(--text-body, #4e5969);
}

.rc-day-col__weekday {
  display: block;
  font-size: 11px;
}

.rc-total-col {
  min-width: 64px;
  font-weight: 500;
}

.rc-cell__hours {
  color: var(--text-body, #4e5969);
}

.rc-cell__empty {
  color: var(--text-4, #c9cdd4);
}

.rc-table .is-weekend {
  background: var(--surface-2, #f7f8fa);
}

.rc-table .is-today {
  box-shadow: inset 0 0 0 1px var(--primary-3, #b8d0fb);
}

.rc-cell.is-conflict {
  background: var(--danger-1, #ffece8);
}

.rc-cell.is-conflict .rc-cell__hours {
  color: var(--danger-6, #f53f3f);
  font-weight: 600;
}

.rc-cell.is-conflict.is-today {
  box-shadow: inset 0 0 0 1px var(--danger-6, #f53f3f);
}

.is-over {
  color: var(--danger-6, #f53f3f);
  font-weight: 600;
}

.rc-drawer__hint {
  margin: 0 0 12px;
  line-height: 20px;
}
</style>
