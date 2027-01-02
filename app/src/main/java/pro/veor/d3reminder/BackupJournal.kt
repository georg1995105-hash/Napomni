package pro.veor.d3reminder

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

// The work directory is private, outside all shared roots and Android backups.
// The journal records only new keys and files. Android may prohibit hard
// links even inside private storage. A same-filesystem move keeps the inode,
// so rollback can distinguish our own addition from a different local file.
internal class BackupJournal(private val c: Context, val work: File) {
    private val feed = File(c.filesDir, "common")
    private val journal = File(work, "intent")
    private val prefs = c.getSharedPreferences(BackupArchive.FLAGS, Context.MODE_PRIVATE)
    private val account = c.getSharedPreferences(BackupArchive.ACCOUNT, Context.MODE_PRIVATE)

    data class Link(val id: String, val attachment: Boolean)
    data class Plan(
        val token: String = UUID.randomUUID().toString(),
        val links: List<Link>,
        val flags: Map<String, Boolean>,
        val sealedAccount: String?,
        val message: String
    )

    private fun sync(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
            Os.fsync(fd)
        } finally { Os.close(fd) }
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    fun prepare(plan: Plan) {
        val tmp = File(work, "writing")
        check(tmp.createNewFile())
        tmp.outputStream().use { file ->
            val out = DataOutputStream(file.buffered())
            out.writeUTF(plan.token)
            out.writeInt(plan.links.size)
            for (link in plan.links) {
                out.writeUTF(link.id)
                out.writeBoolean(link.attachment)
                val (source, target) = path(link)
                val stat = Os.lstat(source.path)
                check(OsConstants.S_ISREG(stat.st_mode))
                out.writeUTF(target.name)
                out.writeLong(stat.st_dev)
                out.writeLong(stat.st_ino)
            }
            out.writeInt(plan.flags.size)
            for (key in plan.flags.keys) out.writeUTF(key)
            out.writeBoolean(plan.sealedAccount != null)
            plan.sealedAccount?.let { out.write(digest(it)) }
            out.flush()
            file.fd.sync()
        }
        check(!journal.exists() && tmp.renameTo(journal))
        sync(work)
        sync(checkNotNull(work.parentFile))
    }

    private fun path(link: Link): Pair<File, File> {
        val id = BackupArchive.id(link.id)
        val meta = File(work, "$id.json")
        if (!link.attachment) return meta to BackupArchive.safe(File(feed, "entries/$id.json"))
        val row = BackupArchive.metadata(meta, id)
        check(!row.isText)
        return File(work, "$id.data") to BackupArchive.safe(File(feed, "items/$id/${row.name}"))
    }

    fun publish(plan: Plan) {
        if (plan.flags.isNotEmpty()) {
            val edit = prefs.edit()
            for ((key, value) in plan.flags) {
                check(!prefs.contains(key))
                edit.putBoolean(key, value)
            }
            check(edit.commit())
        }
        val dirs = mutableSetOf<File>()
        for (link in plan.links) {
            val (from, to) = path(link)
            val parent = checkNotNull(to.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            // All writers of these private paths share Backup.gate. Never use
            // REPLACE_EXISTING or fall back to a cross-device copy.
            check(Os.stat(parent.path).st_dev == Os.lstat(from.path).st_dev)
            Files.move(from.toPath(), to.toPath())
            dirs.add(parent)
            if (link.attachment) dirs.add(checkNotNull(parent.parentFile))
        }
        for (dir in dirs) sync(dir)
        if (dirs.isNotEmpty()) {
            sync(work)
            sync(feed)
            sync(c.filesDir)
        }
        if (plan.sealedAccount != null) {
            check(!account.contains("config") && !account.contains("pending"))
            check(account.edit().putString("config", plan.sealedAccount).commit())
            check(account.getString("config", null) == plan.sealedAccount)
        }
    }

    private fun undo(data: DataInputStream) {
        val links = List(data.readInt().also { require(it in 0..BackupArchive.MAX_FEED * 2) }) {
            val id = BackupArchive.id(data.readUTF())
            val attachment = data.readBoolean()
            val name = data.readUTF()
            require(name.isNotEmpty() && name != "." && name != ".." && File(name).name == name)
            if (!attachment) require(name == "$id.json")
            val target = if (attachment) File(feed, "items/$id/$name") else File(feed, "entries/$name")
            Triple(BackupArchive.safe(target), data.readLong(), data.readLong())
        }
        val keys = List(data.readInt().also { require(it in 0..BackupArchive.MAX_FLAGS) }) {
            data.readUTF().also { BackupArchive.flagId(it) }
        }
        val config = if (data.readBoolean()) ByteArray(32).also { data.readFully(it) } else null
        require(data.read() == -1)
        if (config != null) {
            val now = account.getString("config", null)
            // A failed commit can have cleared the in-memory preference only.
            // Confirm the removal again before discarding the rollback journal.
            if (now == null || digest(now).contentEquals(config)) {
                check(account.edit().remove("config").commit())
            }
        }
        val dirs = mutableSetOf<File>()
        for ((target, device, inode) in links.asReversed()) {
            if (Files.notExists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                // A previous rollback may have unlinked the file and failed on
                // directory fsync. Make that deletion durable before forgetting it.
                val parent = checkNotNull(target.parentFile)
                if (!Files.notExists(parent.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) dirs.add(parent)
                continue
            }
            val stat = Os.lstat(target.path)
            if (stat.st_dev == device && stat.st_ino == inode && OsConstants.S_ISREG(stat.st_mode)) {
                check(target.delete())
                dirs.add(checkNotNull(target.parentFile))
            }
        }
        for (dir in dirs) sync(dir)
        if (keys.isNotEmpty()) {
            val edit = prefs.edit()
            for (key in keys) edit.remove(key)
            check(edit.commit())
        }
    }

    fun finish() {
        if (!work.exists()) return
        if (journal.exists()) {
            journal.inputStream().buffered().use { input ->
                val data = DataInputStream(input)
                val token = BackupArchive.id(data.readUTF())
                // A failed read is not proof of rollback. Retain the journal
                // until SQLite can tell us whether the merge actually committed.
                if (!Store(c).use { it.backupCommitted(token) }) undo(data)
            }
            check(journal.delete())
            sync(work)
        }
        val files = checkNotNull(work.listFiles())
        for (file in files) check(!file.isDirectory && file.delete())
        check(work.delete())
    }
}
