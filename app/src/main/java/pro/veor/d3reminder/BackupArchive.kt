package pro.veor.d3reminder

import android.content.Context
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import org.json.JSONObject
import java.io.*
import java.nio.file.Files
import java.security.SecureRandom
import java.time.LocalDate
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal data class BackupRow(val id: String, val name: String, val hasFile: Boolean)
internal data class BackupContents(
    val entries: List<Entry>,
    val account: JSONObject?,
    val flags: Map<String, Boolean>,
    val feed: List<BackupRow>
)
internal class BackupSpace : IOException("Недостаточно места для восстановления.")

// No ZIP paths or SQL are accepted. Each regular file has one exact length.
// The clear header is authenticated as associated data. A trailer is required
// even if a failed producer managed to close a partial stream successfully.
internal object BackupArchive {
    const val ACCOUNT = "common-dav-v1"
    const val FLAGS = "feed_flags_common"
    const val MAX_FEED = 10_000
    const val MAX_FLAGS = 60_000
    private const val MAX_REMINDERS = 20_000
    private const val MAX_ITEM = 524_288
    private const val MAX_METADATA = 64L * 1024 * 1024
    private const val MAX_CONTENT = 32L * 1024 * 1024 * 1024
    private const val RESERVE = 32L * 1024 * 1024
    private const val END = 0x4e42454e
    private const val SALT = 32
    private val magic = "NAPOMNI-BACKUP-1\n".toByteArray(Charsets.US_ASCII)

    private inline fun <T> stream(password: CharArray, salt: ByteArray, block: (AesGcmHkdfStreaming) -> T): T {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally { spec.clearPassword() }
        return try {
            block(AesGcmHkdfStreaming(key, "HmacSHA256", 32, 65536, 0))
        } finally { key.fill(0) }
    }

    fun id(value: String): String {
        require(value.length == 36 && UUID.fromString(value).toString() == value)
        return value
    }

    fun flagId(key: String): String {
        require(key.length >= 36 && key.dropLast(36) in setOf("hide", "received", "fav"))
        return id(key.takeLast(36))
    }

    fun checkSpace(dir: File, length: Long) {
        if (length < 0 || length > dir.usableSpace - RESERVE) throw BackupSpace()
    }

    fun safe(file: File, levels: Int = 4): File {
        // The system may alias a user storage prefix. Reject links in the
        // app-owned components (common, items, UUID, leaf) specifically.
        var part: File? = file
        repeat(levels) {
            val current = part ?: return@repeat
            require(!Files.isSymbolicLink(current.toPath()))
            part = current.parentFile
        }
        return file
    }

    fun metadata(file: File, id: String): CommonItem {
        safe(file)
        require(file.isFile && file.length() in 1L..MAX_ITEM.toLong())
        val bytes = ByteArrayOutputStream()
        file.inputStream().use { it.copyAttachment(bytes, MAX_ITEM.toLong()) }
        return CommonItem.parse(id, bytes.toByteArray())
    }

    private fun checked(e: Entry): Entry {
        require(e.id > 0 && e.name.isNotBlank() && e.name.length <= 160)
        require(e.date.year in 1..9999 && e.leadDays in 0..Policy.MAX_LEAD && e.minuteOfDay in 0..Policy.MAX_MINUTE)
        require(e.revision in 1L until Long.MAX_VALUE && e.generation in 1L until Long.MAX_VALUE)
        return e
    }

    private fun account(cfg: JSONObject): JSONObject {
        for (key in listOf("url", "user", "password", "key")) {
            val value = cfg.getString(key)
            require(value.length in 1..4096 && value.none { it.isISOControl() })
        }
        require(cfg.getString("url") == cfg.getString("url").trim() &&
            cfg.getString("user") == cfg.getString("user").trim())
        Dav(cfg) // Use the application's own HTTPS and key validation. No request.
        return cfg
    }

    private fun DataInputStream.bit(): Boolean = when (readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> throw IOException()
    }

    private fun DataInputStream.count(max: Int) = readInt().also { require(it in 0..max) }

