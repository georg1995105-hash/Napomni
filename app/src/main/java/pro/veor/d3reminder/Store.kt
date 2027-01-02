package pro.veor.d3reminder

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64

internal enum class Verdict { APPLIED, STALE }
internal data class Mutation(val verdict: Verdict, val id: Long? = null, val cancelTag: String? = null)
internal enum class ProbeStatus { PENDING, POSTED, MISSED }
internal data class Probe(val at: Long, val status: ProbeStatus)
internal class Store(ctx: Context) : SQLiteOpenHelper(ctx, "deadlines.db", null, 4) {
    private val minuteColumn = "minute INTEGER NOT NULL DEFAULT ${Policy.DEFAULT_MINUTE} CHECK(minute BETWEEN 0 AND ${Policy.MAX_MINUTE})"
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE entry (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, day INTEGER NOT NULL, outcome INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL DEFAULT 1, lead INTEGER NOT NULL DEFAULT 3 CHECK(lead BETWEEN 0 AND 365), generation INTEGER NOT NULL DEFAULT 1, $minuteColumn)")
        db.execSQL("CREATE TABLE operation (uuid TEXT PRIMARY KEY, target INTEGER NOT NULL, fingerprint TEXT NOT NULL, cancelTag TEXT, cancelPending INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE probe (id INTEGER PRIMARY KEY CHECK(id=1), at_ms INTEGER NOT NULL, outcome INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        require(old in 1..3 && new==4)
        if(old==1) {
            db.execSQL("ALTER TABLE entry ADD COLUMN outcome INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE entry SET outcome=1 WHERE sent<>0")
            db.execSQL("ALTER TABLE entry ADD COLUMN rev INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE entry ADD COLUMN lead INTEGER NOT NULL DEFAULT 3 CHECK(lead BETWEEN 0 AND 365)")
            db.execSQL("ALTER TABLE entry ADD COLUMN generation INTEGER NOT NULL DEFAULT 1")
            db.execSQL("CREATE TABLE operation (uuid TEXT PRIMARY KEY, target INTEGER NOT NULL, fingerprint TEXT NOT NULL, cancelTag TEXT, cancelPending INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("ALTER TABLE probe ADD COLUMN outcome INTEGER NOT NULL DEFAULT 0")
        } else if(old==2) {
            // Previous source-only v2 receipts did not bind arguments. Never treat
            // an unknown legacy fingerprint as success for a changed operation.
            db.execSQL("ALTER TABLE operation ADD COLUMN fingerprint TEXT")
            db.execSQL("ALTER TABLE operation ADD COLUMN cancelTag TEXT")
            db.execSQL("ALTER TABLE operation ADD COLUMN cancelPending INTEGER NOT NULL DEFAULT 0")
        }
        db.execSQL("ALTER TABLE entry ADD COLUMN $minuteColumn")
    }
    private fun entry(c: android.database.Cursor)=Entry(c.getLong(0), c.getString(1), LocalDate.ofEpochDay(c.getLong(2)), Outcome.entries[c.getInt(3)],c.getLong(4),c.getInt(5),c.getLong(6),c.getInt(7))
    fun list(): List<Entry> = readableDatabase.rawQuery("SELECT id,name,day,outcome,rev,lead,generation,minute FROM entry ORDER BY day,minute,id", null).use { c ->
        buildList { while (c.moveToNext()) add(entry(c)) }
    }
    private fun get(db:SQLiteDatabase,id:Long):Entry? = db.rawQuery("SELECT id,name,day,outcome,rev,lead,generation,minute FROM entry WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) entry(it) else null }
    // Fixed-width numbers + length-prefixed UTF strings give an unambiguous canonical
    // fingerprint. Only a local digest is stored with the receipt, never exported.
    private fun fingerprint(kind:String,id:Long?,rev:Long?,name:String="",date:LocalDate?=null,lead:Int=-1,
                            minuteOfDay:Int=Policy.DEFAULT_MINUTE):String {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { o ->
            o.writeUTF(kind);o.writeLong(id?:-1);o.writeLong(rev?:-1);o.writeUTF(name)
            o.writeLong(date?.toEpochDay()?:Long.MIN_VALUE);o.writeInt(lead)
            // v3 receipts implicitly mean 09:00. Keep those exact bytes on replay.
            if (minuteOfDay != Policy.DEFAULT_MINUTE) o.writeInt(minuteOfDay)
        }
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
    }
    private fun applied(db:SQLiteDatabase,token:String,expected:String):Mutation? =
        db.rawQuery("SELECT target,fingerprint,cancelTag FROM operation WHERE uuid=?",arrayOf(token)).use { c ->
            if(!c.moveToFirst()) null
            else if(c.getString(1)==expected) Mutation(Verdict.APPLIED,c.getLong(0),c.getString(2))
            else Mutation(Verdict.STALE)
        }
    private fun record(db:SQLiteDatabase,token:String,id:Long,digest:String,cancelTag:String?) {
        db.execSQL("INSERT INTO operation(uuid,target,fingerprint,cancelTag,cancelPending) VALUES(?,?,?,?,?)",
            arrayOf<Any?>(token,id,digest,cancelTag,if(cancelTag!=null) 1 else 0))
    }
    fun pendingCancellations():List<String> = readableDatabase.rawQuery("SELECT cancelTag FROM operation WHERE cancelPending=1",null).use { c ->
        buildList { while(c.moveToNext()) add(c.getString(0)) }
    }
    fun cancelled(tag:String) { writableDatabase.execSQL("UPDATE operation SET cancelPending=0 WHERE cancelTag=?",arrayOf(tag)) }
    private inline fun <T> tx(block:(SQLiteDatabase)->T):T {
        val db=writableDatabase
        db.beginTransaction()
        try { val value=block(db);db.setTransactionSuccessful();return value }
        finally { db.endTransaction() }
    }
    // A replay, even after the original row was intentionally deleted, cannot create a duplicate.
    // Receipts bind operation, revision and canonical payload; mismatched retries are stale.
    fun save(token:String, id: Long?, revision:Long?, name: String, date: LocalDate, lead:Int,
             minuteOfDay:Int=Policy.DEFAULT_MINUTE): Mutation = tx { db ->
        require(minuteOfDay in 0..Policy.MAX_MINUTE)
        val digest=fingerprint("save",id,revision,name,date,lead,minuteOfDay)
        applied(db,token,digest)?.let { return@tx it }
        val changed: Boolean
        var cancelTag: String?=null
        val target: Long
        if(id==null) {
            require(!date.isBefore(LocalDate.now()))
            target=db.insertOrThrow("entry", null, ContentValues().apply { put("name",name);put("day",date.toEpochDay());put("lead",lead);put("minute",minuteOfDay) })
            changed=false
        } else {
            val old=get(db,id)
            if(old==null || old.revision!=revision) return@tx Mutation(Verdict.STALE)
            changed=Policy.changed(old,date,lead,minuteOfDay)
            if(changed) cancelTag=old.notificationTag()
            require(!changed || !date.isBefore(LocalDate.now()))
            target=id
            db.execSQL("UPDATE entry SET name=?,outcome=?,day=?,lead=?,minute=?,rev=rev+1,generation=generation+? WHERE id=?",
                arrayOf<Any?>(name,Policy.afterEdit(old,date,lead,minuteOfDay).ordinal,
                    date.toEpochDay(),lead,minuteOfDay,if(changed) 1 else 0,id))
        }
        record(db,token,target,digest,cancelTag)
        Mutation(Verdict.APPLIED,target,cancelTag)
    }
    fun mark(e: Entry,outcome:Outcome) {
        require(outcome!=Outcome.PENDING)
        writableDatabase.execSQL("UPDATE entry SET outcome=? WHERE id=? AND day=? AND generation=? AND outcome=0",arrayOf<Any?>(outcome.ordinal,e.id,e.date.toEpochDay(),e.generation))
    }
    fun delete(token:String,id: Long,rev:Long):Mutation = tx { db ->
        val digest=fingerprint("delete",id,rev)
        applied(db,token,digest)?.let { return@tx it }
        val old=get(db,id)
        if(old==null || old.revision!=rev) return@tx Mutation(Verdict.STALE)
        db.delete("entry","id=?",arrayOf(id.toString()))
        val cancelTag=old.notificationTag()
        record(db,token,id,digest,cancelTag)
        Mutation(Verdict.APPLIED,id,cancelTag)
    }
    // Transfer reminder state, never operation tokens or device notification IDs.
    // Count occurrences so two intentionally identical reminders survive a move,
    // yet importing the same snapshot again adds neither. Local outcomes win.
    internal fun mergeBackup(imported: List<Entry>, token: String, publish: () -> Unit): Int = tx { db ->
        fun Entry.identity() = copy(id = 0, outcome = Outcome.PENDING, revision = 1, generation = 1)
        val current = list()
        val available = current.groupingBy { it.identity() }.eachCount().toMutableMap()
        val states = current.groupingBy { it.identity().copy(outcome = it.outcome) }.eachCount().toMutableMap()
        // Match equal outcomes first. With one local pending reminder and an
        // incoming posted + pending pair, keep the posted copy, not two alarms.
        val unmatched = imported.filter { row ->
            val key = row.identity()
            val state = key.copy(outcome = row.outcome)
            val exact = states[state] ?: 0
            if (exact == 0) true else {
                states[state] = exact - 1
                available[key] = available.getValue(key) - 1
                false
            }
        }
        var inserted = 0
        for (row in unmatched) {
            val key = row.identity()
            val n = available[key] ?: 0
            if (n > 0) {
                available[key] = n - 1
                continue
            }
            // Normal creation rejects past dates. A previously saved date is
            // historical data, including its original terminal outcome.
            db.insertOrThrow("entry", null, ContentValues().apply {
                put("name", row.name)
                put("day", row.date.toEpochDay())
                put("outcome", row.outcome.ordinal)
                put("rev", row.revision)
                put("lead", row.leadDays)
                put("generation", row.generation)
                put("minute", row.minuteOfDay)
            })
            inserted++
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS backup_commit (slot INTEGER PRIMARY KEY CHECK(slot=1), token TEXT NOT NULL)")
        db.execSQL("INSERT OR REPLACE INTO backup_commit(slot,token) VALUES(1,?)", arrayOf(token))
        publish()
        inserted
    }

    internal fun backupCommitted(token: String): Boolean {
        val db = readableDatabase
        if (!db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='backup_commit'", null)
                .use { it.moveToFirst() }) return false
        return db.rawQuery("SELECT 1 FROM backup_commit WHERE slot=1 AND token=?", arrayOf(token))
            .use { it.moveToFirst() }
    }

    fun probe(): Probe? = readableDatabase.rawQuery("SELECT at_ms,outcome FROM probe WHERE id=1",null).use { if(it.moveToFirst()) Probe(it.getLong(0),ProbeStatus.entries[it.getInt(1)]) else null }
    fun startProbe(at: Long):Boolean = tx { db ->
        if(probe()?.status==ProbeStatus.PENDING) return@tx false
        db.execSQL("INSERT OR REPLACE INTO probe(id,at_ms,outcome) VALUES(1,?,0)",arrayOf(at))
        true
    }
    fun markProbe(probe:Probe,status:ProbeStatus) {
        require(status!=ProbeStatus.PENDING)
        writableDatabase.execSQL("UPDATE probe SET outcome=? WHERE id=1 AND at_ms=? AND outcome=0",arrayOf<Any?>(status.ordinal,probe.at))
    }
    fun clearProbe() { writableDatabase.delete("probe",null,null) }
}
