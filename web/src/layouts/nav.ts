import { AUTHENTICATED, type NavGuard } from './navAccess'

/**
 * 导航项：`functionCode` **必填**（TECHNICAL §4.4）——漏写即 vue-tsc 报错，
 * 而不是留到演示现场「菜单看得见、点开 403」。登录可读页写 `AUTHENTICATED`。
 */
export interface NavItem extends NavGuard {
  label: string
  to: string
  icon: string
  /** 角标来源：待办数 / 未读数 */
  badge?: 'todo' | 'unread'
  /**
   * 页面码（MENU 层，r18 起必填）：`''` 表示不受页面保护（通知中心）。
   *
   * 与 `MenuRegistry`（后端契约）和 `sys_menu`（库表）三处同值，`s1` 脚本做三向
   * 比对；改这里必须同步改那两处，否则 rbac-verify s1 立即红。
   */
  pageCode: string
}

export interface NavGroup {
  title: string
  items: NavItem[]
  /** 仅管理员可见（组内所有条目都无权限时整组隐藏） */
  admin?: boolean
}

/**
 * 导航是唯一来源：侧栏分组 + 顶栏 8 项都从这里取。
 * 每条都带 routeName —— 该路由尚未注册（其他开发线还没落地）时自动隐藏，
 * 侧栏不会出现点了 404 的死链。
 *
 * T8 / T9 注册路由时必须使用下列 name，否则对应入口不会出现：
 * requirements, requirement-create, requirement-detail, releases, release-detail,
 * approvals, deploy-orders, deploy-order-detail, defects, defect-board, defect-detail,
 * iterations, testcases, test-plans, test-plan-execute, traceability,
 * admin-orgs, admin-users, admin-vendors, admin-permissions, admin-workflows,
 * admin-api-clients, admin-metrics, admin-audit
 *
 * M6（T9）新增：workbench, test-plan-detail, test-strategies, test-reports,
 * test-report-detail, test-envs, quality-gates, quality-gate-detail,
 * quality-metrics, release-go-no-go
 *
 * M8 新增：gantt, wiki, value-stream（协作组）、code-policies（分支策略）、
 * test-executors（执行器）—— 路由 name 见 web/src/router/routes/{collab,code,deliver}.routes.ts，
 * 名字不一致时入口自动隐藏（不是点了 404）。
 *
 * M9 新增（分析域末尾三项）：portal（岗位工作台）、analytics-dashboard（数据看板）、
 * report-list（自助报表）—— 路由见 web/src/router/routes/analytics.routes.ts。
 * /workbench 是本轮**不动**的既有个人工作台，两项靠 label 区分。
 *
 * r18 新增：admin-roles（角色与权限，页面码 admin.roles）、角色授权页 role-permissions
 * （不在导航里，从角色列表进入）。
 */
