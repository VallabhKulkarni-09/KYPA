package com.notificationmirror.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.notificationmirror.app.core.openFirst

/** Opens Android settings screens with fallbacks (Req 1.3 to 1.6). */
object SettingsIntents {
    /** Listener settings, then the app details page, then system settings. False if none opened. */
    fun openListenerSettings(context: Context): Boolean =
        openFirst(
            listOf(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                appDetails(context),
                Intent(Settings.ACTION_SETTINGS),
            ),
        ) { tryStart(context, it) }

    /** App info page, where "Allow restricted settings" lives on Android 13+ (Req 1.7). */
    fun openAppDetails(context: Context): Boolean =
        openFirst(listOf(appDetails(context), Intent(Settings.ACTION_SETTINGS))) { tryStart(context, it) }

    private fun appDetails(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    private fun tryStart(context: Context, intent: Intent): Boolean =
        try {
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
}
