package pro.veor.d3reminder

import java.time.*

enum class Outcome { PENDING, POSTED, MISSED }
data class Entry(val id: Long, val name: String, val date: LocalDate, val outcome: Outcome,
    val revision: Long = 1, val leadDays: Int = 3, val generation: Long = 1,
    val minuteOfDay: Int = Policy.DEFAULT_MINUTE)
internal fun Entry.notificationTag() = "entry:$id:$generation"
enum class Phase { FUTURE, DUE, SENT, EXPIRED }
object Policy {
    const val DEFAULT_LEAD=3
    const val MAX_LEAD=365
    const val DEFAULT_MINUTE = 9 * 60
    const val MAX_MINUTE = 24 * 60 - 1
    fun trigger(date: LocalDate, zone: ZoneId, leadDays:Int=DEFAULT_LEAD,
                minuteOfDay:Int=DEFAULT_MINUTE): Instant {
        require(leadDays in 0..MAX_LEAD && minuteOfDay in 0..MAX_MINUTE)
        // Store local wall time. Every reschedule uses the current zone's rules.
        return date.minusDays(leadDays.toLong()).atTime(minuteOfDay / 60, minuteOfDay % 60)
            .atZone(zone).toInstant()
    }
    fun phase(entry: Entry, now: Instant, zone: ZoneId): Phase = when {
        entry.outcome == Outcome.POSTED -> Phase.SENT
        entry.outcome == Outcome.MISSED -> Phase.EXPIRED
        entry.date < now.atZone(zone).toLocalDate() -> Phase.EXPIRED
        !now.isBefore(trigger(entry.date, zone, entry.leadDays, entry.minuteOfDay)) -> Phase.DUE
        else -> Phase.FUTURE
    }
    fun changed(entry:Entry,newDate:LocalDate,newLead:Int,minuteOfDay:Int=entry.minuteOfDay) =
        entry.date!=newDate || entry.leadDays!=newLead || entry.minuteOfDay!=minuteOfDay
    fun afterEdit(entry:Entry,newDate:LocalDate,newLead:Int,minuteOfDay:Int=entry.minuteOfDay): Outcome =
        if (changed(entry,newDate,newLead,minuteOfDay)) Outcome.PENDING else entry.outcome
}

internal enum class Submission { ACCEPTED, BLOCKED, RETRY }

// An explicit permission block waits for the user. If Android rejects a post
// while access is still available, leave the existing one-shot recovery armed.
internal inline fun submitNotice(allowed: () -> Boolean, send: () -> Unit): Submission {
    if (!allowed()) return Submission.BLOCKED
    try {
        send()
    } catch (_: SecurityException) {
        return if (allowed()) Submission.RETRY else Submission.BLOCKED
    }
    return if (allowed()) Submission.ACCEPTED else Submission.BLOCKED
}

// Keep due processing independent of either scheduling attempt. A failed
// future/expiry arm must not block current notifications or terminal markers.
internal inline fun <T> schedulePass(prearm:()->Unit, processDue:()->Unit, finalArm:()->T, unknown:T):T {
    runCatching { prearm() }
    processDue()
    return runCatching { finalArm() }.getOrDefault(unknown)
}
