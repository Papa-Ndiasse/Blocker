package com.blocker.app.guard

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.blocker.app.BlockerApp
import com.blocker.app.BuildConfig
import com.blocker.app.admin.DeviceOwnerController
import com.blocker.app.admin.PackageInstallReceiver
import com.blocker.app.admin.TorAppPolicy
import com.blocker.app.filter.FilterDecision
import com.blocker.app.ui.BlockedActivity
import com.blocker.app.ui.LockoutActivity
import com.blocker.app.updater.QuarantineReportWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ultra-lightweight, zero-ANR On-Screen & In-App Content Guard for Samsung Galaxy A55 / One UI:
 *   - Enforces progressive phone lockout (3 blocks in 10 min -> 5 -> 10 -> 20 -> 40 -> 60 min within same hour)
 *   - Enforces weekly quarantine (>10 blocks/7d -> permanent lock + GitHub Issue, update-only unblock)
 *   - Dynamically watches new package installs to auto-uninstall Tor (silent if Device Owner, instant uninstall prompt in No-PC mode)
 *   - Captures graphical/icon-only Reddit & X NSFW/18+ badges via viewIdResourceName (0 extra Binder calls)
 *   - 180-node BFS on Reddit/X/Mihon feeds + 220ms responsiveness; 55-node BFS on other monitored apps
 *   - ALL regex/domain/hash classification runs OFF the Main Thread with AtomicBoolean backpressure
 *   - 64-bit snapshot fingerprint dedup skips ~85% of redundant screen ticks
 *   - 0ms instant early exit for immune everyday apps (Discord, TikTok, Snapchat, Instagram, YouTube, WhatsApp)
 */
class BlockerAccessibilityService : AccessibilityService() {

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isClassifying = AtomicBoolean(false)
    private var packageInstallReceiver: PackageInstallReceiver? = null

    private var lastTriggerTimeMs: Long = 0L
    private var lastTorUninstallPromptElapsedMs: Long = 0L
    private var lastLockoutLaunchElapsedMs: Long = 0L
    private var lastContentScanElapsedMs: Long = 0L
    private var lastScannedPkg: String = ""
    private var lastSnapshotHash: Long = 0L

    @Volatile
    private var keiyoushiNsfwNames: Set<String> = emptySet()

    @Volatile
    private var keiyoushiMixedNames: Set<String> = emptySet()

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = WeakReference(this)

        if (BuildConfig.EMERGENCY_DISABLE) {
            Log.w(TAG, "Emergency disable build active — disabling AccessibilityService")
            _isRunning.value = false
            runCatching { disableSelf() }
            return
        }

        _isRunning.value = true
        registerPackageInstallWatcher()
        Log.i(TAG, "BlockerAccessibilityService connected (A55 One UI + progressive lockout + Tor watcher)")

