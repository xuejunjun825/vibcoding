<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  createProject,
  listProducts,
  listProjectGroups,
  listProjects,
  type ProductRow,
  type ProjectCreatePayload,
  type ProjectGroupRow,
  type ProjectRow,
} from '@/api/projects'
import EmptyState from '@/components/EmptyState.vue'
import ErrorState from '@/components/ErrorState.vue'
import '@/views/admin/admin-shared.css'

/**
 * 项目与产品（r49，页面码 admin.projects，功能码 project:manage）。
 * 四级主数据：项目组 → 项目 →（项目 × 产品 多对多）→ 模块；需求按项目隔离。
 */
const tab = ref<'project' | 'group' | 'product'>('project')

const projects = ref<ProjectRow[]>([])
const groups = ref<ProjectGroupRow[]>([])
const products = ref<ProductRow[]>([])
const loading = ref(false)
const error = ref<{ message: string; code?: string; status?: number } | null>(null)

const dialog = ref(false)
const saving = ref(false)
const form = reactive<ProjectCreatePayload>({
  code: '',
  name: '',
  groupId: null,
  line: 'SELF',
  vendorId: null,
  startDate: null,
  endDate: null,
})

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    const [projectList, groupList, productList] = await Promise.all([
      listProjects(),
      listProjectGroups(),
      listProducts(),
    ])
    projects.value = projectList ?? []
    groups.value = groupList ?? []
    products.value = productList ?? []
  } catch (err) {
    error.value = {
      message: (err as Error).message || '主数据加载失败',
      code: (err as { code?: string }).code,
      status: (err as { status?: number }).status,
    }
  } finally {
    loading.value = false
  }
}

function openCreate(): void {
  form.code = ''
  form.name = ''
  form.groupId = groups.value[0]?.id ?? null
  form.line = 'SELF'
  form.vendorId = null
  form.startDate = null
  form.endDate = null
  dialog.value = true
}

async function submit(): Promise<void> {
  if (!form.code.trim() || !form.name.trim()) {
    ElMessage.warning('项目编码与名称必填')
    return
  }
  if (form.line === 'VENDOR' && !form.vendorId) {
    ElMessage.warning('厂商项目必须选择承接厂商')
    return
  }
  saving.value = true
  try {
    await createProject({ ...form, vendorId: form.line === 'VENDOR' ? form.vendorId : null })
    ElMessage.success('项目已创建')
    dialog.value = false
    await load()
  } catch (err) {
    ElMessage.error((err as Error).message || '创建失败')
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="admin-page">
    <div class="page-head">
      <div>
        <h2>项目与产品</h2>
        <p class="muted">
          项目组 → 项目 → 产品（跨项目共享）→ 模块；需求挂项目后按项目隔离，非成员在列表级就看不到。
        </p>
      </div>
      <el-button type="primary" @click="openCreate">新建项目</el-button>
    </div>

    <el-tabs v-model="tab">
      <el-tab-pane label="项目" name="project">
        <el-table v-loading="loading" :data="projects" border>
          <el-table-column prop="code" label="编码" width="150" />
          <el-table-column prop="name" label="名称" min-width="160" />
          <el-table-column prop="groupName" label="项目组" width="150" />
          <el-table-column prop="line" label="条线" width="90" />
          <el-table-column prop="vendorName" label="承接厂商" width="140" />
          <el-table-column prop="memberCount" label="成员" width="80" />
          <el-table-column prop="startDate" label="开始" width="120" />
          <el-table-column prop="endDate" label="结束" width="120" />
          <el-table-column prop="status" label="状态" width="100" />
        </el-table>
        <ErrorState v-if="error" :message="error.message" :code="error.code" :status="error.status" @retry="load" />
        <EmptyState v-else-if="!loading && !projects.length" title="还没有项目" description="点右上「新建项目」把项目组与条线配上" />
      </el-tab-pane>

      <el-tab-pane label="项目组" name="group">
        <el-table v-loading="loading" :data="groups" border>
          <el-table-column prop="code" label="编码" width="160" />
          <el-table-column prop="name" label="名称" min-width="200" />
          <el-table-column prop="status" label="状态" width="120" />
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="产品" name="product">
        <el-table v-loading="loading" :data="products" border>
          <el-table-column prop="code" label="编码" width="160" />
          <el-table-column prop="name" label="名称" min-width="200" />
          <el-table-column prop="status" label="状态" width="120" />
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="dialog" title="新建项目" width="520px">
      <el-form label-width="96px">
        <el-form-item label="项目编码" required>
          <el-input v-model="form.code" placeholder="PRJ-XXX" />
        </el-form-item>
        <el-form-item label="项目名称" required>
          <el-input v-model="form.name" placeholder="例如：订单中台" />
        </el-form-item>
        <el-form-item label="项目组">
          <el-select v-model="form.groupId" placeholder="选择项目组" style="width: 100%">
            <el-option v-for="g in groups" :key="g.id" :label="`${g.code} · ${g.name}`" :value="g.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="条线">
          <el-radio-group v-model="form.line">
            <el-radio value="SELF">自研</el-radio>
            <el-radio value="VENDOR">厂商承接</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.line === 'VENDOR'" label="承接厂商" required>
          <el-input v-model.number="form.vendorId" placeholder="厂商 ID（VEN-A=1）" />
        </el-form-item>
        <el-form-item label="起止日期">
          <el-date-picker
            v-model="form.startDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="开始"
            style="width: 48%"
          />
          <span style="margin: 0 6px">~</span>
          <el-date-picker
            v-model="form.endDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="结束"
            style="width: 44%"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>
