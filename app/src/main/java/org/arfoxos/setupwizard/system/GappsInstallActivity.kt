/*
 * SPDX-FileCopyrightText: The ArfoxOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.arfoxos.setupwizard.system

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.IRecoverySystem
import android.os.ServiceManager
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import com.google.android.setupcompat.template.FooterBarMixin
import com.google.android.setupcompat.util.ResultCodes.RESULT_SKIP
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.arfoxos.setupwizard.R
import org.arfoxos.setupwizard.base.BaseSetupWizardActivity
import org.arfoxos.setupwizard.util.SetupWizardUtils
import org.json.JSONObject

class GappsInstallActivity : BaseSetupWizardActivity() {

    private enum class GappsChoice {
        SKIP,
        MINIMAL,
        FULL,
        MICROG,
    }

    private enum class UiState {
        IDLE,
        CHECKING,
        READY,
        OFFLINE,
        ERROR,
        DOWNLOADING,
        VERIFYING,
        PREPARING,
    }

    private data class ApkAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long,
    )

    private data class ReleaseInfo(
        val tagName: String,
        val assetName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256Expected: String? = null,
        val apks: List<ApkAsset> = emptyList(),
    )

    private data class OptionViews(
        val card: View,
        val radio: RadioButton,
        val statusText: TextView,
        val progressBar: ProgressBar,
        val progressDetails: View,
        val progressPercent: TextView,
        val progressBytes: TextView,
    )

    private lateinit var skipOptionView: View
    private lateinit var skipRadio: RadioButton
    private lateinit var optionViews: Map<GappsChoice, OptionViews>
    private lateinit var wipeNoticeView: View

    private var selectedChoice = GappsChoice.SKIP
    private var uiState = UiState.IDLE
    private val releases = mutableMapOf<GappsChoice, ReleaseInfo>()
    private val cancelled = AtomicBoolean(false)

    override val layoutResId = R.layout.gapps_install_page
    override val titleResId = R.string.gapps_title
    override val iconResId = R.drawable.ic_gapps
    override val showSkipButton = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (
            SetupWizardUtils.isPackageInstalled(this, "com.google.android.gms") ||
                !SetupWizardUtils.isOwner()
        ) {
            finishAction(RESULT_SKIP)
            return
        }

        skipOptionView = requireViewById(R.id.gapps_option_skip)
        skipRadio = requireViewById(R.id.gapps_radio_skip)
        wipeNoticeView = requireViewById(R.id.gapps_wipe_notice)

        optionViews =
            mapOf(
                GappsChoice.MINIMAL to
                    OptionViews(
                        card = requireViewById(R.id.gapps_option_minimal),
                        radio = requireViewById(R.id.gapps_radio_minimal),
                        statusText = requireViewById(R.id.gapps_minimal_status),
                        progressBar = requireViewById(R.id.gapps_minimal_progress_bar),
                        progressDetails = requireViewById(R.id.gapps_minimal_progress_details),
                        progressPercent = requireViewById(R.id.gapps_minimal_progress_percent),
                        progressBytes = requireViewById(R.id.gapps_minimal_progress_bytes),
                    ),
                GappsChoice.FULL to
                    OptionViews(
                        card = requireViewById(R.id.gapps_option_full),
                        radio = requireViewById(R.id.gapps_radio_full),
                        statusText = requireViewById(R.id.gapps_full_status),
                        progressBar = requireViewById(R.id.gapps_full_progress_bar),
                        progressDetails = requireViewById(R.id.gapps_full_progress_details),
                        progressPercent = requireViewById(R.id.gapps_full_progress_percent),
                        progressBytes = requireViewById(R.id.gapps_full_progress_bytes),
                    ),
                GappsChoice.MICROG to
                    OptionViews(
                        card = requireViewById(R.id.gapps_option_microg),
                        radio = requireViewById(R.id.gapps_radio_microg),
                        statusText = requireViewById(R.id.gapps_microg_status),
                        progressBar = requireViewById(R.id.gapps_microg_progress_bar),
                        progressDetails = requireViewById(R.id.gapps_microg_progress_details),
                        progressPercent = requireViewById(R.id.gapps_microg_progress_percent),
                        progressBytes = requireViewById(R.id.gapps_microg_progress_bytes),
                    ),
            )

        skipOptionView.setOnClickListener { selectChoice(GappsChoice.SKIP) }
        optionViews.forEach { (choice, views) ->
            views.card.setOnClickListener {
                selectChoice(choice)
                if (!releases.containsKey(choice) && uiState != UiState.CHECKING) {
                    checkRelease(choice)
                }
            }
        }

        selectChoice(GappsChoice.SKIP)
        setState(UiState.IDLE)
    }

    override fun onDestroy() {
        cancelled.set(true)
        super.onDestroy()
    }

    override fun onNextPressed() {
        val choice = selectedChoice
        if (choice == GappsChoice.SKIP) {
            finishAction(RESULT_SKIP)
            return
        }
        when (uiState) {
            UiState.READY -> confirmAndInstall(choice)
            UiState.IDLE, UiState.OFFLINE, UiState.ERROR -> checkRelease(choice)
            else -> Unit
        }
    }

    override fun onSkipPressed() {
        when (uiState) {
            UiState.DOWNLOADING -> {
                cancelled.set(true)
                cleanupTempFiles()
                setState(
                    if (releases.containsKey(selectedChoice)) {
                        UiState.READY
                    } else {
                        UiState.IDLE
                    }
                )
            }
            UiState.PREPARING, UiState.VERIFYING -> Unit
            else -> super.onSkipPressed()
        }
    }

    private fun isBusy(): Boolean =
        uiState == UiState.DOWNLOADING ||
            uiState == UiState.VERIFYING ||
            uiState == UiState.PREPARING

    private fun selectChoice(choice: GappsChoice) {
        if (isBusy()) return
        selectedChoice = choice
        skipRadio.isChecked = choice == GappsChoice.SKIP
        optionViews.forEach { (key, views) ->
            views.radio.isChecked = key == choice
            views.progressBar.visibility = View.GONE
            views.progressDetails.visibility = View.GONE
        }
        wipeNoticeView.visibility =
            if (choice == GappsChoice.MINIMAL || choice == GappsChoice.FULL) {
                View.VISIBLE
            } else {
                View.GONE
            }

        if (choice == GappsChoice.SKIP) {
            setState(UiState.IDLE)
        } else {
            setState(if (releases.containsKey(choice)) UiState.READY else UiState.IDLE)
        }
    }

    private fun confirmAndInstall(choice: GappsChoice) {
        val info = releases[choice] ?: return
        val sizeStr = Formatter.formatShortFileSize(this, info.sizeBytes)
        val msgRes =
            if (choice == GappsChoice.MICROG) {
                R.string.gapps_confirm_microg_message
            } else {
                R.string.gapps_confirm_message
            }
        val positiveRes =
            if (choice == GappsChoice.MICROG) {
                R.string.gapps_install
            } else {
                R.string.gapps_confirm_positive
            }
        AlertDialog.Builder(this)
            .setTitle(R.string.gapps_confirm_title)
            .setMessage(getString(msgRes, info.assetName, sizeStr))
            .setPositiveButton(positiveRes) { _, _ ->
                if (choice == GappsChoice.MICROG) {
                    startMicroGInstall(info)
                } else {
                    startInstall(info)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun checkRelease(choice: GappsChoice) {
        if (!hasInternetConnection()) {
            setState(UiState.OFFLINE)
            return
        }

        setState(UiState.CHECKING)
        Thread {
                val result = runCatching { fetchLatestRelease(choice) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    result
                        .onSuccess { info ->
                            releases[choice] = info
                            if (selectedChoice == choice) {
                                setState(UiState.READY)
                            }
                        }
                        .onFailure { e ->
                            Log.e(TAG, "Failed to fetch GApps release for $choice", e)
                            if (selectedChoice == choice) {
                                setState(UiState.ERROR, e.localizedMessage)
                            }
                        }
                }
            }
            .start()
    }

    private fun startMicroGInstall(info: ReleaseInfo) {
        cancelled.set(false)
        setState(UiState.DOWNLOADING)

        Thread {
                val downloadedFiles = mutableListOf<File>()
                try {
                    val totalSize = info.sizeBytes
                    var baseOffset = 0L

                    for (apk in info.apks) {
                        val dest = File(cacheDir, apk.name)
                        if (dest.exists()) dest.delete()
                        downloadedFiles.add(dest)
                        downloadFile(apk.downloadUrl, dest, apk.sizeBytes, baseOffset, totalSize)
                        if (cancelled.get()) {
                            downloadedFiles.forEach { it.delete() }
                            return@Thread
                        }
                        baseOffset += apk.sizeBytes
                    }

                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) setState(UiState.PREPARING)
                    }

                    for (apkFile in downloadedFiles) {
                        installApk(apkFile)
                    }

                    downloadedFiles.forEach { it.delete() }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            finishAction(RESULT_OK)
                        }
                    }
                } catch (e: Exception) {
                    downloadedFiles.forEach { it.delete() }
                    if (cancelled.get()) return@Thread
                    Log.e(TAG, "microG installation failed", e)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            setState(UiState.ERROR, e.localizedMessage)
                        }
                    }
                }
            }
            .start()
    }

    private fun installApk(apkFile: File) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        val action = "${packageName}.INSTALL_COMMIT.$sessionId"
        val latch = CountDownLatch(1)
        val errorRef = AtomicReference<String?>()

        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val status =
                        intent.getIntExtra(
                            PackageInstaller.EXTRA_STATUS,
                            PackageInstaller.STATUS_FAILURE,
                        )
                    if (status != PackageInstaller.STATUS_SUCCESS) {
                        errorRef.set(
                            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                                ?: "Install failed (status $status)"
                        )
                    }
                    latch.countDown()
                }
            }

        registerReceiver(receiver, IntentFilter(action), RECEIVER_NOT_EXPORTED)
        try {
            installer.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite(apkFile.name, 0, apkFile.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val pi =
                    PendingIntent.getBroadcast(
                        this,
                        sessionId,
                        Intent(action).setPackage(packageName),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                session.commit(pi.intentSender)
            }
            if (!latch.await(120, TimeUnit.SECONDS)) {
                throw IOException("Timed out installing ${apkFile.name}")
            }
            errorRef.get()?.let { throw IOException(it) }
        } finally {
            unregisterReceiver(receiver)
        }
    }

    private fun startInstall(info: ReleaseInfo) {
        cancelled.set(false)
        setState(UiState.DOWNLOADING)

        Thread {
                val partFile = File(OTA_DIR, "$PACKAGE_NAME.part")
                val targetFile = File(OTA_DIR, PACKAGE_NAME)
                try {
                    partFile.parentFile?.mkdirs()
                    if (partFile.exists()) partFile.delete()
                    if (targetFile.exists()) targetFile.delete()

                    downloadFile(info.downloadUrl, partFile, info.sizeBytes)
                    if (cancelled.get()) {
                        partFile.delete()
                        return@Thread
                    }

                    val expectedSha = info.sha256Expected
                    if (expectedSha != null) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) setState(UiState.VERIFYING)
                        }
                        verifySha256(partFile, expectedSha)
                    }

                    if (!partFile.renameTo(targetFile)) {
                        throw IOException("Failed to move downloaded package")
                    }
                    targetFile.setReadable(true, false)

                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) setState(UiState.PREPARING)
                    }

                    val rs =
                        IRecoverySystem.Stub.asInterface(
                            ServiceManager.getService(Context.RECOVERY_SERVICE)
                        ) ?: throw IOException("Recovery service unavailable")

                    if (!rs.uncrypt(targetFile.canonicalPath, null)) {
                        throw IOException("Failed to prepare package for recovery")
                    }

                    Settings.Global.putInt(contentResolver, "arfox_gapps_pending_grant", 1)

                    val command = buildString {
                        append("--update_package=@/metadata/ota/block.map\n")
                        append("--skip_verification\n")
                        append("--install_text=Installing Google Apps...\n")
                        append("--locale=").append(Locale.getDefault().toLanguageTag()).append('\n')
                    }
                    if (!rs.setupBcb(command)) {
                        throw IOException("Failed to prepare recovery command")
                    }
                    rs.rebootRecoveryWithCommand(command)
                } catch (e: Exception) {
                    cleanupTempFiles()
                    if (cancelled.get()) return@Thread
                    Log.e(TAG, "GApps installation failed", e)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            setState(UiState.ERROR, e.localizedMessage)
                        }
                    }
                }
            }
            .start()
    }

    private fun activeViews(): OptionViews? = optionViews[selectedChoice]

    private fun setState(state: UiState, errorDetail: String? = null) {
        uiState = state
        val views = activeViews()
        when (state) {
            UiState.IDLE -> {
                template.setHeaderText(getString(R.string.gapps_title))
                optionViews.forEach { (choice, v) ->
                    val info = releases[choice]
                    v.statusText.text =
                        if (info != null) {
                            val sizeStr = Formatter.formatShortFileSize(this, info.sizeBytes)
                            getString(R.string.gapps_ready_info, info.tagName, sizeStr)
                        } else {
                            getString(R.string.gapps_choice_install_prompt)
                        }
                    v.progressBar.visibility = View.GONE
                    v.progressDetails.visibility = View.GONE
                }
            }
            UiState.CHECKING -> {
                template.setHeaderText(getString(R.string.gapps_title))
                views?.apply {
                    statusText.setText(R.string.gapps_checking)
                    progressBar.visibility = View.VISIBLE
                    progressBar.isIndeterminate = true
                    progressDetails.visibility = View.GONE
                }
            }
            UiState.READY -> {
                val info = releases[selectedChoice]
                template.setHeaderText(getString(R.string.gapps_title))
                views?.apply {
                    statusText.text =
                        if (info != null) {
                            val sizeStr = Formatter.formatShortFileSize(this@GappsInstallActivity, info.sizeBytes)
                            getString(R.string.gapps_ready_info, info.tagName, sizeStr)
                        } else {
                            getString(R.string.gapps_choice_install_prompt)
                        }
                    progressBar.visibility = View.GONE
                    progressDetails.visibility = View.GONE
                }
            }
            UiState.OFFLINE -> {
                template.setHeaderText(getString(R.string.gapps_title))
                views?.apply {
                    statusText.setText(R.string.gapps_offline)
                    progressBar.visibility = View.GONE
                    progressDetails.visibility = View.GONE
                }
            }
            UiState.ERROR -> {
                template.setHeaderText(getString(R.string.gapps_title))
                views?.apply {
                    statusText.text =
                        if (!errorDetail.isNullOrBlank()) {
                            getString(R.string.gapps_error_detail, errorDetail)
                        } else {
                            getString(R.string.gapps_error)
                        }
                    progressBar.visibility = View.GONE
                    progressDetails.visibility = View.GONE
                }
            }
            UiState.DOWNLOADING -> {
                template.setHeaderText(getString(R.string.gapps_downloading_title))
                views?.apply {
                    statusText.text = releases[selectedChoice]?.assetName ?: ""
                    progressBar.visibility = View.VISIBLE
                    progressBar.isIndeterminate = false
                    progressBar.progress = 0
                    progressDetails.visibility = View.VISIBLE
                    progressPercent.text = getString(R.string.gapps_percent, 0)
                    progressBytes.text = ""
                }
            }
            UiState.VERIFYING -> {
                template.setHeaderText(getString(R.string.gapps_verifying_title))
                views?.apply {
                    statusText.setText(R.string.gapps_verifying_status)
                    progressBar.visibility = View.VISIBLE
                    progressBar.isIndeterminate = true
                    progressDetails.visibility = View.GONE
                }
            }
            UiState.PREPARING -> {
                val isMicrog = selectedChoice == GappsChoice.MICROG
                template.setHeaderText(
                    getString(
                        if (isMicrog) R.string.gapps_installing_title else R.string.gapps_preparing_title
                    )
                )
                views?.apply {
                    statusText.setText(
                        if (isMicrog) R.string.gapps_installing_status else R.string.gapps_preparing_status
                    )
                    progressBar.visibility = View.VISIBLE
                    progressBar.isIndeterminate = true
                    progressDetails.visibility = View.GONE
                }
            }
        }
        updateFooterButtons()
    }

    private fun updateFooterButtons() {
        val secondaryButton = glifLayout.getMixin(FooterBarMixin::class.java).secondaryButton
        if (selectedChoice == GappsChoice.SKIP) {
            setNextText(R.string.next)
            setNextAllowed(true)
            secondaryButton?.apply {
                setText(this@GappsInstallActivity, R.string.skip)
                isEnabled = true
            }
            return
        }

        when (uiState) {
            UiState.IDLE, UiState.READY -> {
                setNextText(R.string.gapps_install)
                setNextAllowed(true)
                secondaryButton?.apply {
                    setText(this@GappsInstallActivity, R.string.skip)
                    isEnabled = true
                }
            }
            UiState.CHECKING -> {
                setNextText(R.string.gapps_install)
                setNextAllowed(false)
                secondaryButton?.apply {
                    setText(this@GappsInstallActivity, R.string.skip)
                    isEnabled = true
                }
            }
            UiState.OFFLINE, UiState.ERROR -> {
                setNextText(R.string.gapps_retry)
                setNextAllowed(true)
                secondaryButton?.apply {
                    setText(this@GappsInstallActivity, R.string.skip)
                    isEnabled = true
                }
            }
            UiState.DOWNLOADING -> {
                setNextText(R.string.gapps_install)
                setNextAllowed(false)
                secondaryButton?.apply {
                    setText(this@GappsInstallActivity, android.R.string.cancel)
                    isEnabled = true
                }
            }
            UiState.VERIFYING, UiState.PREPARING -> {
                setNextText(R.string.gapps_install)
                setNextAllowed(false)
                secondaryButton?.isEnabled = false
            }
        }
    }

    private fun updateDownloadProgress(downloaded: Long, total: Long) {
        val views = activeViews() ?: return
        val percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
        views.progressBar.progress = percent
        views.progressPercent.text = getString(R.string.gapps_percent, percent)
        val downloadedStr = Formatter.formatShortFileSize(this, downloaded)
        views.progressBytes.text =
            if (total > 0) {
                val totalStr = Formatter.formatShortFileSize(this, total)
                "$downloadedStr / $totalStr"
            } else {
                downloadedStr
            }
    }

    private fun fetchLatestRelease(choice: GappsChoice): ReleaseInfo =
        when (choice) {
            GappsChoice.MINIMAL -> fetchArfoxGappsRelease("minimal")
            GappsChoice.FULL -> fetchArfoxGappsRelease("full")
            GappsChoice.MICROG -> fetchMicroGRelease()
            GappsChoice.SKIP -> throw IllegalStateException("No release for SKIP")
        }

    private fun fetchArfoxGappsRelease(variant: String): ReleaseInfo {
        val arch = resolveArch()
        val json = JSONObject(httpGetText(ARFOX_GAPPS_MANIFEST_URL))
        val manifestArch = json.optString("arch", "arm64")
        if (manifestArch != arch) {
            throw IOException("ArfoxGapps is only available for $manifestArch (device is $arch)")
        }
        val variants = json.getJSONObject("variants")
        val entry = variants.optJSONObject(variant)
            ?: throw IOException("ArfoxGapps variant '$variant' not found")
        return ReleaseInfo(
            tagName = entry.optString("version", json.optString("releaseDate", "latest")),
            assetName = entry.getString("name"),
            downloadUrl = entry.getString("url"),
            sizeBytes = entry.optLong("size", 0L),
            sha256Expected = entry.optString("sha256", "").lowercase(Locale.US).ifEmpty { null },
        )
    }

    private fun fetchMicroGRelease(): ReleaseInfo {
        val apiUrl = "https://api.github.com/repos/microg/GmsCore/releases/latest"
        val json = JSONObject(httpGetText(apiUrl))
        val tag = json.optString("tag_name", "latest")
        val assets = json.getJSONArray("assets")

        var gmsAsset: ApkAsset? = null
        var vendingAsset: ApkAsset? = null

        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.getString("name")
            val entry =
                ApkAsset(
                    name = name,
                    downloadUrl = asset.getString("browser_download_url"),
                    sizeBytes = asset.optLong("size", 0L),
                )
            when {
                MICROG_GMS_REGEX.matches(name) -> gmsAsset = entry
                MICROG_VENDING_REGEX.matches(name) -> vendingAsset = entry
            }
        }

        val apks = listOfNotNull(gmsAsset, vendingAsset)
        if (apks.size != 2) {
            throw IOException("microG APKs not found in release $tag")
        }

        return ReleaseInfo(
            tagName = tag,
            assetName = "microG Services & Companion",
            downloadUrl = "",
            sizeBytes = apks.sumOf { it.sizeBytes },
            apks = apks,
        )
    }

    private fun downloadFile(
        urlString: String,
        dest: File,
        expectedSize: Long,
        progressBase: Long = 0L,
        progressTotal: Long = expectedSize,
    ) {
        val conn = openConnection(urlString)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")

            val total = progressTotal.takeIf { it > 0 } ?: conn.contentLengthLong.takeIf { it > 0 } ?: expectedSize
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
            var downloaded = 0L
            var lastUiUpdate = 0L

            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    while (!cancelled.get()) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 100L) {
                            lastUiUpdate = now
                            val current = progressBase + downloaded
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && uiState == UiState.DOWNLOADING) {
                                    updateDownloadProgress(current, total)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun verifySha256(file: File, expectedHex: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expectedHex) {
            throw IOException("Checksum mismatch")
        }
    }

    private fun httpGetText(urlString: String): String {
        val conn = openConnection(urlString)
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(urlString: String): HttpURLConnection =
        (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ArfoxOS-SetupWizard")
            setRequestProperty("Accept", "application/vnd.github+json, application/json, */*")
        }

    private fun hasInternetConnection(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun resolveArch(): String =
        when (Build.SUPPORTED_ABIS.firstOrNull()) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a" -> "arm"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> "arm64"
        }

    private fun cleanupTempFiles() {
        File(OTA_DIR, "$PACKAGE_NAME.part").delete()
        File(OTA_DIR, PACKAGE_NAME).delete()
    }

    companion object {
        private const val TAG = "GappsInstallActivity"
        private const val OTA_DIR = "/data/ota_package"
        private const val PACKAGE_NAME = "gapps.zip"
        private const val TIMEOUT_MS = 15_000
        private const val ARFOX_GAPPS_MANIFEST_URL =
            "https://gitlab.com/arfoxos/arfoxgapps/-/raw/17/manifest.json"
        private val MICROG_GMS_REGEX = Regex("^com\\.google\\.android\\.gms-\\d+\\.apk$")
        private val MICROG_VENDING_REGEX = Regex("^com\\.android\\.vending-\\d+\\.apk$")
    }
}
