package com.hisbaan.orbit.tools

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.BundleCompat
import com.hisbaan.orbit.agent.PendingAction
import com.hisbaan.orbit.agent.Tool
import com.hisbaan.orbit.agent.ToolOutcome
import com.hisbaan.orbit.agent.int
import com.hisbaan.orbit.agent.integerProperty
import com.hisbaan.orbit.agent.objectSchema
import com.hisbaan.orbit.agent.requireString
import com.hisbaan.orbit.agent.string
import com.hisbaan.orbit.agent.stringProperty
import com.hisbaan.orbit.diagnostics.EventLog
import com.hisbaan.orbit.providers.ToolSpec
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** A notification reduced to what's worth reading out. [lines] are the message(s), oldest first. */
data class NotificationText(val app: String, val title: String?, val lines: List<String>, val postedAt: Long, val replyRef: String? = null)

/**
 * Reads the notifications currently in the shade, through Orbit's notification listener.
 * Ongoing ones (navigation, downloads), media players (playing or paused) and group summaries
 * are left out; media_info covers what's playing.
 */
class NotificationsTool(private val context: Context) : Tool {
    private val replies = NotificationReplies()
    val replyTool: Tool get() = replies
    override val untrustedResult = true
    override val privateResult = true
    override val needsUnlock = true

    override val spec = ToolSpec(
        name = "get_notifications",
        description = "Get the user's current notifications (newest first): app, title, text, age and reply_ref when inline reply is available. " +
            "Use it when the user asks about notifications, messages or what they missed. " +
            "Summarize them briefly, grouped by app; read a message out in full only when asked.",
        parameters = objectSchema(
            emptyList(),
            "app" to stringProperty("Only this app's notifications, e.g. 'WhatsApp'"),
            "limit" to integerProperty("Most notifications to return (default 10)", minimum = 1, maximum = 30),
        ),
    )

    override suspend fun invoke(args: JsonObject): ToolOutcome {
        val listener = connectedListener()
            ?: return ToolOutcome("Error: Orbit has no notification access. Tell the user to allow it in Orbit's setup.")
        val active = try {
            listener.activeNotifications.orEmpty().toList()
        } catch (e: SecurityException) {
            return ToolOutcome("Error: Orbit has no notification access. Tell the user to allow it in Orbit's setup.")
        }
        val app = args.string("app")
        val items = readable(active)
            .filter { app == null || it.second.app.contains(app, ignoreCase = true) }
            .sortedByDescending { it.second.postedAt }
        val limit = (args.int("limit") ?: 10).coerceIn(1, 30)
        val shown = items.mapIndexed { index, (sbn, text) ->
            if (index >= limit) text else text.copy(replyRef = registerReply(sbn, text))
        }
        return ToolOutcome(format(shown, limit, System.currentTimeMillis(), app))
    }

    /** The listener, asking the system to rebind it if access is granted but it isn't connected. */
    private suspend fun connectedListener(): MediaAccessService? {
        MediaAccessService.connected?.let { return it }
        // Without access there's nothing to wait for.
        if (context.packageName !in NotificationManagerCompat.getEnabledListenerPackages(context)) return null
        EventLog.log("notifications", "Listener not connected; requesting rebind")
        NotificationListenerService.requestRebind(ComponentName(context, MediaAccessService::class.java))
        repeat(20) {
            delay(100)
            MediaAccessService.connected?.let { return it }
        }
        return null
    }

    private fun readable(active: List<StatusBarNotification>): List<Pair<StatusBarNotification, NotificationText>> {
        // A summary stands in for its group only when none of the group's children are posted.
        val groupsWithChildren = active
            .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .mapNotNull { it.groupKey }
            .toSet()
        return active
            .filter { it.packageName != context.packageName && !it.isOngoing && !it.isMedia }
            .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 || it.groupKey !in groupsWithChildren }
            .mapNotNull { sbn -> toText(sbn)?.let { sbn to it } }
    }

    /** Player controls. Paused players drop the ongoing flag, so [isOngoing] alone lets them through. */
    private val StatusBarNotification.isMedia: Boolean
        get() = notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            notification.category == Notification.CATEGORY_TRANSPORT

    private fun toText(sbn: StatusBarNotification): NotificationText? {
        val extras = sbn.notification.extras
        val title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: extras.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.takeIf { it.isNotBlank() }
        val lines = messages(extras).ifEmpty {
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it.toString() }
                ?: listOfNotNull((extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString())
        }.map { it.trim() }.filter { it.isNotEmpty() }
        if (title == null && lines.isEmpty()) return null
        return NotificationText(appLabel(context, sbn.packageName), title, lines, sbn.postTime)
    }

    private fun registerReply(sbn: StatusBarNotification, text: NotificationText): String? {
        val title = text.title ?: return null
        val target = sbn.replyTarget() ?: return null
        val key = sbn.key
        val postedAt = text.postedAt
        return replies.register("$title on ${text.app}") { message ->
            val current = connectedListener()?.getActiveNotifications(arrayOf(key))?.singleOrNull()
            if (
                current == null || current.key != key || current.postTime != postedAt ||
                current.replyTarget() != target || toText(current)?.title != title
            ) return@register false
            target.send(context, message)
        }
    }

    /** MessagingStyle messages as "Sender: text". The bundle keys are the framework's. */
    private fun messages(extras: Bundle): List<String> {
        val bundles = BundleCompat.getParcelableArray(extras, Notification.EXTRA_MESSAGES, Parcelable::class.java) ?: return emptyList()
        return bundles.filterIsInstance<Bundle>().mapNotNull { message ->
            val text = message.getCharSequence("text")?.toString() ?: return@mapNotNull null
            val sender = BundleCompat.getParcelable(message, "sender_person", Person::class.java)?.name ?: message.getCharSequence("sender")
            // MessagingStyle leaves the sender out of the user's own messages.
            "${sender?.takeIf { it.isNotBlank() } ?: "You"}: $text"
        }
    }

    companion object {
        private const val MAX_LINES = 4
        private const val MAX_LINE_CHARS = 300

        /** The tool result: one block per notification, newest first, with its age. */
        fun format(items: List<NotificationText>, limit: Int, now: Long, app: String? = null): String {
            if (items.isEmpty()) return if (app != null) "No notifications from $app." else "No notifications."
            val shown = items.take(limit)
            return buildString {
                append("${items.size} notification${if (items.size == 1) "" else "s"}, newest first")
                if (items.size > shown.size) append(" (showing ${shown.size})")
                append(":")
                for (n in shown) {
                    append("\n- [${n.app}, ${age(now - n.postedAt)}]")
                    n.replyRef?.let { append(" [reply_ref=$it]") }
                    n.title?.let { append(" ${it.replace('\n', ' ')}") }
                    val lines = n.lines.takeLast(MAX_LINES)
                    if (n.lines.size > lines.size) append(" (${n.lines.size - lines.size} earlier messages)")
                    for (line in lines) append("\n  ${line.replace('\n', ' ').take(MAX_LINE_CHARS)}")
                }
            }
        }

        private fun age(ms: Long): String {
            val minutes = ms / 60_000
            return when {
                minutes < 1 -> "just now"
                minutes < 60 -> "$minutes min ago"
                minutes < 24 * 60 -> "${minutes / 60} h ago"
                else -> "${minutes / (24 * 60)} d ago"
            }
        }
    }
}

