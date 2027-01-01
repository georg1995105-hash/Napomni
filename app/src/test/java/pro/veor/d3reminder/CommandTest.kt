package pro.veor.d3reminder

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class CommandTest {
    private val now=LocalDateTime.of(2026,12,31,23,50)
    private fun read(s:String,shared:Boolean=false)=Commands.parse(s,shared,now)
    @Test fun daysAtEveryBoundary() {
        assertEquals(listOf(Urgency.DUE,Urgency.DUE,Urgency.SOON,Urgency.SOON,Urgency.WEEK,Urgency.WEEK,Urgency.DISTANT),
            listOf(-1L,0L,1L,3L,4L,7L,8L).map(::urgency))
    }
    @Test fun spokenDayTimeAndAdvance() {
        val c=read("Напомни мне оплатить сервер пятого февраля в десять тридцать за три дня")
        assertNull(c.problem)
        assertEquals("оплатить сервер",c.title)
        assertEquals(LocalDate.of(2027,2,5),c.day)
        assertEquals(630,c.minute)
        assertEquals(3,c.lead)
        assertEquals(LocalDate.of(2027,2,5),read("На пятое февраля в 9.30").day)
        assertEquals(570,read("На пятое февраля в 9.30").minute)
        assertEquals(720,read("Завтра в полдень").minute)
        assertEquals(20,read("Через полчаса").minute)
        assertTrue(read("Встреча завтра в пять").hourChoice)
        assertFalse(read("Встреча завтра в пять вечера").hourChoice)
        assertEquals(LocalDate.of(2027,2,4),read("Счёт четвёртого февраля").day)
        assertEquals(18*60,read("Встреча завтра в шесть вечера").minute)
        assertEquals(10,read("Позвонить через двадцать минут").minute)
        assertEquals(LocalDate.of(2027,1,1),read("Позвонить через двадцать минут").day)
    }
    @Test fun clarificationAndCorrections() {
        assertNotNull(read("Оплата 31 февраля").problem)
        assertNotNull(read("Оплата завтра в 25:10").problem)
        assertNotNull(read("Оплата 1 мая или 5 мая").problem)
        val c=read("Оплата 5 мая в 10:30, нет, завтра в 11:15")
        assertNull(c.problem)
        assertEquals(LocalDate.of(2027,1,1),c.day)
        assertEquals(675,c.minute)
        assertEquals("Оплата",c.title)
        assertEquals(LocalDate.of(2028,2,29),read("Оплата 29 февраля").day)
    }
    @Test fun shareIsNeverAnEdit() {
        val c=read("Перенеси оплату до 05.02.2027 в 15:30",true)
        assertFalse(c.move)
        assertEquals(LocalDate.of(2027,2,5),c.day)
        assertEquals("Перенеси оплату",c.title)
        assertEquals(930,c.minute)
        val url="https://example.org/2028-02-01"
        assertNull(read(url,true).day)
        assertEquals(url,read(url,true).title)
    }
    @Test fun moveAgainstOldDateAndKeepAmbiguousMatches() {
        val c=read("Перенеси оплату сервера ещё на две недели")
        val row=Entry(9,"Оплата сервера",LocalDate.of(2027,1,31),Outcome.POSTED,leadDays=7,minuteOfDay=590)
        assertTrue(c.move)
        assertEquals(1,c.candidates(listOf(row.copy(name="оплатить сервер"))).size)
        assertNotNull(read("Перенеси на завтра, нет, на 5 или 6 мая").problem)
        assertNull(c.problem)
        assertEquals(LocalDate.of(2027,2,14),c.target(row))
        assertEquals(LocalDate.of(2027,2,28),read("Продли на месяц").target(row))
        assertEquals(LocalDate.of(2027,1,14),read("Перенеси через две недели").target(row))
        assertEquals(2,c.candidates(listOf(row,row.copy(id=2,name="Оплата сервера Германия"),row.copy(id=3,name="Почта"))).size)
        assertTrue(c.candidates(listOf(row.copy(name="Почта"))).isEmpty())
    }
    @Test fun calendarDeadlineUsesThreeDaysAndShortVoiceUsesItsExactTime() {
        val zone=ZoneId.of("Europe/Moscow")
        val due=read("Напомни оплатить сервер пятого февраля в 10:30")
        assertNull(due.problem)
        assertEquals(Policy.DEFAULT_LEAD,due.effectiveLead(null))
        assertEquals(LocalDateTime.of(2027,2,2,10,30),
            Policy.trigger(requireNotNull(due.day),zone,due.effectiveLead(null),requireNotNull(due.minute)).atZone(zone).toLocalDateTime())
        val half=read("Позвонить через полчаса")
        assertNull(half.problem)
        assertEquals(0,half.effectiveLead(null))
        assertEquals(LocalDateTime.of(2027,1,1,0,20),
            Policy.trigger(requireNotNull(half.day),zone,half.effectiveLead(null),requireNotNull(half.minute)).atZone(zone).toLocalDateTime())
        for(phrase in listOf("Позвонить через час и двадцать минут","Позвонить через полтора часа","Позвонить в 19:45","Встреча в пять")) {
            val command=read(phrase)
            assertNull(command.problem)
            assertEquals(phrase,0,command.effectiveLead(null))
        }
        assertEquals(3,read("Позвонить завтра в пять").effectiveLead(null))
        assertEquals(3,read("Оплатить сервер через неделю").effectiveLead(null))
        assertEquals(3,read("Оплатить сервер через полчаса, нет, пятого февраля в 10:30").effectiveLead(null))
        assertEquals(0,read("Оплатить сервер пятого февраля в 10:30, нет, через полчаса").effectiveLead(null))
        val close=read("Оплатить счёт завтра в 19:45")
        assertEquals(3,close.effectiveLead(null))
        assertTrue(Policy.trigger(requireNotNull(close.day),zone,close.effectiveLead(null),requireNotNull(close.minute)).isBefore(now.atZone(zone).toInstant()))
    }
    @Test fun leadOverrideShareAndMoveUseSameEffectiveLead() {
        for(n in listOf(0,1,3,7,31,365)) {
            val explicit=read("Оплатить сервер пятого февраля за $n дней")
            assertNull(explicit.problem)
            assertEquals(n,explicit.effectiveLead(null))
        }
        val row=Entry(9,"Оплата сервера",LocalDate.of(2027,1,31),Outcome.PENDING,leadDays=11)
        assertEquals(11,read("Перенеси оплату сервера ещё на две недели").effectiveLead(row))
        assertEquals(7,read("Перенеси оплату сервера на пятое февраля за семь дней").effectiveLead(row))
        val share=read("https://example.org/2028-02-01",true)
        assertNull(share.day)
        assertEquals(3,share.effectiveLead(null))
        assertEquals(3,read("Счёт пятого февраля",true).effectiveLead(null))
        assertEquals(0,read("Shared завтра в 19:45 за 0 дней",true).effectiveLead(null))
    }
    @Test fun naturalTimesAndRanking() {
        val c=read("Напомни мне оплатить счёт завтра в полдевятого вечера")
        assertNull(c.problem)
        assertEquals("оплатить счёт",c.title)
        assertEquals(LocalDate.of(2027,1,1),c.day)
        assertEquals(20*60+30,c.minute)
        assertEquals(8*60+45,read("Встреча без четверти девять утра").minute)
        assertEquals(14*60+15,read("Встреча в четверть третьего дня").minute)
        assertTrue(read("Встреча завтра в половине девятого").hourChoice)
        assertTrue(read("Встреча завтра в половину девятого").hourChoice)
        assertEquals(80,read("Позвонить через полтора часа").minute)
        assertEquals(70,read("Позвонить через час и двадцать минут").minute)
        assertEquals(LocalDate.of(2027,1,1),read("Встреча в 19:45").day)
        assertNull(read("Встреча в 19:45",true).day)
        val variants=listOf("Оплатить","Оплатить завтра в 19:45","Перенеси оплату на завтра")
        assertEquals(variants[1],rankSpeech(variants,emptyList(),now).first())
        val row=Entry(9,"Оплата сервера",LocalDate.of(2027,1,31),Outcome.PENDING)
        val moves=listOf("Перенеси овощи на завтра","Перенеси оплату сервера на завтра")
        assertEquals(moves[1],rankSpeech(moves,listOf(row),now).first())
    }
}
