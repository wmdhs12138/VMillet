package io.github.wmdhs12138.millet.system

import android.os.BatteryManager
import android.os.PowerManager
import io.github.wmdhs12138.millet.core.ActiveImeTracker
import io.github.wmdhs12138.millet.core.AppFreezeDiagnosisItem
import io.github.wmdhs12138.millet.core.AppFreezeDiagnosisReport
import io.github.wmdhs12138.millet.core.AppGateContext
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.DiagnosisSeverity
import io.github.wmdhs12138.millet.core.GateDecision
import io.github.wmdhs12138.millet.core.GateReason
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.ServiceRoleProtection
import io.github.wmdhs12138.millet.core.Tx
import io.github.wmdhs12138.millet.core.VivoCloudPolicy
import io.github.wmdhs12138.millet.core.VivoPowerPolicy
import io.github.wmdhs12138.millet.ipc.SystemBinderService

/**
 * system_server 侧单应用「为什么未冻结」按需实时诊断器（vivo 版）。
 *
 * 复用模块自己的 GateDecision 与 vivo Freezer 状态；不修改系统状态、不主动解冻/冻结。
 */
object AppFreezeDiagnoser {

    fun diagnose(uid: Int, packageName: String): AppFreezeDiagnosisReport {
        val blockingPackages = SystemState.getPackagesForUidBlocking(uid)
        val pkg = packageName.trim().ifEmpty {
            blockingPackages.firstOrNull() ?: SystemState.getPackageNameForUid(uid).orEmpty()
        }
        val allPackages = when {
            blockingPackages.isEmpty() -> if (pkg.isEmpty()) emptyList() else listOf(pkg)
            pkg.isEmpty() || pkg in blockingPackages -> blockingPackages
            else -> buildList(blockingPackages.size + 1) {
                add(pkg)
                addAll(blockingPackages)
            }
        }
        val freezerReady = SystemState.isFreezerReady && VivoFreezer.manager != null
        val uidFrozen = freezerReady && SystemState.isUidFrozen(uid)
        val prefs = PrefReader.systemPrefs
        val items = ArrayList<AppFreezeDiagnosisItem>()

        if (!freezerReady) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "freezer_unready",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_freezer_unready_title"),
                    detail = Tx.of("diag_freezer_unready_detail"),
                    suggestion = Tx.of("diag_freezer_unready_suggestion"),
                )
            )
            return AppFreezeDiagnosisReport(
                uid = uid,
                packageName = pkg,
                freezerReady = false,
                uidFrozen = false,
                items = items,
            )
        }

        if (uidFrozen) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "freezer_frozen_mismatch",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_frozen_mismatch_title"),
                    detail = Tx.of("diag_frozen_mismatch_detail"),
                    suggestion = Tx.of("diag_frozen_mismatch_suggestion"),
                )
            )
        }

        if (AppUidUtils.isDualAppUid(uid) && !prefs.freezeDualApp) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "dual_app_disabled",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_dual_app_disabled_title"),
                    detail = Tx.of("diag_dual_app_disabled_detail"),
                    suggestion = Tx.of("diag_dual_app_disabled_suggestion"),
                )
            )
        }

        // vivo 官方云名单：PEM 的 white_list 在 PEM 进程内生效，system_server 捕获的运行期
        // 免冻来源则受模块的云名单屏蔽开关控制。
        val cloud = runCatching { VivoCloudRuntimeStore.snapshot() }.getOrNull()
        if (cloud != null) {
            val pemWhiteHit = allPackages.any { it in cloud.freezeWhite }
            val pemBlockActive = prefs.blockCloudFrozenWhitelist &&
                SystemBinderService.isPemClientConnected()
            val runtimeSources = LinkedHashSet<String>()
            val blockedSources = LinkedHashSet<String>()
            for (pkg in allPackages) {
                for ((type, packages) in cloud.runtimeNonFreezable) {
                    if (pkg !in packages) continue
                    if (VivoCloudPolicy.shouldBlockNonFreezable(type, prefs)) {
                        blockedSources.add(type)
                    } else {
                        runtimeSources.add(type)
                    }
                }
            }
            if (pemWhiteHit && pemBlockActive) {
                blockedSources.add("PEM white_list")
            }
            if ((pemWhiteHit && !pemBlockActive) || runtimeSources.isNotEmpty()) {
                val sources = buildList {
                    if (pemWhiteHit && !pemBlockActive) add("PEM white_list")
                    addAll(runtimeSources)
                }.joinToString(", ")
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "vivo_cloud_freeze_white",
                        severity = DiagnosisSeverity.BLOCKER,
                        title = Tx.of("diag_vivo_cloud_freeze_title"),
                        detail = Tx.of("diag_vivo_cloud_freeze_detail", sources),
                        suggestion = Tx.of("diag_vivo_cloud_freeze_suggestion"),
                    )
                )
            }
            if (blockedSources.isNotEmpty()) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "vivo_cloud_freeze_blocked",
                        severity = DiagnosisSeverity.INFO,
                        title = Tx.of("diag_vivo_cloud_freeze_blocked_title"),
                        detail = Tx.of(
                            "diag_vivo_cloud_freeze_blocked_detail",
                            blockedSources.joinToString(", "),
                        ),
                        suggestion = null,
                    )
                )
            }
            if (allPackages.any { it in cloud.dozeTabPackages }) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "vivo_cloud_doze_white",
                        severity = DiagnosisSeverity.INFO,
                        title = Tx.of("diag_vivo_cloud_doze_title"),
                        detail = Tx.of("diag_vivo_cloud_doze_detail"),
                        suggestion = Tx.of("diag_vivo_cloud_doze_suggestion"),
                    )
                )
            }
        }

        val vivoPowerMode = runCatching { VivoPowerPolicyReader.query(pkg) }
            .getOrDefault(VivoPowerPolicy.UNKNOWN)
        val nativePersistent = runCatching {
            VivoKeepAliveSync.isInNativePersistentList(pkg)
        }.getOrNull()
        val aospIgnoringBatteryOpt = runCatching {
            SystemState.systemContext
                ?.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(pkg)
        }.getOrNull()
        if (nativePersistent == true) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "vivo_native_persistent",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_vivo_persistent_title"),
                    detail = Tx.of("diag_vivo_persistent_detail"),
                    suggestion = null,
                )
            )
        } else if (nativePersistent == false && aospIgnoringBatteryOpt == true &&
            vivoPowerMode != VivoPowerPolicy.ALLOW_BACKGROUND
        ) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "vivo_aosp_whitelist_only",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_vivo_aosp_whitelist_only_title"),
                    detail = Tx.of("diag_vivo_aosp_whitelist_only_detail"),
                    suggestion = null,
                )
            )
        }

        if (isDeviceCharging() && !prefs.disableCharge) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "device_charging",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_charging_title"),
                    detail = Tx.of("diag_charging_detail"),
                    suggestion = Tx.of("diag_charging_suggestion"),
                )
            )
        }

        if (VivoPowerPolicy.isKnown(vivoPowerMode)) {
            val modeLabel = when (vivoPowerMode) {
                VivoPowerPolicy.ALLOW_BACKGROUND -> Tx.of("policy_sys_battery_vivo_allow")
                VivoPowerPolicy.RESTRICT_BACKGROUND -> Tx.of("policy_sys_battery_vivo_restrict")
                else -> Tx.of("policy_sys_battery_vivo_smart")
            }
            items.add(
                AppFreezeDiagnosisItem(
                    code = "vivo_power_mode",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_vivo_power_mode_title", modeLabel),
                    detail = Tx.of("diag_vivo_power_mode_detail", modeLabel),
                )
            )
        }

        val liveForeground = allPackages.any { SystemState.isPackageCurrentlyForegroundForThaw(it) } ||
            VivoFreezer.isUidForeground(uid)
        val liveCodecSnapshot = HardwareCodecGuard.probeLiveSnapshotForUid(uid)
        val hasLowLatencyCodec = liveCodecSnapshot?.hasLowLatencyCodec == true
        val gateCtx = AppGateContext(
            uid = uid,
            packageName = pkg,
            packageNames = allPackages,
            isFreezerReady = true,
            isUidFrozen = { uidFrozen },
            isCurrentlyForeground = { liveForeground },
            serviceRoleProvider = {
                var resolved = ServiceRoleProtection.NONE
                for (candidate in allPackages) {
                    val role = ActiveImeTracker.resolveServiceRoleProtectionSync(
                        SystemState.systemContext, candidate, uid,
                    )
                    if (role.blocksFreeze) {
                        resolved = role
                        break
                    }
                }
                resolved
            },
            hasForegroundService = { VivoFreezer.hasForegroundService(uid) },
            isActiveLiveWallpaper = { allPackages.any { SystemState.isActiveLiveWallpaper(uid, it) } },
            isActiveAutofillService = {
                allPackages.any { ActiveImeTracker.isActiveAutofillService(SystemState.systemContext, it, uid) }
            },
            isInActiveAutofillOrCredentialSession = {
                AutofillCredentialShield.isUidInActiveSession(uid, allPackages)
            },
            isActiveNetworkTransfer = {
                OnDemandDownloadShield.isProtectionActiveReadOnly(uid)
            },
            hasActiveLowLatencyCodec = { hasLowLatencyCodec },
            isForegroundBinderBound = { SystemState.isForegroundBinderBound(uid) },
            isWidgetApp = { allPackages.any { SystemState.isWidgetApp(uid, it) } },
            isSystemApp = SystemState.isSystemAppUid(uid),
        )
        val gateReason = GateDecision.decideFreeze(gateCtx, prefs, checkFgs = true)
        if (gateReason.blocksFreeze && gateReason != GateReason.UNKNOWN_SERVICE_ROLES) {
            val suggestion = when (gateReason) {
                GateReason.WHITE_LIST -> Tx.of("diag_gate_suggestion_white_list")
                GateReason.FOREGROUND_SERVICE -> Tx.of("diag_gate_suggestion_foreground_service")
                GateReason.ACTIVE_LOW_LATENCY_CODEC -> Tx.of("diag_gate_suggestion_low_latency_codec")
                GateReason.ACTIVE_NETWORK_TRANSFER -> Tx.of("diag_gate_suggestion_network_transfer")
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> Tx.of("diag_gate_suggestion_autofill_session")
                GateReason.DEFAULT_IME, GateReason.ACCESSIBILITY_SERVICE, GateReason.BUILTIN_PROTECT ->
                    Tx.of("diag_gate_suggestion_core_protect")
                else -> null
            }
            val detail = when (gateReason) {
                GateReason.ACTIVE_LOW_LATENCY_CODEC -> {
                    if (liveCodecSnapshot != null) {
                        val codecList = liveCodecSnapshot.lowLatencyCodecs.joinToString(", ")
                        Tx.of("diag_gate_detail_low_latency_codec", codecList)
                    } else {
                        Tx.of("diag_gate_detail_intercepted", gateReason.labelTx)
                    }
                }
                GateReason.ACTIVE_NETWORK_TRANSFER -> Tx.of("diag_gate_detail_network_transfer")
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> Tx.of("diag_gate_detail_autofill_session")
                else -> Tx.of("diag_gate_detail_intercepted", gateReason.labelTx)
            }
            val severity = when (gateReason) {
                GateReason.ACTIVE_LOW_LATENCY_CODEC,
                GateReason.ACTIVE_NETWORK_TRANSFER,
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> DiagnosisSeverity.ACTIVE
                else -> DiagnosisSeverity.BLOCKER
            }
            items.add(
                AppFreezeDiagnosisItem(
                    code = "module_gate_${gateReason.key}",
                    severity = severity,
                    title = Tx.of("diag_gate_title", gateReason.labelTx),
                    detail = detail,
                    suggestion = suggestion,
                )
            )
        }

        // 实时运行态活跃信号：与冻结闸门同源，展示具体原因，避免只看到间接的闸门名称。
        if (liveForeground) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_foreground",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_foreground_title"),
                    detail = Tx.of("diag_active_foreground_detail"),
                )
            )
        }
        val hasFgs = gateCtx.hasForegroundService()
        if (hasFgs && gateReason != GateReason.FOREGROUND_SERVICE) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_fgs",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_fgs_title"),
                    detail = Tx.of("diag_active_fgs_detail"),
                    suggestion = Tx.of("diag_active_fgs_suggestion"),
                )
            )
        }
        if (hasLowLatencyCodec && gateReason != GateReason.ACTIVE_LOW_LATENCY_CODEC) {
            val codecList = liveCodecSnapshot?.lowLatencyCodecs?.joinToString(", ").orEmpty()
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_low_latency_codec",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_low_latency_codec_title"),
                    detail = Tx.of("diag_low_latency_codec_detail", codecList),
                    suggestion = Tx.of("diag_low_latency_codec_suggestion"),
                )
            )
        } else if (liveCodecSnapshot != null && liveCodecSnapshot.hwVideoCodecs.isNotEmpty()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_hw_video_codec",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_hw_video_codec_title"),
                    detail = Tx.of(
                        "diag_hw_video_codec_detail",
                        liveCodecSnapshot.hwVideoCodecs.joinToString(", "),
                    ),
                )
            )
        }
        if (FrozenSensorController.isControlledByModule(uid)) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "sensor_freeze_linked",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_sensor_linked_title"),
                    detail = Tx.of("diag_sensor_linked_detail"),
                )
            )
        } else {
            val activeSensors = FrozenSensorController.activeSensorCount(uid)
            if (activeSensors > 0) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "active_hardware_sensors",
                        severity = DiagnosisSeverity.INFO,
                        title = Tx.plural("diag_active_sensors_title", activeSensors),
                        detail = Tx.of("diag_active_sensors_detail"),
                    )
                )
            }
        }
        if (gateCtx.isActiveLiveWallpaper()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "role_live_wallpaper",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_role_live_wallpaper_title"),
                    detail = Tx.of("diag_role_live_wallpaper_detail"),
                )
            )
        }
        if (gateCtx.isActiveAutofillService()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "role_autofill",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_role_autofill_title"),
                    detail = Tx.of("diag_role_autofill_detail"),
                )
            )
        }
        if (gateCtx.isForegroundBinderBound()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_fg_binder",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_fg_binder_title"),
                    detail = Tx.of("diag_fg_binder_detail"),
                )
            )
        }

        // 最近一次模块侧拦截记录：与上方实时闸门同源时会去重。
        FreezeRejectionTracker.get(uid)?.let { tracked ->
            val matched = GateReason.entries.firstOrNull {
                it.key.equals(tracked.reason, ignoreCase = true) ||
                    it.name.equals(tracked.reason, ignoreCase = true) ||
                    it.labelTx == tracked.reason
            }
            val label = matched?.labelTx ?: tracked.reason
            val dedupCode = matched?.let { "module_gate_${it.key}" }
            if (dedupCode == null || items.none { it.code == dedupCode }) {
                items.add(
                    0,
                    AppFreezeDiagnosisItem(
                        code = "recent_module_gate_${(matched?.key ?: tracked.reason).lowercase()}",
                        severity = DiagnosisSeverity.ACTIVE,
                        title = Tx.of("diag_recent_gate_title", label),
                        detail = Tx.of("diag_recent_gate_detail", label),
                    )
                )
            }
        }

        if (items.none { it.severity != DiagnosisSeverity.INFO }) {
            items.add(
                0,
                AppFreezeDiagnosisItem(
                    code = "waiting_schedule",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_waiting_schedule_title"),
                    detail = Tx.of("diag_waiting_schedule_detail"),
                )
            )
        }

        // 不再用 PowerManager.isIgnoringBatteryOptimizations 判断「vivo 省电策略 = 无限制」：
        // 微信、QQ 等应用处于 vivo「智能控制」时也可能在 AOSP 电池优化白名单中（为了 Doze 收消息），
        // 而 vivo 的冻结由自己的 PEM/ABE 策略决定，AOSP 白名单不能作为「未冻结」的原因。

        return AppFreezeDiagnosisReport(
            uid = uid,
            packageName = pkg,
            freezerReady = true,
            uidFrozen = uidFrozen,
            items = items,
        )
    }

    private fun isDeviceCharging(): Boolean {
        val context = SystemState.systemContext ?: return false
        return runCatching {
            context.getSystemService(BatteryManager::class.java)?.isCharging == true
        }.getOrDefault(false)
    }
}