export const NAV_GROUPS: NavGroup[] = [
  {
    title: '我的',
    items: [
      {
        label: '我的待办',
        to: '/approvals?tab=todo',
        icon: 'inbox',
        routeName: 'approvals',
        functionCode: AUTHENTICATED,
        pageCode: 'me.todo',
        badge: 'todo',
      },
      {
        label: '我的任务',
        to: '/requirements?ownerId=me',
        icon: 'list',
        routeName: 'requirements',
        functionCode: AUTHENTICATED,
        pageCode: 'me.tasks',
      },
      {
        label: '工作台',
        to: '/workbench',
        icon: 'workbench',
        routeName: 'workbench',
        functionCode: ['plan:execute', 'case:manage'],
        pageCode: 'me.workbench',
      },
      {
        label: '通知',
        to: '/notifications',
        icon: 'bell',
        routeName: 'notifications',
        functionCode: AUTHENTICATED,
        // 通知中心不做页面级授权（人人可读自己的通知）：空页面码 = 只看登录态
        pageCode: '',
        badge: 'unread',
      },
    ],
  },
  {
    title: '需求域',
    items: [
      {
        label: '需求池',
        to: '/requirements',
        icon: 'inbox',
        routeName: 'requirements',
        functionCode: AUTHENTICATED,
        pageCode: 'req.pool',
      },
      {
        label: '提报需求',
        to: '/requirements/new',
        icon: 'plus',
        routeName: 'requirement-create',
        functionCode: ['req:report:bus', 'req:report:dev'],
        pageCode: 'req.create',
      },
      {
        label: '版本计划',
        to: '/releases',
        icon: 'calendar',
        routeName: 'releases',
        functionCode: 'release:plan',
        pageCode: 'req.release',
      },
      {
        label: '迭代',
        to: '/iterations',
        icon: 'layout',
        routeName: 'iterations',
        functionCode: 'task:manage',
        pageCode: 'req.iteration',
      },
      {
        // r49：评审中心（PDR 评审 + 厂商工时评估前置）。
        // 页面码与 `MenuRegistry` 的 `new MenuPage("pdr.review", "需求域", "PDR 评审", "pdr-reviews", …)` 同源（a3 R10）；
        // 功能码写 AUTHENTICATED：菜单能否看见由页面码把关（评审人可能是 DEV/QA，没有 req:review 功能码），
        // 而 ActionRegistry 里的 `req.action.pdr_review_*` 才是页内动作的判定（见 PdrReviewPanel）。
        label: '评审中心',
        to: '/pdr-reviews',
        icon: 'audit',
        routeName: 'pdr-reviews',
        functionCode: AUTHENTICATED,
        pageCode: 'pdr.review',
      },
    ],
  },
  {
    title: '交付域',
    items: [
      {
        label: '缺陷',
        to: '/defects',
        icon: 'bug',
        routeName: 'defects',
        functionCode: AUTHENTICATED,
        pageCode: 'defect.list',
      },
      {
        // 厂商不作用例：内部账号才渲染；厂商深链由路由守卫 403（meta.internalOnly）。
        // 唯一例外：VENDOR_PM 可只读进入（vendorPmAllowed），写能力仍由 test.action.case_edit 收口。
        label: '用例库',
        to: '/testcases',
        icon: 'library',
        routeName: 'testcases',
        functionCode: 'case:manage',
        internalOnly: true,
        vendorPmAllowed: true,
        pageCode: 'test.cases',
      },
      {
        label: '测试计划',
        to: '/test-plans',
        icon: 'clipboard',
        routeName: 'test-plans',
        functionCode: 'plan:manage',
        pageCode: 'test.plans',
      },
      {
        label: '测试策略',
        to: '/test-strategies',
        icon: 'compass',
        routeName: 'test-strategies',
        functionCode: 'strategy:manage',
        pageCode: 'test.strategies',
      },
      {
        label: '测试报告',
        to: '/test-reports',
        icon: 'document',
        routeName: 'test-reports',
        // 测试报告不在权限矩阵的读码里：读者面用「生成 / 签发」两码表达
        functionCode: ['report:generate', 'report:sign'],
        pageCode: 'test.reports',
      },
      {
        label: '环境台账',
        to: '/test-envs',
        icon: 'server',
        routeName: 'test-envs',
        functionCode: 'env:manage',
        pageCode: 'test.envs',
      },
      {
        label: '执行器',
        to: '/test-executors',
        icon: 'device',
        routeName: 'test-executors',
        functionCode: 'TEST_EXECUTOR_VIEW',
        pageCode: 'test.executors',
      },
      {
        label: '发布单',
        to: '/deploy-orders',
        icon: 'rocket',
        routeName: 'deploy-orders',
        functionCode: 'deploy:create',
        pageCode: 'deploy.orders',
      },
    ],
  },
  {
    title: '协作',
    items: [
      {
        label: '甘特',
        to: '/gantt',
        icon: 'gantt',
        routeName: 'gantt',
        functionCode: 'GANTT_VIEW',
        pageCode: 'collab.gantt',
      },
      {
        // R56 逾期中心：五类逾期对象的统一入口（页面码 attention.center / 功能码 attention:view，
        // 与 DESIGN-ATTENTION-CENTER §6 一致；本页只有一次「立即提醒」的写动作）
        label: '逾期中心',
        to: '/attention',
        icon: 'bell',
        routeName: 'attention-center',
        functionCode: 'attention:view',
        pageCode: 'attention.center',
      },
      {
        label: 'Wiki',
        to: '/wiki',
        icon: 'book',
        routeName: 'wiki',
        functionCode: 'WIKI_VIEW',
        pageCode: 'collab.wiki',
      },
      {
        label: '价值流',
        to: '/value-stream',
        icon: 'flow',
        routeName: 'value-stream',
        functionCode: 'FLOW_VIEW',
        pageCode: 'collab.value-stream',
      },
      {
        // R51：功能码 retro:view 是冒号风格（与其他域不同），与后端 §6 保持一致
        label: '项目复盘',
        to: '/retrospectives',
        icon: 'audit',
        routeName: 'retrospective-list',
        functionCode: 'retro:view',
        pageCode: 'retrospectives',
      },
      {
        // R53：资源日历挂在协作组，但**不新增**页面码/功能码——沿用迭代页的
        // req.iteration / task:manage（DESIGN-SPRINT-ENHANCE §6，MenuRegistry 计数 41 不变）。
        label: '资源日历',
        to: '/resources/calendar',
        icon: 'calendar',
        routeName: 'resource-calendar',
        functionCode: 'task:manage',
        pageCode: 'req.iteration',
      },
    ],
  },
  {
    title: '分析域',
    items: [
      {
        label: '追溯矩阵',
        to: '/traceability',
        icon: 'matrix',
        routeName: 'traceability',
        functionCode: 'trace:view',
        pageCode: 'qa.trace',
      },
      {
        label: '质量门总览',
        to: '/quality-gates',
        icon: 'gate',
        routeName: 'quality-gates',
        functionCode: 'gate:view',
        pageCode: 'qa.gates',
      },
      {
        label: '质量指标',
        to: '/quality-metrics',
        icon: 'gauge',
        routeName: 'quality-metrics',
        functionCode: 'qualitymetric:view',
        pageCode: 'qa.metrics',
      },
      {
        label: '质量看板',
        to: '/defects/board',
        icon: 'chart',
        routeName: 'defect-board',
        functionCode: 'defect:board',
        pageCode: 'defect.board',
      },
      {
        label: '分支策略',
        to: '/code-policies',
        icon: 'branch',
        routeName: 'code-policies',
        functionCode: 'CCODE_POLICY_VIEW',
        pageCode: 'code.policies',
      },
      {
        // 与既有 /workbench（M6 个人工作台）不是同一页：这里按岗位模板装配五区
        label: '岗位工作台',
        to: '/portal',
        icon: 'workbench',
        routeName: 'portal',
        functionCode: 'PORTAL_VIEW',
        pageCode: 'ana.portal',
      },
      {
        label: '数据看板',
        to: '/dashboard',
        icon: 'chart',
        routeName: 'analytics-dashboard',
        functionCode: 'PORTAL_VIEW',
        pageCode: 'ana.dashboard',
      },
      {
        label: '自助报表',
        to: '/reports',
        icon: 'document',
        routeName: 'report-list',
        functionCode: 'REPORT_VIEW',
        pageCode: 'ana.reports',
      },
    ],
  },
  {
    title: '设置',
    admin: true,
    items: [
      {
        label: '组织与租户',
        to: '/admin/orgs',
        icon: 'building',
        routeName: 'admin-orgs',
        functionCode: ['tenant:manage', 'org:manage'],
        pageCode: 'admin.orgs',
      },
      {
        label: '用户与角色',
        to: '/admin/users',
        icon: 'users',
        routeName: 'admin-users',
        functionCode: 'org:manage',
        pageCode: 'admin.users',
      },
      {
        label: '厂商与域',
        to: '/admin/vendors',
        icon: 'vendor',
        routeName: 'admin-vendors',
        functionCode: 'org:manage',
        pageCode: 'admin.vendors',
      },
      {
        // r49：四级主数据（项目组/项目/产品/模块）与项目级隔离的维护入口
        label: '项目与产品',
        to: '/admin/projects',
        icon: 'folder',
        routeName: 'admin-projects',
        functionCode: 'project:manage',
        pageCode: 'admin.projects',
      },
      {
        // r50：租户自定义字段（页面码 admin.custom-fields，写操作 action custom_field.manage）
        label: '自定义字段',
        to: '/admin/custom-fields',
        icon: 'matrix',
        routeName: 'admin-custom-fields',
        functionCode: 'org:manage',
        pageCode: 'admin.custom-fields',
      },
      {
        label: '权限总览',
        to: '/admin/permissions',
        icon: 'list',
        routeName: 'admin-permissions',
        // 只读总览与运行时同源（FUNCTION 授权行），写入口在「角色与权限」
        functionCode: 'org:manage',
        pageCode: 'admin.permissions',
      },
      {
        label: '角色与权限',
        to: '/admin/roles',
        icon: 'shield',
        routeName: 'admin-roles',
        functionCode: 'org:manage',
        pageCode: 'admin.roles',
      },
      {
        label: '流程定义',
        to: '/admin/workflows',
        icon: 'flow',
        routeName: 'admin-workflows',
        functionCode: 'workflow:manage',
        pageCode: 'admin.workflows',
      },
      {
        label: 'API 客户端',
        to: '/admin/api-clients',
        icon: 'key',
        routeName: 'admin-api-clients',
        functionCode: 'apiclient:manage',
        pageCode: 'admin.api-clients',
      },
      {
        // M7：四个外部系统插槽（DESIGN §3.2，routeName 未注册时本条目自动隐藏）
        label: '集成配置',
        to: '/admin/integrations',
        icon: 'plug',
        routeName: 'admin-integrations',
        functionCode: 'integration:manage',
        pageCode: 'admin.integrations',
      },
      {
        label: '指标字典',
        to: '/admin/metrics',
        icon: 'ruler',
        routeName: 'admin-metrics',
        functionCode: 'metric:manage',
        pageCode: 'admin.metrics',
      },
      {
        label: '审计日志',
        to: '/admin/audit',
        icon: 'audit',
        routeName: 'admin-audit',
        functionCode: 'audit:view',
        pageCode: 'admin.audit',
      },
      {
        // r39：四个路由共用这一项与同一页面码（DESIGN §2「导航只加 1 项」）
        label: '自动化规则',
        to: '/automation/rules',
        icon: 'flow',
        routeName: 'automation-rules',
        functionCode: 'automation:manage',
        pageCode: 'automation.rules',
      },
    ],
  },
]

