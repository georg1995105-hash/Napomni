package pro.veor.d3reminder

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupTest {
    private val password = UUID.randomUUID().toString().toCharArray()
    private val contexts = mutableListOf<Sandbox>()
    private val url = "https://127.0.0.1:1/nap-feed-v1/"

    // Separate files, databases and preferences even under the same test UID.
    // No HTTP requests, account cleanup calls or WorkManager schedules.
    private class Sandbox(target: Context) : ContextWrapper(target) {
        private val folder = Files.createTempDirectory(target.cacheDir.toPath(), "napomni-transfer-").toFile()
        private val keys = mutableSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File {
            require(name == "deadlines.db")
            return File(folder, name)
        }
        override fun getFilesDir(): File = File(folder, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(folder, "private").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            require(name == BackupArchive.ACCOUNT || name == BackupArchive.FLAGS)
            val key = folder.name + "-" + name
            keys.add(key)
            return baseContext.getSharedPreferences(key, mode)
        }
        fun dispose() {
            for (key in keys) {
                check(baseContext.getSharedPreferences(key, Context.MODE_PRIVATE).edit().clear().commit())
                baseContext.deleteSharedPreferences(key)
            }
            SQLiteDatabase.deleteDatabase(getDatabasePath("deadlines.db"))
            check(folder.deleteRecursively())
        }
    }

    private fun fresh(): Context = Sandbox(InstrumentationRegistry.getInstrumentation().targetContext)
        .also { contexts.add(it) }

    @After fun cleanup() {
        password.fill(0.toChar())
        contexts.forEach { it.dispose() }
    }

    private fun entries(c: Context) = Store(c).use { it.list() }
    private fun account(c: Context) = c.getSharedPreferences(BackupArchive.ACCOUNT, Context.MODE_PRIVATE)
    private fun item(name: String = "", size: Long = 0) = CommonItem(
        UUID.randomUUID().toString(), System.currentTimeMillis(), "QA",
        if (name.isEmpty()) "Локальный текст" else "", name, if (name.isEmpty()) "text/plain" else "application/octet-stream", size
    )

    @Test fun portableMergeAndIntegrity() {
        val src = fresh()
        val future = LocalDate.now().plusDays(40)
        Store(src).use { db ->
            val past = db.save("old", null, null, "История", future, 5, 23).id!!
            db.writableDatabase.execSQL("UPDATE entry SET day=?,outcome=?,rev=5,generation=3 WHERE id=?",
                arrayOf<Any>(LocalDate.now().minusDays(80).toEpochDay(), Outcome.MISSED.ordinal, past))
            db.save("sent", null, null, "Срок", future, 0, 1439)
            db.mark(db.list().last(), Outcome.POSTED)
            db.save("another", null, null, "Срок", future, 0, 1439)
        }
        val original = entries(src).map { it.copy(id = 0) }
        assertEquals(listOf(Outcome.MISSED, Outcome.POSTED, Outcome.PENDING), original.map { it.outcome })
        val payload = ByteArray(170_123) { (it * 17).toByte() }
        val file = item("дамп.bin", payload.size.toLong())
        val remote = item("в облаке.bin", 16)
        val text = item()
        val gone = item()
        CommonStore(src).apply {
            atomic(this.file(file)) { it.write(payload) }
            listOf(file, remote, text, gone).forEach { write(it) }
            mark("fav" + file.id)
            mark("received" + remote.id)
            removeEverywhere(gone, true)
            assertEquals(listOf(gone.id), pending())
        }
        CommonAccount.save(src, url, "feed", CommonAccount.randomKey(), CommonAccount.randomKey())
        val sourceCode = CommonAccount.deviceCode(src)
        val bytes = ByteArrayOutputStream().also { Backup.export(src, it, password) }.toByteArray()
        assertTrue(bytes.size > payload.size)
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(url))
        val dst = fresh()
        val peer = CommonStore(dst)

        fun refused(input: InputStream, key: CharArray) {
            val error = runCatching { Backup.restore(dst, input, key) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(entries(dst).isEmpty() && peer.rows().isEmpty())
            assertFalse(CommonAccount.active(dst) || peer.file(file).exists())
            assertTrue(dst.noBackupFilesDir.list().orEmpty().isEmpty())
        }
        refused(bytes.inputStream(), UUID.randomUUID().toString().toCharArray())
        refused(bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }.inputStream(), password)
        refused(bytes.copyOf(bytes.size - 1).inputStream(), password)
        refused(object : ByteArrayInputStream(bytes) {
            override fun close() { super.close(); throw IOException("Synthetic close failure") }
        }, password)

        Backup.restore(dst, bytes.inputStream(), password)
        assertEquals(original, entries(dst).map { it.copy(id = 0) })
        assertEquals(setOf(file, remote, text), peer.rows().toSet())
        assertArrayEquals(payload, peer.file(file).readBytes())
        assertTrue(peer.local(file) && !peer.local(remote))
        assertTrue(peer.flag("fav" + file.id) && peer.flag("received" + text.id))
        assertTrue(peer.flag("hide" + gone.id) && peer.pending().isEmpty())
        assertTrue(CommonAccount.deviceCode(dst) == sourceCode)
        assertFalse(account(dst).getString("config", null) == account(src).getString("config", null))
        assertFalse(account(dst).contains("pending") || account(dst).contains("requestedWork"))

        peer.mark("fav" + file.id, false)
        val local = item()
        peer.write(local)
        peer.removeEverywhere(text, true)
        Store(dst).use { it.save("local", null, null, "Оставить", future.plusDays(2), 3) }
        val before = entries(dst)
        val sealed = account(dst).getString("config", null)
        Backup.restore(dst, bytes.inputStream(), password)
        assertEquals(before, entries(dst))
        assertEquals(setOf(file, remote, local), peer.rows().toSet())
        assertEquals(listOf(text.id), peer.pending())
        assertFalse(peer.flag("fav" + file.id))
        assertTrue(sealed == account(dst).getString("config", null))

        val other = fresh()
        Store(other).use {
            it.save("preexisting", null, null, "Своё", future, 2, 0)
            it.save("matching", null, null, "Срок", future, 0, 1439)
        }
        val prior = entries(other)
        val own = CommonStore(other)
        own.write(local)
        CommonAccount.save(other, url, "feed", CommonAccount.randomKey(), CommonAccount.randomKey())
        val unchanged = account(other).all
        val summary = Backup.restore(other, bytes.inputStream(), password)
        assertTrue(summary.contains("другая лента"))
        assertTrue(entries(other).size == 4 && entries(other).containsAll(prior))
        assertEquals(1, entries(other).count { it.outcome == Outcome.POSTED })
        assertEquals(listOf(local), own.rows())
        assertTrue(unchanged == account(other).all && own.pending().isEmpty())
        assertFalse(own.file(file).exists() || own.flag("hide" + gone.id))
    }

    @Test fun recoveryUsesCommittedMarker() {
        val c = fresh()
        val store = CommonStore(c)
        val local = item()
        store.write(local)
        val original = item("original.bin", 1)
        store.atomic(store.file(original)) { it.write(11) }
        store.write(original)
        Store(c).use { it.save("local", null, null, "Старая", LocalDate.now().plusDays(1), 0) }
        val before = entries(c)
        // Simulate an existing file at a proposed destination. Publishing must
        // refuse to replace it, and rollback must leave its bytes untouched.
        val collision = File(c.noBackupFilesDir, "napomni-backup-work").apply { check(mkdir()) }
        File(collision, original.id + ".json").writeBytes(original.bytes())
        File(collision, original.id + ".data").writeBytes(byteArrayOf(99))
        val attempt = BackupJournal.Plan(links = listOf(BackupJournal.Link(original.id, true)),
            flags = emptyMap(), sealedAccount = null, message = "")
        val guard = BackupJournal(c, collision)
        guard.prepare(attempt)
        assertTrue(runCatching { guard.publish(attempt) }.isFailure)
        guard.finish()
        assertArrayEquals(byteArrayOf(11), store.file(original).readBytes())
        val row = item("staged.bin", 1)
        val key = "received" + row.id
        val restored = Entry(8, "Запись", LocalDate.now().minusDays(1), Outcome.POSTED)
        for (committed in listOf(false, true)) {
            val work = File(c.noBackupFilesDir, "napomni-backup-work").apply { check(mkdir()) }
            File(work, row.id + ".json").writeBytes(row.bytes())
            File(work, row.id + ".data").writeBytes(byteArrayOf(42))
            val journal = BackupJournal(c, work)
            val plan = BackupJournal.Plan(
                links = listOf(BackupJournal.Link(row.id, true), BackupJournal.Link(row.id, false)),
                flags = mapOf(key to true),
                sealedAccount = CommonAccount.seal(url, "feed", CommonAccount.randomKey(), CommonAccount.randomKey()),
                message = ""
            )
            journal.prepare(plan)
            val result = runCatching {
                Store(c).use { db ->
                    db.mergeBackup(listOf(restored), plan.token) {
                        journal.publish(plan)
                        if (!committed) throw IOException("Synthetic interruption before SQLite commit")
                    }
                }
            }
            assertEquals(committed, result.isSuccess)
            assertTrue(store.local(row) && store.flag(key) && CommonAccount.active(c))
            // A failed preference write updates RAM before it reports failure.
            // Recovery must keep its journal and confirm the removal on retry.
            if (!committed) {
                val pref = account(c)
                var attempts = 0
                val failing = object : SharedPreferences by pref {
                    override fun edit(): SharedPreferences.Editor {
                        val delegate = pref.edit()
                        return object : SharedPreferences.Editor by delegate {
                            override fun remove(key: String?): SharedPreferences.Editor {
                                delegate.remove(key)
                                return this
                            }
                            override fun commit(): Boolean {
                                check(delegate.commit())
                                return ++attempts > 1
                            }
                        }
                    }
                }
                val interrupted = object : ContextWrapper(c) {
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == BackupArchive.ACCOUNT) failing else c.getSharedPreferences(name, mode)
                }
                assertTrue(runCatching { Backup.recover(interrupted) }.isFailure)
                assertTrue(work.exists() && !CommonAccount.active(c))
                Backup.recover(interrupted)
                assertEquals(2, attempts)
            }
            // Simulate process re-entry without the importer's finally block.
            Backup.recover(c)
            Backup.recover(c)
            assertFalse(work.exists())
            assertEquals(committed, CommonAccount.active(c))
            assertEquals(committed, store.flag(key))
            assertEquals(committed, store.contains(row.id))
            assertEquals(committed, store.file(row).exists())
            assertEquals(before.size + (if (committed) 1 else 0), entries(c).size)
            assertTrue(before.single() in entries(c) && store.contains(local.id))
            assertArrayEquals(byteArrayOf(11), store.file(original).readBytes())
        }
    }
}