    fun write(c: Context, destination: OutputStream, password: CharArray) {
        val salt = ByteArray(SALT).also { SecureRandom().nextBytes(it) }
        val header = magic + salt
        destination.write(header)
        val provider = object : FilterOutputStream(destination) {
            override fun write(bytes: ByteArray, off: Int, len: Int) = destination.write(bytes, off, len)
            override fun close() = destination.flush()
        }
        stream(password, salt) { cipher ->
            DataOutputStream(cipher.newEncryptingStream(provider, header).buffered()).use { out ->
                val rows = Store(c).use { it.list() }
                require(rows.size <= MAX_REMINDERS)
                out.writeInt(rows.size)
                for (e in rows) {
                    checked(e)
                    out.writeLong(e.id)
                    out.writeUTF(e.name)
                    out.writeLong(e.date.toEpochDay())
                    out.writeInt(e.outcome.ordinal)
                    out.writeLong(e.revision)
                    out.writeInt(e.leadDays)
                    out.writeLong(e.generation)
                    out.writeInt(e.minuteOfDay)
                }
                val accountPrefs = c.getSharedPreferences(ACCOUNT, Context.MODE_PRIVATE)
                val sealed = accountPrefs.getString("config", null)
                val feed = CommonStore(c)
                val dir = safe(File(c.filesDir, "common/entries"))
                val files = checkNotNull(dir.listFiles()).filter {
                    it.extension == "json" && !feed.removed(id(it.nameWithoutExtension))
                }
                require(files.size <= MAX_FEED)
                val config = if (CommonAccount.active(c)) account(CommonAccount.read(c)) else null
                out.writeBoolean(config != null)
                if (config != null) {
                    for (key in listOf("url", "user", "password", "key")) out.writeUTF(config.getString(key))
                }
                val flags = c.getSharedPreferences(FLAGS, Context.MODE_PRIVATE).all
                require(flags.size <= MAX_FLAGS)
                out.writeInt(flags.size)
                for ((key, value) in flags) {
                    flagId(key)
                    out.writeUTF(key)
                    out.writeBoolean(value as Boolean)
                }
                out.writeInt(files.size)
                var room = MAX_CONTENT
                var metadataRoom = MAX_METADATA
                for (file in files) {
                    val row = metadata(file, file.nameWithoutExtension)
                    val bytes = row.bytes()
                    require(bytes.size in 1..MAX_ITEM && bytes.size <= metadataRoom)
                    metadataRoom -= bytes.size
                    out.writeUTF(row.id)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                    val body = if (row.isText) null else safe(feed.file(row))
                    val hasFile = body != null && body.exists()
                    out.writeBoolean(hasFile)
                    if (hasFile) {
                        checkNotNull(body)
                        require(body.isFile && body.length() == row.size && row.size <= room)
                        body.inputStream().use { check(it.copyAttachment(out, row.size) == row.size) }
                        room -= row.size
                    }
                    check(!feed.removed(row.id) && feed.contains(row.id))
                }
                check(accountPrefs.getString("config", null) == sealed)
                out.writeInt(END)
            }
        }
    }

    private fun stage(file: File, body: (OutputStream) -> Unit) {
        check(file.createNewFile())
        file.outputStream().use { out ->
            body(out)
            out.fd.sync()
        }
    }

    fun read(source: InputStream, password: CharArray, dir: File): BackupContents {
        val header = ByteArray(magic.size + SALT)
        DataInputStream(source).readFully(header)
        require(header.copyOf(magic.size).contentEquals(magic))
        val provider = object : FilterInputStream(source) { override fun close() {} }
        return stream(password, header.copyOfRange(magic.size, header.size)) { cipher ->
            DataInputStream(cipher.newDecryptingStream(provider, header).buffered()).use { data ->
                val ids = HashSet<Long>()
                val entries = List(data.count(MAX_REMINDERS)) {
                    val entry = checked(Entry(data.readLong(), data.readUTF(), LocalDate.ofEpochDay(data.readLong()),
                        Outcome.entries[data.count(Outcome.entries.lastIndex)], data.readLong(),
                        data.readInt(), data.readLong(), data.readInt()))
                    require(ids.add(entry.id))
                    entry
                }
                val cfg = if (data.bit()) {
                    val obj = JSONObject()
                    for (key in listOf("url", "user", "password", "key")) obj.put(key, data.readUTF())
                    account(obj)
                } else null
                val flags = mutableMapOf<String, Boolean>()
                repeat(data.count(MAX_FLAGS)) {
                    val key = data.readUTF()
                    flagId(key)
                    require(flags.put(key, data.bit()) == null)
                }
                var room = MAX_CONTENT
                var metadataRoom = MAX_METADATA
                val buffer = ByteArray(65536)
                val feedIds = HashSet<String>()
                val feed = List(data.count(MAX_FEED)) {
                    val id = id(data.readUTF())
                    require(feedIds.add(id))
                    val bytes = ByteArray(data.count(MAX_ITEM))
                    data.readFully(bytes)
                    val row = CommonItem.parse(id, bytes)
                    require(bytes.contentEquals(row.bytes()) && bytes.size <= metadataRoom)
                    metadataRoom -= bytes.size
                    checkSpace(dir, bytes.size.toLong())
                    stage(File(dir, "$id.json")) { it.write(bytes) }
                    val hasFile = data.bit()
                    if (hasFile) {
                        require(!row.isText && row.size <= room)
                        checkSpace(dir, row.size)
                        room -= row.size
                        stage(File(dir, "$id.data")) { out ->
                            var left = row.size
                            while (left > 0) {
                                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                                val n = minOf(left, buffer.size.toLong()).toInt()
                                data.readFully(buffer, 0, n)
                                out.write(buffer, 0, n)
                                left -= n
                            }
                        }
                    }
                    BackupRow(id, row.name, hasFile)
                }
                require(data.readInt() == END && data.read() == -1)
                BackupContents(entries, cfg, flags, feed)
            }
        }
    }
}