        guardScope.launch {
            keiyoushiNsfwNames = loadNameAsset(KEIYOUSHI_NSFW_NAMES_ASSET)
            keiyoushiMixedNames = loadNameAsset(KEIYOUSHI_MIXED_NAMES_ASSET)
            runCatching { (application as? BlockerApp)?.ensureFilterEngineLoaded() }
            runCatching {
                val controller = DeviceOwnerController(this@BlockerAccessibilityService)
                if (controller.isDeviceOwner()) {
                    controller.purgeTorApps()
                }
            }
        }
    }

    private fun registerPackageInstallWatcher() {
        if (packageInstallReceiver != null) return
        val receiver = PackageInstallReceiver()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            packageInstallReceiver = receiver
        }.onFailure { e ->
            Log.w(TAG, "Could not register PackageInstallReceiver: ${e.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleEventSafely(event)
        } catch (t: Throwable) {
            Log.w(TAG, "Accessibility event skipped safely: ${t.message}")
        }
    }

    private fun handleEventSafely(event: AccessibilityEvent?) {
        if (event == null || BuildConfig.EMERGENCY_DISABLE) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val app = application as? BlockerApp ?: return
        val remote = app.preferences.remoteConfig.value

        // 0a. Optional progressive phone lockout (remotely controlled by enableProgressiveLockout in GitHub config)
        if (remote.enableProgressiveLockout) {
            val nowWall = System.currentTimeMillis()
            val lockoutState = app.preferences.loadLockoutState()
            if (CooldownLockoutEngine.isLockoutActive(lockoutState, nowWall)) {
                if (pkg !in EMERGENCY_AND_SYSTEM_ALLOWED_DURING_LOCKOUT && !LockoutActivity.isVisible) {
                    launchLockoutOverlaySafely()
                }
                return
            }
        }

        // Never inspect SystemUI, One UI Home, Keyboard, or immune apps (built-in + remote extraImmunePackages)
        val pkgLower = pkg.lowercase()
        if (pkg in IGNORED_SYSTEM_PACKAGES ||
            pkg in ScreenContentClassifier.IMMUNE_PACKAGES ||
            pkgLower in remote.extraImmunePackages
        ) {
            return
        }

        val flags = app.preferences.hardening.value
        val isSealed = flags.sealPermanentProtection
        val lockMixedMihon = flags.lockMihonMixedExtensions
        val unblockGrants = app.preferences.effectiveUnblockGrantsMs()

        // 0b. Instant 0ms block on remotely force-blocked apps (from blocker_remote_config.json)
        if (pkgLower in remote.forceBlockPackages) {
            triggerBlockOnMain(
                match = ScreenBlockMatch(
                    reason = "Application bloquée via config GitHub",
                    detail = pkg,
                    goHomeImmediately = true
                ),
                sourcePackage = pkg,
                detectedSiteHost = null
            )
            return
        }

        // 0c. Instant 0ms block on permanently quarantined apps (>10 blocks within the same week)
        if (remote.enableWeeklyQuarantine) {
            val quarantineState = app.preferences.quarantineState.value
            val quarantinedApp = WeeklyQuarantineEngine.findQuarantinedApp(quarantineState, pkg, unblockGrants)
            if (quarantinedApp != null) {
                triggerBlockOnMain(
                    match = ScreenBlockMatch(
                        reason = "${ScreenContentClassifier.REASON_WEEKLY_QUARANTINE} : ${quarantinedApp.displayName} — déblocage uniquement via GitHub",
                        detail = quarantinedApp.key,
                        goHomeImmediately = true
                    ),
                    sourcePackage = pkg,
                    detectedSiteHost = null
                )
                return
            }
        }

        // 0d. Instant 0ms block on launching Tor, proxy browsers, Secure Folder (if latched), or locked Reddit/X
        val launchMatch = ScreenContentClassifier.classifyLaunchedPackage(
            packageName = pkg,
            lockRedditEntirely = flags.lockRedditEntirely || remote.lockRedditEntirely,
            lockXEntirely = flags.lockXEntirely || remote.lockXEntirely,
            lockSamsungSecureFolder = flags.lockSamsungSecureFolder
        )
        if (launchMatch != null) {
            if (TorAppPolicy.isTorPackage(pkg)) {
                val controller = DeviceOwnerController(this)
                if (controller.isDeviceOwner()) {
                    guardScope.launch { runCatching { controller.purgeSingleTorPackage(pkg) } }
                    triggerBlockOnMain(launchMatch, pkg, null)
                } else {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if (nowElapsed - lastTorUninstallPromptElapsedMs >= 2_500L) {
                        lastTorUninstallPromptElapsedMs = nowElapsed
                        runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
                        PackageInstallReceiver.requestUninstallPackage(this, pkg)
                    } else {
                        triggerBlockOnMain(launchMatch, pkg, null)
                    }
                }
                return
            }
            triggerBlockOnMain(launchMatch, pkg, null)
            return
        }

        val isBrowser = ScreenContentClassifier.isBrowserPackage(pkg)
        val isMihon = ScreenContentClassifier.isMihonPackage(pkg)
        val isRedditOrX = ScreenContentClassifier.isRedditPackage(pkg) ||
            pkg in ScreenContentClassifier.X_PACKAGES
        val isStoreOrInstaller = pkg in ScreenContentClassifier.STORE_AND_INSTALLER_PACKAGES ||
            pkg.contains("packageinstaller")
        val isSettings = ScreenContentClassifier.isSettingsPackage(pkg)

        // Fast early exit BEFORE touching rootInActiveWindow
        val shouldInspect = isBrowser ||
            isMihon ||
            isRedditOrX ||
            isStoreOrInstaller ||
            isSettings ||
            pkg in ScreenContentClassifier.SOCIAL_MONITORED_PACKAGES

        if (!shouldInspect) return

        // Backpressure: ultra-fast 50ms reaction in Settings & PackageInstaller (anti-uninstall fortress!),
        // 220ms on Reddit/X/Mihon feeds, 450ms on normal monitored apps.
        val isTamperCritical = isSettings || isStoreOrInstaller
        val isHighRiskFeed = isRedditOrX || isMihon
        val debounceMs = when {
            isTamperCritical -> SETTINGS_SCAN_DEBOUNCE_MS
            isHighRiskFeed -> FEED_SCAN_DEBOUNCE_MS
            else -> CONTENT_SCAN_DEBOUNCE_MS
        }
        val eventType = event.eventType
        val nowElapsed = SystemClock.elapsedRealtime()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            pkg == lastScannedPkg &&
            nowElapsed - lastContentScanElapsedMs < debounceMs
        ) {
            return
        }
        if (!isClassifying.compareAndSet(false, true)) {
            return
        }

        lastScannedPkg = pkg
        lastContentScanElapsedMs = nowElapsed

        // Bounded BFS snapshot on main thread:
        // - 220 nodes on Settings/PackageInstaller (always reaches One UI bottom bar Désinstaller/Forcer l'arrêt)
        // - 180 nodes on Reddit/X/Mihon feeds
        // - 55 nodes on other monitored apps
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (root == null) {
            isClassifying.set(false)
            return
        }

        val urlText = if (isBrowser) extractSingleBrowserUrl(root, pkg) else null
        val maxNodes = when {
            isTamperCritical -> MAX_SETTINGS_INSPECTED_NODES
            isHighRiskFeed -> MAX_FEED_INSPECTED_NODES
            else -> MAX_INSPECTED_NODES
        }
        val textSamples = ArrayList<String>(maxNodes + 8)
        if (isTamperCritical) {
            runCatching {
                event.text?.forEach { cs ->
                    val s = cs?.toString()?.trim()
                    if (!s.isNullOrEmpty() && s.length <= 220) textSamples.add(s)
                }
                val evDesc = event.contentDescription?.toString()?.trim()
                if (!evDesc.isNullOrEmpty() && evDesc.length <= 220) textSamples.add(evDesc)
            }
        }
        collectNodeTextBfs(
            node = root,
            out = textSamples,
            maxNodes = maxNodes,
            inspectNsfwViewIds = isRedditOrX,
            childCap = when {
                isTamperCritical -> 48
                isRedditOrX -> 36
                else -> 24
            }
        )

        // 64-bit snapshot fingerprint dedup: skips ~85% of redundant ticks when screen text didn't change
        // (never skip explicit clicks or window transitions on tamper-critical Settings/Installer screens)
        val snapshotHash = computeSnapshotHash(pkg, urlText, textSamples)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            !isTamperCritical &&
            snapshotHash == lastSnapshotHash
        ) {
            isClassifying.set(false)
            return
        }
        lastSnapshotHash = snapshotHash

        // All regex, 600k+ hash lookup, and Keiyoushi 489+ name matching runs OFF the Main Thread!
        guardScope.launch {
            try {
                val match = classifySnapshotOffMain(
                    app = app,
                    pkg = pkg,
                    isBrowser = isBrowser,
                    isMihon = isMihon,
                    isStoreOrInstaller = isStoreOrInstaller,
                    isSealed = isSealed,
                    lockMixedMihon = lockMixedMihon,
                    urlText = urlText,
                    textSamples = textSamples
                )
                if (match != null) {
                    val detectedSiteHost = resolveDetectedSiteHost(isBrowser, urlText, match)
                    lastSnapshotHash = 0L // Force re-check if user returns to same blocked page
                    mainHandler.post { triggerBlockOnMain(match, pkg, detectedSiteHost) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Off-main classification error: ${t.message}")
            } finally {
                isClassifying.set(false)
            }
        }
    }

    private fun resolveDetectedSiteHost(
        isBrowser: Boolean,
        urlText: String?,
        match: ScreenBlockMatch
    ): String? {
        if (!isBrowser) return null
        if (!urlText.isNullOrBlank()) {
            val fromUrlBar = WeeklyQuarantineEngine.normalizeSiteDomain(urlText)
                ?: ScreenContentClassifier.extractDomainsFromText(urlText).firstOrNull()
            if (!fromUrlBar.isNullOrBlank()) return fromUrlBar
        }
        val fromDetail = WeeklyQuarantineEngine.normalizeSiteDomain(match.detail)
        if (!fromDetail.isNullOrBlank()) return fromDetail
        return null
    }

    private fun computeSnapshotHash(pkg: String, urlText: String?, samples: List<String>): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset
        h = (h xor pkg.hashCode().toLong()) * 1099511628211L
        if (urlText != null) {
            h = (h xor urlText.hashCode().toLong()) * 1099511628211L
        }
        for (i in 0 until samples.size) {
            h = (h xor samples[i].hashCode().toLong()) * 1099511628211L
        }
        return h
    }

    private fun classifySnapshotOffMain(
        app: BlockerApp,
        pkg: String,
        isBrowser: Boolean,
        isMihon: Boolean,
        isStoreOrInstaller: Boolean,
        isSealed: Boolean,
        lockMixedMihon: Boolean,
        urlText: String?,
        textSamples: List<String>
    ): ScreenBlockMatch? {
        val remote = app.preferences.remoteConfig.value
        val unblockGrants = app.preferences.effectiveUnblockGrantsMs()
        val quarantineState = app.preferences.quarantineState.value

        // 1. Browser URL bar check (remote immune/force-block + quarantined-site + domain hash + URL keyword)
        if (isBrowser && !urlText.isNullOrBlank()) {
            if (ScreenContentClassifier.isImmuneUrl(urlText) ||
                ScreenContentClassifier.isImmuneText(urlText.lowercase()) ||
                remote.isDomainRemotelyImmune(urlText)
            ) {
                return null
            }
            remote.isDomainRemotelyForceBlocked(urlText)?.let { blockedDomain ->
                return ScreenBlockMatch(
                    reason = "Site bloqué via config GitHub : $blockedDomain",
                    detail = blockedDomain,
                    goHomeImmediately = true
                )
            }
            if (remote.enableWeeklyQuarantine) {
                WeeklyQuarantineEngine.findQuarantinedSite(quarantineState, urlText, unblockGrants)?.let { q ->
                    return ScreenBlockMatch(
                        reason = "${ScreenContentClassifier.REASON_WEEKLY_QUARANTINE} : ${q.displayName} — déblocage uniquement via GitHub",
                        detail = q.key,
                        goHomeImmediately = true
                    )
                }
            }
            for (host in ScreenContentClassifier.extractDomainsFromText(urlText)) {
                if (ScreenContentClassifier.isImmuneUrl(host) || remote.isDomainRemotelyImmune(host)) return null
                remote.isDomainRemotelyForceBlocked(host)?.let { blockedDomain ->
                    return ScreenBlockMatch(
                        reason = "Site bloqué via config GitHub : $blockedDomain",
                        detail = blockedDomain,
                        goHomeImmediately = true
                    )
                }
                if (remote.enableWeeklyQuarantine) {
                    WeeklyQuarantineEngine.findQuarantinedSite(quarantineState, host, unblockGrants)?.let { q ->
                        return ScreenBlockMatch(
                            reason = "${ScreenContentClassifier.REASON_WEEKLY_QUARANTINE} : ${q.displayName} — déblocage uniquement via GitHub",
                            detail = q.key,
                            goHomeImmediately = true
                        )
                    }
                }
                val decision = app.filterEngine.evaluate(host)
                if (decision is FilterDecision.Block) {
                    return ScreenBlockMatch(ScreenContentClassifier.REASON_BROWSER_URL, host)
                }
            }
            val urlMatch = ScreenContentClassifier.classifyUrl(urlText)
            if (urlMatch != null) return urlMatch
        }

        if (textSamples.isEmpty()) return null

        // 2. Domain-engine fallback on visible nodes (Browsers, Mihon WebViews, Google Search)
        if (isBrowser || isMihon || pkg == "com.google.android.googlequicksearchbox") {
            val joinedLower = textSamples.joinToString("\n").lowercase()
            if (!ScreenContentClassifier.isImmuneText(joinedLower)) {
                for (sample in textSamples) {
                    if (!sample.contains('.')) continue
                    for (host in ScreenContentClassifier.extractDomainsFromText(sample)) {
                        if (ScreenContentClassifier.isImmuneUrl(host) || remote.isDomainRemotelyImmune(host)) continue
                        remote.isDomainRemotelyForceBlocked(host)?.let { blockedDomain ->
                            return ScreenBlockMatch(
                                reason = "Site bloqué via config GitHub : $blockedDomain",
                                detail = blockedDomain,
                                goHomeImmediately = true
                            )
                        }
                        if (remote.enableWeeklyQuarantine) {
                            WeeklyQuarantineEngine.findQuarantinedSite(quarantineState, host, unblockGrants)?.let { q ->
                                return ScreenBlockMatch(
                                    reason = "${ScreenContentClassifier.REASON_WEEKLY_QUARANTINE} : ${q.displayName} — déblocage uniquement via GitHub",
                                    detail = q.key,
                                    goHomeImmediately = true
                                )
                            }
                        }
                        val decision = app.filterEngine.evaluate(host)
                        if (decision is FilterDecision.Block) {
                            val reason = if (isMihon) {
                                ScreenContentClassifier.REASON_MIHON_NSFW
                            } else {
                                ScreenContentClassifier.REASON_BROWSER_URL
                            }
                            return ScreenBlockMatch(reason, host)
                        }
                    }
                }
            }
        }

        // 3. Keiyoushi 489+ extension names + Reddit/X/Mihon/Browser/Settings/Installer classifier
        val activeKeiyoushiNames: Set<String> = if (isMihon || isStoreOrInstaller) {
            if (lockMixedMihon && keiyoushiMixedNames.isNotEmpty()) {
                HashSet<String>(keiyoushiNsfwNames.size + keiyoushiMixedNames.size).apply {
                    addAll(keiyoushiNsfwNames)
                    addAll(keiyoushiMixedNames)
                }
            } else {
                keiyoushiNsfwNames
            }
        } else {
            emptySet()
        }

        val textMatch = ScreenContentClassifier.classifyAppText(
            packageName = pkg,
            textSamples = textSamples,
            isSealed = isSealed,
            blockedKeiyoushiNames = activeKeiyoushiNames
        )
        if (textMatch != null && textMatch.isSettingsTamper && !remote.enableSettingsAntiTamper) {
            return null
        }
        return textMatch
    }

    override fun onInterrupt() {
        Log.w(TAG, "BlockerAccessibilityService interrupted")
    }

    override fun onDestroy() {
        _isRunning.value = false
        activeInstance = null
        packageInstallReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        packageInstallReceiver = null
        guardScope.cancel()
        super.onDestroy()
    }

    private fun loadNameAsset(assetName: String): Set<String> {
        val out = HashSet<String>(600)
        try {
            assets.open(assetName).use { input ->
                BufferedReader(InputStreamReader(input)).useLines { lines ->
                    for (line in lines) {
                        val clean = line.trim().lowercase()
                        if (clean.length >= 3 && !ScreenContentClassifier.isImmuneText(clean)) {
                            out.add(clean)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not load $assetName: ${e.message}")
        }
        return out
    }

    private fun launchLockoutOverlaySafely() {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastLockoutLaunchElapsedMs < LOCKOUT_RELAUNCH_COOLDOWN_MS) return
        lastLockoutLaunchElapsedMs = nowElapsed

        try {
            val intent = Intent(this, LockoutActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch LockoutActivity: ${e.message}")
            runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
        }
    }

    private fun triggerBlockOnMain(
        match: ScreenBlockMatch,
        sourcePackage: String,
        detectedSiteHost: String?
    ) {
        val now = SystemClock.elapsedRealtime()
        val requiredCooldown = if (match.isSettingsTamper) SETTINGS_TAMPER_COOLDOWN_MS else TRIGGER_COOLDOWN_MS
        if (now - lastTriggerTimeMs < requiredCooldown) return
        lastTriggerTimeMs = now

        Log.w(TAG, "Blocked screen content in $sourcePackage: ${match.reason} (${match.detail})")

        val app = application as? BlockerApp
        var triggeredLockout = false
        var displayedReason = match.reason
        var forceGoHome = match.goHomeImmediately

        if (app != null) {
            val remote = app.preferences.remoteConfig.value
            val nowWall = System.currentTimeMillis()

            // Optional progressive phone lockout (controlled remotely via blocker_remote_config.json)
            if (remote.enableProgressiveLockout) {
                val currentLockout = app.preferences.loadLockoutState()
                val lockoutOutcome = CooldownLockoutEngine.recordContentBlockStrike(
                    state = currentLockout,
                    nowMs = nowWall
                )
                app.preferences.saveLockoutState(lockoutOutcome.newState)
                triggeredLockout = lockoutOutcome.triggeredLockout
            }

            if (!match.isSettingsTamper) {
                val logTarget = detectedSiteHost ?: sourcePackage
                app.preferences.recordBlocked(logTarget, match.reason)

                // Weekly quarantine: >limit blocks on same app/site in 7 days -> permanent block + GitHub Issue
                if (remote.enableWeeklyQuarantine &&
                    !match.reason.startsWith(ScreenContentClassifier.REASON_WEEKLY_QUARANTINE)
                ) {
                    val isBrowser = ScreenContentClassifier.isBrowserPackage(sourcePackage)
                    val target = WeeklyQuarantineEngine.resolveTarget(
                        sourcePackage = sourcePackage,
                        extractedHost = detectedSiteHost,
                        isBrowser = isBrowser
                    )
                    if (target != null) {
                        val currentQuarantine = app.preferences.quarantineState.value
                        val qOutcome = WeeklyQuarantineEngine.recordBlock(
                            state = currentQuarantine,
                            target = target,
                            reason = match.reason,
                            nowMs = nowWall,
                            unblockGrantsMs = app.preferences.effectiveUnblockGrantsMs(),
                            maxBlocksBeforeQuarantine = remote.weeklyQuarantineLimit
                        )
                        app.preferences.saveQuarantineState(qOutcome.newState)
                        val newlyQuarantined = qOutcome.newlyQuarantined
                        if (newlyQuarantined != null) {
                            Log.w(
                                TAG,
                                "PERMANENT QUARANTINE triggered for ${newlyQuarantined.key} (${newlyQuarantined.weeklyBlockCount} blocks in 7 days)"
                            )
                            forceGoHome = true
                            displayedReason = "${newlyQuarantined.displayName} a été bloqué plus de ${remote.weeklyQuarantineLimit} fois cette semaine → " +
                                "bloqué complètement et marqué sur GitHub. Déblocage uniquement via GitHub."
                            QuarantineReportWorker.enqueue(this)
                        }
                    }
                }
            }
        }

        runCatching {
            if (match.isSettingsTamper) {
                // Double-kick out of Settings / PackageInstaller so Samsung One UI can't stay on the uninstall screen
                performGlobalAction(GLOBAL_ACTION_BACK)
                performGlobalAction(GLOBAL_ACTION_HOME)
                mainHandler.postDelayed({
                    runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
                }, 160L)
            } else if (triggeredLockout || forceGoHome) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }

        if (triggeredLockout) {
            lastLockoutLaunchElapsedMs = 0L
            launchLockoutOverlaySafely()
            return
        }

        try {
            val blockIntent = Intent(this, BlockedActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(BlockedActivity.EXTRA_REASON, displayedReason)
            }
            startActivity(blockIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch BlockedActivity: ${e.message}")
            runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
        }
    }

    /**
     * Direct O(1) lookup: performs AT MOST 1 single Binder IPC call for the active browser package.
     */
    private fun extractSingleBrowserUrl(root: AccessibilityNodeInfo, pkg: String): String? {
        val viewId = BROWSER_URL_VIEW_ID_MAP[pkg] ?: return null
        val nodes = try {
            root.findAccessibilityNodeInfosByViewId(viewId)
        } catch (_: Throwable) {
            null
        }
        return nodes?.firstOrNull()?.text?.toString()
    }

    private fun collectNodeTextBfs(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        maxNodes: Int,
        inspectNsfwViewIds: Boolean,
        childCap: Int = 24
    ) {
        if (node == null || out.size >= maxNodes) return

        val queue = ArrayDeque<AccessibilityNodeInfo>(64)
        queue.addLast(node)
        var visited = 0

        while (queue.isNotEmpty() && visited < maxNodes) {
            val current = queue.removeFirst()
            visited++

            val t = try {
                current.text?.toString()?.trim()
            } catch (_: Throwable) {
                null
            }
            if (!t.isNullOrEmpty() && t.length <= 220) {
                out.add(t)
            }
            val desc = try {
                current.contentDescription?.toString()?.trim()
            } catch (_: Throwable) {
                null
            }
            if (!desc.isNullOrEmpty() && desc.length <= 220 && desc != t) {
                out.add(desc)
            }

            // Detect graphical/icon-only NSFW or 18+ badges on Reddit & X (0 extra Binder calls!)
            if (inspectNsfwViewIds) {
                val resId = try {
                    current.viewIdResourceName?.lowercase()
                } catch (_: Throwable) {
                    null
                }
                if (resId != null && (
                        resId.contains("nsfw") ||
                            resId.contains("over18") ||
                            resId.contains("over_18") ||
                            resId.contains("adult_content") ||
                            resId.contains("sensitive_media")
                        )
                ) {
                    out.add("__viewid_nsfw__")
                }
            }

            val childCount = try {
                current.childCount
            } catch (_: Throwable) {
                0
            }
            val limit = childCount.coerceAtMost(childCap)
            for (i in 0 until limit) {
                val child = try {
                    current.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                queue.addLast(child)
            }
        }
    }

    companion object {
        private const val TAG = "BlockerA11yGuard"
        private const val TRIGGER_COOLDOWN_MS = 1000L
        private const val SETTINGS_TAMPER_COOLDOWN_MS = 350L
        private const val LOCKOUT_RELAUNCH_COOLDOWN_MS = 1200L
        private const val CONTENT_SCAN_DEBOUNCE_MS = 450L
        private const val FEED_SCAN_DEBOUNCE_MS = 220L
        private const val SETTINGS_SCAN_DEBOUNCE_MS = 50L
        private const val MAX_INSPECTED_NODES = 55
        private const val MAX_FEED_INSPECTED_NODES = 180
        private const val MAX_SETTINGS_INSPECTED_NODES = 220
        private const val KEIYOUSHI_NSFW_NAMES_ASSET = "keiyoushi_nsfw_names.txt"
        private const val KEIYOUSHI_MIXED_NAMES_ASSET = "keiyoushi_mixed_names.txt"

        private val IGNORED_SYSTEM_PACKAGES = setOf(
            "com.android.systemui",
            "com.sec.android.app.launcher",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.app.aodservice",
            "com.discord",
            "com.discord.beta",
            "com.discord.canary",
            "com.discord.alpha"
        )

        // Packages that MUST stay accessible during a progressive phone lockout for safety & stability
        private val EMERGENCY_AND_SYSTEM_ALLOWED_DURING_LOCKOUT = setOf(
            "com.android.systemui",
            "com.samsung.android.app.aodservice",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.emergency",
            "com.samsung.android.emergency",
            "com.google.android.dialer"
        )

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        @Volatile
        private var activeInstance: WeakReference<BlockerAccessibilityService>? = null

        private val BROWSER_URL_VIEW_ID_MAP = mapOf(
            "com.sec.android.app.sbrowser" to "com.sec.android.app.sbrowser:id/location_bar_edit_text",
            "com.sec.android.app.sbrowser.beta" to "com.sec.android.app.sbrowser.beta:id/location_bar_edit_text",
            "com.android.chrome" to "com.android.chrome:id/url_bar",
            "com.chrome.beta" to "com.chrome.beta:id/url_bar",
            "com.chrome.dev" to "com.chrome.dev:id/url_bar",
            "com.chrome.canary" to "com.chrome.canary:id/url_bar",
            "com.brave.browser" to "com.brave.browser:id/url_bar",
            "com.microsoft.emmx" to "com.microsoft.emmx:id/url_bar",
            "com.vivaldi.browser" to "com.vivaldi.browser:id/url_bar",
            "com.opera.browser" to "com.opera.browser:id/url_field",
            "com.opera.gx" to "com.opera.gx:id/url_field",
            "com.kiwibrowser.browser" to "com.kiwibrowser.browser:id/url_bar",
            "org.cromite.cromite" to "org.cromite.cromite:id/url_bar",
            "org.mozilla.firefox" to "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
            "org.mozilla.firefox_beta" to "org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view",
            "org.mozilla.fenix" to "org.mozilla.fenix:id/mozac_browser_toolbar_url_view",
            "com.duckduckgo.mobile.android" to "com.duckduckgo.mobile.android:id/omnibarTextInput"
        )

        fun disableForEmergency() {
            if (!BuildConfig.EMERGENCY_DISABLE) return
            _isRunning.value = false
            activeInstance?.get()?.let { service ->
                runCatching { service.disableSelf() }
            }
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.contains(
                "${context.packageName}/${BlockerAccessibilityService::class.java.name}",
                ignoreCase = true
            ) || enabledServices.contains(
                "${context.packageName}/.guard.BlockerAccessibilityService",
                ignoreCase = true
            )
        }
    }
}
