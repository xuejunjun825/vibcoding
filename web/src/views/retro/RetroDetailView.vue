<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '@/api/client'
import { listDictionaryUsers, type DictionaryUser } from '@/api/dictionaries'
import { deleteAttachment, downloadAttachment, listAttachments, uploadAttachment } from '@/api/req'
import type { AttachmentRow } from '@/api/types'
import {
  RETRO_ACTION_STATUSES,
  RETRO_ACTION_STATUS_TEXT,
  addRetroAction,
  deleteRetroAction,
  getRetrospective,
  isRetroActionOverdue,
  retroMessage,
  transitionRetrospective,
  updateRetroAction,
  updateRetrospective,
  type RetroActionPayload,
  type RetroActionRow,
  type RetroActionStatus,
  type RetroDetail,
  type RetroTransitionAction,
  type RetroUpdatePayload,
} from '@/api/retrospectives'
import EmptyState from '@/components/EmptyState.vue'
import CustomFieldValuesPanel from '@/components/req/CustomFieldValuesPanel.vue'
import RetroPill from '@/components/retro/RetroPill.vue'
import { usePermission } from '@/composables/usePermission'
import { requirementPath } from '@/views/req/platform'
import {
  RETRO_SECTIONS,
  closeImpact,
  isRetroReadOnly,
  needsIncidentReport,
  transitionOptions,
} from '@/views/retro/retroFlow'
import { formatDate, formatDateTime, formatNumber } from '@/utils/format'

/**
 * 复盘详情（R51，功能码 retro:view / 动作 retro.action.manage、retro.action.verify）。
 *
 * 权限策略：能看（进入本页即已通过 retro:view）与能改分开——
 * 没有 retro.action.manage 时整页只读并说明原因，而不是把按钮藏掉让人猜。
 * 服务端仍是权威：409（RETRO_ACTIONS_OPEN / RETRO_CLOSED / 报告缺失）会以常驻横幅呈现。
 */
const route = useRoute()
const router = useRouter()
const { canAction, denyActionReason } = usePermission()

const canManage = computed(() => canAction('retro.action.manage'))
const canVerify = computed(() => canAction('retro.action.verify'))
const manageEditReason = computed(() => denyActionReason('retro.action.manage', '编辑复盘内容'))
const manageActionReason = computed(() => denyActionReason('retro.action.manage', '管理改进措施'))
const verifyReason = computed(() => denyActionReason('retro.action.verify', '验证改进措施'))
const createActionReason = computed(() => denyActionReason('retro.action.manage', '新增改进措施'))

const retroId = computed(() => {
  const raw = route.params.id
  const value = Array.isArray(raw) ? raw[0] : raw
  const parsed = Number(value)
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 0
})

const loading = ref(true)
const detail = ref<RetroDetail | null>(null)
const loadError = ref<{ message: string; code: string; status: number } | null>(null)
const forbidden = ref(false)

/** 复盘已关闭/已取消：任何写入都不允许（与服务端 RETRO_CLOSED 对齐） */
const frozen = computed(() => !detail.value || isRetroReadOnly(detail.value))
/** 只读 = 冻结 或 没有 manage：用于正文/措施/附件/扩展信息的统一闸门 */
const readOnly = computed(() => frozen.value || !canManage.value)
const readOnlyHint = computed(() => {
  if (!detail.value) return ''
  if (isRetroReadOnly(detail.value)) {
    return detail.value.status === 'CLOSED'
      ? '复盘已关闭：正文、措施、附件与扩展信息全部只读。'
      : '复盘已取消：正文、措施、附件与扩展信息全部只读。'
  }
  if (!canManage.value) return `${manageEditReason.value}，本页以只读方式呈现。`
  return ''
})

const flash = ref<{ title: string; message: string; tone: 'error' | 'warning' } | null>(null)

function showError(caught: unknown, title = '操作未完成'): void {
  flash.value = { title, message: retroMessage(caught), tone: 'error' }
}

async function fetchDetail(): Promise<void> {
  if (!retroId.value) {
    loading.value = false
    loadError.value = {
      message: '地址里的复盘编号无效，请从复盘列表重新进入。',
      code: 'BAD_ROUTE',
      status: 400,
    }
    return
  }
  loading.value = true
  loadError.value = null
  forbidden.value = false
  try {
    detail.value = await getRetrospective(retroId.value)
    syncForm()
  } catch (caught) {
    detail.value = null
    const apiError = caught instanceof ApiError ? caught : null
    forbidden.value = apiError?.status === 403
    loadError.value = {
      message: retroMessage(caught),
      code: apiError?.code ?? 'UNKNOWN',
      status: apiError?.status ?? 0,
    }
  } finally {
    loading.value = false
  }
}