export interface TopNavItem extends NavGuard {
  key: string
  label: string
  to: string
  routeName: string
  match: string[]
}

/**
 * 顶部 8 项（DESIGN §3.2：不再增加，工作台属 M6）。
 * 每项绑定**落地路由**的码，宁窄不宽，避免「点了才 403」；原 admin 内联六码特判
 * （含 workflow:manage 却落 /admin/orgs）已删除，改由 navVisible 统一判定。
 *
 * 顶栏不配页面码：同一批路由由路守卫按 `pageRegistry` 的 any-of 页面码准入，
 * 顶栏只做"哪个域有活干"的快捷入口（例如 /requirements 同时承载 me.tasks 与 req.pool）。
 */
export const TOP_NAV: TopNavItem[] = [
  {
    key: 'requirements',
    label: '需求',
    to: '/requirements',
    routeName: 'requirements',
    functionCode: AUTHENTICATED,
    match: ['/requirements'],
  },
  {
    key: 'releases',
    label: '版本',
    to: '/releases',
    routeName: 'releases',
    functionCode: 'release:plan',
    match: ['/releases'],
  },
  {
    key: 'approvals',
    label: '审批',
    to: '/approvals',
    routeName: 'approvals',
    functionCode: AUTHENTICATED,
    match: ['/approvals'],
  },
  {
    key: 'deploy',
    label: '发布',
    to: '/deploy-orders',
    routeName: 'deploy-orders',
    functionCode: ['deploy:create', 'deploy:execute', 'deploy:force'],
    match: ['/deploy-orders'],
  },
  {
    key: 'defects',
    label: '缺陷',
    to: '/defects',
    routeName: 'defects',
    functionCode: AUTHENTICATED,
    match: ['/defects'],
  },
  {
    key: 'testing',
    label: '测试',
    to: '/test-plans',
    routeName: 'test-plans',
    functionCode: 'plan:manage',
    match: ['/test-plans', '/testcases', '/test-strategies', '/test-reports', '/test-envs'],
  },
  {
    key: 'trace',
    label: '追溯',
    to: '/traceability',
    routeName: 'traceability',
    functionCode: 'trace:view',
    match: ['/traceability'],
  },
  {
    key: 'admin',
    label: '设置',
    to: '/admin/orgs',
    routeName: 'admin-orgs',
    functionCode: ['tenant:manage', 'org:manage'],
    match: ['/admin'],
  },
]

