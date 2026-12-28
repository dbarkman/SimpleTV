package com.redmesastudios.simpletv

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context

// Makes SimpleTV the stick's device owner, Android's own manager role, which Teenager Mode
// needs to lock apps, installs and settings. Set once over adb, on a stick with no accounts:
//   adb shell dpm set-device-owner com.redmesastudios.simpletv/.TvManager
class TvManager : DeviceAdminReceiver() {
    companion object {
        fun component(context: Context) = ComponentName(context, TvManager::class.java)

        fun isOwner(context: Context): Boolean =
            context.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(context.packageName) == true
    }
}