/** 静默刷新主表（保存/流转后回读），不闪整页骨架 */
async function reload(): Promise<void> {
  if (!retroId.value) return
  try {
    detail.value = await getRetrospective(retroId.value)
    syncForm()
  } catch (caught) {
    showError(caught, '复盘刷新失败')
  }
}

/* ---------------- 正文编辑 ---------------- */

const editing = ref(false)
const saving = ref(false)
const form = reactive({
  title: '',
  objective: '',
  actual: '',
  highlights: '',
  problems: '',
  risks: '',
  incidentScope: '',
})

function syncForm(): void {
  const current = detail.value
  if (!current) return
  form.title = current.title
  form.objective = current.objective
  form.actual = current.actual
  form.highlights = current.highlights
  form.problems = current.problems
  form.risks = current.risks
  form.incidentScope = current.incidentScope
}

function startEdit(): void {
  if (readOnly.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能编辑')
    return
  }
  syncForm()
  editing.value = true
}

function cancelEdit(): void {
  editing.value = false
  syncForm()
}

async function saveContent(): Promise<void> {
  const current = detail.value
  if (!current) return
  const title = form.title.trim()
  if (!title) {
    ElMessage.warning('复盘标题必填')
    return
  }
  saving.value = true
  flash.value = null
  try {
    const payload: RetroUpdatePayload = {
      title,
      objective: form.objective.trim(),
      actual: form.actual.trim(),
      highlights: form.highlights.trim(),
      problems: form.problems.trim(),
      risks: form.risks.trim(),
    }
    if (current.type === 'INCIDENT') payload.incidentScope = form.incidentScope.trim()
    await updateRetrospective(current.id, payload)
    ElMessage.success('复盘正文已保存')
    editing.value = false
    await reload()
  } catch (caught) {
    showError(caught, '复盘正文保存失败')
  } finally {
    saving.value = false
  }
}

/* ---------------- 状态流转 ---------------- */

const transitionBusy = ref<'' | RetroTransitionAction>('')
const attachments = ref<AttachmentRow[]>([])
const transitions = computed(() => {
  const current = detail.value
  if (!current) return []
  return transitionOptions({
    detail: current,
    manageReason: canManage.value ? '' : denyActionReason('retro.action.manage', '推进复盘状态'),
    attachmentCount: attachments.value.length,
  })
})

const terminalNote = computed(() => {
  const current = detail.value
  if (!current) return ''
  if (current.status === 'CLOSED') return '复盘已关闭，状态不再变化。'
  if (current.status === 'CANCELLED') return '复盘已取消，状态不再变化。'
  return ''
})

async function runTransition(action: RetroTransitionAction): Promise<void> {
  const current = detail.value
  if (!current) return
  const option = transitions.value.find((item) => item.action === action)
  if (!option) return
  if (option.disabled) {
    ElMessage.warning(option.reason || '当前状态不能执行该操作')
    return
  }
  if (action === 'close') {
    try {
      await ElMessageBox.confirm(closeImpact(current), '关闭复盘', {
        type: 'warning',
        confirmButtonText: '确认关闭',
        cancelButtonText: '再检查一下',
      })
    } catch {
      return
    }
  }
  if (action === 'cancel') {
    try {
      await ElMessageBox.confirm(
        '取消后复盘不可恢复，正文、措施与附件保留但全部转为只读。',
        '取消复盘',
        { type: 'warning', confirmButtonText: '确认取消', cancelButtonText: '返回' },
      )
    } catch {
      return
    }
  }
  transitionBusy.value = action
  flash.value = null
  try {
    await transitionRetrospective(current.id, action)
    ElMessage.success(`已${option.label}`)
    await reload()
  } catch (caught) {
    showError(caught, `「${option.label}」未完成`)
  } finally {
    transitionBusy.value = ''
  }
}

/* ---------------- 改进措施 ---------------- */

const actionDialog = ref(false)
const actionSaving = ref(false)
const actionEditingId = ref<number | null>(null)
const actionForm = reactive<{
  content: string
  ownerUserId: number | null
  dueDate: string
  verifyMethod: string
  status: RetroActionStatus
}>({
  content: '',
  ownerUserId: null,
  dueDate: '',
  verifyMethod: '',
  status: 'OPEN',
})

