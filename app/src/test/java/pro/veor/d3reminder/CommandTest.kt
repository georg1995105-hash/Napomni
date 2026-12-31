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
}
