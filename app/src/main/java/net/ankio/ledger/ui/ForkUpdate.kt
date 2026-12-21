package net.ankio.ledger.ui

import android.content.ComponentName
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.ankio.ledger.BuildConfig
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.resume

internal class ForkUpdate(private val activity: MainActivity) {
    private val prefs = activity.getSharedPreferences("fork_update", Context.MODE_PRIVATE)
    private val verifier by lazy { UpdateManifestVerifier(channel, loadPublicKey()) }
    private val channel by lazy {
        val repo = BuildConfig.UPDATE_REPOSITORY
        UpdateChannel(repo, aliases = if (repo == "Xeubad/shizhang") setOf("Xeubad/huayoupu-ledger") else emptySet())
    }
    private val sources = UpdateSources(::preference, SystemClock::elapsedRealtime, Instant::now)
    private val transport by lazy { UpdateHttpTransport(UpdateRoutePolicy(channel), sources, SystemClock::elapsedRealtime) }
    private val checks by lazy {
        UpdateCheckService(sources, transport, verifier, Instant::now, ::acceptManifest, clock = SystemClock::elapsedRealtime)
    }
    private val previewChannel by lazy { UpdateChannel(channel.repository, name = PREVIEW_CHANNEL) }
    private val previewVerifier by lazy { UpdateManifestVerifier(previewChannel, loadPublicKey()) }
    private val previewChecks by lazy {
        val previewSources = UpdateSources(::preference, SystemClock::elapsedRealtime, Instant::now)
        val previewTransport = UpdateHttpTransport(UpdateRoutePolicy(previewChannel), previewSources, SystemClock::elapsedRealtime)
        UpdateCheckService(previewSources, previewTransport, previewVerifier, Instant::now, ::acceptManifest,
            clock = SystemClock::elapsedRealtime)
    }
    private var previewEnabled: Boolean
        get() = prefs.getBoolean("preview_enabled", false)
        set(value) {
            prefs.edit().putBoolean("preview_enabled", value).apply()
            job?.cancel()
            clearInstallOffer()
        }

