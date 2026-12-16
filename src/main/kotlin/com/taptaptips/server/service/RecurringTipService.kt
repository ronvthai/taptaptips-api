package com.taptaptips.server.service

import com.taptaptips.server.domain.RecurringTip
import com.taptaptips.server.domain.RecurringTipStatus.ACTIVE
import com.taptaptips.server.domain.RecurringTipStatus.CANCELED
import com.taptaptips.server.domain.RecurringTipStatus.PAUSED
import com.taptaptips.server.repo.AppUserRepository
import com.taptaptips.server.repo.RecurringTipRepository
import com.taptaptips.server.web.CreateTipRequest
import com.taptaptips.server.web.TipResult
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Monthly tips.
 *
 * SETUP (POST /tips/recurring)
 *   The phone signs a normal tip request with "|MONTHLY" appended to the
 *   signed message. The first tip is charged right away, through the same
 *   TipChargeService as a tap. If it goes through (CONFIRMED or HELD), the
 *   monthly tip stays ACTIVE and is next charged on the same day next month
 *   (days 29–31 become the 28th, so every month has the day).
 *
 * EACH MONTH (sweep(), every 15 min)
 *   Due rows are CLAIMED first (one conditional UPDATE), then charged with a
 *   nonce built from the row id, the period and the attempt number. If the
 *   server dies mid-charge the row comes back after the lease, finds the tip
 *   it already created under that nonce, and does NOT charge again.
 *
 *   Success → next month, failure count reset, sender notified.
 *   Temporary failure (card declined, hold caps) → retried after
 *   [retryAfter], up to [maxAttempts] times in the period.
 *   Permanent problem (no card, receiver unavailable, …) or attempts used up
 *   → PAUSED with a reason the app shows, and the sender is notified. Nothing
 *   is charged again until they resume it.
 *
 *   A missed period is never back-charged: after downtime or a resume, the
 *   next charge is the next upcoming day of the month.
 */
