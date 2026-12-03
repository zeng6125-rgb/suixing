package com.suixing.agent.capability

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

object ShizukuManager {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val REQUEST_CODE = 4210

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun isBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isGranted(): Boolean = runCatching {
        isBinderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Returns false when Shizuku is not running (or already granted), so the caller
     * can tell the user why pressing the button appeared to do nothing.
     */
    fun requestPermission(): Boolean = runCatching {
        if (!isBinderAlive()) return@runCatching false
        if (isGranted()) return@runCatching true
        Shizuku.requestPermission(REQUEST_CODE)
        true
    }.getOrDefault(false)

    fun addPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
        try { Shizuku.addRequestPermissionResultListener(listener) } catch (_: Throwable) {}
    }

    fun addBinderAliveListener(listener: Shizuku.OnBinderReceivedListener) {
        try { Shizuku.addBinderReceivedListenerSticky(listener) } catch (_: Throwable) {}
    }

    fun addBinderDeadListener(listener: Shizuku.OnBinderDeadListener) {
        try { Shizuku.addBinderDeadListener(listener) } catch (_: Throwable) {}
    }
}
