# VMillet 文档索引

本目录只描述 VMillet 对 vivo OriginOS 冻结栈的适配与模块实现。

| 文档 | 内容 |
| --- | --- |
| [vivo 冻结栈与适配架构](./vivo-freezer-stack.md) | `com.vivo.services.freezer.*` 冻结栈、闸门策略、统计数据流与单进程 IPC |
| [Hook 点位矩阵](./hook-points-matrix.md) | `V*` vivo 冻结栈点位与 `S*` AOSP/系统服务点位的完整清单 |
| [Doze 与唤醒治理](./doze-and-wake-governance.md) | `DeviceIdleController` 状态机、强制深睡、广播/服务/Job/Alarm 治理与白名单投射 |
| [整体适配报告](./vivo-xmillet-parity-report.md) | vivo 适配完成项、未覆盖项与实机验收记录 |
| [私有策略调查](./vivo-xmillet-parity-plan.md) | XMillet 小米私有能力在 vivo 侧的对应实现与取舍 |

约定：`V*` 为 vivo 冻结栈原生入口，`S*` 为 Android 13–17 通用系统服务入口；点位安装结果统一由
`HookInstallRegistry` 记账并经 `SystemBinderService` 上报给 App。
