package com.helmet.guard.core.ble

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import java.util.regex.Pattern

/** Uses Android's system-owned chooser; the app never receives unrelated scan results. */
class CompanionPairing(private val context: Context) {
    @SuppressLint("MissingPermission")
    fun request(launchChooser: (IntentSender) -> Unit, onFailure: (String) -> Unit) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
            ?: return onFailure("系统不支持配套设备关联")
        // Filter by stable "Hel*" prefix so both HelmetGuard-S3 and custom Hel* prototypes match.
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile("${HelmetProtocol.SYSTEM_NAME_PREFIX}.*", Pattern.CASE_INSENSITIVE))
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        val callback = object : CompanionDeviceManager.Callback() {
            @Deprecated("Used on Android 8-12")
            override fun onDeviceFound(chooserLauncher: IntentSender) = launchChooser(chooserLauncher)

            override fun onFailure(error: CharSequence?) = onFailure(error?.toString() ?: "关联失败")

            override fun onAssociationPending(intentSender: IntentSender) = launchChooser(intentSender)

            override fun onAssociationCreated(associationInfo: AssociationInfo) = Unit
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.associate(request, context.mainExecutor, callback)
            } else {
                manager.associate(request, callback, null)
            }
        }.onFailure { error ->
            onFailure(error.message ?: "当前系统拒绝配套设备关联，请直接扫描连接")
        }
    }

    fun associations(): List<String> {
        val manager = context.getSystemService(CompanionDeviceManager::class.java) ?: return emptyList()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.myAssociations.mapNotNull { it.deviceMacAddress?.toString() }
            } else {
                @Suppress("DEPRECATION") manager.associations
            }
        }.getOrDefault(emptyList())
    }
}
