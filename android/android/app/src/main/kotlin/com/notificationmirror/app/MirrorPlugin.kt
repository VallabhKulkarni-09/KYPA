package com.notificationmirror.app

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.notificationmirror.app.core.JcaRandom
import com.notificationmirror.app.core.Licences
import com.notificationmirror.app.core.PassphraseGenerator
import com.notificationmirror.app.core.SecretCheck
import com.notificationmirror.app.core.SecretPolicy
import com.notificationmirror.app.core.SessionConfig
import com.notificationmirror.app.core.SessionState
import com.notificationmirror.app.core.StatusSnapshot
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/** The only bridge between Dart and native code: `nm/control` and `nm/status`. */
class MirrorPlugin(private val activity: Activity) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "nm-plugin").apply { isDaemon = true } }
    private val filters = FilterStore.get(activity)
    private val generator by lazy { PassphraseGenerator(PassphraseGenerator.BUNDLED_WORDS, JcaRandom()) }
    private var sink: EventChannel.EventSink? = null
    private var pendingPermission: MethodChannel.Result? = null

    private val statusListener: (StatusSnapshot) -> Unit = { s -> main.post { sink?.success(s.toMap()) } }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "getPermissions" -> result.success(permissions())
                "openListenerSettings" -> result.success(SettingsIntents.openListenerSettings(activity))
                "openAppDetails" -> result.success(SettingsIntents.openAppDetails(activity))
                "requestPostNotifications" -> requestPostNotifications(result)
                "validateSecret" -> {
                    val secret = call.argument<String>("secret") ?: ""
                    result.success(SecretPolicy.validate(secret.toCharArray()).toResult())
                }
                "generatePassphrase" -> result.success(generator.generate())
                "start" -> start(call, result)
                "cancel" -> {
                    SessionRegistry.existingController()?.cancel()
                    result.success(null)
                }
                "stop" -> {
                    val c = SessionRegistry.existingController()
                    if (c != null && c.status.state != SessionState.Idle && c.status.state != SessionState.Ended) {
                        // Through the service, so the DELETE and the service stop happen together.
                        activity.startService(Intent(activity, SessionService::class.java).setAction(SessionService.ACTION_STOP))
                    }
                    result.success(null)
                }
                "listApps" -> io.execute { listApps().let { apps -> main.post { result.success(apps) } } }
                "setAllowed" -> {
                    val pkg = call.argument<String>("pkg")
                    val allowed = call.argument<Boolean>("allowed")
                    if (pkg.isNullOrEmpty() || allowed == null) {
                        result.error("invalid_argument", "pkg and allowed are required", null)
                    } else {
                        io.execute {
                            val ok = filters.setAllowed(pkg, allowed)
                            main.post { if (ok) result.success(null) else result.error("persist_failed", "The change was not saved", null) }
                        }
                    }
                }
                "getStatus" -> result.success(SessionRegistry.status.toMap())
                "getLicences" -> result.success(Licences.text)
                else -> result.notImplemented()
            }
        } catch (t: Exception) {
            SafeLog.error("method ${call.method}", t)
            result.error("internal_error", t.javaClass.simpleName, null)
        }
    }

    /** Rejections in this order, before any service start, derivation or POST (Req 3.7, 3.8, 1.11). */
    private fun start(call: MethodCall, result: MethodChannel.Result) {
        val state = SessionRegistry.status.state
        if (SessionRegistry.hasPendingStart() || (state != SessionState.Idle && state != SessionState.Ended)) {
            return result.error("already_running", "A session is already running", null)
        }
        val ttl = call.argument<Any>("ttlSeconds")
        if (ttl !is Int || ttl !in SessionConfig().allowedTtls) {
            return result.error("invalid_ttl", "ttlSeconds must be 3600, 28800 or 86400", null)
        }
        val secretText = call.argument<Any>("secret") as? String
        val secret = (secretText ?: "").toCharArray()
        if (SecretPolicy.validate(secret) != SecretCheck.Ok) {
            secret.fill('\u0000')
            return result.error("invalid_secret", "The secret does not meet the policy", null)
        }
        if (!listenerGranted()) {
            secret.fill('\u0000')
            return result.error("listener_not_granted", "Notification access is not granted", null)
        }
        // In-memory handoff; the Intent carries the action only (Req 16.7, 2.13).
        if (!SessionRegistry.putPendingStart(secret, ttl)) {
            return result.error("already_running", "A session is already running", null)
        }
        try {
            activity.startForegroundService(SessionService.startIntent(activity))
        } catch (t: RuntimeException) {
            SessionRegistry.takePendingStart()?.secret?.fill('\u0000')
            SafeLog.error("startForegroundService", t)
            return result.error("internal_error", t.javaClass.simpleName, null)
        }
        result.success(null)
    }

    private fun SecretCheck.toResult(): Map<String, Any?> = mapOf("ok" to (this == SecretCheck.Ok), "reason" to wire)

    private fun permissions(): Map<String, Any> =
        mapOf(
            "listenerGranted" to listenerGranted(),
            "postNotificationsGranted" to postNotificationsGranted(),
            "sdkInt" to Build.VERSION.SDK_INT,
        )

    private fun listenerGranted(): Boolean {
        val component = ComponentName(activity, MirrorListenerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return activity.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
        }
        val enabled = Settings.Secure.getString(activity.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == component }
    }

    private fun postNotificationsGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        }

    private fun requestPostNotifications(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || postNotificationsGranted()) {
            return result.success(postNotificationsGranted())
        }
        pendingPermission?.success(false)
        pendingPermission = result
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS)
    }

    /** Called by [MainActivity.onRequestPermissionsResult]. */
    fun onPermissionResult(requestCode: Int) {
        if (requestCode != REQUEST_POST_NOTIFICATIONS) return
        pendingPermission?.success(postNotificationsGranted())
        pendingPermission = null
    }

    /** Launcher apps only, one row per package (Req 6.1). */
    private fun listApps(): List<Map<String, Any>> {
        val pm = activity.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val allowed = filters.snapshot().allowed
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
            .map { (pkg, label) -> mapOf("pkg" to pkg, "label" to label, "allowed" to (pkg in allowed)) }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        sink = events
        SessionRegistry.addStatusListener(statusListener)
        events.success(SessionRegistry.status.toMap()) // current snapshot at once (Req 5.7)
    }

    override fun onCancel(arguments: Any?) {
        SessionRegistry.removeStatusListener(statusListener)
        sink = null
    }

    fun dispose() {
        onCancel(null)
        io.shutdown()
    }

    companion object {
        const val REQUEST_POST_NOTIFICATIONS = 4101

        fun register(engine: FlutterEngine, activity: Activity): MirrorPlugin {
            val plugin = MirrorPlugin(activity)
            val messenger = engine.dartExecutor.binaryMessenger
            MethodChannel(messenger, "nm/control").setMethodCallHandler(plugin)
            EventChannel(messenger, "nm/status").setStreamHandler(plugin)
            return plugin
        }
    }
}
