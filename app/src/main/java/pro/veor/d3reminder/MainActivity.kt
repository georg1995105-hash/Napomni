package pro.veor.d3reminder

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Night=Color(0xFF0F1B2A)
private val Panel=Color(0xFF192A3D)
private val Ink=Color(0xFFF3F7FC)
private val Muted=Color(0xFFB8CADA)
private val Ice=Color(0xFFA8DBFF)
private val Edge=Color(0xFF38546A)
internal val Blue=Color(0xFF61B4FF)
internal val ControlShape=RoundedCornerShape(12.dp)
internal fun controlBorder(enabled:Boolean)=BorderStroke(1.dp,if(enabled) Blue else Blue.copy(alpha=.36f))
private val Shape=RoundedCornerShape(22.dp)
private val ru=Locale.forLanguageTag("ru")
private val niceDate=DateTimeFormatter.ofPattern("d MMMM yyyy",ru)
private val dayNumber=DateTimeFormatter.ofPattern("dd",ru)
private val monthShort=DateTimeFormatter.ofPattern("MMM",ru)

class MainActivity : ComponentActivity() {
    private val engine by lazy { Engine.get(this) }
    private var target by mutableStateOf<Long?>(null)
    private var incoming by mutableStateOf<String?>(null)
    private val requestNotifications=registerForActivityResult(ActivityResultContracts.RequestPermission()) { engine.refresh() }
    private fun settings(intent: Intent) {
        try { startActivity(intent) }
        catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
        }
    }
    private fun notifications() {
        val prefs=getSharedPreferences("access",MODE_PRIVATE)
        if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean("asked",false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            prefs.edit().putBoolean("asked",true).apply()
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val nm=getSystemService(android.app.NotificationManager::class.java)
            val action=if(nm.areNotificationsEnabled()) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS
            settings(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE,packageName).putExtra(Settings.EXTRA_CHANNEL_ID,CHANNEL))
        }
    }
    private fun alarms() { if(Build.VERSION.SDK_INT>=31) settings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if(intent.action==Intent.ACTION_SEND) incoming=intent.sharedText()
        else target=intent.getLongExtra("entry",-1).takeIf { it>0 }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge(statusBarStyle=androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),navigationBarStyle=androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        incoming=if(savedInstanceState==null) intent.sharedText() else savedInstanceState.getString("incoming")
        target=(savedInstanceState?.getLong("pendingEntry",-1) ?:
            if(intent.action==Intent.ACTION_SEND) -1L else intent.getLongExtra("entry",-1)).takeIf{it>0}
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=Ice,onPrimary=Night,background=Night,surface=Panel,onSurface=Ink,
                onBackground=Ink,secondary=Ice,secondaryContainer=Blue,onSecondaryContainer=Night,
                onSurfaceVariant=Muted,outline=Blue,outlineVariant=Blue,surfaceVariant=Panel,surfaceTint=Color.Transparent,surfaceContainerHigh=Panel,surfaceContainer=Panel)) {
                Home(engine,target,{target=null},::notifications,::alarms,incoming,{incoming=null})
                AlarmControls(this@MainActivity)
            }
        }
    }
    override fun onResume() { super.onResume(); AlarmService.mainVisible=true; engine.refresh() }
    override fun onPause() { AlarmService.mainVisible=false; super.onPause() }
    override fun onSaveInstanceState(outState:Bundle) { outState.putString("incoming",incoming);outState.putLong("pendingEntry",target?:-1);super.onSaveInstanceState(outState) }
}

