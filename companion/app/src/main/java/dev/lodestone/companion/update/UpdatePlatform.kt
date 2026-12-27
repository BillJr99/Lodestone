// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import dev.lodestone.companion.BuildConfig
import java.io.File
import java.security.MessageDigest

/** What the updater needs from Android, behind an interface so the tests can fake it. */
interface UpdatePlatform {
    val packageName: String
    val installedVersionName: String
    val installedVersionCode: Long
    /** SHA-256 of each certificate the installed app is signed with, lowercase hex. */
    fun installedSigners(): Set<String>
    fun readArchive(file: File): ArchiveFacts?
    fun isMetered(): Boolean
    /** Whether "Install unknown apps" is allowed for this app (REQUEST_INSTALL_PACKAGES). */
    fun canInstall(): Boolean
    fun openInstallPermissionSettings()
    /** Hands the APK to Android's installer, which asks the user to confirm. Deletes the file. */
    fun install(file: File)
    fun now(): Long = System.currentTimeMillis()
}

class AndroidUpdatePlatform(context: Context) : UpdatePlatform {
    private val context = context.applicationContext
    private val pm get() = context.packageManager

    override val packageName: String = context.packageName
    override val installedVersionName: String = BuildConfig.VERSION_NAME
    override val installedVersionCode: Long = BuildConfig.VERSION_CODE.toLong()

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES

    override fun installedSigners(): Set<String> = runCatching {
        val info = if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(signingFlags().toLong()))
        else @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, signingFlags())
        signersOf(info)
    }.getOrDefault(emptySet())

    override fun readArchive(file: File): ArchiveFacts? = runCatching {
        val info = (if (Build.VERSION.SDK_INT >= 33) pm.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(signingFlags().toLong()))
        else @Suppress("DEPRECATION") pm.getPackageArchiveInfo(file.path, signingFlags())) ?: return null
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        ArchiveFacts(info.packageName, code, signersOf(info))
    }.getOrNull()

    override fun isMetered(): Boolean = runCatching {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
    }.getOrDefault(true)

    override fun canInstall(): Boolean = pm.canRequestPackageInstalls()

    override fun openInstallPermissionSettings() {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * Installs through a PackageInstaller session (the app's cache holds the APK; no FileProvider URI is shared
     * with another app). Never silent: Android always shows its own confirmation screen.
     */
    override fun install(file: File) {
        val installer = pm.packageInstaller
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(file.length())
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
            val id = installer.createSession(params)
            try {
                installer.openSession(id).use { session ->
                    file.inputStream().use { input -> session.openWrite("LodestoneCompanion.apk", 0, file.length()).use { out -> input.copyTo(out); session.fsync(out) } }
                    val status = Intent(context, UpdateInstallReceiver::class.java).setAction(UpdateInstallReceiver.ACTION).setPackage(context.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    session.commit(PendingIntent.getBroadcast(context, id, status, flags).intentSender)
                }
            } catch (e: Exception) { runCatching { installer.abandonSession(id) }; throw e }
        } finally { file.delete() }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun signersOf(info: PackageInfo): Set<String> {
            val signing = if (Build.VERSION.SDK_INT >= 28) info.signingInfo else null
            val certs = signing?.apkContentsSigners ?: info.signatures
            return certs?.map { sha256Hex(it.toByteArray()) }?.toSet() ?: emptySet()
        }

        fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

fun sha256Of(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { i -> val b = ByteArray(64 * 1024); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
    return md.digest().joinToString("") { "%02x".format(it) }
}

object UpdateEvents {
    @Volatile var listener: ((status: Int, message: String?) -> Unit)? = null
    fun post(status: Int, message: String?) { listener?.invoke(status, message) }
}

/** Android's installer reports here: first for the user's confirmation (its screen is opened), then success or failure. Not exported. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
            val opened = confirm != null && runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
            if (!opened) UpdateEvents.post(PackageInstaller.STATUS_FAILURE, "Android's installer did not open.")
            return
        }
        UpdateEvents.post(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }

    companion object { const val ACTION = "dev.lodestone.companion.UPDATE_INSTALL_STATUS" }
}
