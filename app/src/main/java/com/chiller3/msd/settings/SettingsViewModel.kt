/*
 * SPDX-FileCopyrightText: 2024-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.msd.settings

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.WorkerThread
import androidx.core.net.toFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chiller3.msd.Preferences
import com.chiller3.msd.daemon.Client
import com.chiller3.msd.daemon.ClientException
import com.chiller3.msd.extension.toSingleLineString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

sealed interface Alert {
    data class QueryStateFailure(val error: String) : Alert

    data class ApplyStateFailure(val error: String) : Alert

    data object NotLocalFile : Alert

    data class CreateImageFailure(val error: String) : Alert

    data class ResizeImageFailure(val error: String) : Alert

    data object BrowserNotFound : Alert

    data object DocumentsUINotFound : Alert
}

private val Throwable.alertMessage: String
    get() = if (this is ClientException) {
        message!!
    } else {
        toSingleLineString()
    }

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val TAG = SettingsViewModel::class.java.simpleName

        private fun sortDevices(devices: MutableList<UiDeviceInfo>) {
            devices.sortWith { a, b ->
                if (a.localPath != null && b.localPath != null) {
                    a.localPath.compareTo(b.localPath)
                } else {
                    a.uri.compareTo(b.uri)
                }
            }
        }

        @WorkerThread
        private fun getLocalPath(pfd: ParcelFileDescriptor): String =
            Os.readlink("/proc/self/fd/${pfd.fd}")

        // Only local files will ever work. Even if a SAF provider provides a regular file via a
        // FUSE mount with StorageManager.openProxyFileDescriptor(), it won't work because Android's
        // FuseAppLoop implementation disallows reopening files. The kernel has no interface for
        // accepting an already-opened file descriptor.
        // https://cs.android.com/android/platform/superproject/main/+/main:frameworks/base/core/java/com/android/internal/os/FuseAppLoop.java;l=269;drc=5d123b67756dffcfdebdb936ab2de2b29c799321
        private fun rejectAppFuse(path: String) {
            if (path.startsWith("/mnt/appfuse/")) {
                throw IOException("StorageManager proxied fd is not reopenable")
            }
        }

        @WorkerThread
        private fun ensureRegularFile(pfd: ParcelFileDescriptor) {
            val stat = Os.fstat(pfd.fileDescriptor)
            if (stat.st_mode and OsConstants.S_IFMT != OsConstants.S_IFREG) {
                throw IOException("Not a regular file")
            }
        }
    }

    private val context: Context
        get() = getApplication()
    private val prefs = Preferences(context)

    // The switches always reflect the real USB state, so everything that reads or changes the state
    // must be serialized. Otherwise, eg. the refresh when returning from the file picker could
    // overwrite the image that was just picked.
    private val stateLock = Mutex()

    private val _alerts = MutableStateFlow<List<Alert>>(emptyList())
    val alerts = _alerts.asStateFlow()

    private val _canAct = MutableStateFlow(true)
    val canAct = _canAct.asStateFlow()

    private val _devices = MutableStateFlow<List<UiDeviceInfo>>(emptyList())
    val devices = _devices.asStateFlow()

    private val _activeFunctions = MutableStateFlow<Map<String, String>>(emptyMap())
    val activeFunctions = _activeFunctions.asStateFlow()

    @WorkerThread
    private fun openFd(uri: Uri, mode: String): ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, mode)
            ?: throw IOException("File provider recently crashed for $uri")

    private suspend fun <T> withLockedUi(block: suspend () -> T): T {
        return stateLock.withLock {
            _canAct.update { false }

            try {
                block()
            } finally {
                _canAct.update { true }
            }
        }
    }

    /** Reload the devices and the actual USB state without blocking the UI. */
    fun refreshUsbState() {
        viewModelScope.launch {
            stateLock.withLock {
                loadUsbState()
            }
        }
    }

    /** Must be called with [stateLock] held. */
    private suspend fun loadUsbState() {
        var functions = emptyMap<String, String>()
        var activeDevices = emptyList<DeviceInfo>()

        try {
            withContext(Dispatchers.IO) {
                Client().use {
                    functions = it.getFunctions()
                    activeDevices = it.getMassStorage()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query USB state", e)
            addAlert(Alert.QueryStateFailure(e.alertMessage))
        }

        val devices = mutableListOf<UiDeviceInfo>()

        for ((uri, type) in prefs.devices) {
            var path: String? = null
            var size: Long? = null

            try {
                withContext(Dispatchers.IO) {
                    openFd(uri, "r").use {
                        path = getLocalPath(it)
                        size = Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_END)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query details of $uri", e)
                // Ignore this. The backing file likely got deleted. The user will get an error
                // message when they try to use this file.
            }

            // Given how low the kernel/hardware limit is for the number of mass storage devices, a
            // dumb linear search is fast enough.
            val activeDevice = activeDevices.find { it.uri.toFile().toString() == path }
            val deviceType = activeDevice?.type ?: type

            devices.add(UiDeviceInfo(
                uri = uri,
                localPath = path,
                type = deviceType,
                enabled = activeDevice != null,
                size = size,
            ))
        }

        sortDevices(devices)

        _activeFunctions.update { functions }
        _devices.update { devices }
    }

    /**
     * Make USB match the enabled devices in [newDevices]. Must be called with [stateLock] held.
     *
     * @return Whether the USB configuration was changed successfully.
     */
    private suspend fun applyUsbState(newDevices: List<UiDeviceInfo>): Boolean = try {
        withContext(Dispatchers.IO) {
            Client().use {
                it.setMassStorage(context, newDevices.filter(UiDeviceInfo::enabled).map { device ->
                    DeviceInfo(device.uri, device.type)
                })
            }
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "Failed to set mass storage devices", e)
        addAlert(Alert.ApplyStateFailure(e.alertMessage))
        false
    }

    private fun writePrefs() {
        prefs.devices = devices.value.map {
            DeviceInfo(it.uri, it.type)
        }
    }

    /** Add a new device, initially turned off, or change the type of an existing device. */
    fun addDevice(uri: Uri, deviceType: DeviceType) {
        viewModelScope.launch {
            withLockedUi {
                addDeviceLocked(uri, deviceType)
            }
        }
    }

    /** Must be called with [stateLock] held. */
    private suspend fun addDeviceLocked(uri: Uri, deviceType: DeviceType) {
        val newDevices = ArrayList(devices.value)
        val index = newDevices.indexOfFirst { it.uri == uri }

        if (index >= 0) {
            newDevices[index] = newDevices[index].copy(type = deviceType)

            // The computer is already using this device, so reconnect it with the new parameters.
            if (newDevices[index].enabled && !applyUsbState(newDevices)) {
                loadUsbState()
                return
            }
        } else {
            var path: String
            var size: Long

            try {
                withContext(Dispatchers.IO) {
                    openFd(uri, "r").use {
                        rejectAppFuse(getLocalPath(it))
                        ensureRegularFile(it)
                        path = getLocalPath(it)
                        size = Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_END)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check image: $uri", e)
                addAlert(Alert.NotLocalFile)
                return
            }

            // Turning on a device reconnects USB, which would interrupt other devices that are in
            // use. Leave that up to the user.
            newDevices.add(UiDeviceInfo(
                uri = uri,
                localPath = path,
                type = deviceType,
                enabled = false,
                size = size,
            ))

            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        sortDevices(newDevices)

        _devices.update { newDevices }

        // Add to persistent settings as well.
        writePrefs()

        loadUsbState()
    }

    enum class OpenMode {
        CREATE,
        RESIZE,
    }

    fun createDevice(uri: Uri, size: Long, mode: OpenMode) {
        val [modeStr, createAlert] = when (mode) {
            OpenMode.CREATE -> "rwt" to Alert::CreateImageFailure
            // android-10.0.0_r1 is the first Android version that guaranteed that O_TRUNC is only
            // passed when 't' is present for "w" vs "wt" [1]. However, "rw" has never truncated
            // since the very beginning [2].
            //
            // [1] https://android.googlesource.com/platform/frameworks/base/+/63280e06fc64672ab36d14f852b13df2274cc328%5E!/
            // [2] https://android.googlesource.com/platform/frameworks/base/+/9066cfe9886ac131c34d59ed0e2d287b0e3c0087%5E!/
            OpenMode.RESIZE -> "rw" to Alert::ResizeImageFailure
        }

        viewModelScope.launch {
            withLockedUi {
                try {
                    withContext(Dispatchers.IO) {
                        openFd(uri, modeStr).use {
                            Os.ftruncate(it.fileDescriptor, size)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to truncate image: $uri", e)
                    addAlert(createAlert(e.toSingleLineString()))
                    return@withLockedUi
                }

                addDeviceLocked(uri, DeviceType.DISK_RW)
            }
        }
    }

    fun removeDevice(uri: Uri) {
        viewModelScope.launch {
            withLockedUi {
                val [removed, remaining] = devices.value.partition { it.uri == uri }

                // Keep the device in the list if the computer still has access to it.
                if (removed.any { it.enabled } && !applyUsbState(remaining)) {
                    loadUsbState()
                    return@withLockedUi
                }

                // It's not documented, but this can throw an exception when trying to release a
                // previously persisted URI that's associated with an app that's no longer
                // installed.
                try {
                    context.contentResolver.releasePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Error when releasing persisted URI permission for: $uri", e)
                }

                _devices.update { remaining }

                // Remove from persistent settings as well.
                writePrefs()

                loadUsbState()
            }
        }
    }

    /** Connect or disconnect a device immediately. */
    fun toggleDevice(uri: Uri, enabled: Boolean) {
        viewModelScope.launch {
            withLockedUi {
                _devices.update { devices ->
                    devices.map {
                        if (it.uri == uri) {
                            it.copy(enabled = enabled)
                        } else {
                            it
                        }
                    }
                }

                // No persistent settings to modify.

                applyUsbState(devices.value)

                // If the change failed, this flips the switch back to the actual state.
                loadUsbState()
            }
        }
    }

    fun acknowledgeFirstAlert() {
        _alerts.update { it.drop(1) }
    }

    fun addAlert(alert: Alert) {
        // The state is refreshed often. Don't queue up the same error repeatedly.
        _alerts.update { if (alert in it) it else it + alert }
    }
}
