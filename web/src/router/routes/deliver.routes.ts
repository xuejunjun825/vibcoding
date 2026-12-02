import type { RouteRecordRaw } from 'vue-router'

// 与 quality.routes.ts 共用同一个惰性视图解析器：同批次页面（T10/T11）尚未落地时
// 不能让静态 import 把 vue-tsc 直接打红，页面真缺时导航抛可读错误（响亮失败）。
import { lazyView } from './quality.routes'

/**
 * 交付域 + 系统管理路由（T9）。
 *
 * 约定（nav.ts 注释 / DESIGN §3.1）：
 * - name 必须与 layouts/nav.ts 里的 routeName 一一对应，侧栏按“路由是否注册”决定显隐；
 * - 路径一律绝对路径（与 base.routes.ts 一致，挂在 AppShell children 下）；
 * - 详情页放在列表页之后声明，`/defects/board` 必须早于 `/defects/:id`；
 * - functionCode 只做入口守卫（服务端仍逐请求鉴权），没有权限的入口直接 403，
 *   绝不出现“点进去才 403”的三态反模式。
 */
const deliverRoutes: RouteRecordRaw[] = [
  {
    path: '/defects',
    name: 'defects',
    component: () => import('@/views/deliver/DefectListView.vue'),
    meta: { title: '缺陷', navKey: 'defects' },
  },
  {
    path: '/defects/board',
    name: 'defect-board',
    component: () => import('@/views/deliver/DefectBoardView.vue'),
    meta: { title: '质量看板', navKey: 'defect-board', functionCode: 'defect:board' },
  },
  {
    // R55 遗留处置：缺陷域下的第二个视图，不是侧栏项；页面码沿用 defect.list，
    // 路由名与列表页不同 → 必须显式声明 pageCode，否则准入守卫取不到页面码。
    // 故意不挂 functionCode：读权限 defect:report 由接口逐请求校验，入口处只做
    // 登录+页面码准入，缺读权限时页面内降级为「没有读取权限」空态而不是整页 403。
    path: '/defects/legacy',
    name: 'defect-legacy',
    component: () => import('@/views/deliver/LegacyDefectView.vue'),
    meta: {
      title: '遗留处置',
      navKey: 'defects',
      parentPath: '/defects',
      pageCode: 'defect.list',
    },
  },
  {
    path: '/defects/:id(\\d+)',
    name: 'defect-detail',
    component: () => import('@/views/deliver/DefectDetailView.vue'),
    meta: { title: '缺陷详情', navKey: 'defects', parentPath: '/defects' },
  },
  {
    path: '/iterations',
    name: 'iterations',
    component: () => import('@/views/deliver/IterationsView.vue'),
    meta: { title: '迭代', navKey: 'iterations', functionCode: 'task:manage' },
  },
  {
    // r53 迭代详情（需求 + 燃尽）：不是侧栏项，页面码沿用 req.iteration，
    // 路由名与列表页不同 → 必须显式带 pageCode，否则准入守卫取不到页面码。
    path: '/iterations/:id(\\d+)',
    name: 'iteration-detail',
    component: () => import('@/views/deliver/IterationDetailView.vue'),
    meta: {
      title: '迭代详情',
      navKey: 'iterations',
      parentPath: '/iterations',
      functionCode: 'task:manage',
      pageCode: 'req.iteration',
    },
  },
  {
    path: '/iterations/:id(\\d+)/board',
    name: 'iteration-board',
    component: () => import('@/views/deliver/IterationBoardView.vue'),
    meta: { title: '迭代看板', navKey: 'iterations', parentPath: '/iterations' },
  },
  {
    path: '/testcases',
    name: 'testcases',
    component: () => import('@/views/deliver/TestCaseLibraryView.vue'),
    // 厂商账号不作用例：菜单侧 nav.ts 同项 internalOnly，深链由 beforeEach 拦成 403。
    // 唯一例外是 VENDOR_PM（vendorPmAllowed），只读进入、写能力由 test.action.case_edit 收口。
    meta: {
      title: '用例库',
      navKey: 'testcases',
      functionCode: 'case:manage',
      internalOnly: true,
      vendorPmAllowed: true,
    },
  },
  {
    path: '/test-plans',
    name: 'test-plans',
    component: () => import('@/views/deliver/TestPlansView.vue'),
    meta: { title: '测试计划', navKey: 'test-plans', functionCode: 'plan:manage' },
  },
  {
    path: '/test-plans/:id(\\d+)',
    name: 'test-plan-detail',
    // M6 计划详情（六 tab）：数据走 `/lifecycle`，不再是 M5 的用例编辑视图
    component: lazyView('deliver/TestPlanDetailView.vue'),
    meta: {
      title: '计划详情',
      navKey: 'test-plans',
      parentPath: '/test-plans',
      functionCode: ['plan:edit', 'plan:approve', 'plan:execute', 'plan:assign', 'case:manage'],
    },
  },
  {
    path: '/workbench',
    name: 'workbench',
    component: lazyView('deliver/WorkbenchView.vue'),
    meta: { title: '工作台', navKey: 'workbench', functionCode: ['plan:execute', 'case:manage'] },
  },
  {
    path: '/test-plans/:id(\\d+)/execute',
    name: 'test-plan-execute',
    component: () => import('@/views/deliver/TestPlanExecuteView.vue'),
    meta: { title: '计划执行', navKey: 'test-plans', parentPath: '/test-plans' },
  },
  {
    path: '/traceability',
    name: 'traceability',
    component: () => import('@/views/deliver/TraceabilityView.vue'),
    meta: { title: '追溯矩阵', navKey: 'traceability', functionCode: 'trace:view' },
  },
  {
    // CTest 执行器台账（T8）：健康五态由服务端派生，页面只渲染
    path: '/test-executors',
    name: 'test-executors',
    component: () => import('@/views/deliver/TestExecutorsView.vue'),
    meta: { title: '执行器', navKey: 'test-executors', functionCode: 'TEST_EXECUTOR_VIEW' },
  },
  {
    path: '/admin',
    component: () => import('@/views/admin/AdminLayout.vue'),
    redirect: { name: 'admin-orgs' },
    children: [
      {
        path: 'orgs',
        name: 'admin-orgs',
        component: () => import('@/views/admin/AdminOrgsView.vue'),
        meta: {
          title: '组织与租户',
          navKey: 'admin-orgs',
          functionCode: ['tenant:manage', 'org:manage'],
        },
      },
      {
        path: 'users',
        name: 'admin-users',
        component: () => import('@/views/admin/AdminUsersView.vue'),
        meta: { title: '用户与角色', navKey: 'admin-users', functionCode: 'org:manage' },
      },
      {
        path: 'vendors',
        name: 'admin-vendors',
        component: () => import('@/views/admin/AdminVendorsView.vue'),
        meta: { title: '厂商与业务域', navKey: 'admin-vendors', functionCode: 'org:manage' },
      },
      {
        path: 'projects',
        name: 'admin-projects',
        component: () => import('@/views/admin/AdminProjectsView.vue'),
        // r49：四级主数据与项目级隔离
        meta: { title: '项目与产品', navKey: 'admin-projects', functionCode: 'project:manage' },
      },
      {
        // r50：租户自定义字段（页面码 admin.custom-fields，与 nav.ts 同值 → s1 三向比对）
        path: 'custom-fields',
        name: 'admin-custom-fields',
        component: () => import('@/views/admin/AdminCustomFieldsView.vue'),
        meta: {
          title: '自定义字段',
          navKey: 'admin-custom-fields',
          functionCode: 'org:manage',
          pageCode: 'admin.custom-fields',
        },
      },
      {
        path: 'permissions',
        name: 'admin-permissions',
        component: () => import('@/views/admin/AdminPermissionsView.vue'),
        // r18：只读总览与运行时同源（FUNCTION 授权行），写入口在「角色与权限」
        meta: {
          title: '权限总览',
          navKey: 'admin-permissions',
          functionCode: 'org:manage',
          pageCode: 'admin.permissions',
        },
      },
      {
        // r18 新增：角色列表（页面码 admin.roles，与 nav.ts 同值 → s1 三向比对）
        path: 'roles',
        name: 'admin-roles',
        component: lazyView('admin/AdminRolesView.vue'),
        meta: {
          title: '角色与权限',
          navKey: 'admin-roles',
          functionCode: 'org:manage',
          pageCode: 'admin.roles',
        },
      },
      {
        // 三级授权页：从角色列表进入，不在导航里；页面码与列表页同属 admin.roles
        path: 'roles/:id(\\d+)/permissions',
        name: 'role-permissions',
        component: lazyView('admin/RolePermissionsView.vue'),
        meta: {
          title: '角色授权',
          navKey: 'admin-roles',
          parentPath: '/admin/roles',
          functionCode: 'org:manage',
          pageCode: 'admin.roles',
        },
      },
      {
        path: 'workflows',
        name: 'admin-workflows',
        component: () => import('@/views/admin/AdminWorkflowsView.vue'),
        meta: {
          title: '流程定义',
          navKey: 'admin-workflows',
          functionCode: 'workflow:manage',
        },
      },
      {
        // r30：发布等级审批链绑定。复用 workflow:manage 与 admin.workflows 页面码口径，
        // 故不带 pageCode、不进侧栏导航——a3 审计的 pageCode 集合与 access 计数都不被本页扰动。
        path: 'flow-bindings',
        name: 'admin-flow-bindings',
        component: () => import('@/views/admin/AdminFlowBindingsView.vue'),
        meta: {
          title: '发布等级审批链',
          navKey: 'admin-workflows',
          parentPath: '/admin/workflows',
          functionCode: 'workflow:manage',
        },
      },
      {
        path: 'api-clients',
        name: 'admin-api-clients',
        component: () => import('@/views/admin/AdminApiClientsView.vue'),
        meta: {
          title: 'API 客户端',
          navKey: 'admin-api-clients',
          functionCode: 'apiclient:manage',
        },
      },
      {
        path: 'metrics',
        name: 'admin-metrics',
        component: () => import('@/views/admin/AdminMetricsView.vue'),
        meta: { title: '指标字典', navKey: 'admin-metrics', functionCode: 'metric:manage' },
      },
      {
        path: 'audit',
        name: 'admin-audit',
        component: () => import('@/views/admin/AdminAuditView.vue'),
        meta: { title: '审计日志', navKey: 'admin-audit', functionCode: 'audit:view' },
      },
    ],
  },
  {
    // r39 自动化：四个路由共用页面码 automation.rules / 导航项 automation-rules（DESIGN §2）
    path: '/automation',
    component: () => import('@/views/admin/AdminLayout.vue'),
    redirect: { name: 'automation-rules' },
    children: [
      {
        path: 'rules',
        name: 'automation-rules',
        component: lazyView('admin/automation/RulesListView.vue'),
        meta: {
          title: '自动化规则',
          navKey: 'automation-rules',
          functionCode: 'automation:manage',
          pageCode: 'automation.rules',
          internalOnly: true,
        },
      },
      {
        path: 'rules/new',
        name: 'automation-rule-create',
        component: lazyView('admin/automation/RuleEditorView.vue'),
        props: { mode: 'create' },
        meta: {
          title: '新建规则',
          navKey: 'automation-rules',
          parentPath: '/automation/rules',
          functionCode: 'automation:manage',
          pageCode: 'automation.rules',
          internalOnly: true,
        },
      },
      {
        path: 'rules/:id(\\d+)/edit',
        name: 'automation-rule-edit',
        component: lazyView('admin/automation/RuleEditorView.vue'),
        props: (route) => ({ mode: 'edit', id: Number(route.params.id) }),
        meta: {
          title: '编辑规则',
          navKey: 'automation-rules',
          parentPath: '/automation/rules',
          functionCode: 'automation:manage',
          pageCode: 'automation.rules',
          internalOnly: true,
        },
      },
      {
        path: 'runs',
        name: 'automation-runs',
        component: lazyView('admin/automation/RunsView.vue'),
        meta: {
          title: '执行日志',
          navKey: 'automation-rules',
          parentPath: '/automation/rules',
          functionCode: 'automation:manage',
          pageCode: 'automation.rules',
          internalOnly: true,
        },
      },
    ],
  },
]

export default deliverRoutes
