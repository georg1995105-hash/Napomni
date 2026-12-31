package pro.veor.d3reminder

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.media.*
import android.net.Uri
import android.os.*
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

private const val CONTROLS="alarm_controls_v1"
private const val IN_APP_CONTROLS="alarm_controls_in_app"
private const val STOP="pro.veor.d3reminder.STOP"
private const val ACTIVE_ID=21
private const val RING_MS=120_000L
private data class Session(val token:String,val title:String,val tags:Set<String>,val startedInApp:Boolean)
private val ringing=MutableStateFlow<Session?>(null)

@Composable
internal fun AlarmControls(ctx:Context) {
    val session by ringing.collectAsState()
    session?.takeIf { it.startedInApp }?.let { active ->
        AlertDialog(onDismissRequest={},title={Text("Будильник")},text={Text(active.title,maxLines=3)},
            confirmButton={Button(onClick={AlarmService.stop(ctx,active.token)}){Text("Остановить")}})
    }
}

@Composable
internal fun AlarmAction(ctx:Context,whenIdle:@Composable ()->Unit) {
    val session by ringing.collectAsState()
    val active=session
    if(active==null || active.startedInApp) whenIdle()
    else ExtendedFloatingActionButton(onClick={AlarmService.stop(ctx,active.token)}) {
        Text("Остановить",fontWeight=FontWeight.Bold)
    }
}

internal fun Context.canShowAlarm():Boolean =
    Build.VERSION.SDK_INT<34 || getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

