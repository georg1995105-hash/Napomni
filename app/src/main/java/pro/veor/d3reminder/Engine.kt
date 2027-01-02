package pro.veor.d3reminder

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val CHANNEL = "due_dates_v1"
private const val EXACT = "pro.veor.d3reminder.DELIVER"
private const val BACKUP = "pro.veor.d3reminder.APPROX"
private const val RECOVERY = "pro.veor.d3reminder.RECOVERY"
internal val formatDate: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
internal enum class Timing { EXACT, APPROXIMATE, UNKNOWN }
internal enum class OperationState { RUNNING, SAVED, STALE, FAILED }
internal data class Screen(
    val rows: List<Entry> = emptyList(), val loaded: Boolean = false,
    val timing: Timing = Timing.UNKNOWN, val notifications: Boolean = false,
    val probe: Probe? = null, val restricted:Boolean=false, val error: String? = null
) { val exact get()=timing==Timing.EXACT }
internal class Engine private constructor(private val ctx: Context) {
    companion object {
        @Volatile private var instance: Engine? = null
        fun get(context: Context): Engine = instance ?: synchronized(this) {
            instance ?: Engine(context.applicationContext).also { instance = it }
        }
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val db = Store(ctx)
    private val clock = ctx.getSystemService(AlarmManager::class.java)
    private val notices = ctx.getSystemService(NotificationManager::class.java)
    private val am = ctx.getSystemService(ActivityManager::class.java)
    private val snapshot = MutableStateFlow(Screen())
    val screen = snapshot.asStateFlow()
    private val ops=MutableStateFlow<Map<String,OperationState>>(emptyMap())
    val operations=ops.asStateFlow()
    @Synchronized private fun operation(token:String,state:OperationState) {
        val updated = LinkedHashMap(ops.value)
        updated[token] = state
        // Receipts in SQLite still protect a replay after this UI cache expires.
        if (updated.size > 128) {
            val oldest = updated.entries.firstOrNull { it.key != token && it.value != OperationState.RUNNING }
            if (oldest != null) updated.remove(oldest.key)
        }
        ops.value = updated
    }
    @Synchronized private fun begin(token:String):Boolean {
        if(ops.value[token]==OperationState.RUNNING || ops.value[token]==OperationState.SAVED) return false
        operation(token,OperationState.RUNNING)
        return true
    }
    private fun work(done: (() -> Unit)? = null, recovered:Boolean=false, token:String?=null, scheduled:Boolean=false, mutate: () -> Verdict = { Verdict.APPLIED }) {
        worker.execute {
            var result:Verdict?=null
            try {
                channel()
                // One bounded, distinct one-shot guard covers the gap between a durable
                // write / consumed callback and rescheduling. It cannot recursively arm itself.
                if(!recovered) try { clock.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,System.currentTimeMillis()+180_000L,ticket(RECOVERY,3)) }
                    catch(_:Exception) { /* persist regardless; scheduling below reports failure */ }
                result=mutate()
                if(reconcile(scheduled)) clock.cancel(ticket(RECOVERY,3))
            } catch (_: Exception) {
                // A durable save succeeded even if the subsequent OS alarm call failed.
                // Re-read durable rows; never present the old schedule as confirmed.
                val old=snapshot.value
                val actual=runCatching { db.list() }
                snapshot.value=Screen(
                    rows=actual.getOrElse{old.rows},loaded=actual.isSuccess || old.loaded,
                    timing=Timing.UNKNOWN, notifications=runCatching { allowed() }.getOrDefault(false),
                    probe=runCatching { db.probe() }.getOrNull(),restricted=restricted(),
                    error="Не удалось подтвердить расписание Android. Проверьте сигнал и повторите обновление."
                )
            } finally {
                if(token!=null) operation(token,when(result){Verdict.APPLIED->OperationState.SAVED;Verdict.STALE->OperationState.STALE;null->OperationState.FAILED})
                done?.invoke()
            }
        }
    }
    // Called from backup IO only. Serialize just the durable merge with other
    // alarm mutations. Decryption and archive staging stay off this executor.
    fun commitRestore(merge: () -> Int): Int {
        val future = worker.submit(java.util.concurrent.Callable {
            clock.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 180_000L, ticket(RECOVERY,3))
            try { merge() } finally { refresh() }
        })
        // Do not release the publication gate while a submitted merge still owns
        // the staged files, even if the submitting thread is interrupted.
        var interrupted = false
        try {
            while (true) {
                try { return future.get() }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun refresh(done: (() -> Unit)? = null, recovered:Boolean=false,scheduled:Boolean=false) = work(done,recovered,scheduled=scheduled)
    fun save(token:String,id: Long?, revision:Long?, name: String, date: LocalDate, lead:Int,
             minuteOfDay:Int=Policy.DEFAULT_MINUTE) {
        if(!begin(token)) return
        work(token=token) {
            require(name.trim().length in 1..160 && lead in 0..Policy.MAX_LEAD)
            db.save(token,id,revision,name.trim(),date,lead,minuteOfDay).verdict
        }
    }
    fun remove(token:String,id: Long,rev:Long) {
        if(!begin(token)) return
        work(token=token) { db.delete(token,id,rev).verdict }
    }
    fun test() = work {
        if (allowed()) db.startProbe(System.currentTimeMillis()+60_000L)
        Verdict.APPLIED
    }
    fun cancelTest() = work {
        db.clearProbe()
        Verdict.APPLIED
    }
    private fun channel() {
        val ch=NotificationChannel(CHANNEL,"Сроки и напоминания",NotificationManager.IMPORTANCE_HIGH)
        ch.description="Сигнал за выбранное число календарных дней до срока"
        ch.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        ch.enableVibration(false)
        ch.lockscreenVisibility=Notification.VISIBILITY_PRIVATE
        notices.createNotificationChannel(ch)
    }
    private fun allowed(): Boolean = (Build.VERSION.SDK_INT < 33 ||
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED) &&
        notices.areNotificationsEnabled() && notices.getNotificationChannel(CHANNEL)?.importance?.let { it > NotificationManager.IMPORTANCE_NONE } == true
    private fun exact(): Boolean = Build.VERSION.SDK_INT < 31 || clock.canScheduleExactAlarms()
    private fun restricted():Boolean = Build.VERSION.SDK_INT>=28 && am.isBackgroundRestricted
    private fun ticket(action: String, request: Int) = PendingIntent.getBroadcast(ctx,request,Intent(ctx,ClockReceiver::class.java).setAction(action),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    @SuppressLint("ScheduleExactAlarm")
    private fun arm(next: Long?): Timing {
        val exactTicket = ticket(EXACT,1)
        val guard = ticket(BACKUP,2)
        if (next == null) { clock.cancel(exactTicket); clock.cancel(guard); return if(exact()) Timing.EXACT else Timing.APPROXIMATE }
        if (exact()) {
            clock.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next+120_000L,guard)
            try {
                if(allowed()) {
                    val open=PendingIntent.getActivity(ctx,12,Intent(ctx,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
                    clock.setAlarmClock(AlarmManager.AlarmClockInfo(next,open),exactTicket)
                } else clock.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next,exactTicket)
                return Timing.EXACT
            }
            catch (_: SecurityException) { /* revoked after canScheduleExactAlarms */ }
        }
        clock.cancel(exactTicket)
        clock.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next,guard)
        return Timing.APPROXIMATE
    }
    private fun tag(e:Entry) = e.notificationTag()
    @SuppressLint("MissingPermission")
    private fun post(tag: String, title: String, body: String, id: Long?, ringing:Boolean): Submission {
        if (!allowed()) return Submission.BLOCKED
        // A crash after enqueue but before the SQLite terminal marker may replay.
        // An existing notification for this occurrence proves a previous submission.
        if(notices.activeNotifications.any{it.tag==tag && it.id==1}) return Submission.ACCEPTED
        val open=Intent(ctx,MainActivity::class.java).apply {
            data=android.net.Uri.parse(if(id==null) "d3:home" else "d3:entry/$id")
            putExtra("entry",id ?: -1); flags=Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tap=PendingIntent.getActivity(ctx,0,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n=Notification.Builder(ctx,CHANNEL).setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(tap).setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                // A grouped child is silent. The active alarm owns audio and the stop action.
                if(ringing)setGroup("napomni.ringing").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            }
            .setCategory(Notification.CATEGORY_ALARM).setAutoCancel(true).setOnlyAlertOnce(true).build()
        // notify is asynchronous/void. This is a submission while both permission
        // checks allow it, never a proof of audible or viewed delivery.
        return submitNotice(::allowed) { notices.notify(tag,1,n) }
    }
    private fun reconcile(scheduled:Boolean):Boolean {
        val now=Instant.now();val zone=ZoneId.systemDefault()
        val rows=db.list();val probe=db.probe()
        // Cancel the exact old generation even if Android has not exposed it in
        // activeNotifications yet. A durable queue survives process interruption.
        var cancelError=false
        var retryNotice=false
        fun accepted(result: Submission): Boolean {
            if (result == Submission.RETRY) retryNotice = true
            return result == Submission.ACCEPTED
        }
        for(oldTag in db.pendingCancellations()) {
            try { AlarmService.cancel(ctx,oldTag);notices.cancel(oldTag,1);db.cancelled(oldTag) }
            catch(_:Exception){cancelError=true}
        }
        val valid=rows.mapTo(HashSet()){tag(it)}
        try {
            notices.activeNotifications.filter { it.tag?.startsWith("entry:")==true && it.tag !in valid }
                .forEach { AlarmService.cancel(ctx,it.tag.orEmpty());notices.cancel(it.tag,it.id) }
        } catch(_:Exception){cancelError=true}
        val pendingRows=rows.filter{it.outcome==Outcome.PENDING}
        fun wake(e:Entry):Long?=when(Policy.phase(e,now,zone)) {
            Phase.FUTURE -> Policy.trigger(e.date,zone,e.leadDays,e.minuteOfDay).toEpochMilli()
            Phase.DUE -> e.date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            else -> null
        }
        val probeExpiry=probe?.let{it.at+86_400_000L}
        fun probeWake(p:Probe?):Long?=when {
            p?.status!=ProbeStatus.PENDING -> null
            p.at>now.toEpochMilli() -> p.at
            probeExpiry!=null && probeExpiry>now.toEpochMilli() -> probeExpiry
            else -> null
        }
        // Arm future entries before notification side effects. Keep expiry checks
        // for blocked due rows; recalculate after terminal markers.
        lateinit var finalRows:List<Entry>
        var finalProbe:Probe?=null
        val toRing=linkedMapOf<String,String>()
        fun deliver(key:String,title:String,body:String,id:Long?,dueAt:Long):Boolean {
            // No surprise siren when restoring history, granting access, or editing overdue dates.
            val fresh=scheduled && exact() && now.toEpochMilli()-dueAt in 0L..300_000L
            val existing=fresh && notices.activeNotifications.any { it.tag==key && it.id==1 }
            val submitted=accepted(post(key,title,body,id,fresh))
            if(submitted && fresh && !existing)toRing[key]=title
            return submitted
        }
        val timing=schedulePass(
            prearm={ arm((pendingRows.mapNotNull(::wake)+listOfNotNull(probeWake(probe))).minOrNull()) },
            processDue={
                for(e in pendingRows) when(Policy.phase(e,now,zone)) {
                    Phase.EXPIRED -> db.mark(e,Outcome.MISSED)
                    Phase.DUE -> if(deliver(tag(e),e.name,"Срок: ${e.date.format(formatDate)}",e.id,
                        Policy.trigger(e.date,zone,e.leadDays,e.minuteOfDay).toEpochMilli()))
                        db.mark(e,Outcome.POSTED)
                    else -> Unit
                }
                if(probe?.status==ProbeStatus.PENDING && probe.at<=now.toEpochMilli()) {
                    if(probeExpiry!=null && probeExpiry<=now.toEpochMilli()) db.markProbe(probe,ProbeStatus.MISSED)
                    else if(deliver("test:${probe.at}","Проверка напоминания","Проверка будильника «Напомни».",null,probe.at)) db.markProbe(probe,ProbeStatus.POSTED)
                }
                if(toRing.isNotEmpty() && allowed()) {
                    val title=toRing.values.singleOrNull() ?: "Напоминаний: "+toRing.size
                    if(!AlarmService.ring(ctx,toRing.keys.toList(),title))AlarmService.fallback(ctx,toRing.keys.toSet())
                }
                finalRows=db.list()
                finalProbe=db.probe()
                val validTest=finalProbe?.let{"test:${it.at}"}
                try {
                    notices.activeNotifications.filter{it.tag?.startsWith("test:")==true && it.tag!=validTest}
                        .forEach{AlarmService.cancel(ctx,it.tag.orEmpty());notices.cancel(it.tag,it.id)}
                } catch(_:Exception){cancelError=true}
            },
            finalArm={
                val next=(finalRows.filter{it.outcome==Outcome.PENDING}.mapNotNull(::wake)+listOfNotNull(probeWake(finalProbe))).minOrNull()
                arm(next)
            },
            unknown=Timing.UNKNOWN
        )
        val error=when {
            timing==Timing.UNKNOWN -> "Не удалось подтвердить расписание Android. Проверьте сигнал и повторите обновление."
            retryNotice -> "Android не принял уведомление. Проверьте разрешения и повторите отправку."
            cancelError -> "Android не подтвердил отмену прежнего сигнала. Повторите обновление."
            else -> null
        }
        snapshot.value=Screen(finalRows,true,timing,allowed(),finalProbe,restricted(),error)
        return error==null
    }
}
class ClockReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if(intent.action !in setOf(EXACT,BACKUP,RECOVERY,Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,Intent.ACTION_TIMEZONE_CHANGED,
                "android.app.action.APP_BLOCK_STATE_CHANGED","android.app.action.NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED",
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED")) return
        val pending=goAsync()
        Engine.get(context).refresh({ pending.finish() }, intent.action==RECOVERY,intent.action==EXACT || intent.action==BACKUP || intent.action==RECOVERY)
    }
}
