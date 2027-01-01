package pro.veor.d3reminder
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.file.Files
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class StoreTest {
    private lateinit var context: Context
    private lateinit var fixtureDir: File
    private val date by lazy { LocalDate.now().plusDays(60) }
    private lateinit var store:Store
    @Before fun init() {
        // Instrumentation runs under the target UID, not the test APK UID. Isolate
        // every fixture in a unique target-cache subdirectory, never app databases.
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        fixtureDir=Files.createTempDirectory(target.cacheDir.toPath(),"napomni-store-test-").toFile()
        context=object:ContextWrapper(target) {
            override fun getDatabasePath(name:String):File {
                require(name=="deadlines.db")
                return File(fixtureDir,name)
            }
            override fun deleteDatabase(name:String):Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
        }
        check(context.getDatabasePath("deadlines.db").parentFile==fixtureDir)
        store=Store(context)
    }
    @After fun cleanup() {
        try {
            if(::store.isInitialized) store.close()
        } finally {
            if(::context.isInitialized) context.deleteDatabase("deadlines.db")
            if(::fixtureDir.isInitialized) check(fixtureDir.delete()) { "Isolated fixture directory not empty" }
        }
    }
    @Test fun dictationCallbacksAreBoundToOneSession() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val speech=Dictation(context)
            val heard=mutableListOf<String>()
            fun result(text:String)=android.os.Bundle().apply {
                putStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION,arrayListOf(text))
            }
            try {
                val cancelled=speech.begin(false) { heard.addAll(it) }
                cancelled.onRmsChanged(8f)
                cancelled.onPartialResults(result("оплатить"))
                assertTrue(speech.listening && speech.level>0f)
                assertEquals("оплатить",speech.live)
                speech.cancel()
                assertFalse(speech.listening)
                val active=speech.begin(false) { heard.addAll(it) }
                cancelled.onResults(result("не сохранять"))
                cancelled.onError(android.speech.SpeechRecognizer.ERROR_CLIENT)
                assertTrue(heard.isEmpty() && speech.listening)
                active.onEndOfSpeech()
                assertTrue(speech.finishing)
                active.onResults(result("завтра в 19:45 оплатить"))
                active.onResults(result("дубль"))
                assertEquals(listOf("завтра в 19:45 оплатить"),heard)
                assertFalse(speech.listening)
                val denied=speech.begin(false) { heard.addAll(it) }
                denied.onError(android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                assertTrue(speech.denied && !speech.listening)
                val request=voiceRequest(false,listOf("личное название"))
                assertTrue(request.getBooleanExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS,false))
                assertFalse(request.hasExtra("android.speech.extra.BIASING_STRINGS"))
                assertFalse(request.getBooleanExtra(android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE,true))
                assertTrue(voiceRequest(true,emptyList()).getBooleanExtra(
                    android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE,false))
            } finally { speech.cancel() }
        }
    }

    @Test fun speechResultToConfirmedMove() {
        val raw=android.os.Bundle().apply {
            putStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION,
                arrayListOf("Оплатить сервер через неделю в 18:20 за два дня","", "Сервер"))
        }
        val options=speechChoices(raw)
        assertEquals(2,options.size)
        val fixed=LocalDate.now().atTime(10,30)
        val add=Commands.parse(options.first(),false,fixed).draft(null)
        assertTrue(store.list().isEmpty())
        fun applyDraft(token:String,b:android.os.Bundle,id:Long?) {
            val result=store.save(token,id,if(id==null) null else b.getLong("revision"),b.getString("title")!!,
                LocalDate.ofEpochDay(b.getLong("day")),b.getInt("lead"),b.getInt("minute"))
            assertEquals(Verdict.APPLIED,result.verdict)
        }
        applyDraft("voice-add",add,null)
        val old=store.list().single()
        assertEquals("Оплатить сервер",old.name)
        assertEquals(fixed.toLocalDate().plusWeeks(1),old.date)
        val cmd=Commands.parse("Перенеси оплату сервера ещё на две недели",false,fixed)
        val moved=cmd.draft(cmd.candidates(store.list()).single())
        assertEquals(old,store.list().single())
        applyDraft("voice-move",moved,old.id)
        val entry=store.list().single()
        assertEquals(old.id,entry.id)
        assertEquals(old.generation+1,entry.generation)
        assertEquals(1100,entry.minuteOfDay)
        assertEquals(2,entry.leadDays)
        assertEquals(old.date.plusWeeks(2),entry.date)
        assertEquals(listOf(old.notificationTag()),store.pendingCancellations())
        assertEquals(Outcome.PENDING,entry.outcome)
    }

    @Test fun voiceCalendarPreviewMatchesSavedDraft() {
        val now=LocalDate.now().atTime(10,30)
        val command=Commands.parse("Оплатить сервер через неделю в 18:20",false,now)
        val due=requireNotNull(command.day)
        val zone=java.time.ZoneId.systemDefault()
        val preview=Policy.trigger(due,zone,command.effectiveLead(null),requireNotNull(command.minute))
        val draft=command.draft(null)
        assertEquals(3,command.effectiveLead(null))
        assertEquals(command.effectiveLead(null),draft.getInt("lead"))
        assertEquals(Verdict.APPLIED,store.save("voice-calendar-default",null,null,draft.getString("title")!!,
            LocalDate.ofEpochDay(draft.getLong("day")),draft.getInt("lead"),draft.getInt("minute")).verdict)
        val saved=store.list().single()
        assertEquals(3,saved.leadDays)
        assertEquals(preview,Policy.trigger(saved.date,zone,saved.leadDays,saved.minuteOfDay))
        assertEquals(due.minusDays(3),preview.atZone(zone).toLocalDate())
    }

    @Test fun createReplayDeleteAndStaleEdit(){
        val id=store.save("create",null,null,"Хостинг",date,3).id!!
        assertEquals(id,store.save("create",null,null,"Хостинг",date,3).id)
        assertEquals(Verdict.STALE,store.save("create",null,null,"Altered",date,3).verdict)
        assertEquals(Verdict.STALE,store.save("create",null,null,"Хостинг",date,7).verdict)
        assertEquals(Verdict.STALE,store.save("create",null,null,"Хостинг",date.plusDays(1),3).verdict)
        assertEquals(1,store.list().size)
        val row=store.list().single()
        assertEquals(Verdict.STALE,store.delete("create",id,row.revision).verdict)
        assertEquals(Verdict.APPLIED,store.delete("delete",id,row.revision).verdict)
        assertEquals(Verdict.APPLIED,store.delete("delete",id,row.revision).verdict)
        assertEquals(Verdict.STALE,store.delete("delete",id+1,row.revision).verdict)
        assertEquals(Verdict.STALE,store.save("delete",null,null,"Другой",date,3).verdict)
        assertEquals(listOf(row.notificationTag()),store.pendingCancellations())
        store.cancelled(row.notificationTag());assertTrue(store.pendingCancellations().isEmpty())
        assertEquals(Verdict.APPLIED,store.save("create",null,null,"Хостинг",date,3).verdict)
        assertEquals(Verdict.STALE,store.save("old-edit",id,row.revision,"Старый",date,3).verdict)
        assertTrue(store.list().isEmpty())
    }
    @Test fun terminalAndGenerationSemantics(){
        val id=store.save("new",null,null,"А",date,3).id!!
        val a=store.list().single()
        store.mark(a,Outcome.MISSED)
        store.save("rename",id,a.revision,"Б",date,3)
        val b=store.list().single()
        assertEquals(Outcome.MISSED,b.outcome)
        assertEquals(a.generation,b.generation)
        assertTrue(store.pendingCancellations().isEmpty())
        assertEquals(Verdict.STALE,store.save("rename",id,a.revision,"Изменено",date,3).verdict)
        assertEquals(Verdict.STALE,store.delete("stale-delete",id,a.revision).verdict)
        assertEquals(Verdict.STALE,store.save("stale",id,a.revision,"А",date,3).verdict)
        store.save("lead",id,b.revision,"Б",date,7)
        val c=store.list().single()
        assertEquals(7,c.leadDays);assertEquals(Outcome.PENDING,c.outcome)
        assertEquals(a.generation+1,c.generation)
        assertEquals(listOf(a.notificationTag()),store.pendingCancellations())
        assertEquals(Verdict.APPLIED,store.save("lead",id,b.revision,"Б",date,7).verdict)
        assertEquals(Verdict.STALE,store.save("lead",id,b.revision,"Б",date,1).verdict)
        store.cancelled(a.notificationTag()); assertTrue(store.pendingCancellations().isEmpty())
        store.mark(a,Outcome.POSTED)
        assertEquals(Outcome.PENDING,store.list().single().outcome)
        store.mark(c,Outcome.POSTED)
        store.save("same",id,c.revision,"В",date,7)
        assertEquals(Outcome.POSTED,store.list().single().outcome)
    }
    @Test fun minuteReschedulePersistsAndInvalidatesOnlyTheOldGeneration() {
        val created=store.save("create",null,null,"Встреча",date,0,1439)
        val a=store.list().single()
        assertEquals(1439,a.minuteOfDay)
        assertEquals(created,store.save("create",null,null,"Встреча",date,0,1439))
        assertEquals(Verdict.STALE,store.save("create",null,null,"Встреча",date,0,540).verdict)
        store.mark(a,Outcome.POSTED)
        val moved=store.save("reschedule",a.id,a.revision,a.name,date,0,0)
        assertEquals(a.notificationTag(),moved.cancelTag)
        store.close()
        store=Store(context)
        val b=store.list().single()
        assertEquals(0,b.minuteOfDay)
        assertEquals(Outcome.PENDING,b.outcome)
        assertEquals(a.generation+1,b.generation)
        assertEquals(moved,store.save("reschedule",a.id,a.revision,a.name,date,0,0))
        assertEquals(Verdict.STALE,store.save("reschedule",a.id,a.revision,a.name,date,0,1).verdict)
        store.mark(a,Outcome.POSTED)
        assertEquals(b,store.list().single())
        store.mark(b,Outcome.POSTED)
        store.save("rename",b.id,b.revision,"Встреча с друзьями",date,0,0)
        val renamed=store.list().single()
        assertEquals(Outcome.POSTED,renamed.outcome)
        assertEquals(b.generation,renamed.generation)
        assertEquals(listOf(a.notificationTag()),store.pendingCancellations())
        assertTrue(runCatching { store.save("bad",null,null,"Некорректное",date,0,1440) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(renamed,store.list().single())
    }
    @Test fun schemaThreePreservesSavedReceiptAndDeliveryState() {
        store.close()
        val payload=java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(payload).use {
            it.writeUTF("save");it.writeLong(-1L);it.writeLong(-1L);it.writeUTF("legacy")
            it.writeLong(date.toEpochDay());it.writeInt(7)
        }
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
        val receipt=java.util.Base64.getEncoder().encodeToString(digest)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("deadlines.db"),null).use { db ->
            db.execSQL("CREATE TABLE entry (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, day INTEGER NOT NULL, outcome INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL DEFAULT 1, lead INTEGER NOT NULL DEFAULT 3 CHECK(lead BETWEEN 0 AND 365), generation INTEGER NOT NULL DEFAULT 1)")
            db.execSQL("CREATE TABLE operation (uuid TEXT PRIMARY KEY, target INTEGER NOT NULL, fingerprint TEXT NOT NULL, cancelTag TEXT, cancelPending INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE probe (id INTEGER PRIMARY KEY CHECK(id=1), at_ms INTEGER NOT NULL, outcome INTEGER NOT NULL)")
            db.execSQL("INSERT INTO entry VALUES(42,'legacy',?,1,1,7,1)",arrayOf(date.toEpochDay()))
            db.execSQL("INSERT INTO operation VALUES('old',42,?,NULL,0)",arrayOf<Any?>(receipt))
            db.version=3
        }
        store=Store(context)
        val e=store.list().single()
        assertEquals(540,e.minuteOfDay)
        assertEquals(Outcome.POSTED,e.outcome)
        assertEquals(42L,store.save("old",null,null,"legacy",date,7,540).id)
        assertEquals(Verdict.STALE,store.save("old",null,null,"legacy",date,7,541).verdict)
        assertEquals(e,store.list().single())
        assertEquals(4,store.readableDatabase.version)
    }
    @Test fun testDedupAndTerminal(){
        assertTrue(store.startProbe(1000));assertFalse(store.startProbe(2000))
        assertEquals(1000L,store.probe()!!.at)
        store.markProbe(store.probe()!!,ProbeStatus.MISSED)
        assertEquals(ProbeStatus.MISSED,store.probe()!!.status)
        assertTrue(store.startProbe(3000));assertEquals(ProbeStatus.PENDING,store.probe()!!.status)
    }
    @Test fun migrationPreservesLegacyRowsAndDefaultLead(){
        val legacyDate=date
        store.close();val db=SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("deadlines.db"),null)
        db.execSQL("CREATE TABLE entry (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, day INTEGER NOT NULL, sent INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE probe (id INTEGER PRIMARY KEY CHECK(id=1), at_ms INTEGER NOT NULL)")
        db.execSQL("INSERT INTO entry(name,day,sent) VALUES('legacy',?,1)",arrayOf(legacyDate.toEpochDay()))
        db.execSQL("INSERT INTO probe(id,at_ms) VALUES(1,123)")
        db.version=1;db.close()
        store=Store(context);val e=store.list().single()
        assertEquals("legacy",e.name);assertEquals(legacyDate,e.date);assertEquals(540,e.minuteOfDay);assertEquals(3,e.leadDays);assertEquals(Outcome.POSTED,e.outcome)
        assertEquals(Probe(123,ProbeStatus.PENDING),store.probe())
        assertEquals(Verdict.APPLIED,store.save("another",null,null,"Новое",date,0).verdict)
    }
}