/** 16×16 线性图标（1.3px 描边，与 Element Plus 图标观感一致） */
export const NAV_ICONS: Record<string, string> = {
  inbox: 'M2.5 9.5 5 3.5h6l2.5 6M2.5 9.5v3h11v-3M6 9.5h4',
  list: 'M5.6 4h7.8M5.6 8h7.8M5.6 12h7.8M2.7 4h.01M2.7 8h.01M2.7 12h.01',
  bell: 'M8 2.4a3.5 3.5 0 0 1 3.5 3.5c0 3 1 3.8 1 3.8h-9s1-.8 1-3.8A3.5 3.5 0 0 1 8 2.4ZM6.7 12.3a1.4 1.4 0 0 0 2.6 0',
  plus: 'M8 3.4v9.2M3.4 8h9.2',
  calendar: 'M3.2 6.4h9.6M4.6 3.2h6.8a1.4 1.4 0 0 1 1.4 1.4v7.6H3.2V4.6a1.4 1.4 0 0 1 1.4-1.4ZM5.9 2.4v1.8M10.1 2.4v1.8',
  layout: 'M3 3h4.1v4.3H3V3ZM8.9 3H13v4.3H8.9V3ZM3 8.7h4.1V13H3V8.7ZM8.9 8.7H13V13H8.9V8.7Z',
  bug: 'M8 4.7a2.8 2.8 0 0 1 2.8 2.8v2a2.8 2.8 0 0 1-5.6 0v-2A2.8 2.8 0 0 1 8 4.7ZM8 2.3v2.4M3.5 6.7h1.8M10.7 6.7h1.8M3.5 11.4h1.8M10.7 11.4h1.8M5.6 3 6.6 4.1M10.4 3 9.4 4.1',
  library: 'M3 3.4h4.1v9.2H3V3.4ZM8.7 3.4h2.2v9.2H8.7V3.4ZM12.4 4l1.2 8.2',
  clipboard: 'M5.9 3.3H5a1.2 1.2 0 0 0-1.2 1.2v8h8.4v-8A1.2 1.2 0 0 0 11 3.3h-.9M5.9 2.4h4.2v1.7H5.9V2.4ZM6.5 7.2h3M6.5 9.9h3',
  rocket: 'M8 9.4c3-1.2 4.3-3.6 4.1-6.4-2.8-.2-5.2 1.2-6.4 4.1M8 9.4 6 7.4M8 9.4c-.8 1.4-2.2 2.3-3.9 2.5.2-1.8 1.2-3.1 2.5-3.9M3.3 12.7c.6-.6 1-1.4 1-2.2',
  matrix: 'M3 3h10v10H3V3ZM3 6.4h10M3 9.6h10M6.4 3v10M9.6 3v10',
  chart: 'M3.2 13V7.2M7 13V4M10.8 13V9M2.2 13.4h11.6',
  building: 'M3.3 13V3.4h6.1V13M9.4 6.6h3.3V13M2.3 13h11.4M5 5.6h1.4M5 8h1.4M5 10.4h1.4',
  users: 'M6 7.4a2.2 2.2 0 1 0 0-4.4 2.2 2.2 0 0 0 0 4.4ZM2.6 13c0-1.9 1.5-3.2 3.4-3.2s3.4 1.3 3.4 3.2M10.4 3.4a2 2 0 0 1 0 3.9M11.2 9.9c1.3.3 2.2 1.4 2.2 3.1',
  vendor: 'M3 3.2h7.1v9.6H3V3.2ZM10.1 6.6h2.4v6.2M2.2 12.8h11.6M4.8 5.4h1.3M4.8 8h1.3',
  shield: 'M8 2.3 3.5 4.1v3.5c0 2.6 1.8 4.8 4.5 5.9 2.7-1.1 4.5-3.3 4.5-5.9V4.1L8 2.3ZM6.2 8l1.4 1.4 2.4-2.6',
  flow: 'M3 3h4v3H3V3ZM9 10h4v3H9v-3ZM5 6v2.4h6V10M3.5 6.6h3M8 3.4h3.6v3',
  key: 'M9.5 6.4a2.6 2.6 0 1 1-3.6 2.4l-.4.4H4v1.4H2.6v1.3H2V10l3.9-3.9a2.6 2.6 0 0 1 3.6.3ZM10.4 5.5h.01',
  ruler: 'M2.9 9.6 9.6 2.9l3.5 3.5-6.7 6.7-3.5-3.5ZM6 5.2l1.2 1.2M7.8 7l1.2 1.2M4.2 7l1.2 1.2',
  audit: 'M3.4 2.6h9.2v10.8H3.4V2.6ZM5.8 6h4.4M5.8 8.6h4.4M5.8 11.2h2.6',
  help: 'M8 13.6a5.6 5.6 0 1 0 0-11.2 5.6 5.6 0 0 0 0 11.2ZM6.4 6.3a1.7 1.7 0 1 1 2.4 1.6c-.5.3-.8.7-.8 1.3M8 11.4h.01',
  search: 'M7.2 12.4a5.2 5.2 0 1 0 0-10.4 5.2 5.2 0 0 0 0 10.4ZM13.5 13.5l-2.9-2.9',
  logout: 'M6.4 13.2H3.6V2.8h2.8M9.6 5.2 12.4 8l-2.8 2.8M6.2 8h6',
  chevron: 'M5.4 6.4 8 9l2.6-2.6',
  // —— M6 质量域 ——
  workbench: 'M2.5 13V3.4M2.5 8h11M13.5 13V3.4M2.5 13h11',
  compass: 'M8 13.6a5.6 5.6 0 1 0 0-11.2 5.6 5.6 0 0 0 0 11.2ZM10.2 5.8 8.8 9 6 10.2 7.4 7Z',
  document: 'M4 2.6h4.6l3.4 3.4v7.4H4V2.6ZM8.6 2.6v3.4H12M6 8.6h4M6 10.8h4',
  server: 'M2.8 3.2h10.4V6.6H2.8V3.2ZM2.8 9.4h10.4v3.4H2.8V9.4ZM5 4.9h.01M5 11.1h.01',
  gate: 'M2.4 5h11.2M2.4 11h11.2M5 2.6V5M11 2.6V5M5 11v3M11 11v3M8 5v6',
  gauge: 'M3 11.4a5 5 0 1 1 10 0M8 11.2l2.6-3.8M2.6 11.4h10.8',
  // M7 集成配置：插头（四槽接线台的隐喻；不借用任何外部系统的主色/商标图形）
  plug: 'M6 2.6V5M10 2.6V5M3.6 5h8.8v2.2a4.4 4.4 0 0 1-8.8 0V5M8 11.4v2.1',
  // M8 协作域：甘特用三根横条（时间轴上的承诺），Wiki 用摊开的书页
  gantt: 'M2.6 4.2h6.6v2.2H2.6V4.2ZM5.6 7.9h7v2.2h-7V7.9ZM2.6 11.6h4.4v2.2H2.6v-2.2Z',
  book: 'M3 3.1h3.9A2 2 0 0 1 8.9 5.1V13H5A2 2 0 0 0 3 14.9V3.1ZM13 3.1H9.1A2 2 0 0 0 7.1 5.1V13H11a2 2 0 0 1 2 1.9V3.1Z',
  // M8 CCode / CTest：分支策略用分叉线（规则挂在分支上），执行器用带完成勾的机箱
  branch: 'M4.2 4.2v7.6M4.2 6.6h4.2a2.2 2.2 0 0 0 2.2-2.2M4.2 3.2h.01M4.2 12.8h.01M10.6 4.4h.01',
  device: 'M2.8 3.4h10.4v7H2.8v-7ZM6.2 12.6h3.6M8 10.4v2.2M6.4 6.8l1.1 1.1 2.1-2.1',
}