@Service
class RecurringTipService(
    private val recurring: RecurringTipRepository,
    private val users: AppUserRepository,
    private val security: TipSecurityService,
    private val charger: TipChargeService,
    private val fcm: FcmNotificationService,
    private val jdbc: JdbcTemplate,
    @Value("\${tips.recurring.enabled:true}") private val enabled: Boolean,
    @Value("\${tips.recurring.maxPerSender:20}") private val maxPerSender: Long,
    @Value("\${tips.recurring.maxAttempts:3}") private val maxAttempts: Int,
    @Value("\${tips.recurring.retryAfterHours:24}") private val retryAfterHours: Long,
    @Value("\${tips.recurring.chargeHourLocal:10}") private val chargeHourLocal: Int,
    @Value("\${tips.recurring.batchSize:50}") private val batchSize: Int,
    /** How far ahead a sender may set the first charge ("start on a date"). */
    @Value("\${tips.recurring.maxStartDays:60}") private val maxStartDays: Long
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val OPEN = listOf(ACTIVE, PAUSED)
    private val retryAfter: Duration get() = Duration.ofHours(retryAfterHours)
    private val LEASE: Duration = Duration.ofHours(2)
    private val PERIOD_KEY = DateTimeFormatter.ofPattern("yyyyMM")

    /** Results that mean "this month's tip went through". */
    private val SUCCESS = setOf("CONFIRMED", "HELD", "DUPLICATE")

    /** Results that won't fix themselves by retrying tomorrow. */
    private val PERMANENT = setOf(
        "NO_PAYMENT_METHOD", "SENDER_NOT_SETUP", "RECEIVER_UNAVAILABLE", "AMOUNT_TOO_SMALL"
    )

    // ════════════════════════════════════════════════════════════════════════
    // Schema: one open monthly tip per sender → receiver
    // ════════════════════════════════════════════════════════════════════════

    /**
     * JPA can't declare a partial unique index, so it's created here on
     * startup (idempotent). Runs after Hibernate has created the table.
     * Without it, setup still checks for an open one first; the index only
     * closes the double-tap race.
     */
    @EventListener(ApplicationReadyEvent::class)
    fun ensureSchema() {
        // The table itself, in case Hibernate's auto-DDL doesn't create new
        // tables on this database (same approach as refresh_token / ble_token).
        // Matches the RecurringTip entity; a no-op if it already exists.
        try {
            jdbc.execute(
                """
                CREATE TABLE IF NOT EXISTS recurring_tip (
                    id              uuid          PRIMARY KEY,
                    sender_id       uuid          NOT NULL,
                    receiver_id     uuid          NOT NULL,
                    amount          numeric(18,2) NOT NULL,
                    base_amount     numeric(18,2) NOT NULL,
                    cover_fees      boolean       NOT NULL DEFAULT false,
                    day_of_month    integer       NOT NULL,
                    timezone        varchar(50)   NOT NULL,
                    status          varchar(16)   NOT NULL,
                    next_period     date          NOT NULL,
                    next_charge_at  timestamptz   NOT NULL,
                    failure_count   integer       NOT NULL DEFAULT 0,
                    charge_count    integer       NOT NULL DEFAULT 0,
                    last_charged_at timestamptz,
                    last_result     varchar(32),
                    paused_reason   varchar(255),
                    device_id       uuid,
                    created_at      timestamptz   NOT NULL,
                    updated_at      timestamptz   NOT NULL,
                    canceled_at     timestamptz
                )
                """.trimIndent()
            )
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_recurring_tip_due ON recurring_tip (status, next_charge_at)")
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_recurring_tip_sender ON recurring_tip (sender_id, status)")
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_recurring_tip_receiver ON recurring_tip (receiver_id, status)")
            log.info("✅ recurring_tip table ready")
        } catch (e: Exception) {
            log.error("❌ Could not create recurring_tip table — monthly tips will fail", e)
        }
        try {
            jdbc.execute(
                """
                CREATE UNIQUE INDEX IF NOT EXISTS ux_recurring_tip_open
                    ON recurring_tip (sender_id, receiver_id)
                    WHERE status IN ('ACTIVE', 'PAUSED')
                """.trimIndent()
            )
        } catch (e: Exception) {
            log.error("❌ Could not create ux_recurring_tip_open — duplicate monthly tips are only checked in code", e)
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // App endpoints
    // ════════════════════════════════════════════════════════════════════════

    data class Outcome(val status: String, val recurring: RecurringTipDto? = null)

    fun create(
        req: CreateTipRequest,
        authUserId: UUID,
        baseAmount: BigDecimal?,
        coverFees: Boolean,
        startDate: String? = null
    ): Outcome {
        if (!enabled) return Outcome("MONTHLY_UNAVAILABLE")

        val zone = zoneOrUtc(req.timezone)
        val today = LocalDate.now(zone)

        // A start date is part of what the device signed, so it can't be
        // changed in transit. Checked before the nonce is spent.
        val start: LocalDate? = startDate?.trim()?.takeIf { it.isNotEmpty() }?.let {
            try { LocalDate.parse(it) } catch (e: Exception) { return Outcome("BAD_START_DATE") }
        }
        if (start != null && (start.isBefore(today) || start.isAfter(today.plusDays(maxStartDays))))
            return Outcome("BAD_START_DATE")
        val suffix = if (startDate.isNullOrBlank()) "|MONTHLY" else "|MONTHLY|${startDate.trim()}"

        val v = try { security.verifyRequest(req, authUserId, suffix) }
                catch (e: TipSecurityService.AlreadyProcessed) { return Outcome("DUPLICATE") }

        if (recurring.existsBySenderIdAndReceiverIdAndStatusIn(v.senderId, v.receiverId, OPEN))
            return Outcome("ALREADY_MONTHLY")
        if (recurring.countBySenderIdAndStatusIn(v.senderId, OPEN) >= maxPerSender)
            return Outcome("MONTHLY_LIMIT")

        // Start later: nothing is charged now. The scheduler sends the first
        // tip on the start date, exactly like any later month.
        if (start != null && start.isAfter(today)) return schedule(v, zone, start, baseAmount, coverFees)
        val day = minOf(today.dayOfMonth, 28)
        val nextPeriod = nextOccurrenceAfter(today, day)
        val now = Instant.now()

        // Reserve the row BEFORE charging: a double tap loses on the unique
        // index here instead of charging twice. It isn't due until next month,
        // so the scheduler leaves it alone while the first charge runs.
        val row = try {
            recurring.saveAndFlush(
                RecurringTip(
                    senderId     = v.senderId,
                    receiverId   = v.receiverId,
                    amount       = v.amount,
                    baseAmount   = (baseAmount?.takeIf { it > BigDecimal.ZERO && it <= v.amount } ?: v.amount)
                                       .setScale(2, RoundingMode.HALF_UP),
                    coverFees    = coverFees,
                    dayOfMonth   = day,
                    timezone     = zone.id,
                    nextPeriod   = nextPeriod,
                    nextChargeAt = chargeAt(nextPeriod, zone),
                    deviceId     = v.verifiedDeviceId,
                    createdAt    = now,
                    updatedAt    = now
                )
            )
        } catch (e: DataIntegrityViolationException) {
            return Outcome("ALREADY_MONTHLY")
        }

        // First tip now — same path as a tap.
        val first = try { charger.charge(v, zone.id) }
                    catch (e: Exception) {
                        log.error("❌ First monthly charge crashed for ${row.id}", e)
                        TipResult("PAYMENT_FAILED")
                    }

        if (first.status !in SUCCESS) {
            // Nothing was charged: drop the reservation so they can try again.
            recurring.deleteById(row.id)
            return Outcome(first.status)
        }

        row.chargeCount = 1
        row.lastChargedAt = Instant.now()
        row.lastResult = first.status
        row.updatedAt = Instant.now()
        val saved = recurring.save(row)
        log.info("🔁 Monthly tip ${saved.id}: ${v.senderId} → ${v.receiverId} ${v.amount} on day $day (first: ${first.status})")
        return Outcome(first.status, toDto(saved))
    }

    /**
     * A monthly tip whose first charge is on [start] (a future date). The
     * card and the receiver are checked now so the sender hears about a
     * problem today, not on the start date. Later months fall on the same
     * day, capped at the 28th (a start on the 30th → the 28th after that).
     */
    private fun schedule(
        v: TipSecurityService.VerifiedInput,
        zone: ZoneId,
        start: LocalDate,
        baseAmount: BigDecimal?,
        coverFees: Boolean
    ): Outcome {
        val sender = users.findById(v.senderId).orElse(null) ?: return Outcome("SENDER_NOT_SETUP")
        if (sender.stripeCustomerId == null) return Outcome("SENDER_NOT_SETUP")
        if (sender.defaultPaymentMethodId == null) return Outcome("NO_PAYMENT_METHOD")
        val receiver = users.findById(v.receiverId).orElse(null)
        if (receiver == null || receiver.suspended) return Outcome("RECEIVER_UNAVAILABLE")

        val now = Instant.now()
        val row = try {
            recurring.saveAndFlush(
                RecurringTip(
                    senderId     = v.senderId,
                    receiverId   = v.receiverId,
                    amount       = v.amount,
                    baseAmount   = (baseAmount?.takeIf { it > BigDecimal.ZERO && it <= v.amount } ?: v.amount)
                                       .setScale(2, RoundingMode.HALF_UP),
                    coverFees    = coverFees,
                    dayOfMonth   = minOf(start.dayOfMonth, 28),
                    timezone     = zone.id,
                    nextPeriod   = start,
                    nextChargeAt = chargeAt(start, zone),
                    deviceId     = v.verifiedDeviceId,
                    createdAt    = now,
                    updatedAt    = now
                )
            )
        } catch (e: DataIntegrityViolationException) {
            return Outcome("ALREADY_MONTHLY")
        }
        log.info("🔁 Monthly tip ${row.id}: ${v.senderId} → ${v.receiverId} ${v.amount}, first on $start (scheduled)")
        return Outcome("SCHEDULED", toDto(row))
    }

    fun listForSender(senderId: UUID): List<RecurringTipDto> =
        recurring.findAllBySenderIdAndStatusInOrderByCreatedAtAsc(senderId, OPEN).map { toDto(it) }

    fun pause(id: UUID, senderId: UUID): Outcome {
        val n = recurring.transition(id, senderId, listOf(ACTIVE.name), PAUSED.name, "Paused by you", Instant.now())
        return result(n, id, senderId)
    }

    fun cancel(id: UUID, senderId: UUID): Outcome {
        val n = recurring.transition(id, senderId, OPEN.map { it.name }, CANCELED.name, null, Instant.now())
        return if (n == 1) Outcome("CANCELED") else Outcome("NOT_FOUND")
    }

    /**
     * Back to ACTIVE. The next charge is the next upcoming day of the month;
     * a period missed while paused isn't charged.
     */
    fun resume(id: UUID, senderId: UUID): Outcome {
        val r = recurring.findByIdAndSenderId(id, senderId) ?: return Outcome("NOT_FOUND")
        if (r.status != PAUSED) return Outcome("NOT_PAUSED", toDto(r))

        val sender = users.findById(senderId).orElse(null) ?: return Outcome("NOT_FOUND")
        if (sender.stripeCustomerId == null || sender.defaultPaymentMethodId == null)
            return Outcome("NO_PAYMENT_METHOD", toDto(r))
        val receiver = users.findById(r.receiverId).orElse(null)
        if (receiver == null || receiver.suspended) return Outcome("RECEIVER_UNAVAILABLE", toDto(r))

        val zone = zoneOrUtc(r.timezone)
        val next = nextChargeFrom(Instant.now(), r.dayOfMonth, zone)
        r.status = ACTIVE
        r.pausedReason = null
        r.failureCount = 0
        r.nextPeriod = next
        r.nextChargeAt = chargeAt(next, zone)
        r.updatedAt = Instant.now()
        return Outcome("RESUMED", toDto(recurring.save(r)))
    }

    /**
     * Change the monthly amount, "cover the fees" and the day of the month.
     * Nothing is charged. The new amount is signed by the sender's device,
     * like the setup ("|MONTHLY_EDIT|<id>|<day>").
     *
     * The next tip moves to the new day in the same month it was due
     * (or the month after, if that day has already passed), so a month is
     * never charged twice or skipped by an edit.
     *
     * Refused with CHARGING_NOW while this month's tip is due or being
     * retried: the scheduler is about to save the row, and that would undo
     * the edit.
     */
    fun edit(
        id: UUID,
        senderId: UUID,
        req: CreateTipRequest,
        baseAmount: BigDecimal?,
        coverFees: Boolean,
        dayOfMonth: Int
    ): Outcome {
        if (dayOfMonth !in 1..28) return Outcome("BAD_DAY")
        val r = recurring.findByIdAndSenderId(id, senderId) ?: return Outcome("NOT_FOUND")
        if (r.status != ACTIVE && r.status != PAUSED) return Outcome("NOT_FOUND")
        if (req.receiverId != r.receiverId) return Outcome("NOT_FOUND")

        val v = try { security.verifyRequest(req, senderId, "|MONTHLY_EDIT|$id|$dayOfMonth") }
                catch (e: TipSecurityService.AlreadyProcessed) { return Outcome("DUPLICATE") }

        val zone = zoneOrUtc(r.timezone)
        val now = Instant.now()
        if (r.status == ACTIVE && !chargeAt(r.nextPeriod, zone).isAfter(now))
            return Outcome("CHARGING_NOW", toDto(r))

        var next = r.nextPeriod.withDayOfMonth(dayOfMonth)
        if (!chargeAt(next, zone).isAfter(now)) next = next.plusMonths(1).withDayOfMonth(dayOfMonth)
        val base = (baseAmount?.takeIf { it > BigDecimal.ZERO && it <= v.amount } ?: v.amount)
            .setScale(2, RoundingMode.HALF_UP)

        // Only if the scheduler hasn't touched the row since we read it.
        val n = jdbc.update(
            """
            UPDATE recurring_tip
               SET amount = ?, base_amount = ?, cover_fees = ?, day_of_month = ?,
                   next_period = ?, next_charge_at = ?, updated_at = ?
             WHERE id = ? AND sender_id = ? AND status IN ('ACTIVE','PAUSED')
               AND next_charge_at = ?
            """.trimIndent(),
            v.amount.setScale(2, RoundingMode.HALF_UP), base, coverFees, dayOfMonth,
            java.sql.Date.valueOf(next), java.sql.Timestamp.from(chargeAt(next, zone)),
            java.sql.Timestamp.from(now), id, senderId, java.sql.Timestamp.from(r.nextChargeAt)
        )
        if (n != 1) return Outcome("CHARGING_NOW", toDto(r))
        log.info("✏️ Monthly tip $id edited: ${v.amount} on day $dayOfMonth, next $next")
        // Built from the new values: [r] may be cached for this request and
        // wouldn't show the UPDATE above.
        return Outcome("UPDATED", toDto(r).copy(
            amount         = v.amount.setScale(2, RoundingMode.HALF_UP),
            baseAmount     = base,
            coverFees      = coverFees,
            dayOfMonth     = dayOfMonth,
            nextChargeDate = if (r.status == ACTIVE) next.toString() else null
        ))
    }

    private fun result(n: Int, id: UUID, senderId: UUID): Outcome {
        val r = recurring.findByIdAndSenderId(id, senderId) ?: return Outcome("NOT_FOUND")
        return Outcome(if (n == 1) r.status.name else "NO_CHANGE", toDto(r))
    }

    // ════════════════════════════════════════════════════════════════════════
    // Scheduler
    // ════════════════════════════════════════════════════════════════════════

    @Scheduled(fixedDelayString = "\${tips.recurring.sweepMs:900000}", initialDelay = 180_000)
    fun sweep() {
        if (!enabled) return
        try {
            val now = Instant.now()
            val due = recurring.findDueIds(now, batchSize)
            if (due.isNotEmpty()) log.info("🔁 ${due.size} monthly tip(s) due")
            due.forEach { id ->
                if (recurring.claim(id, now, now.plus(LEASE)) == 1) {
                    try { chargeOne(id) }
                    catch (e: Exception) {
                        // Leave it claimed: it retries after the lease, and the
                        // nonce check below stops a second charge.
                        log.error("❌ Monthly tip $id crashed", e)
                    }
                }
            }
        } catch (e: Exception) {
            log.error("❌ Monthly tip sweep failed", e)
        }
    }

    private fun chargeOne(id: UUID) {
        val r = recurring.findById(id).orElse(null) ?: return
        if (r.status != ACTIVE) return
        val zone = zoneOrUtc(r.timezone)

        val sender = users.findById(r.senderId).orElse(null)
        val receiver = users.findById(r.receiverId).orElse(null)
        val receiverName = receiver?.displayName?.takeIf { it.isNotBlank() } ?: "them"

        if (sender == null || sender.suspended) {
            pauseBySystem(r, "Your account can't send tips right now.", null, receiverName)
            return
        }
        if (receiver == null || receiver.suspended) {
            pauseBySystem(r, "$receiverName can't receive tips right now.", "RECEIVER_UNAVAILABLE", receiverName)
            return
        }

        // Stable per period AND attempt: a crash-and-retry reuses it.
        val nonce = "rec-${r.id}-${r.nextPeriod.format(PERIOD_KEY)}-${r.failureCount}"

        val code = when (val already = tipStatusFor(r.senderId, nonce)) {
            null -> charger.charge(
                TipSecurityService.VerifiedInput(
                    senderId         = r.senderId,
                    receiverId       = r.receiverId,
                    amount           = r.amount,
                    nonce            = nonce,
                    timestamp        = Instant.now().toEpochMilli(),
                    verifiedDeviceId = r.deviceId
                ),
                zone.id
            ).status
            "FAILED" -> "PAYMENT_FAILED"
            else -> {
                log.warn("🔧 Monthly tip ${r.id}: tip $nonce already exists ($already) — not charging again")
                "DUPLICATE"
            }
        }

        val now = Instant.now()
        r.lastResult = code
        r.updatedAt = now

        if (code in SUCCESS) {
            val next = nextChargeFrom(now, r.dayOfMonth, zone, after = r.nextPeriod)
            r.failureCount = 0
            r.chargeCount += 1
            r.lastChargedAt = now
            r.nextPeriod = next
            r.nextChargeAt = chargeAt(next, zone)
            recurring.save(r)
            if (code != "DUPLICATE") {
                notify(r.senderId, "Monthly tip sent",
                    "Your ${money(r.baseAmount)} monthly tip to $receiverName went through.", r.id)
            }
            log.info("🔁 Monthly tip ${r.id} charged ($code); next ${r.nextPeriod}")
            return
        }

        r.failureCount += 1
        if (code in PERMANENT || r.failureCount >= maxAttempts) {
            pauseBySystem(r, reasonFor(code, receiverName), code, receiverName)
        } else {
            r.nextChargeAt = now.plus(retryAfter)
            recurring.save(r)
            log.warn("🔁 Monthly tip ${r.id} failed ($code), attempt ${r.failureCount}/$maxAttempts — retrying ${r.nextChargeAt}")
        }
    }

    private fun pauseBySystem(r: RecurringTip, reason: String, code: String?, receiverName: String) {
        r.status = PAUSED
        r.pausedReason = reason.take(255)
        if (code != null) r.lastResult = code
        r.updatedAt = Instant.now()
        recurring.save(r)
        log.warn("⏸️ Monthly tip ${r.id} paused: $reason")
        notify(r.senderId, "Monthly tip paused",
            "Your monthly tip to $receiverName is paused. $reason Open TapTapTips to fix it.", r.id)
    }

    private fun reasonFor(code: String, receiverName: String): String = when (code) {
        "NO_PAYMENT_METHOD", "SENDER_NOT_SETUP" -> "There's no card on file."
        "PAYMENT_FAILED" -> "Your card was declined."
        "RECEIVER_UNAVAILABLE" -> "$receiverName can't receive tips right now."
        "RECEIVER_HOLD_LIMIT" -> "$receiverName has too many tips waiting until they link a bank."
        "SENDER_HOLD_LIMIT" -> "You've reached the daily limit for tips to people who haven't linked a bank."
        "AMOUNT_TOO_SMALL" -> "The amount is too small to cover processing fees."
        else -> "The tip couldn't be sent ($code)."
    }

    private fun notify(userId: UUID, title: String, body: String, recurringId: UUID) {
        try {
            fcm.sendSimple(userId, title, body, mapOf(
                "type" to "recurring_tip",
                "recurringTipId" to recurringId.toString()
            ))
        } catch (e: Exception) {
            log.warn("⚠️ Monthly tip notice to $userId failed: ${e.message}")
        }
    }

    /** Status of the tip already created under [nonce], or null if none. */
    private fun tipStatusFor(senderId: UUID, nonce: String): String? =
        jdbc.query(
            "SELECT status FROM tip WHERE sender_id = ? AND nonce = ? LIMIT 1",
            RowMapper { rs, _ -> rs.getString(1) },
            senderId, nonce
        ).firstOrNull()

    // ════════════════════════════════════════════════════════════════════════
    // Dates
    // ════════════════════════════════════════════════════════════════════════

    private fun zoneOrUtc(tz: String?): ZoneId =
        try { ZoneId.of(tz ?: "UTC") } catch (e: Exception) { ZoneId.of("UTC") }

    /** The charge moment for a period: mid-morning local time. */
    private fun chargeAt(period: LocalDate, zone: ZoneId): Instant =
        period.atTime(LocalTime.of(chargeHourLocal.coerceIn(0, 23), 0)).atZone(zone).toInstant()

    /** [day] in the month after [from]'s month. */
    private fun nextOccurrenceAfter(from: LocalDate, day: Int): LocalDate =
        from.plusMonths(1).withDayOfMonth(day)

    /**
     * The first [day]-of-month date whose charge time is still ahead of [now]
     * (and after [after], when given). Never returns a past period, so a
     * missed month is skipped, not charged late.
     */
    private fun nextChargeFrom(now: Instant, day: Int, zone: ZoneId, after: LocalDate? = null): LocalDate {
        val today = now.atZone(zone).toLocalDate()
        var d = today.withDayOfMonth(day)
        if (after != null && !d.isAfter(after)) d = after.plusMonths(1).withDayOfMonth(day)
        while (!chargeAt(d, zone).isAfter(now)) d = d.plusMonths(1).withDayOfMonth(day)
        return d
    }

    private fun money(a: BigDecimal): String =
        "$" + if (a.stripTrailingZeros().scale() <= 0) a.setScale(0, RoundingMode.HALF_UP).toPlainString()
              else a.setScale(2, RoundingMode.HALF_UP).toPlainString()

    // ════════════════════════════════════════════════════════════════════════
    // DTO
    // ════════════════════════════════════════════════════════════════════════

    private fun toDto(r: RecurringTip): RecurringTipDto {
        val receiver = users.findById(r.receiverId).orElse(null)
        val zone = zoneOrUtc(r.timezone)
        return RecurringTipDto(
            id               = r.id.toString(),
            receiverId       = r.receiverId.toString(),
            receiverName     = receiver?.displayName ?: "",
            receiverHasPhoto = receiver?.profilePicture != null,
            amount           = r.amount,
            baseAmount       = r.baseAmount,
            coverFees        = r.coverFees,
            dayOfMonth       = r.dayOfMonth,
            status           = r.status.name,
            nextChargeDate   = if (r.status == ACTIVE) r.nextChargeAt.atZone(zone).toLocalDate().toString() else null,
            lastChargedAt    = r.lastChargedAt?.toString(),
            lastResult       = r.lastResult,
            pausedReason     = r.pausedReason,
            chargeCount      = r.chargeCount,
            createdAt        = r.createdAt.toString()
        )
    }
}

data class RecurringTipDto(
    val id: String,
    val receiverId: String,
    val receiverName: String,
    val receiverHasPhoto: Boolean,
    /** Charged each month (includes covered fees). */
    val amount: BigDecimal,
    /** What the sender picked. Show this one. */
    val baseAmount: BigDecimal,
    val coverFees: Boolean,
    val dayOfMonth: Int,
    /** ACTIVE | PAUSED */
    val status: String,
    /** yyyy-MM-dd, sender's local date; null while paused. */
    val nextChargeDate: String?,
    val lastChargedAt: String?,
    val lastResult: String?,
    val pausedReason: String?,
    val chargeCount: Int,
    val createdAt: String
)