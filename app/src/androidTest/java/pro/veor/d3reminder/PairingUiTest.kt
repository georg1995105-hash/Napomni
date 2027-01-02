package pro.veor.d3reminder

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CaptureActivity
import org.junit.Test
import java.util.UUID

/** Disposable, offline debug AVD with CAMERA granted and an emulated rear camera. */
class PairingUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val scan = "Сканировать QR"
    private val show = "Показать QR"

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
            SystemClock.sleep(100)
        }
    }

    private fun find(view: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (view == null) return null
        if (view.isVisibleToUser && (view.text?.toString() == label ||
                view.contentDescription?.toString() == label)) return view
        for (i in 0 until view.childCount) find(view.getChild(i), label)?.let { return it }
        return null
    }

    private fun visible(label: String) = find(ui.rootInActiveWindow, label) != null

    private fun tap(label: String) = await(label) {
        var node = find(ui.rootInActiveWindow, label)
        while (node != null && !node.isClickable) node = node.parent
        node != null && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun preview(view: View): Boolean =
        (view is BarcodeView && view.isShown && view.isPreviewActive) ||
            (view is ViewGroup && (0 until view.childCount).any { preview(view.getChildAt(it)) })

    private fun onMain(condition: () -> Boolean): Boolean {
        var result = false
        instrumentation.runOnMainSync { result = condition() }
        return result
    }

    @androidx.annotation.RequiresApi(29)
    private fun scannerRoundTrip(configured: Boolean) {
        tap("Лента")
        tap(if (configured) "Мои устройства" else "Подключить устройства")
        await("pairing actions") { visible(scan) && visible("Закрыть") }
        check(visible(show) == configured)
        tap(scan)
        await("live camera preview") {
            onMain {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<CaptureActivity>().any { it.hasWindowFocus() && preview(it.window.decorView) }
            }
        }
        check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        await("pairing dialog after scanner cancellation") { visible(scan) && visible("Закрыть") }
        check(visible(show) == configured)
        if (configured) {
            tap(show)
            await("protected pairing QR") {
                visible("QR для второго устройства") && onMain {
                    val root = WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() }
                    val attributes = root?.layoutParams as? WindowManager.LayoutParams
                    attributes != null && attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                }
            }
        }
        tap("Закрыть")
        await("return to feed") { visible("Прикрепить файл") && !visible("Закрыть") }
        tap("Напоминания")
        await("return to reminders") { visible("Настройки уведомлений") }
    }

    @Test fun scannerAvailableBeforeAndAfterSetup() {
        if (Build.VERSION.SDK_INT < 29) error("Use a current disposable emulator")
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(listOf("ro.kernel.qemu", "ro.boot.qemu").any { prop ->
            val fd = ui.executeShellCommand("getprop $prop")
            ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText().trim() == "1" }
        })
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        check(network.activeNetwork == null) { "Disconnect the disposable emulator first" }
        val account = context.getSharedPreferences("common-dav-v1", Context.MODE_PRIVATE)
        val store = CommonStore(context)
        check(account.all.isEmpty() && store.rows().isEmpty() && store.pending().isEmpty())
        val fixture = CommonItem(UUID.randomUUID().toString(), System.currentTimeMillis(),
            "QA", "Pairing fixture", "", "text/plain", 0L)
        store.write(fixture)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                scannerRoundTrip(configured = false)
                check(!CommonAccount.active(context) && !account.contains("pending"))
                check(network.activeNetwork == null)
                CommonAccount.save(context, "https://127.0.0.1:1/nap-feed-v1/", "feed",
                    CommonAccount.randomKey(), CommonAccount.randomKey())
                val original = CommonAccount.deviceCode(context)
                val encryptedConfig = checkNotNull(account.getString("config", null))
                check(CommonAccount.sameFeed(context, original))
                check(!CommonAccount.sameFeed(context, original.substringBeforeLast('|') + "|" + CommonAccount.randomKey()))
                check(!CommonAccount.sameFeed(context, "NAP2|bad"))
                check(!CommonAccount.sameFeed(context, "NAP1|https://127.0.0.1:1/nap-feed-v1/|fixture"))
                check(account.getString("config", null) == encryptedConfig)
                scannerRoundTrip(configured = true)
                check(network.activeNetwork == null)
                check(CommonAccount.deviceCode(context) == original)
                check(account.getString("config", null) == encryptedConfig && !account.contains("pending"))
                check(CommonStore(context).rows() == listOf(fixture))
            }
        } finally {
            CommonAccount.clear(context)
            store.hide(fixture)
        }
    }
}
