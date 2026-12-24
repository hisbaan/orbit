package com.hisbaan.orbit.tools

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.AlarmClock
import com.hisbaan.orbit.agent.Tool
import com.hisbaan.orbit.agent.ToolOutcome
import com.hisbaan.orbit.agent.int
import com.hisbaan.orbit.agent.integerProperty
import com.hisbaan.orbit.agent.objectSchema
import com.hisbaan.orbit.agent.string
import com.hisbaan.orbit.agent.stringProperty
import com.hisbaan.orbit.providers.ToolSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Sends set-timer / set-alarm requests to the clock app one at a time. Google Clock handles
 * them in a single-instance activity and drops a request that arrives while it's still
 * handling the previous one: two timers in one reply (4 ms apart) made only the first.
 * Verified on the Pixel: back to back, one timer; 0.3 s apart, both.
 */
internal object ClockApp {
    private const val GAP_MS = 600L
    private val lock = Mutex()
    private var lastSentAt = 0L

    suspend fun send(context: Context, intent: Intent) = lock.withLock {
        val wait = lastSentAt + GAP_MS - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
        context.startActivity(intent)
        lastSentAt = SystemClock.elapsedRealtime()
    }
}

/** Timers via the clock app, without showing its UI. Immediate. */
class SetTimerTool(private val context: Context) : Tool {
    override val confirms = true

    override val spec = ToolSpec(
        name = "set_timer",
        description = "Start a countdown timer.",
        parameters = objectSchema(
            listOf("seconds"),
            "seconds" to integerProperty("Timer length in seconds", minimum = 1, maximum = 86_400),
            "label" to stringProperty("Optional label, e.g. 'pasta'"),
        ),
    )

    override suspend fun invoke(args: JsonObject): ToolOutcome {
        val seconds = args.int("seconds")?.takeIf { it in 1..86_400 }
            ?: return ToolOutcome("Error: seconds must be between 1 and 86400")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        args.string("label")?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        ClockApp.send(context, intent)
        return ToolOutcome("Timer set for $seconds seconds.", done = true)
    }
}

/**
 * When an alarm said as a time of day goes off. The model passes the hour as the user said it
 * and an AM/PM only if they said one, since it doesn't know the time without a lookup and
 * guessed blind between 7 and 19. Resolved here against the phone's clock instead.
 */
internal object AlarmTime {
    data class Resolved(val at: ZonedDateTime, val guessed: Boolean)

    /**
     * [hour] 0-23. [period] "am"/"pm" fixes a 1-12 hour; without one, a 1-12 hour is whichever
     * of its AM and PM times comes next ("7" at 11 pm is 7 AM, at 2 pm it's 7 PM). An hour of 0
     * or 13-23 is a 24-hour time and ignores [period].
     */
    fun resolve(hour: Int, minute: Int, period: String?, now: ZonedDateTime): Resolved {
        val twelveHour = hour in 1..12
        val candidates = when {
            !twelveHour -> listOf(hour)
            period == "am" -> listOf(hour % 12)
            period == "pm" -> listOf(hour % 12 + 12)
            else -> listOf(hour % 12, hour % 12 + 12)
        }
        val at = candidates.minOf { next(it, minute, now) }
        return Resolved(at, guessed = candidates.size > 1)
    }

    /** The next time the clock reads [hour]:[minute], strictly after [now]. */
    private fun next(hour: Int, minute: Int, now: ZonedDateTime): ZonedDateTime {
        val today = now.with(LocalTime.of(hour, minute))
        return if (today.isAfter(now)) today else now.toLocalDate().plusDays(1).atTime(hour, minute).atZone(now.zone)
    }

    /** "7:00 AM tomorrow (Tuesday), in 8 hours 20 minutes". */
    fun describe(at: ZonedDateTime, now: ZonedDateTime): String {
        val time = at.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
        val day = when (ChronoUnit.DAYS.between(now.toLocalDate(), at.toLocalDate())) {
            0L -> "today"
            else -> "tomorrow (${at.format(DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH))})"
        }
        val minutes = Duration.between(now, at).toMinutes().coerceAtLeast(1)
        val hours = minutes / 60
        val rest = minutes % 60
        val until = listOfNotNull(
            hours.takeIf { it > 0 }?.let { "$it hour${if (it == 1L) "" else "s"}" },
            rest.takeIf { it > 0 }?.let { "$it minute${if (it == 1L) "" else "s"}" },
        ).joinToString(" ")
        return "$time $day, in $until"
    }
}

/** Alarms via the clock app, without showing its UI. Immediate. */
class SetAlarmTool(
    private val context: Context,
    private val clock: () -> ZonedDateTime = ZonedDateTime::now,
) : Tool {
    override val confirms = true

    override val spec = ToolSpec(
        name = "set_alarm",
        description = "Set an alarm for a time of day; it goes off the next time the clock reads that time. Pass the " +
            "time as the user said it: \"7\" is hour 7 with no period, \"7 pm\" is hour 7 with period pm, \"19:00\" " +
            "is hour 19. No current_time lookup is needed. If the user gave no AM/PM, the result says which one was " +
            "set; tell them.",
        parameters = objectSchema(
            listOf("hour", "minute"),
            "hour" to integerProperty(
                "Hour as the user said it: 1-12, or 0-23 if they used a 24-hour time. Don't convert to 24-hour yourself.",
                minimum = 0,
                maximum = 23,
            ),
            "minute" to integerProperty("Minute", minimum = 0, maximum = 59),
            "period" to stringProperty(
                "am or pm, only if the user made it clear (\"am\", \"pm\", \"in the morning\", \"tonight\", \"this " +
                    "afternoon\"). Leave it out otherwise: the next one of the two is chosen.",
                enum = listOf("am", "pm"),
            ),
            "label" to stringProperty("Optional label"),
        ),
    )

    override suspend fun invoke(args: JsonObject): ToolOutcome {
        val hour = args.int("hour")?.takeIf { it in 0..23 } ?: return ToolOutcome("Error: hour must be 0-23")
        val minute = args.int("minute")?.takeIf { it in 0..59 } ?: return ToolOutcome("Error: minute must be 0-59")
        val period = args.string("period")?.lowercase()?.takeIf { it == "am" || it == "pm" }
        val now = clock()
        val alarm = AlarmTime.resolve(hour, minute, period, now)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, alarm.at.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, alarm.at.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        args.string("label")?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        ClockApp.send(context, intent)
        val set = "Alarm set for ${AlarmTime.describe(alarm.at, now)}."
        // A guessed AM/PM is news to the model, whose confirmation was written before it was
        // picked: hand it the result to say instead of ending the turn on that confirmation.
        return if (alarm.guessed) {
            ToolOutcome("$set The user didn't say AM or PM; tell them which time was set, briefly.")
        } else {
            ToolOutcome(set, done = true)
        }
    }
}

/**
 * The current date and time. A tool rather than part of the system prompt, so the prompt
 * stays identical between requests and the provider's prompt cache keeps hitting.
 */
class CurrentTimeTool(private val clock: () -> ZonedDateTime = ZonedDateTime::now) : Tool {
    override val spec = ToolSpec(
        name = "current_time",
        description = "Get the current date, time and time zone. Use it for the time or date, and before working out " +
            "anything relative to now (\"in two hours\", \"next Friday\").",
        parameters = objectSchema(),
    )

    override suspend fun invoke(args: JsonObject): ToolOutcome {
        val now = clock()
        return ToolOutcome("${now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH))} (${now.zone.id})")
    }
}