private data class ReplyTarget(val intent: PendingIntent, val resultKey: String) {
    fun send(context: Context, message: String): Boolean {
        val fillIn = Intent()
        val results = Bundle().apply { putCharSequence(resultKey, message) }
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(resultKey).build()), fillIn, results)
        return try {
            intent.send(context, 0, fillIn)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }
}

// Some messaging apps omit semanticAction. Accept a single unlabelled free-form input
// only if there is no explicit Reply. Never infer a reply from an action's display text.
private fun StatusBarNotification.replyTarget(): ReplyTarget? {
    if (isOngoing || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
    val actions = notification.actions.orEmpty()
    val explicit = actions.filter { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }
    val candidates = explicit.ifEmpty {
        if (notification.category != Notification.CATEGORY_MESSAGE && !notification.extras.containsKey(Notification.EXTRA_MESSAGES)) return null
        actions.filter { it.semanticAction == Notification.Action.SEMANTIC_ACTION_NONE }
    }
    return candidates.mapNotNull { action ->
        val intent = action.actionIntent ?: return@mapNotNull null
        if (intent.isImmutable || intent.isActivity || intent.creatorPackage != packageName) return@mapNotNull null
        val input = action.remoteInputs.orEmpty().singleOrNull { it.allowFreeFormInput } ?: return@mapNotNull null
        ReplyTarget(intent, input.resultKey)
    }.singleOrNull()
}

/** Only notifications actually offered to the model can be selected. Never address by list position. */
internal class NotificationReplies(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : Tool {
    private companion object { const val REF_TTL_MS = 120_000L }

    private class Destination(val label: String, val created: Long, val send: suspend (String) -> Boolean)
    private val targets = linkedMapOf<String, Destination>()

    @Synchronized
    fun register(label: String, send: suspend (String) -> Boolean): String {
        targets.values.removeAll { now() - it.created > REF_TTL_MS }
        val ref = UUID.randomUUID().toString().take(12)
        targets[ref] = Destination(label, now(), send)
        while (targets.size > 90) targets.remove(targets.keys.first())
        return ref
    }

    override val privateResult = true
    override val needsUnlock = true
    override val spec = ToolSpec(
        name = "reply_notification",
        description = "Prepare a reply to one conversation from get_notifications. Only on explicit request. " +
            "Never guess the ref. Ask if ambiguous. Orbit reads back the draft and asks before sending.",
        parameters = objectSchema(
            listOf("reply_ref", "message"),
            "reply_ref" to stringProperty("Exact reply_ref from get_notifications"),
            "message" to stringProperty("The complete outgoing message, preserving the user's words"),
        ),
    )

    override suspend fun invoke(args: JsonObject): ToolOutcome {
        val ref = args.requireString("reply_ref")
        val message = args.requireString("message").trim()
        val target = synchronized(this) { targets[ref] }?.takeIf { now() - it.created <= REF_TTL_MS }
            ?: return ToolOutcome("Unknown or expired reply_ref. Check get_notifications again.")
        val question = "Reply to ${target.label} with “$message”. Send it?"
        return ToolOutcome(
            "Draft only. Ask: $question",
            pending = PendingAction("reply to notification", needsUnlock = true, question = question) {
                val valid = synchronized(this) { targets.remove(ref) === target }
                if (valid && now() - target.created <= REF_TTL_MS && target.send(message)) {
                    ToolOutcome("Reply submitted to the app.", done = true)
                } else {
                    ToolOutcome("Reply not sent. The notification changed or is unavailable. Check notifications and ask again.")
                }
            },
        )
    }
}
