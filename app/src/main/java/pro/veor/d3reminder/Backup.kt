package pro.veor.d3reminder

import android.content.Context
import org.json.JSONObject
import java.io.*

/** Blocking, local operations. Call from an IO dispatcher after explicit consent.
 * Both methods own their stream. The caller owns and clears the password array.
 * No cloud operation, notification permission or work request is replayed here. */
internal object Backup {
    val gate = Any()
    private val operation = Any()
    private var active: File? = null

    private fun work(c: Context) = BackupArchive.safe(File(c.noBackupFilesDir, "napomni-backup-work"), levels = 2)

    // Also called before a worker can observe a feed left by a process death.
    fun recover(c: Context) {
        synchronized(gate) {
            val dir = work(c)
            if (dir != active && dir.exists()) BackupJournal(c, dir).finish()
        }
    }

    private fun passwordValid(password: CharArray) {
        require(password.size in 8..1024 && password.any { !it.isWhitespace() }) {
            "Пароль должен содержать от 8 до 1024 символов."
        }
    }

    fun export(c: Context, out: OutputStream, password: CharArray) {
        synchronized(operation) {
            out.use {
                passwordValid(password)
                recover(c)
                BackupArchive.write(c, it, password)
            }
        }
    }

    fun restore(c: Context, input: InputStream, password: CharArray,
                commit: (() -> Int) -> Int = { it() }): String = synchronized(operation) {
        var job: BackupJournal? = null
        try {
            // Close the provider before changing any visible data. Even a close
            // failure following successful authentication must abort this import.
            val content = input.use {
                passwordValid(password)
                val dir = synchronized(gate) {
                    recover(c)
                    val path = work(c)
                    check(path.mkdir())
                    job = BackupJournal(c, path)
                    active = path
                    path
                }
                BackupArchive.checkSpace(dir, 0)
                try {
                    BackupArchive.read(it, password, dir)
                } catch (e: BackupSpace) {
                    throw e
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (_: Exception) {
                    throw IOException("Неверный пароль или файл резервной копии повреждён.")
                }
            }
            val journal = checkNotNull(job)
            synchronized(gate) {
                try {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    BackupArchive.checkSpace(journal.work, content.entries.size * 1024L)
                    val plan = plan(c, content, journal.work)
                    journal.prepare(plan)
                    val count = commit {
                        Store(c).use { db ->
                            db.mergeBackup(content.entries, plan.token) { journal.publish(plan) }
                        }
                    }
                    "Добавлено напоминаний — $count. ${plan.message}"
                } finally {
                    // Hold the same monitor through rollback, including on an
                    // exception thrown by SQLite while completing the transaction.
                    job = null
                    try { journal.finish() } finally { active = null }
                }
            }
        } finally {
            // Only private, unpublished staging remains after a read failure.
            job?.let { journal ->
                try { journal.finish() } finally { synchronized(gate) { active = null } }
            }
        }
    }

    private fun sameAccount(a: JSONObject, b: JSONObject) =
        listOf("url", "user", "password", "key").all { a.getString(it) == b.getString(it) }

    private fun plan(c: Context, content: BackupContents, work: File): BackupJournal.Plan {
        val account = c.getSharedPreferences(BackupArchive.ACCOUNT, Context.MODE_PRIVATE)
        val configured = account.contains("config")
        val incoming = content.account
        if (configured && incoming != null && !sameAccount(CommonAccount.read(c), incoming)) {
            return BackupJournal.Plan(links = emptyList(), flags = emptyMap(), sealedAccount = null,
                message = "Лента из копии пропущена, на устройстве подключена другая лента. Текущая привязка и файлы сохранены.")
        }
        val store = CommonStore(c)
        val prefs = c.getSharedPreferences(BackupArchive.FLAGS, Context.MODE_PRIVATE)
        val root = File(c.filesDir, "common")
        fun empty(child: String) = checkNotNull(BackupArchive.safe(File(root, child)).listFiles()).all { entry ->
            // A prior interrupted publication may have left an empty UUID directory.
            child == "items" && BackupArchive.safe(entry).isDirectory && entry.list()?.isEmpty() == true
        }
        val pristine = !configured && !account.contains("pending") && prefs.all.isEmpty() &&
            empty("entries") && empty("items") && empty("deleted")
        // Never attach existing local content, activations or pending deletes
        // to an account imported from another installation.
        val sealedAccount = if (pristine && incoming != null) {
            CommonAccount.seal(incoming.getString("url"), incoming.getString("user"),
                incoming.getString("password"), incoming.getString("key"))
        } else null
        val linked = incoming != null && (configured || sealedAccount != null)
        val links = mutableListOf<BackupJournal.Link>()
        val flags = mutableMapOf<String, Boolean>()
        var count = 0
        var attachments = 0
        var remote = 0
        var unavailable = 0
        for (row in content.feed) {
            val id = row.id
            if (store.removed(id) || store.flag("hide$id") || content.flags["hide$id"] == true) continue
            val meta = BackupArchive.safe(File(root, "entries/$id.json"))
            val exists = meta.exists()
            if (exists && BackupArchive.metadata(meta, id) != BackupArchive.metadata(File(work, "$id.json"), id)) continue
            val file = if (row.name.isEmpty()) null else BackupArchive.safe(File(root, "items/$id/${row.name}"))
            if (!exists && file != null && file.exists()) continue
            val addFile = row.hasFile && file != null && !file.exists()
            if (!exists && file != null && !row.hasFile && !linked) {
                unavailable++
                continue
            }
            if (!exists || addFile) {
                val received = "received$id"
                if (prefs.contains(received) && !store.flag(received)) continue
                if (!prefs.contains(received)) flags[received] = true
            }
            if (addFile) {
                links.add(BackupJournal.Link(id, true))
                attachments++
            }
            if (!exists) {
                links.add(BackupJournal.Link(id, false))
                count++
                if (file != null && !row.hasFile) remote++
            }
            val fav = "fav$id"
            if (!prefs.contains(fav)) content.flags[fav]?.let { flags[fav] = it }
        }
        // Local hides are passive preferences. A delete marker must never be
        // recreated from a backup or sent to DAV, even on a newly paired device.
        if (linked || pristine || (!configured && incoming == null)) {
            for ((key, value) in content.flags) {
                if (!key.startsWith("hide") || prefs.contains(key)) continue
                val id = BackupArchive.flagId(key)
                if (!store.contains(id) && !store.removed(id)) flags[key] = value
            }
        }
        require(flags.size <= BackupArchive.MAX_FLAGS)
        val message = buildString {
            append("Добавлено записей ленты — $count, файлов — $attachments.")
            if (remote != 0) append(" Ещё $remote файлов нужно скачать отдельно.")
            if (unavailable != 0) append(" Пропущено записей без доступного файла — $unavailable.")
            if (sealedAccount != null) append(" Подключение ленты восстановлено.")
            else if (!configured && incoming != null) append(" Локальная лента сохранена. Автоматическое подключение из копии пропущено.")
        }
        return BackupJournal.Plan(links = links, flags = flags, sealedAccount = sealedAccount, message = message)
    }
}