// Only the app can start playback. A stale action cannot stop a later alarm.
class AlarmService : Service() {
    companion object {
        // Read and written only on the main thread.
        internal var mainVisible=false
        // If Android denies a background playback request, re-alert the same
        // reminder once via its original channel. Never resurrect a dismissed item.
        @SuppressLint("MissingPermission")
        fun fallback(ctx:Context,tags:Set<String>) {
            val nm=ctx.getSystemService(NotificationManager::class.java)
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching {
                    val current=nm.activeNotifications.firstOrNull { it.id==1 && it.tag in tags }
                    if(current!=null && nm.areNotificationsEnabled()) {
                        val normal=Notification.Builder.recoverBuilder(ctx,current.notification)
                            .setGroup(null).setGroupAlertBehavior(Notification.GROUP_ALERT_ALL)
                            .setOnlyAlertOnce(false).build()
                        nm.notify(current.tag,1,normal)
                    }
                }
            },350)
        }
        fun ring(ctx:Context,tags:List<String>,title:String):Boolean {
            if(tags.isEmpty())return false
            val intent=Intent(ctx,AlarmService::class.java)
                .putStringArrayListExtra("tags",ArrayList(tags)).putExtra("title",title)
            return runCatching { ctx.startForegroundService(intent)!=null }.getOrDefault(false)
        }
        fun cancel(ctx:Context,tag:String) {
            val current=ringing.value ?: return
            if(tag in current.tags) Handler(Looper.getMainLooper()).post {
                val live=ringing.value
                if(live?.token==current.token && tag in live.tags) {
                    if(live.tags.size==1) stop(ctx,live.token)
                    else ringing.value=live.copy(tags=live.tags-tag,title="Напоминания")
                }
            }
        }
        internal fun stop(ctx:Context,token:String) {
            if(ringing.value?.token==token)ctx.stopService(Intent(ctx,AlarmService::class.java))
        }
    }

    private val main=Handler(Looper.getMainLooper())
    private var player:MediaPlayer?=null
    private var request:AudioFocusRequest?=null
    private val attrs=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val expire=Runnable { stopSelf() }
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val old=ringing.value
        if(intent?.action==STOP) {
            if(old==null || intent.data?.schemeSpecificPart==old.token)stopSelf()
            return START_NOT_STICKY
        }
        val tags=intent?.getStringArrayListExtra("tags").orEmpty()
        if(tags.isEmpty()) { if(old==null)stopSelf();return START_NOT_STICKY }
        val session=if(old==null)Session(UUID.randomUUID().toString(),intent?.getStringExtra("title") ?: "Напоминание",tags.toSet(),
            mainVisible && !getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            else old.copy(title="Напоминания",tags=old.tags+tags)
        try {
            ringing.value=session
            startForeground(ACTIVE_ID,control(session))
            if(old==null || tags.any { it !in old.tags }) {
                main.removeCallbacks(expire)
                main.postDelayed(expire,RING_MS)
            }
            if(old==null) play()
        } catch (_:Exception) { failed() }
        return START_NOT_STICKY
    }
    private fun control(session:Session):Notification {
        val nm=getSystemService(NotificationManager::class.java)
        val inApp=session.startedInApp && mainVisible && !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val channel=if(inApp) IN_APP_CONTROLS else CONTROLS
        val importance=if(inApp) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH
        nm.createNotificationChannel(NotificationChannel(channel,if(inApp) "Остановка в приложении" else "Звонок будильника",importance).apply {
            setSound(null,null)
            lockscreenVisibility=Notification.VISIBILITY_PRIVATE
        })
        val uri=Uri.fromParts("napomni",session.token,null)
        val stop=PendingIntent.getService(this,0,Intent(this,AlarmService::class.java).setAction(STOP).setData(uri),PendingIntent.FLAG_IMMUTABLE)
        val show=PendingIntent.getActivity(this,0,Intent(this,AlarmActivity::class.java).setData(uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,channel).setSmallIcon(R.drawable.ic_notice)
            .setContentTitle("Звонит будильник").setContentText(if(session.tags.size>1) "Напоминания" else session.title)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(show).setDeleteIntent(stop).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,R.drawable.ic_notice),"Остановить",stop).build())
            .apply { if(!inApp && canShowAlarm())setFullScreenIntent(show,true) }.build()
    }
    private fun failed() {
        ringing.value?.let { fallback(applicationContext,it.tags) }
        stopSelf()
    }
    private fun play() {
        val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs).setOnAudioFocusChangeListener({ change ->
                if(change==AudioManager.AUDIOFOCUS_LOSS || change==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)stopSelf()
            },main).build()
        if(audio.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){failed();return}
        request=focus
        val p=MediaPlayer()
        player=p
        p.setAudioAttributes(attrs)
        p.setWakeMode(this,PowerManager.PARTIAL_WAKE_LOCK)
        p.setDataSource(this,RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
        p.isLooping=true
        p.setOnErrorListener { _,_,_ -> failed();true }
        p.setOnPreparedListener { prepared ->
            if(player===prepared)runCatching { prepared.start() }.onFailure { failed() }
        }
        p.prepareAsync()
    }
    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        player?.release()
        player=null
        request?.let { audio.abandonAudioFocusRequest(it) }
        ringing.value=null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

class AlarmActivity : ComponentActivity() {
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val token=intent.data?.schemeSpecificPart
        if(token==null || ringing.value?.token!=token) {finish();return}
        if(Build.VERSION.SDK_INT>=27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val session by ringing.collectAsState()
            LaunchedEffect(session) { if(session?.token!=token)finish() }
            val locked=getSystemService(KeyguardManager::class.java).isKeyguardLocked
            Surface(color=Color(0xFF0F1B2A),modifier=Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(28.dp),
                    verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                    Text("Напомни",color=Color(0xFFA8DBFF),fontSize=18.sp)
                    Spacer(Modifier.height(22.dp))
                    Text(if(locked)"Время напоминания" else session?.title.orEmpty(),color=Color.White,
                        fontSize=30.sp,lineHeight=38.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center,maxLines=4)
                    Spacer(Modifier.height(40.dp))
                    Button(onClick={AlarmService.stop(this@AlarmActivity,token);finish()},modifier=Modifier.fillMaxWidth().heightIn(min=64.dp),
                        colors=ButtonDefaults.buttonColors(containerColor=Color(0xFFA8DBFF),contentColor=Color(0xFF0F1B2A))) {
                        Text("Остановить",fontSize=20.sp,fontWeight=FontWeight.Bold)
                    }
                }
            }
        }
    }
}