@Composable
private fun Home(engine:Engine,target:Long?,consume:()->Unit,notifications:()->Unit,alarms:()->Unit,
                 incoming:String?,received:()->Unit) {
    val s by engine.screen.collectAsState()
    var edit by rememberSaveable { mutableStateOf<Long?>(null) } // zero = new
    var access by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<Long?>(null) }
    var removeRevision by rememberSaveable { mutableStateOf<Long?>(null) }
    var removeToken by rememberSaveable { mutableStateOf<String?>(null) }
    val operations by engine.operations.collectAsState()
    var updates by rememberSaveable { mutableStateOf(false) }
    var command by rememberSaveable { mutableStateOf(false) }
    var shared by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by rememberSaveable { mutableStateOf<Bundle?>(null) }
    LaunchedEffect(incoming,s.loaded,command,edit,removing,target) {
        if(incoming!=null && s.loaded && !command && edit==null && removing==null && target==null) {
            access=false
            updates=false
            shared=incoming
            command=true
            received()
        }
    }
    if(command) CommandDialog(shared,s.rows,engine,operations,{command=false;shared=null}) { id,seed ->
        draft=seed
        edit=id
        command=false
        shared=null
    }
    LaunchedEffect(target,s.loaded,edit,removing,command) {
        if(target!=null && s.loaded && !command) {
            access=false
            updates=false
            // Defer opening another entry while the user is editing or confirming deletion.
            if(removing==null && (edit==null || edit==target)) {
                if(edit==null && s.rows.any{it.id==target}) {draft=null;edit=target}
                consume()
            }
        }
    }
    var backup by rememberSaveable { mutableStateOf(false) }
    if(updates) UpdateDialog(backup={ updates=false; backup=true }) { updates=false }
    if(backup) BackupDialog { backup=false }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(s) {
        while(true) {
            today=LocalDate.now()
            val midnight=today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant()
            kotlinx.coroutines.delay(Duration.between(Instant.now(),midnight).toMillis().coerceAtLeast(1000L))
        }
    }
    val soon=s.rows.firstOrNull { !it.date.isBefore(today) }
    var feed by rememberSaveable { mutableStateOf(false) }
    val sections=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val listState=androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(target,incoming) { if(target!=null || incoming!=null)feed=false }
    androidx.activity.compose.BackHandler(enabled=feed){feed=false}
    if(feed){
        sections.SaveableStateProvider("feed"){
            Feed(null,null){feed=false}
        }
        return
    }
    Scaffold(containerColor=Night,
        bottomBar={SectionTabs(false){feed=true}},
        floatingActionButton={
            AlarmAction(LocalContext.current) {
                Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                    FloatingActionButton(onClick={shared=null;command=true},containerColor=Panel,contentColor=Ice,
                        modifier=Modifier.semantics { contentDescription="Голосовая команда" }) { Mark("mic",Ice) }
                    ExtendedFloatingActionButton(onClick={draft=null;edit=0L},containerColor=Ice,contentColor=Night) { Text("+   Добавить срок",fontWeight=FontWeight.Bold) }
                }
            }
        }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding),state=listState,contentPadding=PaddingValues(start=20.dp,end=20.dp,top=18.dp,bottom=100.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                    Text(stringResource(R.string.app_name),fontSize=31.sp,lineHeight=36.sp,fontWeight=FontWeight.Bold,color=Ink,modifier=Modifier.weight(1f))
                    IconButton(onClick={updates=true},modifier=Modifier.semantics { contentDescription="Обновления" }) { Mark("update",Ice) }
                    IconButton(onClick={access=true},modifier=Modifier.semantics { contentDescription="Настройки уведомлений" }) { Mark("bell",Ice) }
                }
            }
            if(s.error!=null) item { Text(s.error!!,color=Color(0xFFFFB9AA));TextButton(onClick={engine.refresh()}) { Text("Повторить") } }
            if(s.loaded && (!s.notifications || !s.exact || s.restricted)) item {
                Surface(shape=Shape,color=Panel,border=BorderStroke(1.dp,Edge)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(when { !s.notifications -> "Уведомления выключены"; s.timing==Timing.UNKNOWN -> "Расписание не подтверждено"; s.restricted -> "Фоновая работа ограничена"; else -> "Для будильника нужно разрешение" },fontWeight=FontWeight.SemiBold)
                        Text(when { !s.notifications -> "Разрешите уведомления, чтобы телефон напомнил о сроке."; s.timing==Timing.UNKNOWN -> "Проверьте системные настройки и повторите обновление."; s.restricted -> "Проверьте ограничения батареи в настройках Android. Сигнал может задержаться."; else -> "Без него придёт обычное уведомление, возможно с задержкой." },color=Muted)
                        TextButton(onClick=when { !s.notifications -> notifications; s.timing==Timing.UNKNOWN || s.restricted -> ({access=true}); else -> alarms }) { Text(when { !s.notifications -> "Включить уведомления"; s.timing==Timing.UNKNOWN || s.restricted -> "Проверить сигнал"; else -> "Настроить точное время" }) }
                    }
                }
            }
            if(s.loaded) item {
                val frame=Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(Color(0xFF274861),Color(0xFF172E43))),Shape).border(1.dp,Edge,Shape)
                Column((if(soon!=null) frame.clickable(onClickLabel="Изменить ближайший срок") {draft=null;edit=soon.id} else frame).padding(22.dp), verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(when { soon!=null -> "БЛИЖАЙШИЙ СРОК"; s.rows.isEmpty() -> "НАПОМИНАНИЯ"; else -> "ПРОШЕДШИЕ СРОКИ" },color=Ice,fontSize=12.sp,letterSpacing=1.5.sp,fontWeight=FontWeight.Bold)
                    Text(soon?.name ?: if(s.rows.isEmpty()) "Что не забыть?" else "Все сроки прошли",fontSize=26.sp,lineHeight=30.sp,fontWeight=FontWeight.SemiBold,color=Ink)
                    if(soon!=null) DeadlineBadge(soon.date,today)
                    Text(soon?.date?.format(niceDate) ?: if(s.rows.isEmpty()) "Укажите название и дату. Выберите, за сколько дней напомнить." else "Откройте запись, чтобы продлить срок.",color=Muted)
                }
            }
            if(s.rows.isNotEmpty()) item { Text("Все сроки · ${s.rows.size}",color=Muted,modifier=Modifier.padding(top=6.dp),fontWeight=FontWeight.Medium) }
            items(s.rows,key={it.id}) { e ->
                Surface(onClick={draft=null;edit=e.id},shape=Shape,color=Panel,border=BorderStroke(1.dp,Edge.copy(alpha=.65f))) {
                    Row(Modifier.fillMaxWidth().padding(14.dp),horizontalArrangement=Arrangement.spacedBy(16.dp),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.widthIn(min=45.dp),horizontalAlignment=Alignment.CenterHorizontally){
                            Text(e.date.format(dayNumber),fontSize=24.sp,fontWeight=FontWeight.Bold,color=Ice)
                            Text(e.date.format(monthShort),fontSize=12.sp,color=Muted)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(e.name,color=Ink,fontWeight=FontWeight.SemiBold)
                            DeadlineBadge(e.date,today)
                            Text("Срок: ${e.date.format(formatDate)}",color=Muted,fontSize=13.sp,lineHeight=18.sp)
                            val localTrigger=Policy.trigger(e.date,ZoneId.systemDefault(),e.leadDays,e.minuteOfDay).atZone(ZoneId.systemDefault())
                            val text=when {
                                e.outcome==Outcome.MISSED -> "Срок пропущен · без сигнала"
                                e.outcome==Outcome.POSTED -> if(e.date<today) "Срок прошёл · уведомление отправлено" else "Уведомление отправлено"
                                e.date<today -> "Срок прошёл · без сигнала"
                                !s.notifications -> "Уведомления выключены"
                                s.timing==Timing.UNKNOWN -> "Расписание не подтверждено"
                                else -> "Напомнить: ${localTrigger.format(formatDate)} · " + (if(s.exact) "" else "около ") + timeLabel(localTrigger.hour*60+localTrigger.minute)
                            }
                            Text(text,color=Muted,fontSize=13.sp,lineHeight=18.sp)
                        }
                    }
                }
            }
        }
    }
    if(access) AlertDialog(onDismissRequest={access=false},title={Text("Будильник")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(when {
                !s.notifications -> "Разрешите уведомления в настройках телефона."
                s.restricted -> "Телефон ограничивает работу приложения в фоне."
                s.timing==Timing.UNKNOWN -> "Не удалось проверить расписание."
                !s.exact -> "Без разрешения на точное время придёт обычное уведомление с возможной задержкой."
                else -> "Звонок до нажатия «Остановить» или до истечения двух минут с последнего сигнала."
            },color=Muted)
            val ctx=LocalContext.current
            val volume=ctx.getSystemService(android.media.AudioManager::class.java).getStreamVolume(android.media.AudioManager.STREAM_ALARM)
            Text(if(volume==0)"Громкость будильника на нуле" else "Используется громкость будильника.",color=if(volume==0)Color(0xFFFFB9AA) else Muted)
            if(Build.VERSION.SDK_INT>=34 && !ctx.canShowAlarm()) {
                TextButton(onClick={runCatching {ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,Uri.parse("package:"+ctx.packageName)))}
                    .onFailure {ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+ctx.packageName)))} }) { Text("Показывать на экране блокировки") }
            }
            TextButton(onClick=notifications) { Text(if(s.notifications) "Звук и уведомления" else "Включить уведомления") }
            if(!s.exact) TextButton(onClick=alarms) {Text("Настроить точное время")}
            HorizontalDivider(color=Edge)
            if(s.probe?.status==ProbeStatus.PENDING) {
                Text("Проверка назначена",color=Ice)
                TextButton(onClick={engine.cancelTest()}) { Text("Отменить проверку") }
            } else {
                OutlinedButton(onClick={engine.test()},enabled=s.notifications,modifier=Modifier.fillMaxWidth(),
                    shape=ControlShape,border=controlBorder(s.notifications)) { Text("Проверка через минуту") }
                if(s.probe?.status==ProbeStatus.POSTED) Text("Проверочное уведомление отправлено",color=Muted)
                if(s.probe?.status==ProbeStatus.MISSED) Text("Проверка пропущена",color=Muted)
            }
        }
    },confirmButton={TextButton(onClick={access=false}) {Text("Закрыть")}})
    edit?.let { token ->
        val entry=s.rows.firstOrNull{it.id==token}
        if(token==0L || entry!=null) key(token) {
            Editor(entry,draft,{edit=null;draft=null},{ originalRevision -> entry?.let { removing=it.id;removeRevision=originalRevision;removeToken=java.util.UUID.randomUUID().toString() }},engine,operations)
        } else if(s.loaded && removing!=token) {
            AlertDialog(onDismissRequest={edit=null},title={Text("Срок уже удалён")},confirmButton={TextButton(onClick={edit=null}){Text("Закрыть")}})
        }
    }
    removing?.let { id ->
        val token=removeToken
        val rev=removeRevision
        val status=token?.let{operations[it]}
        LaunchedEffect(status) { if(status==OperationState.SAVED) {removing=null;edit=null;draft=null;removeToken=null} }
        AlertDialog(onDismissRequest={if(status!=OperationState.RUNNING) removing=null},title={Text("Удалить срок?")},
            text={Text(when(status) { OperationState.FAILED -> "Не удалось удалить. Повторите."; OperationState.STALE -> "Срок изменился. Откройте его заново."; else -> "Уведомление для «${s.rows.firstOrNull{it.id==id}?.name.orEmpty()}» будет отменено." })},
            confirmButton={TextButton(enabled=token!=null && rev!=null && status!=OperationState.RUNNING && status!=OperationState.STALE,onClick={if(token!=null && rev!=null) engine.remove(token,id,rev)}){Text(if(status==OperationState.RUNNING) "Удаление…" else "Удалить",color=Color(0xFFFFB9AA))}},
            dismissButton={TextButton(onClick={removing=null},enabled=status!=OperationState.RUNNING){Text("Отмена")}})
    }
}
@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable
private fun Editor(entry:Entry?,draft:Bundle?,close:()->Unit,remove:(Long)->Unit,engine:Engine,operations:Map<String,OperationState>) {
    var name by rememberSaveable { mutableStateOf(draft?.getString("title") ?: entry?.name ?: "") }
    var day by rememberSaveable { mutableLongStateOf(draft?.takeIf{it.containsKey("day")}?.getLong("day") ?: (entry?.date ?: LocalDate.now().plusDays(7)).toEpochDay()) }
    var minute by rememberSaveable { mutableIntStateOf(draft?.getInt("minute") ?: entry?.minuteOfDay ?: Policy.DEFAULT_MINUTE) }
    var choosingTime by rememberSaveable { mutableStateOf(false) }
    var picker by rememberSaveable { mutableStateOf(false) }
    var dated by rememberSaveable { mutableStateOf(draft==null || draft.containsKey("day")) }
    val startLead=draft?.getInt("lead") ?: entry?.leadDays ?: Policy.DEFAULT_LEAD
    var custom by rememberSaveable { mutableStateOf(startLead !in listOf(0,1,3,7)) }
    var leadText by rememberSaveable { mutableStateOf(startLead.toString()) }
    var previousPreset by rememberSaveable { mutableIntStateOf(if(custom) Policy.DEFAULT_LEAD else leadText.toIntOrNull() ?: Policy.DEFAULT_LEAD) }
    val lead=leadText.toIntOrNull()?.takeIf{it in 0..Policy.MAX_LEAD}
    val token=rememberSaveable { java.util.UUID.randomUUID().toString() }
    // rememberSaveable's value must be non-null; revision zero is reserved for a new draft.
    val savedRevision: Long=rememberSaveable { draft?.getLong("revision") ?: entry?.revision ?: 0L }
    val startRevision: Long?=savedRevision.takeIf { it>0L }
    val op=operations[token]
    val saving=op==OperationState.RUNNING
    LaunchedEffect(op) { if(op==OperationState.SAVED) close() }
    val date=LocalDate.ofEpochDay(day); val valid=dated && name.isNotBlank() && lead!=null && (!date.isBefore(LocalDate.now()) || (entry!=null && entry.date==date && entry.leadDays==lead && entry.minuteOfDay==minute))
    AlertDialog(onDismissRequest={if(!saving) close()},title={Text(if(entry==null) "Новый срок" else "Изменить срок")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(shape=ControlShape,value=name,onValueChange={if(it.length<=160) name=it},label={Text("Название")},placeholder={Text("Например, хостинг")},singleLine=true,enabled=!saving,
                modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.Sentences))
            OutlinedButton(onClick={picker=true},enabled=!saving,modifier=Modifier.fillMaxWidth(),shape=ControlShape,border=controlBorder(!saving)) { Text(if(dated) "Дата: ${date.format(niceDate)}" else "Выбрать дату") }
            OutlinedButton(onClick={choosingTime=true},enabled=!saving,modifier=Modifier.fillMaxWidth(),shape=ControlShape,border=controlBorder(!saving)) {
                Mark("clock",Ice,18)
                Spacer(Modifier.width(8.dp))
                Text("Будильник в "+timeLabel(minute))
            }
            Text("За сколько дней напомнить",fontWeight=FontWeight.Medium)
            FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf(0,1,3,7).forEach { n ->
                    FilterChip(shape=ControlShape,border=controlBorder(!saving),selected=!custom && lead==n,onClick={previousPreset=n;custom=false;leadText=n.toString()},enabled=!saving,
                        label={Text(if(n==0) "В срок" else n.toString())},modifier=Modifier.semantics{contentDescription=if(n==0)"В день срока" else "За $n дн."})
                }
            }
            TextButton(onClick={custom=!custom;if(!custom) leadText=previousPreset.toString()},enabled=!saving){Text(if(custom) "Использовать обычный выбор" else "Другое число дней")}
            if(custom) OutlinedTextField(shape=ControlShape,value=leadText,onValueChange={if(it.length<=3 && it.all(Char::isDigit)) leadText=it},
                modifier=Modifier.fillMaxWidth(),label={Text("Дней до срока (0–365)")},singleLine=true,enabled=!saving,isError=lead==null,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
            val zone=ZoneId.systemDefault()
            val remind=lead?.let{Policy.trigger(date,zone,it,minute)}?.atZone(zone)
            Text(when {
                !dated -> "Укажите дату срока."
                lead==null || remind==null -> "Введите число дней от 0 до 365."
                date<LocalDate.now() && (entry==null || Policy.changed(entry,date,lead,minute)) -> "Выберите сегодня или более позднюю дату."
                entry?.outcome==Outcome.POSTED && entry.date==date && entry.leadDays==lead && entry.minuteOfDay==minute -> "Для этой даты уведомление уже отправлено."
                entry?.outcome==Outcome.MISSED && entry.date==date && entry.leadDays==lead && entry.minuteOfDay==minute -> "Для прежнего срока сигнал пропущен. Выберите новую дату."
                !Instant.now().isBefore(remind.toInstant()) -> "Выбранное время уже прошло. Напомним сразу после сохранения, если уведомления включены."
                else -> "Напоминание: ${remind.format(niceDate)} в ${timeLabel(remind.hour*60+remind.minute)}"
            },color=Muted)
            if(valid && entry!=null && lead!=null && entry.outcome!=Outcome.PENDING && Policy.changed(entry,date,lead,minute)) Text("Сохраните изменения, чтобы напомнить ещё раз.",color=Muted)
            if(entry!=null && startRevision!=null) TextButton(onClick={ remove(startRevision) },enabled=!saving) { Text("Удалить срок",color=Color(0xFFFFB9AA)) }
            if(op==OperationState.FAILED) Text("Не удалось сохранить. Проверьте дату и повторите.",color=Color(0xFFFFB9AA))
            if(op==OperationState.STALE) Text("Срок уже изменён. Закройте и откройте его снова.",color=Color(0xFFFFB9AA))
        }
    },confirmButton={Button(shape=ControlShape,enabled=valid && !saving && op!=OperationState.STALE,onClick={
        if(lead!=null) engine.save(token,entry?.id,startRevision,name,date,lead,minute)
    }) {Text(if(saving) "Сохранение…" else "Сохранить")}},dismissButton={TextButton(onClick=close,enabled=!saving){Text("Отмена")}})
    if(choosingTime) {
        val state=rememberTimePickerState(initialHour=minute/60,initialMinute=minute%60,is24Hour=true)
        AlertDialog(onDismissRequest={choosingTime=false},title={Text("Время напоминания")},text={
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
                TimeInput(state=state)
            }
        },confirmButton={TextButton(onClick={
            minute=state.hour*60+state.minute
            choosingTime=false
        }){Text("Готово")}},dismissButton={TextButton(onClick={choosingTime=false}){Text("Отмена")}})
    }
    if(picker) {
        // Material date picker epoch is UTC midnight, not midnight in the device zone.
        val state=rememberDatePickerState(initialSelectedDateMillis=date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates=remember { object:SelectableDates {
                override fun isSelectableDate(utcTimeMillis:Long)=!Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().isBefore(LocalDate.now())
            }})
        DatePickerDialog(onDismissRequest={picker=false},confirmButton={TextButton(enabled=state.selectedDateMillis!=null,onClick={
            state.selectedDateMillis?.let { day=Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay();dated=true };picker=false
        }) {Text("Выбрать")}},dismissButton={TextButton(onClick={picker=false}){Text("Отмена")}}) { DatePicker(state=state) }
    }
}

