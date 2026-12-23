/*
 * Copyright (C) 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.systemui.applocker

import android.app.AxSandboxManager
import android.app.AxSandboxManager.AppLockState
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import com.android.internal.app.IAppLockStateListener
import com.android.internal.app.IAppSessionListener
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.shade.QuickSettingsControllerImpl
import com.android.systemui.shade.ShadeController
import com.android.systemui.statusbar.policy.KeyguardStateController
import dagger.Lazy
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import javax.inject.Inject

/**
 * Caches app lock state for notification rows and QS tiles. The cache is refreshed off the main
 * thread whenever the lock, session or keyguard state changes, so view code only makes a binder
 * call the first time it sees a package.
 */
@SysUISingleton
class AppLockerHelper @Inject constructor(
    private val qsController: Lazy<QuickSettingsControllerImpl>,
    private val shadeController: Lazy<ShadeController>,
    private val keyguardStateController: KeyguardStateController,
    private val sandboxManager: AxSandboxManager?,
    @Main private val mainExecutor: Executor,
    @Background private val bgExecutor: Executor,
) : CoreStartable {

    companion object {
        private const val TAG = "AppLockerHelper"
        // How long after tapping a locked notification an unlock still counts as notification only.
        private const val PENDING_EXPIRY_MS = 120_000L
        private fun sessionKey(userId: Int, packageName: String): String = "$userId:$packageName"
    }

    @Volatile private var listenersRegistered = false
    private val stateCache = ConcurrentHashMap<String, AppLockState>()
    // Locked packages per user, so packages without a lock never need a binder call.
    private val lockedPackages = ConcurrentHashMap<Int, Set<String>>()
    // Locked packages that also lock their notifications, per user.
    private val notificationLockedPackages = ConcurrentHashMap<Int, Set<String>>()
    private val refreshListeners = CopyOnWriteArrayList<Runnable>()
    private val notifUnlocks = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val pendingNotifOnly = ConcurrentHashMap<String, Long>()

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            if (keyguardStateController.isShowing) {
                notifUnlocks.clear()
                pendingNotifOnly.clear()
            }
            // The server reports every locked app as locked while the keyguard is up, so both
            // transitions change the answer.
            bgExecutor.execute {
                refreshCachedStates { true }
                mainExecutor.execute { refreshState() }
            }
        }
    }

    private val lockStateListener = object : IAppLockStateListener.Stub() {
        override fun onAppLockStateChanged(packageName: String, locked: Boolean) {
            if (packageName.isBlank()) return
            val suffix = ":$packageName"
            if (!locked) {
                notifUnlocks.removeAll { it.endsWith(suffix) }
                pendingNotifOnly.keys.removeAll { it.endsWith(suffix) }
            }
            // The callback carries no user, so refresh every user this package is cached for.
            lockedPackages.keys.forEach { loadLockedPackages(it) }
            refreshCachedStates { it.endsWith(suffix) }
            mainExecutor.execute {
                qsController.get().onAppLockerUpdated(packageName)
                refreshState()
            }
        }
    }

    private val sessionListener = object : IAppSessionListener.Stub() {
        override fun onAppUnlocked(packageName: String, userId: Int) {
            if (packageName.isBlank()) return
            val key = sessionKey(userId, packageName)
            val pendingTs = pendingNotifOnly.remove(key)
            val now = SystemClock.elapsedRealtime()
            val notifOnly = pendingTs != null && now - pendingTs < PENDING_EXPIRY_MS
            if (notifOnly) notifUnlocks.add(key)
            stateCache[key] = fetchState(packageName, userId)
            mainExecutor.execute {
                if (notifOnly) {
                    shadeController.get().animateExpandShade()
                }
                qsController.get().onAppLockerUpdated(packageName)
                refreshState()
            }
        }

        override fun onAppLocked(packageName: String, userId: Int) {
            if (packageName.isBlank()) return
            val key = sessionKey(userId, packageName)
            pendingNotifOnly.remove(key)
            stateCache[key] = fetchState(packageName, userId)
            mainExecutor.execute {
                qsController.get().onAppLockerUpdated(packageName)
                refreshState()
            }
        }
    }

    fun addRefreshListener(listener: Runnable) {
        refreshListeners.addIfAbsent(listener)
    }

    fun removeRefreshListener(listener: Runnable) {
        refreshListeners.remove(listener)
    }

    private fun refreshState() {
        refreshListeners.forEach { it.run() }
    }

    /** Re-fetches cached states whose key matches; runs on a binder or background thread. */
    private fun refreshCachedStates(predicate: (String) -> Boolean) {
        for (key in stateCache.keys.filter(predicate)) {
            val colon = key.indexOf(':')
            val userId = key.substring(0, colon).toIntOrNull() ?: continue
            stateCache[key] = fetchState(key.substring(colon + 1), userId)
        }
    }

    private fun registerListeners() {
        if (listenersRegistered) return
        val manager = sandboxManager ?: return
        try {
            manager.registerAppLockStateListener(lockStateListener)
            manager.registerAppSessionListener(sessionListener)
            listenersRegistered = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to register listeners", e)
        }
    }

    override fun start() {
        keyguardStateController.addCallback(keyguardCallback)
        registerListeners()
        bgExecutor.execute { loadLockedPackages(UserHandle.USER_SYSTEM) }
    }

    private fun loadLockedPackages(userId: Int) {
        val manager = sandboxManager ?: return
        try {
            lockedPackages[userId] = manager.getLockedPackages(userId).toSet()
            notificationLockedPackages[userId] =
                manager.getNotificationLockedPackages(userId).toSet()
        } catch (e: RuntimeException) {
            Log.w(TAG, "getLockedPackages failed", e)
        }
    }

    fun getState(packageName: String): AppLockState = getState(packageName, UserHandle.USER_SYSTEM)

    fun getState(packageName: String, userId: Int): AppLockState {
        if (packageName.isBlank()) return AppLockState.NONE
        val locked = lockedPackages[userId]
        if (locked == null) {
            bgExecutor.execute { loadLockedPackages(userId) }
        } else if (packageName !in locked) {
            return AppLockState.NONE
        }
        return stateCache.getOrPut(sessionKey(userId, packageName)) {
            fetchState(packageName, userId)
        }
    }

    private fun fetchState(packageName: String, userId: Int): AppLockState {
        val manager = sandboxManager ?: return AppLockState.NONE
        return try {
            manager.getAppLockState(packageName, userId)
        } catch (e: RuntimeException) {
            Log.w(TAG, "getState failed", e)
            AppLockState.NONE
        }
    }

    fun hasAppLock(packageName: String, userId: Int = UserHandle.USER_SYSTEM): Boolean =
        getState(packageName, userId).hasAppLock()

    fun needsAuth(packageName: String, userId: Int): Boolean {
        if (packageName.isBlank()) return false
        if (notifUnlocks.contains(sessionKey(userId, packageName))) return false
        return getState(packageName, userId).needsAuth()
    }

    /** Whether the app's notifications are redacted: it locks them and is locked right now. */
    fun needsNotificationAuth(packageName: String, userId: Int): Boolean {
        if (packageName.isBlank()) return false
        val notificationLocked = notificationLockedPackages[userId]
        if (notificationLocked == null) {
            bgExecutor.execute { loadLockedPackages(userId) }
            return false
        }
        return packageName in notificationLocked && needsAuth(packageName, userId)
    }

    fun promptUnlock(packageName: String, userId: Int) {
        val manager = sandboxManager ?: return
        val key = sessionKey(userId, packageName)
        pendingNotifOnly[key] = SystemClock.elapsedRealtime()
        shadeController.get().collapseShade()
        try {
            manager.promptUnlock(packageName, userId)
        } catch (e: RuntimeException) {
            pendingNotifOnly.remove(key)
            Log.e(TAG, "Failed to prompt unlock", e)
        }
    }
}
