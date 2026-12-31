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
    val problem:String?
) {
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
        fun stem(s:String)=if(s.length<5) s else s.replace(Regex("(ами|ями|ого|ой|ом|ов|ей|[аыяиуео])$"),"")
        val query=terms(title)
        return rows.filter { row ->
            val names=terms(row.name)
            query.all { word -> names.any { it==word || stem(it)==stem(word) } }
        }.sortedByDescending { it.name.equals(title,true) }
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
    private val moveVerb=Regex("""^(?:пожалуйста,? )?(?:перенеси|перенести|перенос|сдвинь|отложи|продли|передвинь|измени дату|замени срок)(?: (?:напоминание|срок|дату))?\b[ ,]*""",RegexOption.IGNORE_CASE)
    private val correction=Regex("""\b(?:нет|точнее|поправка|вернее|лучше)\b|,\s*а\s+""",RegexOption.IGNORE_CASE)
    private val leadRule=Regex("""\b(?:напомн(?:и|ить) )?за (?:($num) )?(день|дня|дней|сутки|неделю|недели|недель)\b""",RegexOption.IGNORE_CASE)
    private val relative=Regex("""\b(через|(?:ещ[её] )?на) (?:($num) )?($unit)\b""",RegexOption.IGNORE_CASE)
    private val dayWord=Regex("""\b(?:на |к |до )?(сегодня|завтра|послезавтра)\b""",RegexOption.IGNORE_CASE)
    private val weekday=Regex("""\b(?:(?:в|во|на|до|к) )?(?:следующ(?:ую|ий|ее) )?("""+weekdays.joinToString("|") + """)\b""",RegexOption.IGNORE_CASE)
    private val numericDate=Regex("""(?<![\d./])(?:(\d{4})-(\d{1,2})-(\d{1,2})|(\d{1,2})[./](\d{1,2})(?:[./](\d{4}|\d{2}))?)(?![./]\d|\d)""")
    private val spokenDate=Regex("""\b(\d{1,2}(?:-?го)?|(?:двадцать |тридцать )?(?:"""+
        ordinals.joinToString("|")+"""|тридцатого)) ("""+months.joinToString("|")+""")(?: (\d{4})(?: года)?)?\b""",RegexOption.IGNORE_CASE)
    private val clock=Regex("""\b(?:(?:в|к|на) )?(\d{1,2}):(\d{2})(?: (утра|вечера|дня|ночи))?\b""",RegexOption.IGNORE_CASE)
    private val spokenTime=Regex("""\b(?:в|к) ($num)(?: (?:часа|часов|час))?(?: ($num)(?: (?:минуты|минуту|минут))?)?(?: (утра|вечера|дня|ночи))?\b""",RegexOption.IGNORE_CASE)
    private val after=Regex("""\bчерез (?:($num) )?(час|часа|часов|минуту|минуты|минут)\b""",RegexOption.IGNORE_CASE)
    private val spaces=Regex("""\s+""")

    fun parse(input:String,shared:Boolean,now:LocalDateTime=LocalDateTime.now()):Command {
        val today=now.toLocalDate()
        var text=input.take(4096).replace(spaces," ").trim()
        val move=!shared && moveVerb.containsMatchIn(text)
        if(move) text=text.replaceFirst(moveVerb,"")
        text=text.replaceFirst(Regex("""^(?:напомни(?: мне)?|добавь(?: срок| напоминание)?|создай напоминание)\b[ ,:]*""",RegexOption.IGNORE_CASE),"")
        val correct=!shared && correction.containsMatchIn(text)
        var problem:String?=null
        var date:LocalDate?=null
        var shift:Period?=null
        var minute:Int?=null
        var lead:Int?=null
        fun issue(s:String) { if(problem==null) problem=s }
        fun setDay(d:LocalDate?,delta:Period?=null) {
            if(d==null && delta==null) { issue("Такой даты нет. Исправьте число или месяц.");return }
            if((date!=null || shift!=null) && !correct && (d!=date || delta!=shift))
                issue("Нашёл несколько дат. Оставьте одну дату срока.")
            date=d;shift=delta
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
        fun time(h:Int,m:Int,suffix:String) {
            val hour=when {
                h>12 && suffix.isNotEmpty() -> 25
                suffix in listOf("вечера","дня") && h<12 -> h+12
                suffix in listOf("ночи","утра") && h==12 -> 0
                else -> h
            }
            if(hour !in 0..23 || m !in 0..59) issue("Проверьте время от 00:00 до 23:59.")
            else {
                val value=hour*60+m
                if(minute!=null && minute!=value && !correct) issue("Уточните, какое время оставить.")
                minute=value
            }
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
            text=part.trim()
            extract(leadRule) { g ->
                val n=period(if(g[1].isEmpty()) 1 else number(g[1]),g[2]).days
                if(n>365 || (lead!=null && n!=lead && !correct)) issue("Уточните, за сколько дней напомнить (0–365).")
                else lead=n
            }
            extract(after) { g ->
                val n=if(g[1].isEmpty()) 1 else number(g[1])
                val at=now.plusMinutes(n.toLong() * (if(g[2].startsWith("час")) 60L else 1L))
                setDay(at.toLocalDate());time(at.hour,at.minute,"")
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
            extract(clock) { time(it[1].toInt(),it[2].toInt(),it[3]) }
            extract(spokenTime) { time(number(it[1]),if(it[2].isEmpty()) 0 else number(it[2]),it[3]) }
            remaining+=text.trim(' ','.',',','!','?',':',';')
        }
        text=remaining.joinToString(" ").replace(spaces," ")
        text=text.replace(Regex("""(?i)\bне\s*,?\s*а\b""")," ")
            .replace(spaces," ").trim(' ','.',',','!','?',':',';')
            .replace(Regex("""(?i)(?:^| )(?:на|до|к|в|за|не|ещё|еще)(?: (?:на|до|к|в|не))*$"""),"")
            .replace(Regex("""(?i)^(?:на|до|к|в) +"""),"").trim(' ','.',',',':')
        var index=0
        text=Regex("\uE000").replace(text) { links.getOrNull(index++).orEmpty() }
        if((date?.year ?: today.year) !in 1900..2100) issue("Выберите год до 2100.")
        if(date?.isBefore(today)==true) issue("Эта дата уже прошла. Уточните год.")
        if(move && date==null && shift==null && minute==null) issue("На какую дату или на сколько дней перенести?")
        return Command(text,move,date,shift,minute,lead,problem)
    }
}
