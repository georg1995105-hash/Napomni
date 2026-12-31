package pro.veor.d3reminder

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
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

internal fun speechChoices(data:Intent?):List<String> = runCatching {
    data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty().take(5)
        .map { it.trim().take(1024) }.filter { it.isNotBlank() }.distinct()
}.getOrDefault(emptyList())

internal fun Command.draft(row:Entry?)=Bundle().apply {
    putString("title",row?.name ?: title.take(160))
    target(row)?.let { putLong("day",it.toEpochDay()) }
    putInt("minute",minute ?: row?.minuteOfDay ?: Policy.DEFAULT_MINUTE)
    putInt("lead",lead ?: row?.leadDays ?: 0)
    if(row!=null) putLong("revision",row.revision)
}

@Composable
internal fun CommandDialog(shared:String?,rows:List<Entry>,close:()->Unit,
                           review:(Long,Bundle)->Unit) {
    var phrase by rememberSaveable { mutableStateOf(shared.orEmpty()) }
    var firstLaunch by rememberSaveable { mutableStateOf(shared==null) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var choices by remember { mutableStateOf(emptyList<String>()) }
    var selected by rememberSaveable(phrase) { mutableStateOf<Long?>(null) }
    val recognizer=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val variants=if(result.resultCode==Activity.RESULT_OK) speechChoices(result.data) else emptyList()
        if(variants.isEmpty()) feedback="Повторите фразу или введите её вручную."
        else {
            choices=variants
            phrase=variants.first()
            feedback=""
        }
    }
    fun speak() {
        val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE,"ru-RU")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,5)
            .putExtra(RecognizerIntent.EXTRA_PROMPT,"Назовите срок или скажите, что перенести")
        try { recognizer.launch(intent) }
        catch(_:android.content.ActivityNotFoundException) {
            feedback="На телефоне нет службы распознавания речи. Введите команду вручную."
        } catch(_:SecurityException) { feedback="Распознавание недоступно. Введите команду вручную." }
    }
    LaunchedEffect(Unit) { if(firstLaunch) { firstLaunch=false;speak() } }
    val now=remember(phrase) { LocalDateTime.now() }
    var hour by rememberSaveable(phrase) { mutableStateOf<Int?>(null) }
    val parsed=remember(phrase,shared,now) { Commands.parse(phrase,shared!=null,now) }
    val cmd=if(parsed.hourChoice && hour!=null) parsed.copy(minute=hour) else parsed
    val matches=remember(cmd,rows) { if(cmd.move) cmd.candidates(rows) else emptyList() }
    val chosen=matches.singleOrNull() ?: matches.find { it.id==selected }
    val dest=cmd.target(chosen)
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
    AlertDialog(onDismissRequest=close,title={
        Text(when { shared!=null -> "Из другого приложения";cmd.move -> "Перенос срока";else -> "Голосовая команда" })
    },text={
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(value=phrase,onValueChange={if(it.length<=4096) {phrase=it;choices=emptyList();feedback=""}},
                label={Text(if(shared==null) "Команда" else "Полученный текст")},maxLines=5,
                modifier=Modifier.fillMaxWidth(),shape=ControlShape)
            if(shared==null) {
                TextButton(onClick={speak()}) { Text("Сказать ещё раз") }
                if(feedback.isNotEmpty()) Text(feedback)
                if(phrase.isBlank()) Text("«Оплатить счёт пятого мая в 10:30 за два дня»\n«Перенеси оплату на неделю»")
                choices.filter { it!=phrase }.take(2).forEach { variant ->
                    TextButton(onClick={phrase=variant}) { Text(variant,maxLines=2) }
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
                if(chosen!=null) Text(chosen.name+" · "+chosen.date.format(formatDate))
                else Text(cmd.title.take(160).ifEmpty { "Добавьте название в редакторе" })
                if(cmd.title.length>160 && !cmd.move) Text("Проверьте сокращённое название.")
                Text((dest?.format(formatDate) ?: "Укажите дату в редакторе")+" · "+
                    timeLabel(cmd.minute ?: chosen?.minuteOfDay ?: Policy.DEFAULT_MINUTE),color=Blue)
                val lead=cmd.lead ?: chosen?.leadDays ?: 0
                Text(if(lead==0) "Сигнал в день срока" else "За $lead дн. до срока")
            }
        }
    },confirmButton={
        Button(onClick={review(chosen?.id ?: 0L,cmd.draft(chosen))},enabled=phrase.isNotBlank() && warning==null,shape=ControlShape) {
            Text("Проверить")
        }
    },dismissButton={TextButton(onClick=close){Text("Отмена")}})
}
