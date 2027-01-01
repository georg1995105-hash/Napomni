package pro.veor.d3reminder

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.math.*
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalDateTime

internal fun Intent.sharedText():String? {
    if(action!=Intent.ACTION_SEND || type?.startsWith("text/")!=true) return null
    return runCatching {
        val content=getCharSequenceExtra(Intent.EXTRA_TEXT) ?: clipData?.takeIf { it.itemCount>0 }?.getItemAt(0)?.text
        content?.take(4096)?.toString()?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

internal fun Command.draft(row:Entry?)=Bundle().apply {
    putString("title",row?.name ?: title.take(160))
    target(row)?.let { putLong("day",it.toEpochDay()) }
    putInt("minute",minute ?: row?.minuteOfDay ?: Policy.DEFAULT_MINUTE)
    putInt("lead",effectiveLead(row))
    if(row!=null) putLong("revision",row.revision)
}

@Composable
private fun Wave(session:Dictation) {
    Canvas(Modifier.fillMaxWidth().height(64.dp)) {
        val step=size.width/33
        for(i in 0..32) {
            val x=(i+.5f)*step
            val weight=1f-abs(i-16)/20f
            val amplitude=if(session.finishing) .08f else session.level
            val height=2.dp.toPx()+weight*size.height*.45f*amplitude*(.55f+.45f*abs(sin(i*1.9f)))
            drawLine(Blue.copy(alpha=.45f+.55f*weight),Offset(x,center.y-height),
                Offset(x,center.y+height),step*.53f,StrokeCap.Round)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CommandDialog(shared:String?,rows:List<Entry>,engine:Engine,operations:Map<String,OperationState>,
                           close:()->Unit,review:(Long,Bundle)->Unit) {
    val context=LocalContext.current
    val owner=LocalActivity.current as ComponentActivity
    val voice=remember { Dictation(context.applicationContext) }
    var spokenAt by rememberSaveable { mutableStateOf(LocalDateTime.now().toString()) }
    var phrase by rememberSaveable { mutableStateOf(shared.orEmpty()) }
    var choices by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable(phrase) { mutableStateOf<Long?>(null) }
    var firstLaunch by rememberSaveable { mutableStateOf(shared==null) }
    var service by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val token=rememberSaveable { UUID.randomUUID().toString() }
    val op=operations[token]
    val saving=op==OperationState.RUNNING
    val locked=saving || op==OperationState.STALE || op==OperationState.SAVED
    LaunchedEffect(op) { if(op==OperationState.SAVED) close() }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if(allowed) pending=true else voice.permissionDenied()
    }
    DisposableEffect(owner,voice) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) resumed=true
            if(event==Lifecycle.Event.ON_PAUSE || event==Lifecycle.Event.ON_STOP) {
                resumed=false
                pending=false
                voice.cancel()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer);voice.cancel() }
    }
    fun speak(useService:Boolean=false) {
        if(locked || shared!=null || voice.listening || !resumed) return
        phrase=""
        choices=arrayListOf()
        expanded=false
        selected=null
        service=useService
        if(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
            pending=true
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(resumed,pending) {
        if(!resumed || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        if(firstLaunch) { firstLaunch=false;speak() }
        if(pending && !locked && shared==null) {
            pending=false
            voice.start(service,rows.take(25).map { it.name }) { results ->
                val heard=LocalDateTime.now()
                spokenAt=heard.toString()
                val ranked=rankSpeech(results,rows,heard)
                choices=ArrayList(ranked)
                expanded=false
                phrase=ranked.first()
                selected=null
            }
        }
    }
    val now=remember(spokenAt,phrase) { if(phrase in choices) LocalDateTime.parse(spokenAt) else LocalDateTime.now() }
    var hour by rememberSaveable(phrase,spokenAt) { mutableStateOf<Int?>(null) }
    val parsed=remember(phrase,shared,now) { Commands.parse(phrase,shared!=null,now) }
    val cmd=if(parsed.hourChoice && hour!=null) parsed.copy(minute=hour) else parsed
    val matches=remember(cmd,rows) { if(cmd.move) cmd.candidates(rows) else emptyList() }
    val chosen=matches.singleOrNull() ?: matches.find { it.id==selected }
    val dest=cmd.target(chosen) ?: hour?.takeIf { !cmd.move && cmd.hourChoice && cmd.lead==null }?.let {
        if(it>now.hour*60+now.minute) now.toLocalDate() else now.toLocalDate().plusDays(1)
    }
    fun draft()=cmd.copy(day=dest).draft(chosen)
    val warning=when {
        phrase.isBlank() -> null
        cmd.problem!=null -> cmd.problem
        cmd.hourChoice && hour==null -> "Какое время вы имели в виду?"
        cmd.move && matches.isEmpty() -> "Не нашёл срок. Уточните название или оставьте только команду переноса."
        cmd.move && chosen==null -> "Какой срок перенести?"
        dest!=null && (dest.year>2100 || dest<LocalDate.now()) -> "Уточните новую дату."
        cmd.move && dest==chosen?.date && (cmd.minute==null || cmd.minute==chosen?.minuteOfDay) &&
            (cmd.lead==null || cmd.lead==chosen?.leadDays) -> "Дата, время и интервал остались прежними."
        else -> null
    }
    val spoken=shared==null
    val name=chosen?.name ?: cmd.title
    val minute=cmd.minute ?: chosen?.minuteOfDay ?: Policy.DEFAULT_MINUTE
    val lead=cmd.effectiveLead(chosen)
    val zone=ZoneId.systemDefault()
    val trigger=dest?.let { Policy.trigger(it,zone,lead,minute) }
    val complete=spoken && dest!=null && name.isNotBlank() && name.length<=160 &&
        trigger!=null && trigger.isAfter(Instant.now()) && warning==null && voice.message.isEmpty()
    val listening=voice.listening
    fun dismiss() {
        if(!saving) { pending=false;voice.cancel();close() }
    }
    AlertDialog(onDismissRequest={dismiss()},title={
        Text(when {
            !spoken -> "Из другого приложения"
            listening -> if(voice.finishing) "Распознаю…" else "Слушаю"
            phrase.isBlank() -> "Голосовая команда"
            cmd.move -> "Перенос срока"
            else -> "Новый срок"
        })
    },text={
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if(listening) {
                Wave(voice)
                Text(voice.live.ifBlank { "Например, «Оплатить счёт завтра в шесть вечера»" },
                    style=MaterialTheme.typography.bodyLarge,
                    color=if(voice.live.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else Color.White)
                return@Column
            }
            if(spoken && voice.message.isNotEmpty()) Text(voice.message,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(!spoken || expanded || phrase.isBlank() || warning!=null || !complete) {
                OutlinedTextField(value=phrase,onValueChange={
                    if(it.length<=4096) { phrase=it;choices=arrayListOf();expanded=spoken;voice.message="" }
                },enabled=!locked,label={Text(if(spoken) "Команда" else "Полученный текст")},maxLines=5,
                    modifier=Modifier.fillMaxWidth(),shape=ControlShape)
                if(expanded) choices.filter { it!=phrase }.forEach { variant ->
                    TextButton(onClick={phrase=variant;expanded=false},enabled=!locked) { Text(variant,maxLines=3) }
                }
            }
            if(warning!=null) Text(warning,color=Color(0xFFFFC380))
            if(parsed.hourChoice && parsed.minute!=null) {
                val early=parsed.minute
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    listOf(early,early+720).forEach { value ->
                        FilterChip(selected=hour==value,onClick={hour=value},label={Text(timeLabel(value))},
                            shape=ControlShape,border=controlBorder(true))
                    }
                }
            }
            if(cmd.move && matches.size>1) {
                matches.take(12).forEach { row ->
                    OutlinedButton(onClick={selected=row.id},modifier=Modifier.fillMaxWidth(),
                        shape=ControlShape,border=controlBorder(true)) {
                        Text((if(row.id==selected) "✓ " else "")+row.name+" · "+row.date.format(formatDate)+" · "+timeLabel(row.minuteOfDay))
                    }
                }
                if(matches.size>12) Text("Уточните название, чтобы сузить поиск.")
            }
            if(phrase.isNotBlank() && warning==null) {
                if(chosen!=null) Text("Было "+chosen.date.format(formatDate)+" в "+timeLabel(chosen.minuteOfDay),
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
                Text(name.take(160).ifEmpty { "Добавьте название в редакторе" },fontSize=19.sp,fontWeight=FontWeight.SemiBold)
                if(name.length>160) Text("Проверьте сокращённое название.")
                Text("Срок: "+(dest?.format(formatDate) ?: "укажите дату в редакторе")+" · "+timeLabel(minute),color=Blue,
                    fontSize=18.sp,fontWeight=FontWeight.Medium)
                if(trigger!=null) {
                    val signal=trigger.atZone(zone)
                    Text("Сигнал: "+signal.format(formatDate)+" · "+timeLabel(signal.hour*60+signal.minute)+
                        if(lead==0) " (в день срока)" else "")
                    if(!trigger.isAfter(Instant.now())) Text("Расчётное время сигнала уже прошло. Проверьте в редакторе: напоминание может сработать сразу после сохранения.")
                } else Text("Сигнал: после выбора даты.")
                if(complete) {
                    OutlinedButton(onClick={review(chosen?.id ?: 0L,draft())},enabled=!locked,
                        shape=ControlShape,border=controlBorder(!locked)) { Text("Изменить срок") }
                }
            }
            if(spoken && !locked) {
                if(voice.denied) TextButton(onClick={
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:"+context.packageName))) }
                }) { Text("Настройки микрофона") }
                if(voice.offerService) {
                    Text("Служба телефона может обрабатывать речь через интернет.",style=MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick={speak(true)},shape=ControlShape,border=controlBorder(true)) {
                        Text("Использовать один раз")
                    }
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick={speak()}) { Mark("mic",Blue,18);Text(" Повторить") }
                    if(phrase.isNotBlank() && (choices.size>1 || complete)) TextButton(onClick={expanded=!expanded}) {
                        Text(if(expanded) "Свернуть" else if(choices.size>1) "Варианты" else "Править текст")
                    }
                }
            }
            if(op==OperationState.FAILED) Text("Не удалось сохранить. Повторите попытку.")
            if(op==OperationState.STALE) Text("Срок уже изменён. Откройте его заново.")
        }
    },confirmButton={
        if(listening) Button(onClick={voice.stop()},enabled=!voice.finishing,shape=ControlShape) { Text("Готово") }
        else Button(onClick={
            if(complete && dest!=null) {
                if(trigger?.isAfter(Instant.now())==true)
                    engine.save(token,chosen?.id,chosen?.revision,name,dest,lead,minute)
                else voice.message="Время уже прошло."
            } else review(chosen?.id ?: 0L,draft())
        },enabled=phrase.isNotBlank() && warning==null && !locked && !pending,shape=ControlShape) {
            Text(when {
                saving -> "Сохранение…"
                !spoken -> "Проверить"
                !complete -> "Уточнить"
                chosen!=null -> "Перенести"
                else -> "Сохранить"
            })
        }
    },dismissButton={TextButton(onClick={dismiss()},enabled=!saving){Text("Отмена")}})
}
