# VMillet 全功能对齐与 vivo 深度适配报告

## 1. 基线与目标

- 上游基线：XMillet `1.6.1`（versionCode `1610`）
- 适配版本：VMillet `1.6.1-vivo.13`（versionCode `1622`）；实机功能验收基于
  `vivo.10`，`vivo.11` 补全 v1/v2/v3 签名方案，`vivo.12` 修复模板自冻结与
  启动期强制冻结，`vivo.13` 禁止强制冻结系统/预装应用。
- 包名 / namespace：`io.github.wmdhs12138.vmillet` / `io.github.wmdhs12138.millet`
- 目标：在 VMillet 中保留 XMillet 的通用功能、策略模型、统计与交互，同时把小米私有冻结栈
  替换为 vivo OriginOS 的 `FreezerManager / PEM / ABE / RMS / DeviceIdle` 真实链路。

## 2. 总体结论

用户可感知功能与通用系统策略已对齐；小米专属 Hook 已由 vivo 冻结栈实现替代。
当前剩余差异集中在 vivo 不存在的厂商诊断接口、DPM 企业策略，以及需要在实机重启模块后确认的
运行期上报项，详见第 4 节。

## 3. 已完成适配

### 3.1 冻结栈与 Hook

- system_server 作用域：
  - `V2–V8`：`FreezerManager` freeze/forceFreeze/freezeProcess/thaw/forceThaw/thawProcess；
  - `V9/V10/V11`：`Process#setProcessFrozen`、`FreezeRecord#doFreeze/doThaw`；
  - `V12/V16/V17`：RMS 策略判定、RMS 包级强杀、RMS 批量 PID 强杀的查杀保护；
  - `V13/V14/V15`：云免冻 / 云 Doze / 后台启动云名单捕获；
  - `V18/V19`：外部刷新后重放 `alarm_app` / `job_app` / `im_push` 保活投影；
  - AOSP 通用 S 点位与 `S71/S72` 启动阶段门控。
- `com.vivo.pem` 作用域：
  - `VP1/VP2`：连接 system_server，按开关清空/重载 `FreezeApp` 内存 `white_list`；
  - `VP3`：拦截 PEM `ForceStopUtils` 后台 `force_stop`，保留高温/口袋模式；
  - `VP4/VP5`：按独立开关拦截 PEM 后台增删 AOSP 省电白名单。
- Hook 覆盖账本：
  - system_server 与 PEM 两个进程分别记账，PEM 通过 `TX_REPORT_AUX_HOOK_COVERAGE`
    上报；UI 合并显示 `installed/total` 与跳过/失败明细；
  - HookCheck 映射与当前实际安装点一一对应。

### 3.2 查杀保护

- `disableKill` 开启时保护三方应用；
- 关闭 `disableKill` 时仍保护已冻结应用与 `whiteAppSet` 应用；
- PEM 的 `ForceStopUtils` 与 RMS 包级/批量执行路径均有兜底；
- 保护的查询路径避免在热路径做阻塞式 PackageManager 查询。
- 实机日志已记录 `RmsKillingSkipServer` 与 `VivoAmsImpl.killProcessByRms`
  的 `KILL_BLOCKED` 事件（V12/V17 生效）；V16 包级强杀路径仍保留为代码路径验证，
  当前无独立触发记录。

### 3.3 充电策略

- `V5–V7` 继续拦截 `reason="charging"` 解冻；
- Aligning 小米 `P33_CHARGE_STRATEGY` 后确认 vivo 没有“插电停止新冻结”的同名机制，
  `FrozenConfig.updatePackageChargingState` 只影响充电豁免，不照搬该 Hook；
- 单应用诊断新增“设备正在充电”提示。

### 3.4 电池策略真值

- `BatteryPolicyApplier` 除 AOSP Doze 白名单 / AppOps 外，新增：
  - 通过 ABE `content://com.vivo.abe.highpower.provider/malicelist` 写
    `buttonStatus` / `isUserChoice` / `userKill`，与 `com.iqoo.powersaving` 使用同一写路径；
  - 允许后台耗电 → 目标模式 `ALLOW_BACKGROUND`；恢复默认 → `SMART_CONTROL`；
- 新增 `VivoPowerPolicyWriter`；Provider 写路径已用 Root shell 对无害系统行验证并恢复原值；
- 新增 `VivoPowerPolicyJournal` 记录模块改动前的 vivo 模式，模块清理时逐项恢复；
- AppProfile 继续显示智能控制 / 允许后台耗电 / 限制后台耗电，并区分 AOSP 白名单与 vivo 原生
  `type_request_dpms_persistent` 名单；
- `type_request_dpms_persistent` 属于 DPM/企业限制链路，不自动改写，仅提供诊断展示。

### 3.5 保活名单

- `VivoKeepAliveSync` 将 `messageAppSet`（扣除 `ignoreNetworkWakeSet`）投影到：
  - `FrozenConfig["alarm_app"]`
  - `FrozenConfig["job_app"]`
  - `FrozenImApp` 的 `im_push`（仅在原生 IM 冻结支持开启时）
