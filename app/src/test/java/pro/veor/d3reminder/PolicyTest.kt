package pro.veor.d3reminder

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class PolicyTest {
    private val m=ZoneId.of("Europe/Moscow")
    private fun d(s:String)=LocalDate.parse(s)
    @Test fun customTimeDrivesWakeAndDeliveryInTheCurrentZone() {
        val date=d("2028-03-01")
        val e=Entry(1,"Срок",date,Outcome.PENDING,leadDays=1,minuteOfDay=18*60+47)
        for (z in listOf(m, ZoneId.of("Asia/Kathmandu"))) {
            val t=Policy.trigger(date,z,e.leadDays,e.minuteOfDay)
            assertEquals(d("2028-02-29").atTime(18,47),t.atZone(z).toLocalDateTime())
            assertEquals(Phase.FUTURE,Policy.phase(e,t.minusMillis(1),z))
            assertEquals(Phase.DUE,Policy.phase(e,t,z))
        }
        val posted=e.copy(outcome=Outcome.POSTED)
        assertFalse(Policy.changed(posted,date,1,posted.minuteOfDay))
        assertEquals(Outcome.POSTED,Policy.afterEdit(posted,date,1,posted.minuteOfDay))
        assertEquals(Outcome.PENDING,Policy.afterEdit(posted,date,1,posted.minuteOfDay+1))
    }
    @Test fun allowedMinutesAndDaylightSavingTransitions() {
        val day=d("2027-03-14")
        assertEquals(day.atStartOfDay(m).toInstant(),Policy.trigger(day,m,0,0))
        assertEquals(day.atTime(23,59),Policy.trigger(day,m,0,1439).atZone(m).toLocalDateTime())
        for (invalid in listOf(-1,1440)) {
            assertThrows(IllegalArgumentException::class.java){Policy.trigger(day,m,0,invalid)}
        }
        val ny=ZoneId.of("America/New_York")
        // A nonexistent local minute advances through the gap. A repeated minute fires once.
        assertEquals(Instant.parse("2027-03-14T07:30:00Z"),Policy.trigger(day,ny,0,150))
        assertEquals(Instant.parse("2027-11-07T05:30:00Z"),Policy.trigger(d("2027-11-07"),ny,0,90))
    }
    @Test fun subtractionUsesLocalCalendar() {
        for ((due,actual) in listOf("2027-01-02" to "2026-12-30","2028-03-03" to "2028-02-29","2027-03-03" to "2027-02-28","2027-02-10" to "2027-02-07")) {
            assertEquals(d(actual).atTime(9,0),Policy.trigger(d(due),m).atZone(m).toLocalDateTime())
        }
    }
    @Test fun daylightSavingChangesElapsedHoursNotLocalWallTime() {
        val z=ZoneId.of("America/New_York")
        for((due,hours) in listOf("2027-03-15" to 71L,"2027-11-08" to 73L)) {
            val end=d(due); val start=Policy.trigger(end,z)
            assertEquals(hours,Duration.between(start,end.atTime(9,0).atZone(z).toInstant()).toHours())
            assertEquals(LocalTime.of(9,0),start.atZone(z).toLocalTime())
        }
    }
    @Test fun exactBoundariesAndCatchup() {
        val entry=Entry(1,"Хостинг",d("2027-02-10"),Outcome.PENDING)
        val start=Policy.trigger(entry.date,m)
        assertEquals(Phase.FUTURE,Policy.phase(entry,start.minusMillis(1),m))
        assertEquals(Phase.DUE,Policy.phase(entry,start,m))
        val end=entry.date.plusDays(1).atStartOfDay(m).toInstant()
        assertEquals(Phase.DUE,Policy.phase(entry,end.minusMillis(1),m))
        assertEquals(Phase.EXPIRED,Policy.phase(entry,end,m))
        assertEquals(Phase.SENT,Policy.phase(entry.copy(name="Новое имя",outcome=Outcome.POSTED),start,m))
    }
    @Test fun zonesRecalculateLocalNine() {
        val date=d("2027-02-10");val a=Policy.trigger(date,m);val z=ZoneId.of("Asia/Tokyo")
        assertNotEquals(a,Policy.trigger(date,z))
        assertEquals(LocalTime.of(9,0),Policy.trigger(date,z).atZone(z).toLocalTime())
    }
    @Test fun zeroDayAndCustomLead() {
        val today=d("2028-03-01")
        val e=Entry(1,"Срок",today,Outcome.PENDING,leadDays=0)
        val t=Policy.trigger(today,m,0)
        assertEquals(today.atTime(9,0),t.atZone(m).toLocalDateTime())
        assertEquals(Phase.FUTURE,Policy.phase(e,t.minusMillis(1),m))
        assertEquals(Phase.DUE,Policy.phase(e,t,m))
        assertEquals(d("2027-03-02"),Policy.trigger(today,m,365).atZone(m).toLocalDate())
        assertThrows(IllegalArgumentException::class.java){Policy.trigger(today,m,366)}
    }
    @Test fun terminalMissSurvivesClockRewindAndOnlyIntentionalRescheduleResets() {
        val e=Entry(1,"Срок",d("2027-02-10"),Outcome.MISSED,leadDays=3)
        val t=Policy.trigger(e.date,m,3)
        assertEquals(Phase.EXPIRED,Policy.phase(e,t.minusSeconds(1),m))
        assertEquals(Outcome.MISSED,Policy.afterEdit(e,e.date,3))
        assertEquals(Outcome.PENDING,Policy.afterEdit(e,e.date,7))
        assertEquals(Outcome.PENDING,Policy.afterEdit(e,e.date.plusMonths(1),3))
    }
    @Test fun differentLeadDaysForSameDate() {
        val date=d("2027-02-10")
        for((lead,expected) in listOf(0 to "2027-02-10",1 to "2027-02-09",3 to "2027-02-07",7 to "2027-02-03",30 to "2027-01-11")) {
            assertEquals(d(expected).atTime(9,0),Policy.trigger(date,m,lead).atZone(m).toLocalDateTime())
        }
    }
    @Test fun transientRejectionKeepsOneShotRecoveryButPermissionBlocksWait() {
        var attempts=0
        fun attempt():Submission = submitNotice({true}) {
            attempts++
            if (attempts == 1) throw SecurityException("temporary")
        }
        assertEquals(Submission.RETRY,attempt())
        assertEquals(Submission.ACCEPTED,attempt())
        assertEquals(2,attempts)
        assertEquals(Submission.BLOCKED,submitNotice({false}) { error("blocked") })
        var granted=true
        assertEquals(Submission.BLOCKED,submitNotice({granted}) {
            granted=false
            throw SecurityException("revoked")
        })
        granted=true
        assertEquals(Submission.BLOCKED,submitNotice({granted}) { granted=false })
    }
    @Test fun failedPrearmNeverSkipsDueProcessingOrFinalRetry() {
        val steps=mutableListOf<String>()
        val first=schedulePass(prearm={steps.add("pre");error("alarm unavailable")},
            processDue={steps.add("due")},finalArm={steps.add("final");"exact"},unknown="unknown")
        assertEquals(listOf("pre","due","final"),steps)
        assertEquals("exact",first)
        steps.clear()
        val second=schedulePass(prearm={steps.add("pre");error("alarm unavailable")},
            processDue={steps.add("due")},finalArm={steps.add("final");error("alarm unavailable")},unknown="unknown")
        assertEquals(listOf("pre","due","final"),steps)
        assertEquals("unknown",second)
    }
}