@Composable
private fun DeadlineBadge(day:LocalDate,today:LocalDate) {
    val days=day.toEpochDay()-today.toEpochDay()
    val tint=when(urgency(days)) {
        Urgency.DISTANT -> Blue
        Urgency.WEEK -> Color(0xFFFFDA64)
        Urgency.SOON -> Color(0xFFFFA457)
        Urgency.DUE -> Color(0xFFFF808A)
    }
    val label=when {
        days<0 -> "Просрочено · ${-days} дн."
        days==0L -> "Сегодня"
        days==1L -> "Завтра"
        else -> "Осталось · $days дн."
    }
    Surface(color=tint.copy(alpha=.12f),shape=RoundedCornerShape(8.dp),modifier=Modifier.padding(vertical=4.dp)) {
        Text(label,modifier=Modifier.padding(horizontal=8.dp,vertical=3.dp),color=tint,fontSize=13.sp,lineHeight=18.sp,fontWeight=FontWeight.SemiBold)
    }
}

internal fun timeLabel(minutes:Int) = "%02d:%02d".format(Locale.ROOT,minutes/60,minutes%60)

@Composable
internal fun Mark(kind:String,tint:Color,side:Int=24) {
    Canvas(Modifier.size(side.dp)) {
        val u=size.minDimension/24f
        fun p(x:Int,y:Int)=Offset(x*u,y*u)
        fun line(x:Int,y:Int,x2:Int,y2:Int)=drawLine(tint,p(x,y),p(x2,y2),2*u,StrokeCap.Round)
        val stroke=Stroke(width=2*u,cap=StrokeCap.Round)
        when(kind) {
            "update" -> { line(12,3,12,15);line(7,10,12,15);line(12,15,17,10);line(4,17,4,21);line(4,21,20,21);line(20,21,20,17) }
            "mic" -> {
                drawRoundRect(tint,p(9,2),Size(6*u,12*u),androidx.compose.ui.geometry.CornerRadius(3*u,3*u),style=stroke)
                drawArc(tint,0f,180f,false,p(5,4),Size(14*u,14*u),style=stroke)
                line(12,18,12,22);line(9,22,15,22)
            }
            "clock" -> { drawCircle(tint,9*u,style=stroke);line(12,7,12,12);line(12,12,16,14) }
            "bell" -> {
                drawArc(tint,180f,180f,false,p(6,4),Size(12*u,12*u),style=stroke)
                line(12,2,12,4);line(6,10,6,13);line(18,10,18,13)
                line(6,13,4,17);line(18,13,20,17);line(4,17,20,17)
                drawArc(tint,25f,130f,false,p(10,18),Size(4*u,4*u),style=stroke)
            }
            else -> Unit
        }
    }
}
