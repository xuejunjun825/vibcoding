# TeamFlow 起不来（subagents 注册表为空）— 根因与修法

- 记录时间：2026-12-03
- 宿主：DSH `0.2.2-rc.5`（`@deepseek-ai/dsh-desktop-runtime`）
- 插件：`dsh-plugin-teamflow` 原 `0.3.3` → 升级 `0.3.5`

## 现象

`teamflow_start` 恒失败：`启动流水线失败：没有可用的子代理提供者（subagents 注册表为空）`。
但 `subagent` / `list_agents` 工具正常，说明宿主侧 provider 是存在的。

## 根因（两条，都是 dsh 0.2.2-rc.2 的破坏性变更）

1. **`ctx.subagents.list()` 被删除**：`SubagentRuntime` 现在只有 `providers: Map` 与 `getProvider(name)`。
   插件 `0.3.3` 的 `providerName()` 是 `if (typeof subagents.list !== "function") return null` → 直接返回 null → 报 `run.noProvider`。
2. **`startActivation` 的 `request` 嵌套被移除**：`prompt` / `parent` / `agentOptions` 提升到 spec 顶层。
   插件仍传 `{ request: { prompt, parent, ... } }` → 宿主读 `spec.parent.id` 会 TypeError（第 1 条修好后立刻撞上）。

## 修法

把插件升级到官方修复版：`dsh-plugin-teamflow` **0.3.5**（0.3.4 起两条都已修：`providerName()` 改为
`getProvider("spawn") → getProvider("fork") → list()` 回退；`startActivation` 改为 spec 顶层展开 + 兼容性保留 `request`）。

升级命令（profile 目录内）：

```
cd ~/.dsh/profiles/desktop
dsh plugin --profile desktop add dsh-plugin-teamflow@0.3.5
```

升级后**必须重启 DSH**（宿主模块在进程内加载，改了磁盘不会热替换）。

## 验证

重启后调用 `teamflow_start`（带 `branchPolicy="keep"`），能返回 runId 即修复；随后 `teamflow_cancel` 收掉验证 run。

## 备注

- `engines.dsh` 仍为 `>=0.2.1-rc.5 <0.3.0`，0.3.5 覆盖当前宿主，无需版本豁免。
- 手工补丁（改 `lib/host.mjs` 的 `providerName` 与两处 `startActivation`）在升级前已还原，避免与 0.3.5 冲突。

## 验证结果（2026-12-03）

- 重启 DSH 后实测：`teamflow_start` 返回 `runId=tf-mx6tvp8h-ekhw8y, status=running` —— 流水线正常起跑，故障已修复。
- 验证 run 随后 `teamflow_cancel` 取消（只为自检，不产出代码）。
