package pro.veor.d3reminder

import java.time.*
import java.time.temporal.TemporalAdjusters

internal enum class Urgency { DISTANT, WEEK, SOON, DUE }

internal fun urgency(days:Long)=when {
    days<=0 -> Urgency.DUE
    days<=3 -> Urgency.SOON
    days<=7 -> Urgency.WEEK
    else -> Urgency.DISTANT
}

internal data class Command(
    val title:String,
    val move:Boolean,
    val day:LocalDate?,
    val shift:Period?,
    val minute:Int?,
    val lead:Int?,
    val problem:String?,
    val hourChoice:Boolean,
    val immediate:Boolean=false
) {
    // Calendar deadlines inherit the same default as the manual editor;
    // short clock reminders have no advance, and moves keep the stored interval.
    fun effectiveLead(row:Entry?):Int = lead ?: row?.leadDays ?: if(immediate) 0 else Policy.DEFAULT_LEAD
    fun target(row:Entry?):LocalDate? = when {
        shift!=null && row!=null -> runCatching { row.date.plus(shift) }.getOrNull()
        day!=null -> day
        minute!=null && move -> row?.date
        else -> null
    }
    fun candidates(rows:List<Entry>):List<Entry> {
        if(title.isBlank()) return rows
        fun terms(s:String)=Regex("[а-яёa-z0-9]+").findAll(s.lowercase().replace('ё','е'))
            .map { it.value }.filter { it !in setOf("по","для","у","в","и","за","на","из","мне","мой","мою") }.toList()
        val ending=Regex("(ами|ями|ого|ой|ом|ов|ей|[аыяиуео])$")
        fun stem(s:String)=when(s) {
            "оплатить","оплата","оплату","оплаты","оплате" -> "оплат"
            else -> if(s.length<5) s else s.replace(ending,"")
        }
        val query=terms(title).distinct()
        if(query.isEmpty() || query.size>24) return rows.filter { it.name.equals(title,true) }
        return rows.filter { row ->
            val names=terms(row.name)
            query.all { word -> names.any { it==word || stem(it)==stem(word) } }
        }.sortedByDescending { it.name.equals(title,true) }
    }
}

// Keep the recognizer's order among equally usable readings. Never turn
// a request to create a reminder into an edit based on a secondary variant.
internal fun rankSpeech(variants:List<String>,rows:List<Entry>,now:LocalDateTime):List<String> {
    val parsed=variants.take(5).distinct().associateWith { Commands.parse(it,false,now) }
    val first=parsed.values.firstOrNull() ?: return emptyList()
    return parsed.keys.sortedByDescending { phrase ->
        val c=parsed.getValue(phrase)
        when {
            c.move!=first.move -> -2
            c.problem!=null -> -1
            c.move -> when(c.candidates(rows).size) { 0 -> 0;1 -> 4;else -> 2 }
            c.title.isBlank() || c.day==null -> 0
            c.minute==null || c.hourChoice -> 2
            else -> 4
        }
    }
}