const users = ref<DictionaryUser[]>([])
const usersLoaded = ref(false)

const actionStatusOptions = computed(() =>
  RETRO_ACTION_STATUSES.filter(
    (status) => status !== 'VERIFIED' || canVerify.value || actionForm.status === 'VERIFIED',
  ).map((status) => ({ value: status, label: RETRO_ACTION_STATUS_TEXT[status] })),
)

function isOverdue(action: RetroActionRow): boolean {
  return action.overdue ?? isRetroActionOverdue(action)
}

async function ensureUsers(): Promise<void> {
  if (usersLoaded.value) return
  usersLoaded.value = true
  try {
    users.value = (await listDictionaryUsers()) ?? []
  } catch {
    // 人员字典是可选辅助：取不到就退回「按编号显示」，不阻断措施维护
    users.value = []
  }
}

function openCreateAction(): void {
  if (readOnly.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能改措施')
    return
  }
  if (!canManage.value) {
    ElMessage.warning(createActionReason.value)
    return
  }
  actionEditingId.value = null
  actionForm.content = ''
  actionForm.ownerUserId = null
  actionForm.dueDate = ''
  actionForm.verifyMethod = ''
  actionForm.status = 'OPEN'
  actionDialog.value = true
  void ensureUsers()
}

function openEditAction(row: RetroActionRow): void {
  if (readOnly.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能改措施')
    return
  }
  if (!canManage.value) {
    ElMessage.warning(manageActionReason.value)
    return
  }
  actionEditingId.value = row.id
  actionForm.content = row.content
  actionForm.ownerUserId = row.ownerUserId ?? null
  actionForm.dueDate = row.dueDate ?? ''
  actionForm.verifyMethod = row.verifyMethod ?? ''
  actionForm.status = row.status
  actionDialog.value = true
  void ensureUsers()
}

async function saveAction(): Promise<void> {
  const current = detail.value
  if (!current) return
  const content = actionForm.content.trim()
  if (!content) {
    ElMessage.warning('改进措施内容必填')
    return
  }
  if (!actionForm.dueDate) {
    ElMessage.warning('改进措施必须给截止日期，否则无法计算逾期')
    return
  }
  if (actionForm.status === 'VERIFIED' && !canVerify.value) {
    ElMessage.warning(verifyReason.value)
    return
  }
  const payload: RetroActionPayload = {
    content,
    ownerUserId: actionForm.ownerUserId,
    dueDate: actionForm.dueDate,
    verifyMethod: actionForm.verifyMethod.trim() || null,
    status: actionForm.status,
  }
  actionSaving.value = true
  flash.value = null
  try {
    if (actionEditingId.value === null) {
      await addRetroAction(current.id, payload)
      ElMessage.success('改进措施已新增')
    } else {
      await updateRetroAction(current.id, actionEditingId.value, payload)
      ElMessage.success('改进措施已更新')
    }
    actionDialog.value = false
    await reload()
  } catch (caught) {
    showError(caught, '改进措施保存失败')
  } finally {
    actionSaving.value = false
  }
}

