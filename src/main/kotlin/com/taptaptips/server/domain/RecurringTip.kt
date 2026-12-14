package com.taptaptips.server.domain

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class RecurringTipStatus {
    ACTIVE,
    /** By the sender, or by the server after repeated failures (see pausedReason). */
    PAUSED,
    CANCELED
}

/**
 * A monthly tip: the sender's saved card is charged [amount] on
 * [dayOfMonth] every month, through the same path as a tap
 * (TipChargeService). Each charge is an ordinary Tip row, so it shows up in
 * both people's history, totals, receipts and webhooks like any other tip.
 *
 * One open (ACTIVE or PAUSED) monthly tip per sender → receiver pair is
 * enforced by a partial unique index (RecurringTipService.ensureSchema).
 */
@Entity
@Table(
    name = "recurring_tip",
    indexes = [
        // The scheduler's "what's due" scan.
        Index(name = "idx_recurring_tip_due", columnList = "status,next_charge_at"),
        // "My monthly tips" in the app.
        Index(name = "idx_recurring_tip_sender", columnList = "sender_id,status"),
        Index(name = "idx_recurring_tip_receiver", columnList = "receiver_id,status")
    ]
)
open class RecurringTip(
    @Id val id: UUID = UUID.randomUUID(),

    @Column(name = "sender_id", nullable = false)
    val senderId: UUID,

    @Column(name = "receiver_id", nullable = false)
    val receiverId: UUID,

    /** What is charged each month (already includes "cover the fees" if on). */
    @Column(name = "amount", nullable = false, precision = 18, scale = 2)
    val amount: BigDecimal,

    /** The amount the sender picked, before covering fees. Display only. */
    @Column(name = "base_amount", nullable = false, precision = 18, scale = 2)
    val baseAmount: BigDecimal,

    @Column(name = "cover_fees", nullable = false)
    val coverFees: Boolean = false,

    /** 1–28, so every month has the day. */
    @Column(name = "day_of_month", nullable = false)
    val dayOfMonth: Int,

    /** Sender's time zone; the charge runs mid-morning on that local day. */
    @Column(name = "timezone", nullable = false, length = 50)
    val timezone: String,

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    var status: RecurringTipStatus = RecurringTipStatus.ACTIVE,

    /** The local date of the next scheduled charge (the billing period). */
    @Column(name = "next_period", nullable = false)
    var nextPeriod: LocalDate,

    /** When the scheduler should next try: the period's charge time, or a retry. */
    @Column(name = "next_charge_at", nullable = false)
    var nextChargeAt: Instant,

    /** Failed attempts in the current period. Resets on success. */
    @Column(name = "failure_count", nullable = false)
    var failureCount: Int = 0,

    @Column(name = "charge_count", nullable = false)
    var chargeCount: Int = 0,

    @Column(name = "last_charged_at")
    var lastChargedAt: Instant? = null,

    /** Last charge result code (CONFIRMED, HELD, PAYMENT_FAILED, …). */
    @Column(name = "last_result", length = 32)
    var lastResult: String? = null,

    /** Shown to the sender when PAUSED. */
    @Column(name = "paused_reason", length = 255)
    var pausedReason: String? = null,

    /** Device that signed the setup. Stored on held tips for audit. */
    @Column(name = "device_id")
    val deviceId: UUID? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column(name = "canceled_at")
    var canceledAt: Instant? = null
)
