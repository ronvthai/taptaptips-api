package com.taptaptips.server.service

import com.taptaptips.server.repo.AppUserRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Emails you (APP_ALERT_EMAIL) when one account racks up declined payments.
 *
 * Called after every declined tip — in-app (TipChargeService, so monthly tips
 * too), web link (GuestTipService) and late declines from Stripe's webhook.
 * Two checks per decline:
 *
 *   TO a receiver   declined tips to one person, app + web link. Many
 *                   different failing cards to one account is what card
 *                   testing / stolen-card cash-out looks like.
 *   FROM a sender   one person's card declining again and again (expired
 *                   card, or someone trying stolen cards from the app).
 *
 * When either count reaches "Decline alert: declines" within "Decline alert:
 * window" (admin Settings → Alerts), one email goes out for that account, and
 * no more for that account until the window has passed, so a burst doesn't
 * flood your inbox. 0 declines = off. Blank APP_ALERT_EMAIL = log only.
 *
 * Runs on its own thread: never slows down or breaks the payment that failed.
 */
@Service
class DeclineAlertService(
    private val jdbc: JdbcTemplate,
    private val users: AppUserRepository,
    private val email: EmailService,
    private val settings: RuntimeSettings,
    @Value("\${tips.guest.baseUrl:https://tip.taptaptips.com}") private val baseUrl: String,
    @Value("\${tips.guest.timezone:America/Los_Angeles}") zone: String
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val zoneId: ZoneId = runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.of("America/Los_Angeles"))
    private val timeFmt = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US).withZone(zoneId)

    /** "R:<id>" / "S:<id>" → when we last emailed about it. */
    private val lastAlert = ConcurrentHashMap<String, Instant>()

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "decline-alerts").apply { isDaemon = true }
    }

    /** A tip just failed. Either id may be null (web-link tips have no sender). */
    fun onDecline(receiverId: UUID?, senderId: UUID?) {
        worker.execute {
            try {
                val threshold = settings.int(RuntimeSettings.DECLINE_ALERT_COUNT)
                if (threshold <= 0) return@execute
                val window = Duration.ofMinutes(settings.long(RuntimeSettings.DECLINE_ALERT_MINUTES).coerceAtLeast(1))
                val since = Instant.now().minus(window)
                receiverId?.let { check("R", it, threshold, window, since) }
                senderId?.let { check("S", it, threshold, window, since) }
            } catch (e: Exception) {
                log.warn("⚠️ Decline alert check failed: ${e.message}")
            }
        }
    }

    private data class Failure(val at: Instant, val cents: Long, val source: String, val other: String, val reason: String?)

    private fun check(kind: String, userId: UUID, threshold: Int, window: Duration, since: Instant) {
        val failures = if (kind == "R") failuresTo(userId, since) else failuresFrom(userId, since)
        if (failures.size < threshold) return

        // One email per account per window.
        val key = "$kind:$userId"
        val now = Instant.now()
        val prev = lastAlert[key]
        if (prev != null && prev.isAfter(now.minus(window))) return
        lastAlert[key] = now

        val user = users.findById(userId).orElse(null)
        val name = user?.displayName?.takeIf { it.isNotBlank() } ?: "(no name)"
        val mins = window.toMinutes()
        val subject = if (kind == "R")
            "[TapTapTips] ${failures.size} declined tips to $name in $mins min"
        else
            "[TapTapTips] ${failures.size} declined payments from $name in $mins min"

        val body = buildString {
            appendLine(if (kind == "R")
                "${failures.size} tips TO this account were declined in the last $mins minutes."
            else
                "${failures.size} tips FROM this account were declined in the last $mins minutes.")
            appendLine()
            appendLine("Account:  $name")
            appendLine("Email:    ${user?.email ?: "—"}")
            appendLine("User ID:  $userId")
            if (user?.suspended == true) appendLine("Status:   already SUSPENDED")
            appendLine()
            appendLine(if (kind == "R")
                "Many different cards failing for one receiver can be card testing or a stolen-card " +
                    "cash-out. Web-link tips to them pause on their own after the limit in Settings; " +
                    "app tips don't."
            else
                "Usually an expired or maxed-out card. Many declines in a short time can also mean " +
                    "someone trying stolen cards.")
            appendLine()
            appendLine("Latest declines (${zoneId.id}):")
            failures.take(15).forEach { f ->
                appendLine("  ${timeFmt.format(f.at)}  ${money(f.cents)}  ${f.source}  " +
                    (if (kind == "R") "from " else "to ") + f.other +
                    (f.reason?.takeIf { it.isNotBlank() }?.let { "  — ${it.take(120)}" } ?: ""))
            }
            if (failures.size > 15) appendLine("  … and ${failures.size - 15} more")
            appendLine()
            appendLine("Open in the admin console: ${baseUrl.trimEnd('/')}/console#/user/$userId")
            user?.stripeAccountId?.let { appendLine("Stripe payout account: $it") }
            appendLine()
            appendLine("You'll get at most one of these per account every $mins minutes. " +
                "Change the limits in the admin console: Settings → Alerts.")
        }

        log.warn("🚨 $subject")
        email.sendAdminAlertAsync(subject, body)
    }

    /** Declined tips TO [userId]: app tips (tip) + web-link tips (guest_tip). */
    private fun failuresTo(userId: UUID, since: Instant): List<Failure> {
        val ts = Timestamp.from(since)
        val app = jdbc.query(
            """
            SELECT t.created_at, ROUND(t.amount * 100) AS cents, t.failure_reason,
                   COALESCE(s.display_name, '(unknown)') AS other
              FROM tip t LEFT JOIN app_user s ON s.id = t.sender_id
             WHERE t.receiver_id = ? AND t.status = 'FAILED' AND t.created_at >= ?
            """.trimIndent(),
            RowMapper { rs, _ ->
                Failure(rs.getTimestamp(1).toInstant(), rs.getLong(2), "app", rs.getString(4), rs.getString(3))
            },
            userId, ts
        )
        val web = jdbc.query(
            """
            SELECT created_at, amount_cents FROM guest_tip
             WHERE receiver_id = ? AND status = 'FAILED' AND created_at >= ?
            """.trimIndent(),
            RowMapper { rs, _ ->
                Failure(rs.getTimestamp(1).toInstant(), rs.getLong(2), "web link", "a guest", null)
            },
            userId, ts
        )
        return (app + web).sortedByDescending { it.at }
    }

    /** Declined tips FROM [userId] (their card). */
    private fun failuresFrom(userId: UUID, since: Instant): List<Failure> =
        jdbc.query(
            """
            SELECT t.created_at, ROUND(t.amount * 100) AS cents, t.failure_reason,
                   COALESCE(r.display_name, '(unknown)') AS other
              FROM tip t LEFT JOIN app_user r ON r.id = t.receiver_id
             WHERE t.sender_id = ? AND t.status = 'FAILED' AND t.created_at >= ?
             ORDER BY t.created_at DESC
            """.trimIndent(),
            RowMapper { rs, _ ->
                Failure(rs.getTimestamp(1).toInstant(), rs.getLong(2), "app", rs.getString(4), rs.getString(3))
            },
            userId, Timestamp.from(since)
        )

    private fun money(cents: Long): String = "$" + String.format(Locale.US, "%.2f", cents / 100.0)
}
