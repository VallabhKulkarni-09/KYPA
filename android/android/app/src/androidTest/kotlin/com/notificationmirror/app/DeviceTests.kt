package com.notificationmirror.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notificationmirror.app.core.SessionState
import nm.crypto.CryptoEngine
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Instrumented tests (Req 20.5, task 13.7 and 13.8). Run on an emulator at API 37 and one at
 * API 26 to 36. The listener test needs the helper app installed first:
 * `./gradlew :helper-test-app:installDebug :app:connectedDebugAndroidTest`.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTests {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext

    private fun shell(cmd: String): String {
        val pfd: ParcelFileDescriptor = instrumentation.uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    /** (a) Shared vectors on Android's crypto providers, including non-ASCII secrets. */
    @Test
    fun cryptoVectorsOnAndroidProviders() {
        val text = instrumentation.context.assets.open("crypto-vectors.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val vectors = JSONObject(text).getJSONArray("vectors")
        assertTrue(vectors.length() > 0)
        var nonAscii = 0
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val name = v.getString("name")
            val secret = v.getString("secret")
            if (secret.any { it.code > 127 }) nonAscii++
            assertEquals("$name NFKC", v.getString("normalizedSecret"), CryptoEngine.normalizeSecret(secret))
            val master = CryptoEngine.deriveMasterKey(secret, b64(v.getString("salt")), v.getInt("iterations"))
            assertEquals("$name master", v.getString("masterKey"), CryptoEngine.base64UrlEncode(master))
            val checkKey = CryptoEngine.deriveCheckKey(master)
            val eventsKey = CryptoEngine.deriveEventsKey(master)
            assertEquals("$name checkKey", v.getString("checkKey"), CryptoEngine.base64UrlEncode(checkKey))
            assertEquals("$name eventsKey", v.getString("eventsKey"), CryptoEngine.base64UrlEncode(eventsKey))
            val check = v.getJSONObject("check")
            val ct = CryptoEngine.aesGcmEncrypt(checkKey, b64(check.getString("nonce")), CryptoEngine.checkAad(), CryptoEngine.CHECK_PLAINTEXT.toByteArray())
            assertEquals("$name check ct", check.getString("ct"), CryptoEngine.base64UrlEncode(ct))
            val events = v.getJSONArray("events")
            for (j in 0 until events.length()) {
                val e = events.getJSONObject(j)
                val seq = e.getLong("seq")
                val nonce = CryptoEngine.buildEventNonce(b64(e.getString("prefix")), seq)
                assertArrayEquals("$name nonce", b64(e.getString("nonce")), nonce)
                val padded = CryptoEngine.padPlaintextJson(e.getString("plaintextJson"))
                assertArrayEquals("$name padding", b64(e.getString("plaintext")), padded)
                val out = CryptoEngine.aesGcmEncrypt(eventsKey, nonce, CryptoEngine.eventAad(e.getString("code"), seq), padded)
                assertEquals("$name event ct", e.getString("ct"), CryptoEngine.base64UrlEncode(out))
            }
        }
        assertTrue("vectors include non-ASCII secrets", nonAscii > 0)
    }

    /** (b) The listener receives a notification posted by the helper app within 10 s. */
    @Test
    fun listenerReceivesHelperNotification() {
        val helper = "com.notificationmirror.helpertest"
        val uid = app.packageManager.getPackageUid(helper, 0)
        val component = ComponentName(app, MirrorListenerService::class.java).flattenToString()
        shell("cmd notification allow_listener $component")
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant $helper android.permission.POST_NOTIFICATIONS")
        val got = AtomicReference<Pair<String, String>?>()
        val latch = CountDownLatch(1)
        SessionRegistry.deliveryObserver = { pkg, key ->
            if (pkg == helper && got.compareAndSet(null, pkg to key)) latch.countDown()
        }
        try {
            // Wait for the listener to bind after access is granted.
            val bindDeadline = System.currentTimeMillis() + 10_000
            while (!SessionRegistry.listenerConnected && System.currentTimeMillis() < bindDeadline) Thread.sleep(100)
            val tag = "nm-it-${System.nanoTime()}"
            shell("am start -n $helper/.PostActivity --es mode single --es tag $tag --ei id 4242")
            assertTrue("no delivery within 10 s", latch.await(10, TimeUnit.SECONDS))
            val (pkg, key) = got.get()!!
            assertEquals(helper, pkg)
            assertEquals("0|$helper|4242|$tag|$uid", key)
        } finally {
            SessionRegistry.deliveryObserver = null
        }
    }

    /**
     * (c) SessionService runs in the foreground with the type chosen for OQ-4, and
     * (13.8) the secret never reaches SharedPreferences, files or logcat.
     */
    @Test
    fun sessionServiceIsSpecialUseForegroundAndKeepsSecretsOut() {
        val marker = "MARKERsecret-Qp7-${System.nanoTime()}-river"
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        shell("logcat -c")
        val c = SessionRegistry.controller(app)
        assertTrue(SessionRegistry.putPendingStart(marker.toCharArray(), 3600))
        val intent = SessionService.startIntent(app)
        assertTrue("start Intent carries no extras", intent.extras == null || intent.extras!!.isEmpty)
        app.startForegroundService(intent)
        val deadline = System.currentTimeMillis() + 5_000
        while (SessionService.runningForegroundType == -1 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        if (Build.VERSION.SDK_INT >= 34) {
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, SessionService.runningForegroundType)
        }
        val declared = app.packageManager.getServiceInfo(ComponentName(app, SessionService::class.java), 0)
        if (Build.VERSION.SDK_INT >= 29) assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, declared.foregroundServiceType)
        // The relay host in test builds does not resolve, so the start ends with CreateFailed.
        c.cancel()
        val endDeadline = System.currentTimeMillis() + 60_000
        while (c.status.state != SessionState.Ended && System.currentTimeMillis() < endDeadline) Thread.sleep(100)
        assertEquals(SessionState.Ended, c.status.state)

        val encodings =
            listOf(marker, CryptoEngine.base64UrlEncode(marker.toByteArray()), marker.toByteArray().joinToString("") { "%02x".format(it) })
        val dataDir = File(app.applicationInfo.dataDir)
        dataDir.walkTopDown().filter { it.isFile && it.length() < 4_000_000 }.forEach { f ->
            val content = f.readBytes().toString(Charsets.ISO_8859_1)
            for (e in encodings) assertFalse("secret found in ${f.name}", content.contains(e))
        }
        val log = shell("logcat -d")
        for (e in encodings) assertFalse("secret found in logcat", log.contains(e))
        assertNotNull(c.status.endReason)
        assertFalse(c.status.toMap().toString().contains(marker))
    }

    private fun b64(s: String) = CryptoEngine.base64UrlDecode(s)
}
