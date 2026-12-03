import type { RouteRecordRaw } from 'vue-router'

/**
 * 协作域路由（T7 · TECHNICAL §4.1 / DESIGN §3）。
 *
 * 由 `router/index.ts` 的 `import.meta.glob('./routes/*.ts', { eager: true })` 自动挂载。
 * 三条约定：
 * - `name` 必须与 `layouts/nav.ts` 的 `routeName` 逐字一致，否则入口自动隐藏；
 * - `functionCode` 只做入口守卫（服务端 PermissionRouteTable 仍逐请求鉴权）；
 * - `meta.title` 用于页签/面包屑，`navKey` 决定侧栏哪一项高亮。
 *
 * `/value-stream/stages` 不进侧栏（只从看板右上角「阶段配置」进入），
 * 且要求 `FLOW_CONFIG`：改阶段会影响所有人的指标口径，不该是可点开的只读页。
 */
const collabRoutes: RouteRecordRaw[] = [
  {
    path: '/gantt',
    name: 'gantt',
    component: () => import('@/views/collab/GanttView.vue'),
    meta: { title: '甘特', navKey: 'gantt', functionCode: 'GANTT_VIEW' },
  },
  {
    // R56 逾期中心：只读聚合 + 一次性提醒；清单与工作量视图同页，没有 :id 详情路由。
    // 页面码 attention.center 与侧栏项一一对应，深链刷新时准入守卫直接取这里的 pageCode。
    path: '/attention',
    name: 'attention-center',
    component: () => import('@/views/collab/AttentionCenterView.vue'),
    meta: {
      title: '逾期中心',
      navKey: 'attention-center',
      functionCode: 'attention:view',
      pageCode: 'attention.center',
    },
  },
  {
    path: '/wiki',
    name: 'wiki',
    component: () => import('@/views/collab/WikiView.vue'),
    meta: { title: 'Wiki', navKey: 'wiki', functionCode: 'WIKI_VIEW' },
  },
  {
    path: '/value-stream',
    name: 'value-stream',
    component: () => import('@/views/collab/ValueStreamView.vue'),
    meta: { title: '价值流', navKey: 'value-stream', functionCode: 'FLOW_VIEW' },
  },
  {
    // R51 项目复盘：列表与详情同属一个页面码（详情不是侧栏项，深链刷新仍要过准入）
    path: '/retrospectives',
    name: 'retrospective-list',
    component: () => import('@/views/retro/RetroListView.vue'),
    meta: { title: '项目复盘', navKey: 'retrospective-list', functionCode: 'retro:view' },
  },
  {
    path: '/retrospectives/:id',
    name: 'retrospective-detail',
    component: () => import('@/views/retro/RetroDetailView.vue'),
    meta: {
      title: '复盘详情',
      navKey: 'retrospective-list',
      parentPath: '/retrospectives',
      functionCode: 'retro:view',
    },
  },
  {
    // R53 资源日历：页面码沿 req.iteration、功能码沿 task:manage（DESIGN-SPRINT-ENHANCE §6：
    // 不新增页面码/功能码，否则 MenuRegistry 与 PermissionMatrix 的 41/64 计数要跟着改）。
    path: '/resources/calendar',
    name: 'resource-calendar',
    component: () => import('@/views/deliver/ResourceCalendarView.vue'),
    meta: {
      title: '资源日历',
      navKey: 'resource-calendar',
      functionCode: 'task:manage',
      pageCode: 'req.iteration',
    },
  },
  {
    path: '/value-stream/stages',
    name: 'value-stream-stages',
    component: () => import('@/views/collab/StageConfigView.vue'),
    meta: {
      title: '阶段配置',
      navKey: 'value-stream',
      parentPath: '/value-stream',
      functionCode: 'FLOW_CONFIG',
    },
  },
]

export default collabRoutes