    private val downloads by lazy {
        UpdateDownload(sources, transport, SystemClock::elapsedRealtime, Instant::now)
    }
    private val connectivity by lazy { activity.getSystemService(ConnectivityManager::class.java) }
    private var registered = false
    private var observedNetwork: Network? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { activity.runOnUiThread { updateNetwork(network) } }
        override fun onLost(network: Network) {
            activity.runOnUiThread { if (network == observedNetwork) updateNetwork(connectivity.activeNetwork) }
        }
    }

    private var job: Job? = null
    private var sheet: MintDialog? = null
    private var settingsPanel: MintDialog? = null
    private var checkPanel: MintDialog? = null
    private var checkRoute: ProgressRouteAction? = null
    private var activeDownload: DownloadProgress? = null
    private var consent: MintDialog? = null
    private val installPermission = UpdateInstallPermission()
    private var ready: UpdateInstallTarget? = null
    private var offered: UpdateCheck.Available? = null
    private var foreground = false
    private var status: String? = null
    private var automaticJob = false
    private var checking = false

    val isDeviceSandbox get() = activity.packageName == "$UPDATE_PACKAGE.deviceqa"
    val online: Boolean
        get() = BuildConfig.ONLINE_UPDATE && activity.packageName == UPDATE_PACKAGE &&
            BuildConfig.UPDATE_REPOSITORY.isNotEmpty() && verifier.available

    var autoCheckEnabled: Boolean
        get() = online && prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            if (!online) return
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()
            if (!value && automaticJob) job?.cancel()
            if (value) check(manual = false)
        }

    private fun loadPublicKey(): ByteArray? = runCatching {
        val resources = activity.resources
        val id = resources.getIdentifier("shizhang_update_public", "raw", activity.packageName)
        if (id == 0) null else resources.openRawResource(id).use { stream ->
            val bytes = ByteArray(513)
            var count = 0
            while (count < bytes.size) {
                val read = stream.read(bytes, count, bytes.size - count)
                if (read <= 0) break
                count += read
            }
            bytes.copyOf(count)
        }
    }.getOrNull()

    private fun updateNetwork(network: Network?) {
        if (!registered || network == observedNetwork) return
        observedNetwork = network
        transport.networkChanged(network)
    }

    private fun observeNetwork() {
        if (registered) return
        runCatching {
            observedNetwork = connectivity.activeNetwork
            transport.networkChanged(observedNetwork)
            connectivity.registerDefaultNetworkCallback(networkCallback)
        }.onSuccess { registered = true }
    }

    fun resume() {
        foreground = true
        if (!online) return
        observeNetwork()
        if (installPermission.awaitingResult) {
            finishPermissionReturn()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (autoCheckEnabled && job?.isActive != true && now >= nextAutoCheckAt) {
            nextAutoCheckAt = now + 30 * 60_000L
            check(manual = false)
        }
    }

    fun pause() {
        foreground = false
        consent?.dismiss()
    }

    fun destroy() {
        job?.cancel()
        consent?.dismiss()
        sheet?.dismiss()
        if (registered) {
            registered = false
            connectivity.unregisterNetworkCallback(networkCallback)
        }
    }

    fun saveState(outState: Bundle) {
        val snapshot = installPermission.snapshot() ?: return
        outState.putBundle(KEY_PENDING_INSTALL, Bundle().apply {
            putString("apk", snapshot.pending.filename)
            putByteArray("envelope", snapshot.pending.signedEnvelope())
            putBoolean("returned", snapshot.returned)
        })
    }

    fun restoreState(savedState: Bundle?) {
        val record = savedState?.getBundle(KEY_PENDING_INSTALL) ?: return
        if (!online) return
        val pending = PendingUpdateInstall.from(record.getString("apk"), record.getByteArray("envelope")) ?: return
        installPermission.restore(UpdateInstallPermission.Snapshot(pending, record.getBoolean("returned")))
    }

    fun open() {
        if (!foreground) return
        if (job?.isActive == true) {
            if (checking && checkPanel == null && consent == null) showCheckProgress()
            return
        }
        if (ready?.release?.expiresAt?.let { !Instant.now().isBefore(it) } == true) ready = null
        if (offered?.release?.expiresAt?.let { !Instant.now().isBefore(it) } == true) offered = null
        settingsPanel = show("版本与更新", "当前版本 ${BuildConfig.VERSION_NAME}") {
            if (!online) {
                content.addView(text(if (isDeviceSandbox) "设备测试版已禁用在线更新。" else "此构建未启用在线更新。"))
                if (activity.packageName == UPDATE_PACKAGE) {
                    content.addView(text("如需手动更新，请从 GitHub 官方发布页下载同签名的拾账正式版 APK，再用系统文件管理器打开并确认安装。"))
                    officialReleasesAction()
                }
                return@show
            }
            status?.let { content.addView(text(it)) }
            val downloaded = ready
            val release = offered
            when {
                downloaded != null -> {
                    releaseDetails(downloaded.release)
                    action("安装已下载的 ${downloaded.release.versionName}", true) {
                        if (ready === downloaded) {
                            dismiss()
                            prepareInstall(downloaded)
                        } else open()
                    }
                }
                release != null -> {
                    releaseDetails(release.release, release.source)
                    action("下载 ${release.release.versionName}", true) {
                        if (offered === release) {
                            dismiss()
                            download(release.verified)
                        } else open()
                    }
                }
            }
            action("检查更新", downloaded == null && release == null) { check() }
            officialReleasesAction()
            content.addView(Switch(activity).apply {
                text = "自动检查更新"
                isChecked = autoCheckEnabled
                setOnCheckedChangeListener { _, enabled -> autoCheckEnabled = enabled }
            })
            content.addView(Switch(activity).apply {
                text = "接收预览版更新"
                isChecked = previewEnabled
                setOnCheckedChangeListener { _, enabled -> previewEnabled = enabled }
            })
            action("更新线路 · ${preferenceLabel()}") { showRouteSettings() }
        }
    }

    fun check(manual: Boolean = true) {
        if (!online || !foreground || job?.isActive == true || installPermission.awaitingResult ||
            (!manual && !autoCheckEnabled)) return
        observeNetwork()
        automaticJob = !manual
        checking = true
        job = activity.uiScope.launch {
            if (manual) showCheckProgress()
            try {
                val result = runCheck(allowPrompt = foreground && preference() == UpdatePreference.UNDECIDED)
                status = when (result) {
                    is UpdateCheck.Available -> "发现新版本 ${result.release.versionName}"
                    UpdateCheck.Latest -> "当前已是最新版本"
                    UpdateCheck.NoChannel -> "暂无更新渠道"
                    is UpdateCheck.Unconfirmed -> result.reason
                }
                when (result) {
                    is UpdateCheck.Available -> {
                        offered = result
                        if (ready?.verified?.payloadSha256 != result.verified.payloadSha256) ready = null
                    }
                    UpdateCheck.Latest, UpdateCheck.NoChannel -> clearInstallOffer()
                    is UpdateCheck.Unconfirmed -> Unit
                }
                if (foreground && (checkPanel != null || settingsPanel?.dialog?.isShowing == true ||
                        result is UpdateCheck.Available)) openAfterJob()
            } catch (cancelled: CancellationException) {
                if (checkPanel != null && foreground) showFailure("已取消检查", ::checkAgain)
                throw cancelled
            } catch (failure: IOException) {
                if (failure is UpdateTrustFailure) clearInstallOffer()
                status = failure.updateMessage("检查更新失败")
                if (foreground && checkPanel != null) showFailure(requireNotNull(status), ::checkAgain)
                else if (foreground && settingsPanel?.dialog?.isShowing == true) openAfterJob()
            } finally {
                checkPanel?.dismiss()
                checkPanel = null
                checkRoute = null
                checking = false
                automaticJob = false
            }
        }
    }

    private fun clearInstallOffer() {
        offered = null
        ready = null
        installPermission.clear()
    }

    private fun showCheckProgress() {
        checkPanel = show("正在检查更新", "优先连接 GitHub", closable = false) {
            dialog.setCancelable(false)
            checkRoute = ProgressRouteAction(this)
            action("取消") { job?.cancel() }
        }
    }

    private suspend fun runCheck(allowPrompt: Boolean) = withContext(Dispatchers.IO) {
        val code = BuildConfig.VERSION_CODE.toLong()
        val stable = checks.check(code, online, allowPrompt) {
            withContext(Dispatchers.Main.immediate) { askAcceleration("GitHub 直连失败") }
        }
        selectUpdate(stable, previewEnabled) { previewChecks.check(code, online, false) }
    }

    private fun checkAgain() { check() }

    private fun openAfterJob() {
        activity.window.decorView.post { if (foreground) open() }
    }

    private fun download(verified: VerifiedUpdate) {
        if (!online || !foreground || job?.isActive == true || installPermission.awaitingResult) return
        val release = verified.manifest
        automaticJob = false
        job = activity.uiScope.launch {
            val progress = DownloadProgress(release)
            activeDownload = progress
            try {
                val downloaded = withContext(Dispatchers.IO) {
                    verified.requireCurrent(readCheckpoint(release.channelName), Instant.now())
                    val partial = File(directory("update-transfer"), "partial.apk")
                    val identity = "${release.assetUrl}|${release.assetPath}|${release.sizeBytes}|${release.sha256}"
                    downloads.download(release, partial, readPartial(identity),
                        askAcceleration = {
                            withContext(Dispatchers.Main.immediate) { askAcceleration("GitHub 连接失败或持续低速") }
                        }, save = { savePartial(identity, it) }, progress = progress::report)
                    // 每个验证通过的 APK 使用独立路径。已经授权给安装器的 URI 不会被下次更新覆盖。
                    val apk = File.createTempFile("verified-", ".apk", directory("updates"))
                    partial.inputStream().use { input -> apk.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                        }
                    } }
                    UpdateInstallTarget(verified, apk).also { verifyApk(it) }
                }
                ready = downloaded
                status = "安装包已校验"
                progress.close()
                if (foreground) requestInstall(downloaded)
            } catch (cancelled: CancellationException) {
                progress.close()
                if (foreground) showFailure("下载已取消，可手动重试", { download(verified) })
                throw cancelled
            } catch (failure: IOException) {
                progress.close()
                if (foreground) {
                    val retry = if (failure is UpdateTrustFailure) ::checkAgain else ({ download(verified) })
                    showFailure(failure.updateMessage("下载失败，可手动重试"), retry)
                }
            } finally {
                progress.close()
                if (activeDownload === progress) activeDownload = null
            }
        }
    }

    private inner class DownloadProgress(private val release: UpdateManifest) {
        private lateinit var bar: ProgressBar
        private lateinit var label: android.widget.TextView
        lateinit var route: ProgressRouteAction
        @Volatile private var closed = false
        private val rate = UpdateDownloadRate(release.sizeBytes)
        private var lastPosted = 0L
        private var bytes = 0L
        private var byteLabel = "正在连接 github.com…"
        private var estimate: UpdateDownloadEstimate? = null
        private var lastPostedAt = 0L
        private val render = object : Runnable {
            override fun run() {
                if (closed) return
                val current = estimate?.takeIf { SystemClock.elapsedRealtime() - lastPostedAt < 3_000 }
                label.text = when {
                    bytes == release.sizeBytes -> "正在校验安装包…"
                    current == null -> byteLabel
                    else -> "$byteLabel\n${Formatter.formatShortFileSize(activity, current.bytesPerSecond)}/秒 · 约剩 ${remainingTime(current.secondsLeft)}"
                }
                label.postDelayed(this, 1_000)
            }
        }
        private val panel = show("正在下载更新", release.versionName, closable = false) {
            dialog.setCancelable(false)
            bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
            label = text("正在连接 github.com…")
            content.addView(bar)
            content.addView(label)
            route = ProgressRouteAction(this)
            action("取消下载") { job?.cancel() }
        }

        init { label.postDelayed(render, 1_000) }

        fun report(source: UpdateSource, received: Long, restarted: Boolean) {
            val now = SystemClock.elapsedRealtime()
            rate.record(now, received, restarted)
            if (!restarted && received < release.sizeBytes && now - lastPosted < 200) return
            lastPosted = now
            val sample = rate.estimate(now)
            activity.runOnUiThread {
                if (closed) return@runOnUiThread
                bytes = received
                estimate = sample
                lastPostedAt = now
                bar.progress = (received * 1000 / release.sizeBytes).toInt()
                byteLabel = "${source.host} · ${Formatter.formatShortFileSize(activity, received)} / ${Formatter.formatShortFileSize(activity, release.sizeBytes)}"
                label.removeCallbacks(render)
                render.run()
            }
        }

        private fun remainingTime(seconds: Long) = if (seconds < 60) "${seconds}秒" else "${(seconds + 59) / 60}分钟"

        fun close() {
            closed = true
            label.removeCallbacks(render)
            panel.dismiss()
        }
    }

    private inner class ProgressRouteAction(panel: MintDialog) {
        private val disclosure = panel.text(ACCELERATION_DISCLOSURE).also { panel.content.addView(it) }
        private val button = panel.action("") {
            setPreference(if (sources.canAccelerate()) UpdatePreference.DIRECT_ONLY else UpdatePreference.ACCELERATE)
        }

        init { render() }

        fun render() {
            val allowed = sources.canAccelerate()
            disclosure.visibility = if (allowed) android.view.View.GONE else android.view.View.VISIBLE
            button.text = if (allowed) "改为仅直连" else "允许失败或持续低速时加速"
        }
    }

    private suspend fun askAcceleration(reason: String): Boolean {
        if (!online || !foreground || preference() != UpdatePreference.UNDECIDED) return sources.canAccelerate()
        return suspendCancellableCoroutine { continuation ->
            val panel = MintDialog(activity, "是否启用更新加速", reason, closable = false)
            consent = panel
            panel.content.addView(panel.text(ACCELERATION_DISCLOSURE))
            var agreed = false
            panel.action("同意加速", true) {
                if (foreground && continuation.isActive) {
                    setPreference(UpdatePreference.ACCELERATE)
                    agreed = true
                }
                panel.dismiss()
            }
            panel.action("仅直连") {
                if (foreground && continuation.isActive) setPreference(UpdatePreference.DIRECT_ONLY)
                panel.dismiss()
            }
            panel.dialog.setOnDismissListener {
                if (consent === panel) consent = null
                if (continuation.isActive) continuation.resume(agreed && foreground)
            }
            continuation.invokeOnCancellation { activity.runOnUiThread { panel.dismiss() } }
            panel.show()
        }
    }

    private fun showRouteSettings() {
        show("更新线路", preferenceLabel()) {
            content.addView(text("每次检查或下载优先连接 github.com。$ACCELERATION_DISCLOSURE"))
            action("同意加速", true) { setPreference(UpdatePreference.ACCELERATE); open() }
            action("仅直连") { setPreference(UpdatePreference.DIRECT_ONLY); open() }
            action("返回") { open() }
        }
    }

    private fun preference(): UpdatePreference = when (prefs.getString(KEY_ROUTE, null)) {
        UpdatePreference.ACCELERATE.name -> UpdatePreference.ACCELERATE
        UpdatePreference.DIRECT_ONLY.name -> UpdatePreference.DIRECT_ONLY
        else -> UpdatePreference.UNDECIDED
    }

    private fun preferenceLabel(): String = when (preference()) {
        UpdatePreference.UNDECIDED -> "直连失败时询问"
        UpdatePreference.DIRECT_ONLY -> "仅直连"
        UpdatePreference.ACCELERATE -> "失败时允许加速"
    }

    private fun setPreference(value: UpdatePreference) {
        prefs.edit().putString(KEY_ROUTE, value.name).apply()
        if (value == UpdatePreference.DIRECT_ONLY) transport.cancelAccelerators()
        checkRoute?.render()
        activeDownload?.route?.render()
    }

    private fun readCheckpoint(channelName: String = UPDATE_CHANNEL): UpdateCheckpoint? = synchronized(CHECKPOINT_LOCK) {
        val prefix = if (channelName == PREVIEW_CHANNEL) {
            if (!previewEnabled) throw UpdateTrustFailure("预览更新已关闭")
            "preview_"
        } else ""
        if (prefs.contains(prefix + "sequence") || prefs.contains(prefix + "payload_sha256") || prefs.contains(prefix + "version_code")) {
            val sequence = prefs.getLong(prefix + "sequence", 0)
            val digest = prefs.getString(prefix + "payload_sha256", null)
            val code = prefs.getLong(prefix + "version_code", 0)
            if (sequence <= 0 || code <= 0 || digest == null || !Regex("[a-f0-9]{64}").matches(digest)) {
                throw UpdateTrustFailure("更新防回滚记录损坏")
            }
            UpdateCheckpoint(sequence, digest, code)
        } else null
    }

    private fun acceptManifest(verified: VerifiedUpdate) = synchronized(CHECKPOINT_LOCK) {
        val previous = readCheckpoint(verified.manifest.channelName)
        val prefix = if (verified.manifest.channelName == PREVIEW_CHANNEL) "preview_" else ""
        val next = verified.acceptAfter(previous)
        if (next != previous && !prefs.edit().putLong(prefix + "sequence", next.sequence)
                .putString(prefix + "payload_sha256", next.payloadSha256).putLong(prefix + "version_code", next.versionCode).commit()) {
            throw UpdateTrustFailure("无法保存更新防回滚记录")
        }
    }

    private fun readPartial(identity: String): PartialUpdate? = with(prefs) {
        if (getString("partial_asset", null) != identity) return null
        val tag = strongEtag(getString("partial_etag", null)) ?: return null
        PartialUpdate(getLong("partial_bytes", 0), tag)
    }

    private fun savePartial(identity: String, state: PartialUpdate?) {
        val editor: SharedPreferences.Editor = prefs.edit()
        if (state == null) editor.remove("partial_asset").remove("partial_etag").remove("partial_bytes")
        else editor.putString("partial_asset", identity).putString("partial_etag", state.etag).putLong("partial_bytes", state.bytes)
        editor.commit()
    }

    private fun directory(name: String) = File(activity.cacheDir, name).apply {
        if (!isDirectory && !mkdirs()) throw IOException("更新缓存不可用")
    }

    private suspend fun verifyApk(target: UpdateInstallTarget) {
        if (!online) throw UpdateTrustFailure("此构建未启用在线更新")
        target.verifyApk({ readCheckpoint(target.release.channelName) }, Instant::now, ::installedIdentity, ::archiveIdentity)
    }

    @Suppress("DEPRECATION")
    private fun installedIdentity() = try {
        activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_SIGNING_CERTIFICATES).updateIdentity()
    } catch (failure: PackageManager.NameNotFoundException) {
        throw UpdateTrustFailure("无法校验已安装的拾账正式版", failure)
    }

    @Suppress("DEPRECATION")
    private fun archiveIdentity(file: File) = activity.packageManager.getPackageArchiveInfo(
        file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)?.updateIdentity()

    private fun PackageInfo.updateIdentity() = ApkIdentity(packageName, versionName, longVersionCode,
        signingInfo?.apkContentsSigners?.map { sha256Hex(java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
            ?.toSet().orEmpty())

    private fun prepareInstall(target: UpdateInstallTarget) {
        if (!online || !foreground || installPermission.awaitingResult || job?.isActive == true) return
        automaticJob = false
        job = activity.uiScope.launch {
            try {
                withContext(Dispatchers.IO) { verifyApk(target) }
                if (foreground) requestInstall(target)
            } catch (failure: IOException) {
                ready = null
                if (foreground) showFailure(failure.updateMessage("无法校验安装包"), ::checkAgain)
            }
        }
    }

    private fun requestInstall(target: UpdateInstallTarget) {
        if (!online || !foreground || installPermission.awaitingResult) return
        if (activity.packageManager.canRequestPackageInstalls()) {
            install(target.file)
            return
        }
        show("允许安装更新") {
            content.addView(text("Android 需要你允许拾账安装更新包。返回后会重新校验安装包，再交由系统确认安装。"))
            action("前往系统设置", true) {
                dismiss()
                val pending = PendingUpdateInstall.from(target.file.name, target.verified.signedEnvelope())
                if (pending == null) {
                    showFailure("无法保存待安装的更新", ::checkAgain)
                    return@action
                }
                installPermission.begin(pending)
                runCatching {
                    activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")), INSTALL_PERMISSION_REQUEST)
                }.onFailure {
                    installPermission.clear()
                    showFailure("无法打开安装授权设置", { prepareInstall(target) })
                }
            }
            action("稍后") { open() }
        }
    }

    fun permissionReturned() {
        installPermission.returned()
        if (foreground) finishPermissionReturn()
    }

    private fun finishPermissionReturn() {
        val pending = installPermission.snapshot()?.takeIf { it.returned }?.pending ?: return
        if (!online || !foreground || job?.isActive == true) return
        automaticJob = false
        job = activity.uiScope.launch {
            try {
                val target = withContext(Dispatchers.IO) {
                    val root = File(activity.cacheDir, "updates")
                    try {
                        pending.restore(root, verifier, { readCheckpoint() }, Instant::now, ::installedIdentity, ::archiveIdentity)
                    } catch (failure: UpdateTrustFailure) {
                        if (!previewEnabled) throw failure
                        pending.restore(root, previewVerifier, { readCheckpoint(PREVIEW_CHANNEL) }, Instant::now,
                            ::installedIdentity, ::archiveIdentity)
                    }
                }
                if (!foreground || installPermission.takeIfReturned() !== pending) return@launch
                ready = target
                if (activity.packageManager.canRequestPackageInstalls()) install(target.file)
                else {
                    status = "尚未允许安装，已下载的更新可稍后重试"
                    openAfterJob()
                }
            } catch (failure: IOException) {
                if (installPermission.takeIfReturned() !== pending) return@launch
                ready = null
                status = failure.updateMessage("无法恢复待安装的更新")
                if (foreground) showFailure(requireNotNull(status), ::checkAgain)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun install(apk: File) {
        val started = runCatching {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            val packages = activity.packageManager
            val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
            listOf(Intent.ACTION_INSTALL_PACKAGE, Intent.ACTION_VIEW).any { action ->
                val request = Intent(action).setDataAndType(uri, UPDATE_APK_MIME)
                val installed = packages.queryIntentActivities(request, flags).mapNotNull { it.activityInfo }
                installed.filter { it.exported && packages.checkPermission(android.Manifest.permission.INSTALL_PACKAGES,
                    it.packageName) == PackageManager.PERMISSION_GRANTED }.any { handler ->
                    val component = ComponentName(handler.packageName, handler.name)
                    runCatching { activity.startActivity(updateInstallerIntent(action, uri, component)) }.isSuccess
                }
            }
        }.getOrDefault(false)
        if (!started) {
            ready?.let { target -> showFailure("系统安装器没有响应", { prepareInstall(target) }) }
        }
    }

    private fun showFailure(reason: String, retry: () -> Unit) {
        status = reason
        show("版本与更新", reason) {
            action("重试", true) { dismiss(); retry() }
            officialReleasesAction()
            action("返回更新设置") { open() }
        }
    }

    private fun MintDialog.releaseDetails(release: UpdateManifest, source: UpdateSource? = null) {
        val size = Formatter.formatShortFileSize(activity, release.sizeBytes)
        val origin = source?.let { " · 清单来自 ${it.host}" }.orEmpty()
        content.addView(text("版本 ${release.versionName} · 安装包 $size$origin"))
        // 手机端只展示「更新概述」条目，与 GitHub Release 正文（markdown）分开；
        // 旧清单混入 markdown 时经 ReleaseNotes 清洗兜底，清洗后仍为空才退回整段纯文本。
        val overview = ReleaseNotes.overview(release.releaseNotes)
        if (overview.isNotEmpty()) notes(overview, "更新概述")
        else if (release.releaseNotes.isNotBlank()) {
            label("更新概述")
            content.addView(text(ReleaseNotes.clean(release.releaseNotes)).apply { autoLinkMask = 0; linksClickable = false })
        }
    }

    private fun MintDialog.officialReleasesAction() {
        action("打开 GitHub 官方发布页") {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(OFFICIAL_RELEASES_URL)).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(activity, "找不到可打开 GitHub 发布页的浏览器", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun show(title: String, subtitle: String = "", closable: Boolean = true, setup: MintDialog.() -> Unit): MintDialog {
        sheet?.dismiss()
        return MintDialog(activity, title, subtitle, closable).apply { setup(); show(); sheet = this }
    }

    private fun IOException.updateMessage(fallback: String): String = when (this) {
        is UpdateTrustFailure, is UpdateHttpFailure, is UpdateTimeout, is UpdateUnavailable, is java.io.EOFException -> message ?: fallback
        else -> fallback
    }

    companion object {
        const val INSTALL_PERMISSION_REQUEST = 17
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_ROUTE = "route_preference_v1"
        private const val KEY_PENDING_INSTALL = "shizhang_pending_install"
        private const val OFFICIAL_RELEASES_URL = "https://github.com/Xeubad/shizhang/releases"
        private const val ACCELERATION_DISCLOSURE = "加速服务能看到你请求的公开发行资源和客户端网络地址。"
        private val CHECKPOINT_LOCK = Any()
        private var nextAutoCheckAt = 0L
    }
}

private const val UPDATE_APK_MIME = "application/vnd.android.package-archive"

internal fun updateInstallerIntent(action: String, uri: Uri, installer: ComponentName): Intent = Intent(action)
    .setDataAndType(uri, UPDATE_APK_MIME)
    .setComponent(installer)
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
