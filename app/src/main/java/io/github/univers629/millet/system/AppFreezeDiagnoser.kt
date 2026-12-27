package io.github.univers629.millet.system

import io.github.univers629.millet.core.ActiveImeTracker
import io.github.univers629.millet.core.AppFreezeDiagnosisItem
import io.github.univers629.millet.core.AppFreezeDiagnosisReport
import io.github.univers629.millet.core.AppGateContext
import io.github.univers629.millet.core.AppUidUtils
import io.github.univers629.millet.core.DiagnosisSeverity
import io.github.univers629.millet.core.GateDecision
import io.github.univers629.millet.core.GateReason
import io.github.univers629.millet.core.PrefReader
import io.github.univers629.millet.core.ServiceRoleProtection
import io.github.univers629.millet.core.Tx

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
        val freezerReady = SystemState.isGreezeReady && VivoFreezer.manager != null
        val uidFrozen = freezerReady && SystemState.isUidFrozen(uid)
        val prefs = PrefReader.systemPrefs
        val items = ArrayList<AppFreezeDiagnosisItem>()

        if (!freezerReady) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "greeze_unready",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_greeze_unready_title"),
                    detail = Tx.of("diag_greeze_unready_detail"),
                    suggestion = Tx.of("diag_greeze_unready_suggestion"),
                )
            )
            return AppFreezeDiagnosisReport(
                uid = uid,
                packageName = pkg,
                greezeReady = false,
                uidInGreezeFrozen = false,
                items = items,
            )
        }

        if (uidFrozen) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "greeze_frozen_mismatch",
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

        val liveForeground = allPackages.any { SystemState.isPackageCurrentlyForegroundForThaw(it) } ||
            VivoFreezer.isUidForeground(uid)
        val liveCodecSnapshot = HardwareCodecGuard.probeLiveSnapshotForUid(uid)
        val hasLowLatencyCodec = liveCodecSnapshot?.hasLowLatencyCodec == true
        val gateCtx = AppGateContext(
            uid = uid,
            packageName = pkg,
            packageNames = allPackages,
            isGreezeReady = true,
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

        val inForceFreeze = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, allPackages, uid)
        val noRestrict = runCatching {
            val ctx = SystemState.systemContext
            ctx != null && allPackages.any {
                val pm = ctx.getSystemService(android.os.PowerManager::class.java)
                pm?.isIgnoringBatteryOptimizations(it) == true
            }
        }.getOrDefault(false)
        if (noRestrict) {
            if (inForceFreeze) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "no_restrict_bypassed",
                        severity = DiagnosisSeverity.INFO,
                        title = Tx.of("diag_no_restrict_bypassed_title"),
                        detail = Tx.of("diag_no_restrict_bypassed_detail"),
                    )
                )
            } else {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "no_restrict_app",
                        severity = DiagnosisSeverity.BLOCKER,
                        title = Tx.of("diag_no_restrict_title"),
                        detail = Tx.of("diag_no_restrict_detail"),
                        suggestion = Tx.of("diag_no_restrict_suggestion"),
                    )
                )
            }
        }

        return AppFreezeDiagnosisReport(
            uid = uid,
            packageName = pkg,
            greezeReady = true,
            uidInGreezeFrozen = uidFrozen,
            items = items,
        )
    }
}