async function verifyAction(row: RetroActionRow): Promise<void> {
  const current = detail.value
  if (!current) return
  if (frozen.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能改措施')
    return
  }
  if (!canVerify.value) {
    ElMessage.warning(verifyReason.value)
    return
  }
  if (row.status !== 'DONE') {
    ElMessage.warning('只有「已完成」的措施可以验证；先把它改成已完成')
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认措施 #${row.seq}「${row.content}」已达到预期效果？验证后状态为「已验证」。`,
      '验证改进措施',
      { type: 'info', confirmButtonText: '确认验证', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  flash.value = null
  try {
    await updateRetroAction(current.id, row.id, { status: 'VERIFIED' })
    ElMessage.success('措施已验证')
    await reload()
  } catch (caught) {
    showError(caught, '措施验证失败')
  }
}

function deleteBlockedReason(row: RetroActionRow): string {
  if (!canManage.value) return manageActionReason.value
  if (readOnly.value) return readOnlyHint.value || '当前状态不允许改措施'
  if (row.status !== 'OPEN') return '只有「待开始」的措施能删除；已开始的请改成已取消并保留原因'
  if (row.reminderSentAt) return '这条措施已经发过提醒，删除会丢掉催办记录；请改成已取消'
  return ''
}

async function removeAction(row: RetroActionRow): Promise<void> {
  const current = detail.value
  if (!current) return
  const blocked = deleteBlockedReason(row)
  if (blocked) {
    ElMessage.warning(blocked)
    return
  }
  try {
    await ElMessageBox.confirm(`删除改进措施 #${row.seq}「${row.content}」？`, '删除改进措施', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  flash.value = null
  try {
    await deleteRetroAction(current.id, row.id)
    ElMessage.success('改进措施已删除')
    await reload()
  } catch (caught) {
    showError(caught, '改进措施删除失败')
  }
}

/* ---------------- 附件 ---------------- */

const attachmentsLoading = ref(false)
const attachmentError = ref('')
const uploading = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)

async function refreshAttachments(): Promise<void> {
  if (!retroId.value) return
  attachmentsLoading.value = true
  attachmentError.value = ''
  try {
    attachments.value = (await listAttachments('RETROSPECTIVE', retroId.value)) ?? []
  } catch (caught) {
    attachments.value = []
    attachmentError.value = `附件加载失败：${retroMessage(caught)}`
  } finally {
    attachmentsLoading.value = false
  }
}

function pickFile(): void {
  if (readOnly.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能上传附件')
    return
  }
  fileInput.value?.click()
}

async function onFileChange(event: Event): Promise<void> {
  const target = event.target as HTMLInputElement
  const file = target.files?.[0]
  if (!file) return
  const body = new FormData()
  body.append('file', file)
  body.append('bizType', 'RETROSPECTIVE')
  body.append('bizId', String(retroId.value))
  uploading.value = true
  try {
    await uploadAttachment(body)
    ElMessage.success('附件已上传')
    await refreshAttachments()
  } catch (caught) {
    showError(caught, '附件上传失败')
  } finally {
    uploading.value = false
    target.value = ''
  }
}

async function removeAttachment(row: AttachmentRow): Promise<void> {
  if (readOnly.value) {
    ElMessage.warning(readOnlyHint.value || '当前不能删除附件')
    return
  }
  try {
    await ElMessageBox.confirm(`删除附件「${row.fileName}」？`, '删除附件', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    await deleteAttachment(row.id)
    ElMessage.success('附件已删除')
    await refreshAttachments()
  } catch (caught) {
    showError(caught, '附件删除失败')
  }
}

function download(row: AttachmentRow): void {
  void downloadAttachment(row.id, row.fileName).catch((caught: unknown) => {
    showError(caught, '附件下载失败')
  })
}

function sizeText(size?: number): string {
  if (!size) return '—'
  return `${formatNumber(Math.round(size / 1024))} KB`
}

const incidentReportMissing = computed(() => {
  const current = detail.value
  if (!current) return false
  return needsIncidentReport(current) && attachments.value.length === 0
})

function ownerName(row: RetroActionRow): string {
  if (row.ownerName) return row.ownerName
  if (row.ownerUserId) return `#${row.ownerUserId}`
  return '未指定'
}

function goBack(): void {
  void router.push({ name: 'retrospective-list' })
}

onMounted(() => {
  void fetchDetail()
  void refreshAttachments()
})
</script>

<template>
  <div class="retro-detail">
    <div class="retro-detail__crumb">
      <el-button link @click="goBack">← 返回复盘列表</el-button>
    </div>

    <div v-if="loading" class="retro-detail__skeleton" aria-hidden="true">
      <div v-for="index in 10" :key="index" class="skeleton skeleton__row" />
    </div>

    <EmptyState
      v-else-if="loadError"
      :variant="forbidden ? 'forbidden' : 'error'"
      :title="forbidden ? '你没有查看这条复盘的权限' : '复盘打不开'"
      :description="
        loadError.message +
        (loadError.status === 404 && !forbidden
          ? '（也可能是后端复盘接口尚未上线，接口就绪后刷新即可）'
          : '')
      "
      icon="lock"
    >
      <template #action>
        <el-button @click="goBack">返回列表</el-button>
        <el-button type="primary" @click="fetchDetail">重试</el-button>
      </template>
    </EmptyState>

    <template v-else-if="detail">
      <header class="page-head">
        <div class="page-head__left">
          <span class="t-code">{{ detail.code }}</span>
          <h1 class="t-page-title">{{ detail.title }}</h1>
          <RetroPill kind="type" :value="detail.type" />
          <RetroPill kind="status" :value="detail.status" />
          <RetroPill v-if="detail.actionStats.overdue > 0" kind="overdue">
            {{ detail.actionStats.overdue }} 条措施逾期
          </RetroPill>
        </div>
        <div class="page-head__actions">
          <el-button
            v-if="!editing"
            :disabled="readOnly"
            :title="readOnly ? readOnlyHint : '编辑五段正文'"
            @click="startEdit"
          >
            编辑正文
          </el-button>
          <template v-else>
            <el-button :disabled="saving" @click="cancelEdit">取消</el-button>
            <el-button type="primary" :loading="saving" @click="saveContent">保存</el-button>
          </template>
          <el-button
            v-for="option in transitions"
            :key="option.action"
            :type="option.tone === 'primary' ? 'primary' : option.tone === 'danger' ? 'danger' : 'default'"
            :plain="option.tone === 'danger'"
            :disabled="option.disabled || Boolean(transitionBusy)"
            :title="option.disabled ? option.reason : `把复盘推进到「${option.label}」`"
            :loading="transitionBusy === option.action"
            @click="runTransition(option.action)"
          >
            {{ option.label }}
          </el-button>
        </div>
      </header>

      <div v-if="readOnlyHint" class="retro-detail__notice">
        {{ readOnlyHint }}
      </div>
      <div v-if="terminalNote" class="retro-detail__notice">{{ terminalNote }}</div>

      <div v-if="flash" class="retro-detail__flash" role="alert">
        <div class="retro-detail__flash-body">
          <strong class="retro-detail__flash-title">{{ flash.title }}</strong>
          <span class="retro-detail__flash-text">{{ flash.message }}</span>
        </div>
        <el-button link @click="flash = null">关闭</el-button>
      </div>

      <section class="surface surface--pad retro-detail__meta-col">
        <dl class="retro-detail__facts">
          <div>
            <dt>触发原因</dt>
            <dd><RetroPill kind="trigger" :value="detail.triggerReason" size="sm" /></dd>
          </div>
          <div>
            <dt>项目</dt>
            <dd>{{ detail.projectName ?? '未关联' }}</dd>
          </div>
          <div>
            <dt>版本</dt>
            <dd>{{ detail.releaseCode ?? detail.releaseName ?? (detail.releaseId ? `#${detail.releaseId}` : '未关联') }}</dd>
          </div>
          <div>
            <dt>负责人</dt>
            <dd>{{ detail.ownerName ?? (detail.ownerUserId ? `#${detail.ownerUserId}` : '未指定') }}</dd>
          </div>
          <div>
            <dt>创建时间</dt>
            <dd>{{ formatDateTime(detail.createdAt) }}</dd>
          </div>
          <div>
            <dt>更新时间</dt>
            <dd>{{ formatDateTime(detail.updatedAt) }}</dd>
          </div>
          <div v-if="detail.closedAt">
            <dt>关闭时间</dt>
            <dd>{{ formatDateTime(detail.closedAt) }}</dd>
          </div>
        </dl>
      </section>

      <section class="surface surface--pad">
        <header class="retro-detail__block-head">
          <h2 class="t-block-title">复盘正文</h2>
          <span class="t-aux">五段：目标 / 实际 / 亮点 / 问题与根因 / 风险登记</span>
        </header>

        <div v-if="editing" class="retro-detail__form">
          <label class="retro-detail__form-row">
            <span>标题</span>
            <el-input v-model="form.title" maxlength="200" show-word-limit />
          </label>
          <label class="retro-detail__form-row">
            <span>复盘目标</span>
            <el-input v-model="form.objective" type="textarea" :rows="3" maxlength="4000" show-word-limit />
          </label>
          <label class="retro-detail__form-row">
            <span>实际结果</span>
            <el-input v-model="form.actual" type="textarea" :rows="3" maxlength="4000" show-word-limit />
          </label>
          <label class="retro-detail__form-row">
            <span>亮点</span>
            <el-input v-model="form.highlights" type="textarea" :rows="3" maxlength="4000" show-word-limit />
          </label>
          <label class="retro-detail__form-row">
            <span>问题与根因</span>
            <el-input v-model="form.problems" type="textarea" :rows="4" maxlength="4000" show-word-limit />
          </label>
          <label class="retro-detail__form-row">
            <span>风险登记</span>
            <el-input v-model="form.risks" type="textarea" :rows="3" maxlength="4000" show-word-limit />
          </label>
          <label v-if="detail.type === 'INCIDENT'" class="retro-detail__form-row">
            <span>故障影响范围</span>
            <el-input
              v-model="form.incidentScope"
              type="textarea"
              :rows="3"
              maxlength="2000"
              show-word-limit
            />
          </label>
          <p class="retro-detail__form-hint">
            保存走整体提交；清空某段即等于「这段还没写」，不会报错。收起编辑前点「保存」才生效。
          </p>
        </div>

        <div v-else class="retro-detail__sections">
          <section
            v-for="section in RETRO_SECTIONS"
            :key="section.key"
            class="retro-detail__section"
          >
            <h3 class="retro-detail__section-title">{{ section.label }}</h3>
            <p v-if="detail[section.key]" class="retro-detail__section-text">
              {{ detail[section.key] }}
            </p>
            <p v-else class="retro-detail__section-empty">
              未填写<span class="t-aux">（{{ section.hint }}）</span>
            </p>
          </section>
          <section v-if="detail.type === 'INCIDENT'" class="retro-detail__section">
            <h3 class="retro-detail__section-title">故障影响范围</h3>
            <p v-if="detail.incidentScope" class="retro-detail__section-text">
              {{ detail.incidentScope }}
            </p>
            <p v-else class="retro-detail__section-empty">未填写</p>
          </section>
        </div>
      </section>

      <section class="surface surface--pad">
        <header class="retro-detail__block-head">
          <h2 class="t-block-title">改进措施</h2>
          <span class="t-aux">
            共 {{ detail.actionStats.total }} 条 · 未完成 {{ detail.actionStats.open }} · 逾期
            {{ detail.actionStats.overdue }}
          </span>
          <el-button
            class="retro-detail__head-action"
            type="primary"
            plain
            :disabled="readOnly || !canManage"
            :title="readOnly ? readOnlyHint : canManage ? '新增一条改进措施' : createActionReason"
            @click="openCreateAction"
          >
            + 新增措施
          </el-button>
        </header>

        <el-table :data="detail.actions" border row-key="id" size="small" empty-text="暂无数据">
          <el-table-column label="#" width="56">
            <template #default="{ row }">
              <span class="t-code">{{ row.seq }}</span>
            </template>
          </el-table-column>
          <el-table-column label="改进内容" min-width="240">
            <template #default="{ row }">
              <span class="retro-detail__action-text">{{ row.content }}</span>
            </template>
          </el-table-column>
          <el-table-column label="责任人" width="110">
            <template #default="{ row }">{{ ownerName(row) }}</template>
          </el-table-column>
          <el-table-column label="截止日期" width="130">
            <template #default="{ row }">
              <span :class="{ 'retro-detail__due--late': isOverdue(row) }">{{
                formatDate(row.dueDate)
              }}</span>
              <RetroPill v-if="isOverdue(row)" kind="overdue" size="sm" class="retro-detail__due-pill" />
            </template>
          </el-table-column>
          <el-table-column label="验证方式" min-width="150">
            <template #default="{ row }">
              <span class="retro-detail__verify">{{ row.verifyMethod || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <RetroPill kind="action" :value="row.status" size="sm" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="190" fixed="right">
            <template #default="{ row }">
              <el-button
                link
                type="primary"
                :disabled="readOnly || !canManage"
                :title="readOnly ? readOnlyHint : canManage ? '编辑措施' : manageActionReason"
                @click="openEditAction(row)"
              >
                编辑
              </el-button>
              <el-button
                link
                type="primary"
                :disabled="frozen || !canVerify || row.status !== 'DONE'"
                :title="
                  frozen
                    ? readOnlyHint
                    : !canVerify
                      ? verifyReason
                      : row.status !== 'DONE'
                        ? '只有「已完成」的措施可以验证'
                        : '标记为已验证'
                "
                @click="verifyAction(row)"
              >
                验证
              </el-button>
              <el-button
                link
                type="danger"
                :disabled="Boolean(deleteBlockedReason(row))"
                :title="deleteBlockedReason(row) || '删除这条措施'"
                @click="removeAction(row)"
              >
                删除
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState
              compact
              title="还没有改进措施"
              description="措施要能验证：写清做什么、谁负责、什么时候完成、怎么判断做到了。"
              icon="inbox"
            />
          </template>
        </el-table>
      </section>

      <section class="surface surface--pad">
        <header class="retro-detail__block-head">
          <h2 class="t-block-title">关联需求</h2>
          <span class="t-aux">共 {{ detail.requirements.length }} 条</span>
        </header>
        <el-table
          :data="detail.requirements"
          border
          row-key="id"
          size="small"
          empty-text="暂无数据"
        >
          <el-table-column label="编号" width="140">
            <template #default="{ row }">
              <router-link class="retro-detail__link" :to="requirementPath(row.id)">
                {{ row.code }}
              </router-link>
            </template>
          </el-table-column>
          <el-table-column label="标题" min-width="280">
            <template #default="{ row }">
              <router-link class="retro-detail__link" :to="requirementPath(row.id)">
                {{ row.title }}
              </router-link>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">{{ row.status || '—' }}</template>
          </el-table-column>
          <el-table-column label="优先级" width="100">
            <template #default="{ row }">{{ row.priority || '—' }}</template>
          </el-table-column>
          <template #empty>
            <EmptyState
              compact
              title="没有关联需求"
              description="阶段复盘建议关联这个版本交付的需求；关联后可从需求反查复盘。"
              icon="inbox"
            />
          </template>
        </el-table>
      </section>

      <section class="surface surface--pad">
        <header class="retro-detail__block-head">
          <h2 class="t-block-title">附件</h2>
          <span class="t-aux">
            事故报告、复盘纪要、监控截图等{{ needsIncidentReport(detail) ? '；故障类复盘提交评审前至少 1 个' : '' }}
          </span>
          <el-button
            class="retro-detail__head-action"
            type="primary"
            plain
            :loading="uploading"
            :disabled="readOnly"
            :title="readOnly ? readOnlyHint : '上传附件'"
            @click="pickFile"
          >
            上传附件
          </el-button>
          <input ref="fileInput" type="file" class="retro-detail__file" @change="onFileChange" />
        </header>

        <p v-if="incidentReportMissing" class="retro-detail__warn">
          这次是
          {{ detail.triggerReason === 'ROLLBACK' ? '回滚' : detail.triggerReason === 'P0_DEFECT' ? 'P0' : 'P1' }}
          级故障复盘：提交评审前必须上传事故报告，否则服务端会拒绝并提示
          「故障类复盘提交评审前必须上传事故报告附件」。
        </p>
        <p v-if="attachmentError" class="retro-detail__warn">{{ attachmentError }}</p>

        <div v-if="attachmentsLoading" class="retro-detail__skeleton" aria-hidden="true">
          <div v-for="index in 3" :key="index" class="skeleton skeleton__row" />
        </div>
        <EmptyState
          v-else-if="attachments.length === 0"
          compact
          title="还没有附件"
          :description="
            needsIncidentReport(detail)
              ? '故障复盘请上传事故报告；没有附件时「提交评审」按钮会保持禁用。'
              : '可以上传复盘纪要、数据截图等佐证材料。'
          "
          icon="file"
        />
        <ul v-else class="retro-detail__files">
          <li v-for="row in attachments" :key="row.id" class="retro-detail__file-row">
            <button type="button" class="retro-detail__file-name" @click="download(row)">
              {{ row.fileName }}
            </button>
            <span class="t-aux">{{ sizeText(row.size) }}</span>
            <span class="t-aux">{{ row.uploadedBy || '—' }}</span>
            <span class="t-aux">{{ formatDateTime(row.createdAt) }}</span>
            <el-button
              link
              type="danger"
              :disabled="readOnly"
              :title="readOnly ? readOnlyHint : '删除附件'"
              @click="removeAttachment(row)"
            >
              删除
            </el-button>
          </li>
        </ul>
      </section>

      <CustomFieldValuesPanel
        biz-type="RETROSPECTIVE"
        :biz-id="detail.id"
        :project-id="detail.projectId"
        :readonly="isRetroReadOnly(detail) || !canManage"
      />

      <p class="retro-detail__foot t-aux">
        最后更新 {{ formatDateTime(detail.updatedAt) }} · 编号 {{ detail.code }}
      </p>

      <el-dialog
        v-model="actionDialog"
        :title="actionEditingId === null ? '新增改进措施' : '编辑改进措施'"
        width="560px"
      >
        <el-form label-width="96px">
          <el-form-item label="改进内容" required>
            <el-input
              v-model="actionForm.content"
              type="textarea"
              :rows="3"
              maxlength="2000"
              show-word-limit
              placeholder="做什么、改哪个环节，写清可验证的结果"
            />
          </el-form-item>
          <el-form-item label="责任人">
            <el-select
              v-model="actionForm.ownerUserId"
              clearable
              filterable
              placeholder="默认留空表示未指定"
              style="width: 100%"
            >
              <el-option
                v-for="user in users"
                :key="user.id"
                :label="`${user.name}（${user.username}）`"
                :value="user.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="截止日期" required>
            <el-date-picker
              v-model="actionForm.dueDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择日期"
              style="width: 100%"
            />
            <p class="retro-detail__form-hint">超过截止日期仍未完成，列表会打上「逾期」红标。</p>
          </el-form-item>
          <el-form-item label="验证方式">
            <el-input
              v-model="actionForm.verifyMethod"
              maxlength="500"
              placeholder="怎么判断做到了，例如「回归用例全绿 + 监控 7 天无告警」"
            />
          </el-form-item>
          <el-form-item label="状态">
            <el-select v-model="actionForm.status" style="width: 100%">
              <el-option
                v-for="option in actionStatusOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <p v-if="!canVerify" class="retro-detail__form-hint">
              {{ verifyReason }}，所以「已验证」不可选；你仍可以把它改成已完成。
            </p>
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="actionDialog = false">取消</el-button>
          <el-button type="primary" :loading="actionSaving" @click="saveAction">保存</el-button>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<style scoped>
.retro-detail {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.retro-detail__crumb {
  display: flex;
  align-items: center;
}
.retro-detail__skeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.retro-detail__notice {
  padding: 8px 12px;
  background: var(--color-info-bg);
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  font-size: 12px;
  color: var(--info-ink);
  line-height: 1.6;
}
.retro-detail__flash {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  background: var(--color-danger-bg);
  border: 1px solid var(--color-danger);
  border-radius: var(--r-ctl);
}
.retro-detail__flash-body {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.retro-detail__flash-title {
  font-size: 13px;
  color: var(--danger-ink);
}
.retro-detail__flash-text {
  font-size: 12px;
  color: var(--danger-ink);
  line-height: 1.6;
}
.retro-detail__facts {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px 16px;
  margin: 0;
}
.retro-detail__facts dt {
  font-size: 12px;
  color: var(--text-muted-aa);
}
.retro-detail__facts dd {
  margin: 2px 0 0;
  font-size: 13px;
  color: var(--text-body);
}
.retro-detail__block-head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--divider);
}
.retro-detail__head-action {
  margin-left: auto;
}
.retro-detail__sections {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.retro-detail__section {
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-card);
}
.retro-detail__section:first-child {
  grid-column: 1 / -1;
}
.retro-detail__section-title {
  margin: 0 0 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted-aa);
}
.retro-detail__section-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-body);
  white-space: pre-wrap;
}
.retro-detail__section-empty {
  margin: 0;
  font-size: 13px;
  color: var(--text-weak);
}
.retro-detail__form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.retro-detail__form-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-muted-aa);
}
.retro-detail__form-hint {
  margin: 4px 0 0;
  width: 100%;
  font-size: 12px;
  color: var(--text-muted-aa);
  line-height: 1.6;
}
.retro-detail__action-text {
  white-space: pre-wrap;
  line-height: 1.6;
}
.retro-detail__verify {
  color: var(--text-body);
  line-height: 1.6;
}
.retro-detail__due--late {
  color: var(--color-danger);
}
.retro-detail__due-pill {
  margin-left: 6px;
}
.retro-detail__link {
  color: var(--color-primary);
  text-decoration: none;
}
.retro-detail__link:hover {
  text-decoration: underline;
}
.retro-detail__warn {
  margin: 0 0 10px;
  padding: 8px 12px;
  background: var(--color-warning-bg);
  border: 1px solid var(--color-warning-bg);
  border-radius: var(--r-ctl);
  font-size: 12px;
  color: var(--warning-ink);
  line-height: 1.6;
}
.retro-detail__files {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.retro-detail__file-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--r-ctl);
  font-size: 12px;
}
.retro-detail__file-name {
  border: 0;
  background: none;
  padding: 0;
  font-size: 13px;
  color: var(--color-primary);
  cursor: pointer;
  text-align: left;
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.retro-detail__file-name:hover {
  text-decoration: underline;
}
.retro-detail__file-name:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 2px;
}
.retro-detail__file {
  display: none;
}
.retro-detail__foot {
  margin: 0;
  text-align: right;
}
@media (max-width: 1100px) {
  .retro-detail__facts {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .retro-detail__sections {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
