<script setup lang="ts">
/**
 * 燃尽图（R53 · DESIGN-SPRINT-ENHANCE §5.1）。
 *
 * 为什么不用 `components/analytics/ChartView.vue`：它一次只画**一种** series
 * （BAR / LINE / PIE / HEATMAP 互斥），而燃尽图必须「两条折线 + 一条柱」同屏。
 * 这里沿用它的按需注册与生命周期套路（use → init → setOption → ResizeObserver → dispose，
 * 空数据不 init），只是把 option 直接写成混合图。
 *
 * 三条线/柱的语义（缺一不可，否则图会骗人）：
 * - 理想剩余（虚线）：首日总量线性递减到末日 0，斜率由服务端算好，前端不重算；
 * - 实际剩余（实线）：每天没做完的量，抬起来就是「欠账」；
 * - 已完成（柱）：当天完成量，柱子越高说明当天推进越多。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use } from 'echarts/core'
import type { ComposeOption, EChartsType } from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import type { BarSeriesOption, LineSeriesOption } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import type {
  GridComponentOption,
  LegendComponentOption,
  TooltipComponentOption,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { BurndownPoint } from '@/api/types'
import { formatHours } from '@/views/deliver/sprintMeta'

use([BarChart, LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

type ECOption = ComposeOption<
  | BarSeriesOption
  | LineSeriesOption
  | GridComponentOption
  | TooltipComponentOption
  | LegendComponentOption
>

const props = withDefaults(
  defineProps<{
    points: BurndownPoint[]
    height?: number
  }>(),
  { height: 320 },
)

const wrap = ref<HTMLDivElement | null>(null)
const host = ref<HTMLDivElement | null>(null)
let chart: EChartsType | null = null
let observer: ResizeObserver | null = null

function cssToken(name: string, fallback: string): string {
  if (typeof window === 'undefined' || !document?.documentElement) return fallback
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return value || fallback
}

/** X 轴只显示 MM-DD：完整 YYYY-MM-DD 在 20+ 天时必然重叠 */
const categories = computed(() => props.points.map((point) => String(point.date ?? '').slice(5)))
const isEmpty = computed(() => props.points.length === 0)

function seriesData(key: keyof BurndownPoint): number[] {
  return props.points.map((point) => {
    const value = point[key]
    return typeof value === 'number' ? value : 0
  })
}

function buildOption(): ECOption {
  const textColor = cssToken('--text-body', '#4e5969')
  const muted = cssToken('--text-muted-aa', '#6b7280')
  const border = cssToken('--border', '#e5e6eb')
  const primary = cssToken('--color-primary', '#2b6fe5')
  const success = cssToken('--color-success', '#1f9d45')
  const ideal = cssToken('--text-muted-aa', '#86909c')

  return {
    animationDuration: 220,
    textStyle: { fontFamily: cssToken('--font-sans', 'sans-serif'), color: textColor, fontSize: 12 },
    legend: {
      top: 0,
      left: 0,
      itemWidth: 10,
      itemHeight: 8,
      itemGap: 12,
      textStyle: { color: muted, fontSize: 12 },
    },
    grid: { left: 8, right: 16, top: 34, bottom: 4, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      formatter: (params: unknown) => {
        const items = Array.isArray(params) ? params : [params]
        const first = items[0] as { name?: string } | undefined
        const lines = items.map((raw) => {
          const point = raw as { marker?: string; seriesName?: string; value?: unknown }
          const value = typeof point.value === 'number' ? `${formatHours(point.value)} 小时` : '—'
          return `${point.marker ?? ''}${point.seriesName ? `${point.seriesName}：` : ''}${value}`
        })
        return [`<b>${first?.name ?? ''}</b>`, ...lines].join('<br/>')
      },
      textStyle: { color: textColor, fontSize: 12 },
    },
    xAxis: {
      type: 'category',
      data: categories.value,
      axisLabel: { color: muted, fontSize: 11, hideOverlap: true },
      axisLine: { lineStyle: { color: border } },
      axisTick: { show: false },
    },
    yAxis: {
      type: 'value',
      name: '小时',
      nameTextStyle: { color: muted, fontSize: 11, padding: [0, 0, 0, 4] },
      axisLabel: { color: muted, fontSize: 11, formatter: (value: number) => formatHours(value) },
      splitLine: { lineStyle: { color: border, type: 'dashed' } },
      axisLine: { show: false },
    },
    series: [
      {
        type: 'bar',
        name: '已完成',
        data: seriesData('doneHours'),
        barMaxWidth: 18,
        itemStyle: { color: success, borderRadius: [3, 3, 0, 0], opacity: 0.32 },
        emphasis: { focus: 'series' },
        z: 1,
      },
      {
        type: 'line',
        name: '理想剩余',
        data: seriesData('idealRemainingHours'),
        smooth: false,
        symbol: 'none',
        lineStyle: { width: 2, type: 'dashed', color: ideal },
        itemStyle: { color: ideal },
        emphasis: { focus: 'series' },
        z: 3,
      },
      {
        type: 'line',
        name: '实际剩余',
        data: seriesData('remainingHours'),
        smooth: false,
        symbol: 'circle',
        symbolSize: 4,
        lineStyle: { width: 2, color: primary },
        itemStyle: { color: primary },
        areaStyle: { color: primary, opacity: 0.06 },
        emphasis: { focus: 'series' },
        z: 4,
      },
    ],
  }
}

function disposeChart(): void {
  if (chart) {
    chart.dispose()
    chart = null
  }
}

function render(): void {
  const el = host.value
  if (!el) return
  if (isEmpty.value) {
    disposeChart()
    return
  }
  if (!chart) chart = init(el, undefined, { renderer: 'canvas' })
  chart.setOption(buildOption(), { notMerge: true })
}

function rerender(): void {
  void nextTick(render)
}

function onWindowResize(): void {
  chart?.resize()
}

onMounted(() => {
  rerender()
  if (typeof ResizeObserver !== 'undefined' && wrap.value) {
    observer = new ResizeObserver(() => chart?.resize())
    observer.observe(wrap.value)
  } else {
    window.addEventListener('resize', onWindowResize)
  }
})

onBeforeUnmount(() => {
  observer?.disconnect()
  observer = null
  window.removeEventListener('resize', onWindowResize)
  disposeChart()
})

watch(() => props.points, rerender, { deep: true })
watch(
  () => props.height,
  () => void nextTick(() => chart?.resize()),
)

defineExpose({ render })
</script>

<template>
  <div ref="wrap" class="burndown" :style="{ height: `${props.height}px` }">
    <div v-if="!isEmpty" ref="host" class="burndown__canvas" role="img" aria-label="迭代燃尽图：理想剩余、实际剩余与每日完成量" />
  </div>
</template>

<style scoped>
.burndown {
  position: relative;
  width: 100%;
  min-width: 0;
}

.burndown__canvas {
  width: 100%;
  height: 100%;
}
</style>
