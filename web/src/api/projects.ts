/**
 * 项目组 / 项目 / 产品 / 模块（r49）。
 * 端点前缀 /api/req/projects|project-groups|products，契约见 docs/teamflow/DESIGN-PROJECT-MODEL.md §4。
 */
import { http } from './client'

const REQ = '/api/req'

export interface ProjectGroupRow {
  id: number
  code: string
  name: string
  ownerUserId?: number | null
  status?: string
}

export interface ProductRow {
  id: number
  code: string
  name: string
  ownerUserId?: number | null
  status?: string
}

export interface ModuleRow {
  id: number
  productId: number
  code: string
  name: string
  sortNo?: number
  status?: string
}

export interface ProjectRow {
  id: number
  code: string
  name: string
  domainId?: number | null
  ownerUserId?: number | null
  status?: string
  groupId?: number | null
  groupCode?: string | null
  groupName?: string | null
  line?: 'SELF' | 'VENDOR' | string
  vendorId?: number | null
  vendorName?: string | null
  startDate?: string | null
  endDate?: string | null
  productIds?: number[]
  memberCount?: number
}

export interface ProjectCreatePayload {
  code: string
  name: string
  domainId?: number | null
  ownerUserId?: number | null
  groupId?: number | null
  line?: 'SELF' | 'VENDOR'
  vendorId?: number | null
  startDate?: string | null
  endDate?: string | null
}

export function listProjectGroups(): Promise<ProjectGroupRow[]> {
  return http.get<ProjectGroupRow[] | { items: ProjectGroupRow[] }>(`${REQ}/project-groups`).then((r) =>
    Array.isArray(r) ? r : r.items ?? [],
  )
}

export function listProducts(): Promise<ProductRow[]> {
  return http.get<ProductRow[] | { items: ProductRow[] }>(`${REQ}/products`).then((r) =>
    Array.isArray(r) ? r : r.items ?? [],
  )
}

export function listModules(productId: number): Promise<ModuleRow[]> {
  return http.get<ModuleRow[] | { items: ModuleRow[] }>(`${REQ}/products/${productId}/modules`).then((r) =>
    Array.isArray(r) ? r : r.items ?? [],
  )
}

export function listProjects(): Promise<ProjectRow[]> {
  return http.get<ProjectRow[] | { items: ProjectRow[] }>(`${REQ}/projects`).then((r) =>
    Array.isArray(r) ? r : r.items ?? [],
  )
}

export function listMyProjects(): Promise<ProjectRow[]> {
  return http.get<ProjectRow[]>(`${REQ}/projects/mine`)
}

export function createProject(payload: ProjectCreatePayload): Promise<ProjectRow> {
  return http.post<ProjectRow>(`${REQ}/projects`, payload)
}

export function updateProject(id: number, payload: Partial<ProjectCreatePayload>): Promise<ProjectRow> {
  return http.put<ProjectRow>(`${REQ}/projects/${id}`, payload)
}