- 保留原生项，只回滚模块新增项；支持外部刷新与热重载账本；
- 消息应用变更联动 `DeviceIdleController` AppId 投射与上述名单刷新。
- 实机将 `com.android.bips` 临时设为消息应用后，三条同步日志均出现
  `message=1`：`alarm_app native=4→total=5`、`job_app native=0→total=1`、
  `im_push native=3→total=4`；关闭后分别恢复为 `4/0/3`，验证了投影与回滚。
- 实机将微信、QQ 依次设为消息应用：`alarm_app` 由 4 增至 5、6，
  `job_app` 由 0 增至 1、2；`im_push` 保持 native=3 不变，说明两者已在原生 IM
  保活名单中且模块不重复添加；关闭后恢复 `alarm_app=4`、`job_app=0`。

### 3.6 云名单与 Doze

- 读取 PEM UEPP 的 FreezeApp / DozeWhiteAppPlugin 配置，并捕获 system_server 运行期免冻来源；
- 捕获 `BackgroundActivityWhite/Black` 后台启动云名单；
- 云名单页保留四个标签页与完整中文标签；
- 独立恢复 `blockAddPowerSaveWhitelistApps` 开关（默认开启），不再与云 Doze 开关混用；
- 模块未连接时，App 侧可读取 UEPP 文件；Root 可用时回退到 `/data/bbkcore` 云覆盖文件。

### 3.7 诊断与 UI

- 单应用“为什么未冻结”新增：
  - 前台可见、活跃前台服务、低延迟/常规硬解、传感器联动、动态壁纸、自动填充角色、
    前台 Binder 绑定、充电状态；
  - 模块最近一次拦截记录（`FreezeRejectionTracker`，修复此前只清空不写入）；
  - vivo 原生 persistent 名单、AOSP 电池优化白名单、vivo 后台耗电模式区分；
  - 无明确 blocker 时的“等待系统调度”说明。
- 实机对微信执行“未冻结诊断”：输出“云免冻来源已被模块屏蔽”、
  “命中 vivo 云 Doze 白名单”和“当前等待系统调度”，验证了新增诊断项与云报文字段。
- 硬件传感器联动改为 vivo Android 17 `SensorService` 的
  `set-uid-state <package> idle --user <id>` / `reset-uid-state` shellCommand，
  替代 Xiaomi 的 `sensorsControl stop/resume`。
- 应用列表新增“云名单”分类筛选；
- 实机应用策略页验证分类菜单存在 `云名单 (26)` 筛选项；
- 修复法语/德语入口但缺少资源的问题：恢复上游 `values-de` / `values-fr` 并替换品牌；
- 恢复 About 支持区块与二维码预览（资源文件原本仍随包打包）；
- 抬头状态、统计、策略模板、备份恢复继续沿用 XMillet 结构，新增偏好键已加入备份/重置白名单。

### 3.8 故障处理与清理

- 模块清理时同时恢复 AOSP 电池策略与 vivo 后台耗电模式；
- 清理预览计数包含两份账本；
- Hook 覆盖读取兼容旧版 `sys=` 协议，新增 `pem=` 段。

## 4. 未实现、不适用或待验证项

| 项目 | 状态 | 原因 / 后续 |
| --- | --- | --- |
| 小米 PowerKeeper / Greezer / Aurogon / Millet 私有 Hook | 不适用 | vivo 无对应宿主；已由 V2–V19 与 VP1–VP5 替代 |
| 小米官方拒冻原因、Greeze 音频/GPS/超级岛诊断 | 不适用 | 依赖小米 Greezer 接口；vivo 无同源一手字段，仅保留模块闸门与实时信号诊断 |
| `P33_CHARGE_STRATEGY` 插电停止新冻结 | 不适用 | vivo 充电只走 `charging` 解冻原因与豁免限制；V5–V7 已拦截解冻，未发现同名新冻结开关 |
| DPM `type_request_dpms_persistent` 自动投影 | 未自动写入 | 属企业策略名单；普通用户“无限制”使用 ABE 模式。为避免越权修改企业策略，只做诊断展示 |
| 模块禁用时读取运行期后台启动/强冻名单 | 部分实现 | 无模块时只能读 UEPP XML；`BackgroundActivityWhite/Black` 与运行期 Hook 捕获无法获得 |
| 模块禁用时 Root 读取 UEPP | 已实现 | 仅在 Root 已授权时尝试读取 `/data/bbkcore`，不主动弹 Root 授权 |
| 德/法翻译的 VMillet 新页面文案 | 部分实现 | 已恢复上游德/法资源；vivo 专属新增字符串缺翻译时回退英文 |
| 实机重启后 ABE 写模式、PEM 覆盖账本 | 已验证 | vivo.10 实机上 ABE 写入/回滚、原始 vivo 模式日志、PEM Hook 覆盖账本均已实测；`malicelist` 兜底也已在 vivo.10 上确认生效 |
| RMS V16 包级强杀实测 | 代码验证 | V12/V17 已由实机日志与统计确认；尝试通过 RMS 服务触发 V16 未产生独立拦截记录，需后续构造真实包级强杀场景 |
| `blockAddPowerSaveWhitelistApps` 实际拦截 | 未主动触发 | 开关存在且代码编译通过；本次触发 PEM 配置刷新未观察到 DozeWhiteAppPlugin 添加调用 |