internal object Commands {
    private val months="января февраля марта апреля мая июня июля августа сентября октября ноября декабря".split(" ")
    private val weekdays="понедельник вторник среду четверг пятницу субботу воскресенье".split(" ")
    private val ordinals=("первого второго третьего четвертого пятого шестого седьмого восьмого девятого десятого "+
        "одиннадцатого двенадцатого тринадцатого четырнадцатого пятнадцатого шестнадцатого семнадцатого "+
        "восемнадцатого девятнадцатого двадцатого").split(" ")
    private val numbers=("ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать "+
        "четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать двадцать").split(" ")
    private val values=buildMap<String,Int> {
        numbers.forEachIndexed { index,word -> put(word,index) }
        put("одну",1);put("одна",1);put("две",2);put("пару",2)
        put("тридцать",30);put("сорок",40);put("пятьдесят",50)
    }
    private val num="(?:\\d{1,4}|(?:двадцать|тридцать|сорок|пятьдесят) (?:один|два|три|четыре|пять|шесть|семь|восемь|девять)|"+values.keys.joinToString("|")+")"
    private fun number(s:String)=s.toIntOrNull() ?: s.split(" ").sumOf { values.getValue(it) }
    private val unit="день|дня|дней|сутки|неделю|недели|недель|месяц|месяца|месяцев|год|года|лет"
    private fun period(n:Int,u:String)=when {
        u.startsWith("нед") -> Period.ofWeeks(n)
        u.startsWith("мес") -> Period.ofMonths(n)
        u.startsWith("год") || u=="лет" -> Period.ofYears(n)
        else -> Period.ofDays(n)
    }
    private const val start="""(?<![\p{L}\p{N}_])"""
    private const val end="""(?![\p{L}\p{N}_])"""
    private val halfHour=Regex("""${start}через полчаса${end}""",RegexOption.IGNORE_CASE)
    private val midday=Regex("""${start}(?:в |к )?(полдень|полночь)${end}""",RegexOption.IGNORE_CASE)
    private val dotClock=Regex("""${start}(в|к) (\d{1,2})\.(\d{2})(?!\.\d)${end}""",RegexOption.IGNORE_CASE)
    private val dayNames=ordinals + "тридцатого"
    private val neutral=dayNames.associateBy { if(it.endsWith("ьего")) it.dropLast(3)+"е" else it.dropLast(3)+"ое" }
    private val neutralDay=Regex("""${start}("""+neutral.keys.joinToString("|").replace("четвертое","четв[её]ртое")+
        """) (?=(?:"""+months.joinToString("|")+""")${end})""",RegexOption.IGNORE_CASE)
    private val moveVerb=Regex("""^(?:пожалуйста,? )?(?:перенеси|перенести|перенос|сдвинь|отложи|продли|передвинь|измени дату|замени срок)(?: (?:напоминание|срок|дату))?${end}[ ,]*""",RegexOption.IGNORE_CASE)
    private val correction=Regex("""${start}(?:нет|точнее|поправка|вернее|лучше)${end}|,\s*а\s+""",RegexOption.IGNORE_CASE)
    private val leadRule=Regex("""${start}(?:напомн(?:и|ить) )?за (?:($num) )?(день|дня|дней|сутки|неделю|недели|недель)${end}""",RegexOption.IGNORE_CASE)
    private val relative=Regex("""${start}(через|(?:ещ[её] )?на) (?:($num) )?($unit)${end}""",RegexOption.IGNORE_CASE)
    private val dayWord=Regex("""${start}(?:на |к |до )?(сегодня|завтра|послезавтра)${end}""",RegexOption.IGNORE_CASE)
    private val weekday=Regex("""${start}(?:(?:в|во|на|до|к) )?(?:следующ(?:ую|ий|ее) )?("""+weekdays.joinToString("|") + """)${end}""",RegexOption.IGNORE_CASE)
    private val numericDate=Regex("""(?<![\d./])(?:(\d{4})-(\d{1,2})-(\d{1,2})|(\d{1,2})[./](\d{1,2})(?:[./](\d{4}|\d{2}))?)(?![./]\d|\d)""")
    private val spokenDate=Regex("""${start}(\d{1,2}(?:-?го)?|(?:двадцать |тридцать )?(?:"""+
        ordinals.joinToString("|").replace("четвертого","четв[её]ртого")+"""|тридцатого)) ("""+months.joinToString("|")+""")(?: (\d{4})(?: года)?)?${end}""",RegexOption.IGNORE_CASE)
    private val clock=Regex("""${start}(?:(?:в|к|на) )?(\d{1,2}):(\d{2})(?: (утра|вечера|дня|ночи))?${end}""",RegexOption.IGNORE_CASE)
    private val spokenTime=Regex("""${start}(?:в|к) ($num)(?: (?:часа|часов|час))?(?: ($num)(?: (?:минуты|минуту|минут))?)?(?: (утра|вечера|дня|ночи))?${end}""",RegexOption.IGNORE_CASE)
    private val after=Regex("""${start}через (?:($num) )?(час|часа|часов|минуту|минуты|минут)${end}""",RegexOption.IGNORE_CASE)
    private val ordinalHours=ordinals.take(12).joinToString("|").replace("четвертого","четв[её]ртого")
    private val fraction=Regex("""${start}(?:(?:в|к|на) )?(пол ?|половин[ауе] |четверть )($ordinalHours)(?: (утра|вечера|дня|ночи))?${end}""",RegexOption.IGNORE_CASE)
    private val beforeHour=Regex("""${start}(?:(?:в|к|на) )?без (пяти|десяти|четверти|двадцати|5|10|15|20)(?: минут)? (час|$num)(?: (утра|вечера|дня|ночи))?${end}""",RegexOption.IGNORE_CASE)
    private val hourAndMinutes=Regex("""${start}через (?:($num) )?(?:час|часа|часов) (?:и )?($num) (?:минуту|минуты|минут)${end}""",RegexOption.IGNORE_CASE)
    private val spaces=Regex("""\s+""")

