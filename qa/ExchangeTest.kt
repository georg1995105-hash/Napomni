package pro.veor.d3reminder

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.util.UUID
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import pro.veor.d3reminder.exchange106.CommonAccount as OldAccount
import pro.veor.d3reminder.exchange106.CommonItem as OldItem
import pro.veor.d3reminder.exchange106.CommonStore as OldStore
import pro.veor.d3reminder.exchange106.Dav as OldDav

/** Generated with qa/prepare-exchange.py. Two real clients, one in-memory HTTP boundary. */
class ExchangeTest {
    private val url = "https://exchange.invalid/nap-feed-v1/"

    // Prevent any contact with existing preferences, files or WorkManager jobs.
    private class Sandbox(base: Context) : ContextWrapper(base) {
        private val folder = File(base.filesDir, "exchange-" + UUID.randomUUID())
        private val names = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = folder
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val scoped = folder.name + "-" + name
            names.add(scoped)
            return super.getSharedPreferences(scoped, mode)
        }

        fun discard() {
            names.forEach { baseContext.deleteSharedPreferences(it) }
            folder.deleteRecursively()
        }
    }

    private fun scan(code: String): String {
        val matrix = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 640, 640)
        val pixels = IntArray(matrix.width * matrix.height) { i ->
            if (matrix.get(i % matrix.width, i / matrix.width)) Color.BLACK else Color.WHITE
        }
        val source = RGBLuminanceSource(matrix.width, matrix.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    }

    private class Feed(password: String) {
        private val collection = "/nap-feed-v1/"
        private val resource = Regex("/nap-feed-v1/nap-[0-9a-f]{24}-[0-9a-f-]{36}[.](entry|data)")
        private val auth = Credentials.basic("feed", password, Charsets.UTF_8)
        private val objects = linkedMapOf<String, ByteArray>()
        var puts = 0
        var gets = 0
        var deletes = 0
        var lists = 0

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            check(request.url.isHttps && request.url.host == "exchange.invalid")
            check(request.header("Authorization") == auth)
            check(if (request.method == "PROPFIND") path == collection else resource.matches(path))
            var status = 200
            val bytes = when (request.method) {
                "PROPFIND" -> {
                    check(request.header("Depth") == "1")
                    lists++
                    status = 207
                    // The feed returns only href within each response, with no status element.
                    objects.keys.filterNot { it.endsWith(".data") }.joinToString(
                        separator = "", prefix = "<multistatus xmlns=\"DAV:\">", postfix = "</multistatus>"
                    ) { "<response><href>$it</href></response>" }.toByteArray()
                }
                "PUT" -> {
                    val buffer = Buffer()
                    checkNotNull(request.body).writeTo(buffer)
                    check(objects.put(path, buffer.readByteArray()) == null) { "Duplicate upload" }
                    puts++
                    status = 201
                    byteArrayOf()
                }
                "GET" -> {
                    gets++
                    checkNotNull(objects[path])
                }
                "DELETE" -> {
                    check(path.endsWith(".entry"))
                    val root = path.removeSuffix(".entry")
                    objects.remove(path)
                    objects.remove("$root.data")
                    objects["$root.gone"] = byteArrayOf(1)
                    deletes++
                    byteArrayOf()
                }
                else -> error("Unexpected DAV request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("OK").body(bytes.toResponseBody()).build()
        }.build()

        fun verifyStored(first: ByteArray, second: ByteArray) {
            assertEquals(4, objects.keys.count { it.endsWith(".entry") })
            val data = objects.filterKeys { it.endsWith(".data") }.values
            assertEquals(2, data.size)
            assertTrue(data.none { it.contentEquals(first) || it.contentEquals(second) })
        }
    }

    @Test fun configured106And109ExchangeAfterQrScan() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val c = Sandbox(app)
        try {
            val password = OldAccount.randomKey()
            val secret = OldAccount.randomKey()
            OldAccount.save(c, url, "feed", password, secret)
            CommonAccount.save(c, url, "feed", password, secret)
            val old = OldStore(c)
            val current = CommonStore(c)
            old.text("Из версии 1.0.6")
            current.text("Из версии 1.0.9")
            val oldText = old.rows().single()
            val newText = current.rows().single()
            val first = ByteArray(150_007) { (it % 251).toByte() }
            val second = ByteArray(131_111) { (it % 239 + 1).toByte() }
            val fromOld = OldItem(UUID.randomUUID().toString(), 10L, "106", "", "old.bin",
                "application/octet-stream", first.size.toLong())
            val fromNew = CommonItem(UUID.randomUUID().toString(), 20L, "109", "", "new.bin",
                "application/octet-stream", second.size.toLong())
            old.atomic(old.file(fromOld)) { it.write(first) }
            old.write(fromOld)
            current.atomic(current.file(fromNew)) { it.write(second) }
            current.write(fromNew)

            val feed = Feed(password)
            fun oldDav() = OldDav(OldAccount.read(c), feed.client)
            fun newDav() = Dav(CommonAccount.read(c), feed.client)
            fun oldSync() = oldDav().sync(c, OldStore(c)) { false }
            fun newSync() = newDav().sync(c, CommonStore(c)) { false }
            val previous = c.getSharedPreferences("common-dav-v1", Context.MODE_PRIVATE)
            val saved = checkNotNull(previous.getString("config", null))
            val legacyPrefs = c.getSharedPreferences("test-exchange-106-dav", Context.MODE_PRIVATE)
            val oldSaved = checkNotNull(legacyPrefs.getString("config", null))
            check(saved != oldSaved)
            val oldCode = OldAccount.deviceCode(c)
            val scanned = scan(oldCode)
            check(scanned == oldCode && OldAccount.active(c) && CommonAccount.active(c))
            check(!CommonAccount.sameFeed(c, scan(oldCode.substringBeforeLast('|') + "|" + OldAccount.randomKey())))
            check(CommonAccount.sameFeed(c, scanned))
            check(previous.getString("config", null) == saved && !previous.contains("pending"))
            assertEquals(setOf(oldText, fromOld), old.rows().toSet())
            assertEquals(setOf(newText, fromNew), current.rows().toSet())

            oldSync()
            assertEquals(3, feed.puts)
            newSync()
            assertEquals(6, feed.puts)
            oldSync()
            val incomingOld = current.rows().single { it.id == fromOld.id }
            val incomingNew = old.rows().single { it.id == fromNew.id }
            assertFalse(current.local(incomingOld))
            assertFalse(old.file(incomingNew).exists())
            newDav().fetch(incomingOld, current)
            oldDav().fetch(incomingNew, old)

            fun verifyBoth() {
                val expected = listOf(newText, fromNew, CommonItem.parse(fromOld.id, fromOld.bytes()),
                    CommonItem.parse(oldText.id, oldText.bytes())).associateBy { it.id }
                val a = OldStore(c).rows()
                val b = CommonStore(c).rows()
                assertEquals(4, a.size)
                assertEquals(4, b.size)
                assertEquals(expected, a.associate { it.id to CommonItem.parse(it.id, it.bytes()) })
                assertEquals(expected, b.associateBy { it.id })
                assertArrayEquals(first, old.file(fromOld).readBytes())
                assertArrayEquals(first, current.file(incomingOld).readBytes())
                assertArrayEquals(second, current.file(fromNew).readBytes())
                assertArrayEquals(second, old.file(incomingNew).readBytes())
                feed.verifyStored(first, second)
            }
            verifyBoth()
            val reads = feed.gets
            val lists = feed.lists
            repeat(2) {
                check(CommonAccount.sameFeed(c, scan(OldAccount.deviceCode(c))))
                newSync()
                oldSync()
                verifyBoth()
            }
            assertEquals(lists + 4, feed.lists)
            assertEquals(reads, feed.gets)
            assertEquals(6, feed.puts)
            assertEquals(0, feed.deletes)

            // Delete only an extra synthetic record. Preserve the exchanged files on both sides.
            old.text("Временная запись")
            val temporary = old.rows().single { it.text == "Временная запись" }
            oldSync()
            newSync()
            current.removeEverywhere(current.rows().single { it.id == temporary.id }, true)
            newSync()
            oldSync()
            newSync()
            oldSync()
            assertTrue(old.removed(temporary.id) && current.removed(temporary.id))
            assertTrue(current.pending().isEmpty() && old.pending().isEmpty())
            assertEquals(1, feed.deletes)
            assertEquals(7, feed.puts)
            verifyBoth()
            check(previous.getString("config", null) == saved && OldAccount.deviceCode(c) == oldCode)
            check(legacyPrefs.getString("config", null) == oldSaved)
            android.util.Log.i("ExchangeTest", "PASS 1.0.6/1.0.9 QR, texts=2 files=2 repeats=2 deletes=1")
        } finally {
            c.discard()
        }
    }
}