## 5. 验证

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease --console=plain -q`
  全部通过；
- 新增 `VivoPowerPolicyTest`、`HookCoverageMergeTest`，原有单测全量通过；
- 实机（OriginOS / Android 17，Vector 2.2 API 102）重启验证：
  - 实机验收时安装包 `io.github.wmdhs12138.vmillet` `1.6.1-vivo.10`（1619）；
  - 启动日志记录 system_server Hook `57/59`，随后 HookCheck UI 汇总为 `58/60`
    （`S16/S10` gated，无 failed）；
  - 合并 PEM 账本后的 HookCheck UI 为 `63/65`，PEM 侧 `5/5`；
  - `com.vivo.pem` 作用域注入并连接；
  - 日志确认 `sensorservice UID 状态联动已启用`，不再出现 `sensorservice 联动不可用`；
- 实机验收补充（vivo.9/vivo.10，按本报告缺口逐项验证）：
  - Hook 覆盖合并显示 `63/65`，系统侧 `58/60`，跳过项仅 `S16`、`S10`，无 failed；
    由此确认 PEM 侧 `5/5` 账本已上报并合并；
  - 通过应用页对无害系统应用 `com.android.bips` 实测电池策略：
    - 开启免冻白名单后 Provider 行变为
      `buttonStatus=2, userKill=0, isUserChoice=1`，AOSP Doze 白名单出现该包；
    - system_server 日志出现
      `vivo 后台耗电模式已写入: com.android.bips mode=2 row=1272` 和
      `电池策略[无限制] ... doze=true appops=true vivo=true`；
    - 关闭后 Provider 回到 `buttonStatus=0, userKill=1`，AOSP 白名单移除，日志为 `mode=1`；
    - 测试后已手动恢复该测试应用原始 `isUserChoice=0`，不影响用户实际设置；
  - 验收中发现 `VivoPowerPolicyReader` 的 `appList` 不含该测试系统包，导致原 vivo 模式
    无法记入 `VivoPowerPolicyJournal`；已在 vivo.10 增加 `malicelist` 表格兜底并补充
    `resolveMode` 单测；
  - vivo.10 软重启后复测同一测试应用：
    - 开启时 `vmillet_vivo_power_policy_journal.xml` 写入
      `origin_entries=com.android.bips=1`，证明已通过 `malicelist` 读到原模式
      `SMART_CONTROL`；
    - 关闭后日志写入 `mode=1`，原生日志恢复为空、AOSP 白名单移除；
    - 测试应用的 Provider 行已再次恢复为 `isUserChoice=0`，未留下模块改动；
  - 消息应用保活投影实测：将 `com.android.bips` 临时设为消息应用后：
    - `vivo alarm_app 同步完成: native=4, message=1, total=5`
    - `vivo job_app 同步完成: native=0, message=1, total=1`
    - `vivo im_push 同步完成: native=3, message=1, total=4`
    - 关闭后原生数量恢复为 `4/0/3`，未留下模块新增项；
  - 云名单分类 UI 实测存在“云名单 (26)”筛选项；
  - 查杀保护实机证据：关闭详细日志前，logcat 已记录
    `阻止 RMS 查杀受保护应用`；`stats.v1` 已存在 `RmsKillingSkipServer` 和
    `VivoAmsImpl.killProcessByRms` 的 `KILL_BLOCKED` 记录。V16 经 RMS 服务调用
    未产生独立拦截记录，尚不能算实机确认；
  - 模块禁用时读取后台启动/强冻运行期名单未在本次验收中主动触发；
    验证期间临时开启的详细日志与消息应用设置均已恢复默认状态。
  - `vivo.11`：修复 AGP 在 minSdk 33 下只产出 v3 签名、部分 vivo 安装器报
    “安装包缺乏开发者证书”的问题；构建配置显式开启 v1/v2 signing，产物经
    `apksigner verify --min-sdk-version 23` 验证 v1/v2/v3 全部存在。
  - `vivo.12`：模块自身不再是任何策略/模板目标，并加入内置免冻保护，避免
    “全选应用”套用强制冻结后把模块自身冻结；`ForceFreezeBridge` 等待
    BootCompleted 后才下发，避免启动期误冻结系统组件；相关规则已由单测覆盖。
  - `vivo.13`：识别无 `FLAG_SYSTEM` 的 vivo 预装组件（`/data/preload`、`com.vivo.*`
    等）以及 `FLAG_UPDATED_SYSTEM_APP`；强制冻结及其依附策略不再作用于系统/预装应用，
    解冻闸门对其始终放行；Schema v7 会清理已有名单中的这类条目。
- GitHub Releases 提供签名后的 release APK 与 debug APK。

## 6. 关键新增文件

- `core/VivoPowerPolicyJournal.kt`
- `system/VivoPowerPolicyWriter.kt`
- `system/VivoCloudConfigReader.kt` 的 App 侧 Root 回退读取
- `docs/vivo-xmillet-parity-report.md`（本报告）