    fun parse(input:String,shared:Boolean,now:LocalDateTime=LocalDateTime.now()):Command {
        val today=now.toLocalDate()
        var text=input.take(4096).replace(spaces," ").trim()
        if(!shared) text=text.replaceFirst(Regex("""^(?:пожалуйста|слушай)[, ]+""",RegexOption.IGNORE_CASE),"")
        val move=!shared && moveVerb.containsMatchIn(text)
        if(move) text=text.replaceFirst(moveVerb,"")
        text=text.replaceFirst(Regex("""^(?:напомни(?: мне)?|добавь(?: срок| напоминание)?|(?:создай|поставь) (?:мне )?напоминание(?: на)?)${end}[ ,:]*""",RegexOption.IGNORE_CASE),"")
        val correct=!shared && correction.containsMatchIn(text)
        var problem:String?=null
        var date:LocalDate?=null
        var shift:Period?=null
        var dateFromImmediate=false
        var minute:Int?=null
        var hourChoice=false
        var lead:Int?=null
        var foundDate=false
        var foundTime=false
        var foundLead=false
        fun issue(s:String) { if(problem==null) problem=s }
        fun setDay(d:LocalDate?,delta:Period?=null,shortTime:Boolean=false) {
            if(d==null && delta==null) { issue("Такой даты нет. Исправьте число или месяц.");return }
            if(foundDate && (d!=date || delta!=shift))
                issue("Нашёл несколько дат. Оставьте одну дату срока.")
            date=d;shift=delta;dateFromImmediate=shortTime;foundDate=true
        }
        fun calendar(day:Int,month:Int,year:Int?) {
            val result=runCatching {
                if(year!=null) LocalDate.of(year,month,day)
                else {
                    val md=MonthDay.of(month,day)
                    (today.year..today.year+8).firstNotNullOfOrNull { y ->
                        if(md.isValidYear(y)) md.atYear(y).takeUnless { it<today } else null
                    }
                }
            }.getOrNull()
            setDay(result)
        }
        fun time(h:Int,m:Int,suffix:String,spoken:Boolean=false) {
            val hour=when {
                h>12 && suffix.isNotEmpty() -> 25
                suffix in listOf("вечера","дня") && h<12 -> h+12
                suffix in listOf("ночи","утра") && h==12 -> 0
                else -> h
            }
            if(hour !in 0..23 || m !in 0..59) issue("Проверьте время от 00:00 до 23:59.")
            else {
                val value=hour*60+m
                if(foundTime && minute!=value) issue("Уточните, какое время оставить.")
                minute=value;foundTime=true
                hourChoice=spoken && h in 1..11 && suffix.isEmpty()
            }
        }
        fun partHour(next:Int,minutes:Int,suffix:String) {
            if(next !in 1..24 || (suffix.isNotBlank() && next>12)) {
                issue("Уточните время.")
                return
            }
            val h=if(next==1 && suffix !in listOf("ночи","утра")) 12 else next-1
            if(h==12 && suffix.isEmpty()) issue("Уточните время цифрами, например 12:30.")
            else time(h,minutes,suffix,spoken=true)
        }
        // Keep links intact. A URL may contain a date or colon-separated port.
        val links=mutableListOf<String>()
        text=Regex("""https?://\S+""",RegexOption.IGNORE_CASE).replace(text) { links+=it.value;"\uE000" }
        fun extract(rule:Regex,consume:(List<String>)->Unit) {
            text=rule.replace(text) { found ->
                consume(found.groupValues.map { it.lowercase().replace('ё','е') })
                " "
            }.replace(spaces," ")
        }
        val parts=if(correct) correction.split(text,limit=6) else listOf(text)
        val remaining=mutableListOf<String>()
        for(part in parts) {
            foundDate=false;foundTime=false;foundLead=false
            text=part.trim()
                .replace(halfHour,"через 30 минут")
                .replace(dotClock) { it.groupValues[1]+" "+it.groupValues[2]+":"+it.groupValues[3] }
                .replace(neutralDay) { neutral.getValue(it.groupValues[1].lowercase().replace('ё','е'))+" " }
            if(Regex("""(?i)\d +или +\d""").containsMatchIn(text)) issue("Уточните, какой вариант оставить.")
            if(!shared) {
                text=text.replace(Regex("""(?i)${start}через (?:полтора|1[.,]5) часа${end}"""),"через 90 минут")
                    .replace(Regex("""(?i)${start}через четверть часа${end}"""),"через 15 минут")
                    .replace(Regex("""(?i)${start}через час с половиной${end}"""),"через 90 минут")
                extract(hourAndMinutes) { g ->
                    val n=(if(g[1].isBlank()) 1 else number(g[1]))*60+number(g[2])
                    val at=now.plusMinutes(n.toLong())
                    setDay(at.toLocalDate(),shortTime=true);time(at.hour,at.minute,"")
                }
                extract(fraction) { g ->
                    partHour(ordinals.indexOf(g[2])+1,if(g[1].startsWith("четверть")) 15 else 30,g[3])
                }
                extract(beforeHour) { g ->
                    val offset=when(g[1]) { "пяти" -> 5;"десяти" -> 10;"четверти" -> 15;"двадцати" -> 20;else -> g[1].toInt() }
                    partHour(if(g[2]=="час") 1 else number(g[2]),60-offset,g[3])
                }
            }
            extract(leadRule) { g ->
                val n=period(if(g[1].isEmpty()) 1 else number(g[1]),g[2]).days
                if(n>365 || (foundLead && n!=lead)) issue("Уточните, за сколько дней напомнить (0–365).")
                else { lead=n;foundLead=true }
            }
            extract(after) { g ->
                val n=if(g[1].isEmpty()) 1 else number(g[1])
                val at=now.plusMinutes(n.toLong() * (if(g[2].startsWith("час")) 60L else 1L))
                setDay(at.toLocalDate(),shortTime=true);time(at.hour,at.minute,"")
            }
            extract(relative) { g ->
                val p=period(if(g[2].isEmpty()) 1 else number(g[2]),g[3])
                if(move && g[1]!="через") setDay(null,p) else setDay(today.plus(p))
            }
            extract(dayWord) { setDay(today.plusDays(listOf("сегодня","завтра","послезавтра").indexOf(it[1]).toLong())) }
            extract(weekday) { setDay(today.with(TemporalAdjusters.next(DayOfWeek.of(weekdays.indexOf(it[1])+1)))) }
            extract(numericDate) { g ->
                if(g[1].isNotEmpty()) calendar(g[3].toInt(),g[2].toInt(),g[1].toInt())
                else calendar(g[4].toInt(),g[5].toInt(),g[6].toIntOrNull()?.let { if(it<100) it+2000 else it })
            }
            extract(spokenDate) { g ->
                val word=g[1].removeSuffix("го").removeSuffix("-")
                val day=word.toIntOrNull() ?: when {
                    g[1].startsWith("двадцать ") -> 21+ordinals.indexOf(g[1].substringAfter(' '))
                    g[1].startsWith("тридцать ") -> 31+ordinals.indexOf(g[1].substringAfter(' '))
                    g[1]=="тридцатого" -> 30
                    else -> ordinals.indexOf(g[1])+1
                }
                calendar(day,months.indexOf(g[2])+1,g[3].toIntOrNull())
            }
            extract(midday) { time(if(it[1]=="полдень") 12 else 0,0,"") }
            extract(clock) { time(it[1].toInt(),it[2].toInt(),it[3]) }
            extract(spokenTime) { time(number(it[1]),if(it[2].isEmpty()) 0 else number(it[2]),it[3],spoken=true) }
            remaining+=text.trim(' ','.',',','!','?',':',';')
        }
        text=remaining.joinToString(" ").replace(spaces," ")
        text=text.replace(Regex("""(?i)${start}не\s*,?\s*а${end}""")," ")
            .replace(spaces," ").trim(' ','.',',','!','?',':',';')
            .replace(Regex("""(?i)(?:^| )(?:на|до|к|в|за|не|ещё|еще)(?: (?:на|до|к|в|не))*$"""),"")
            .replace(Regex("""(?i)^(?:на|до|к|в) +"""),"").trim(' ','.',',',':')
        var index=0
        text=Regex("\uE000").replace(text) { links.getOrNull(index++).orEmpty() }
        if(!shared && !move && !hourChoice && date==null && minute!=null && problem==null && lead==null) {
            date=if(requireNotNull(minute)>now.hour*60+now.minute) today else today.plusDays(1)
            dateFromImmediate=true
        }
        if((date?.year ?: today.year) !in 1900..2100) issue("Выберите год до 2100.")
        if(date?.isBefore(today)==true) issue("Эта дата уже прошла. Уточните год.")
        if(move && date==null && shift==null && minute==null) issue("На какую дату или на сколько дней перенести?")
        // A pure inferred clock (including an unresolved morning/evening choice)
        // is not a due-date reminder; shared text without a date stays a deadline draft.
        val immediate=!move && (dateFromImmediate || (!shared && date==null && minute!=null && shift==null))
        return Command(text,move,date,shift,minute,lead,problem,hourChoice,immediate)
    }
}
