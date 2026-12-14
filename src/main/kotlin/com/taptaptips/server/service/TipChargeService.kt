package com.taptaptips.server.service

import com.taptaptips.server.domain.AppUser
import com.taptaptips.server.domain.Tip
import com.taptaptips.server.domain.TipStatus
import com.taptaptips.server.repo.AppUserRepository
import com.taptaptips.server.repo.HeldTipRepository
import com.taptaptips.server.repo.TipRepository
import com.taptaptips.server.web.TipResult
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * Charges ONE tip whose sender has already been verified, and records it.
 *
 * This is the body of POST /tips after the signature check, moved here
 * unchanged so monthly tips (RecurringTipService) charge through exactly the
 * same path as a tap: destination charge when the receiver is onboarded,
 * held flow when they aren't, same fees, same caps, same webhooks.
 *
 * Callers:
 *   - TipController.create        (signed request from the phone)
 *   - RecurringTipService         (first charge when set up, then monthly)
 *
 * Returns the same codes the apps already understand:
 *   CONFIRMED | HELD | DUPLICATE | SENDER_NOT_SETUP | NO_PAYMENT_METHOD |
 *   PAYMENT_FAILED | AMOUNT_TOO_SMALL | RECEIVER_UNAVAILABLE |
 *   RECEIVER_HOLD_LIMIT | SENDER_HOLD_LIMIT
 */
@Service
class TipChargeService(
    private val tips: TipRepository,
    private val users: AppUserRepository,
    private val stripeService: StripePaymentService,
    private val heldTipService: HeldTipService,
    private val heldTips: HeldTipRepository,
    private val declineAlerts: DeclineAlertService,
    txManager: PlatformTransactionManager
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Short transactions for the steps around the Stripe call — see charge(). */
    private val tx = TransactionTemplate(txManager)

    /**
     * No @Transactional here on purpose. The Stripe call below takes
     * 0.5–3 s; holding a pooled DB connection (and, on the held path, a row
     * lock on the receiver) for that long meant ~10 simultaneous tips could
     * drain the connection pool and stall every other request. Each DB step
     * commits on its own:
     *   1. save the PENDING tip (+ AWAITING_PAYMENT hold)  — short tx
     *   2. call Stripe                                     — no tx
     *   3. record the outcome with a conditional UPDATE    — short tx
     *
     * The receiver's "tip received" push is sent by
     * StripeWebhookController.handleChargeSucceeded(), as before.
     */
    fun charge(v: TipSecurityService.VerifiedInput, timezone: String): TipResult {
        val sender   = users.findById(v.senderId).orElseThrow()
        val receiver = users.findById(v.receiverId).orElseThrow()

        val senderCustomerId = sender.stripeCustomerId
            ?: return TipResult("SENDER_NOT_SETUP")
        val paymentMethodId = sender.defaultPaymentMethodId
            ?: return TipResult("NO_PAYMENT_METHOD")

        // Receiver fully onboarded → destination-charge flow (money goes
        // straight to their connected account). Otherwise → held flow.
        // An Express account exists as soon as onboarding STARTS, so
        // stripeAccountId != null alone isn't enough.
        val receiverStripeAccountId = receiver.stripeAccountId
        if (!receiver.stripeOnboarded || receiverStripeAccountId == null) {
            return chargeHeld(v, timezone, sender, senderCustomerId, paymentMethodId)
        }

        val feeBreakdown = stripeService.calculateFeeBreakdown(v.amount)

        // ── 1. Record the attempt (commits immediately) ──
        val tipId = try {
            tx.execute {
                val now = Instant.now()
                // References, not the users loaded above: those are detached by
                // now, and merging them would re-SELECT both full user rows.
                tips.save(
                    Tip(
                        sender         = users.getReferenceById(v.senderId),
                        receiver       = users.getReferenceById(v.receiverId),
                        amount         = v.amount,
                        netAmount      = feeBreakdown.receiverGets,
                        totalFees      = feeBreakdown.totalFee,
                        platformFee    = feeBreakdown.platformFee,
                        createdAt      = now,
                        createdAtLocal = now.atZone(ZoneId.of(timezone)).toLocalDate(),
                        timezone       = timezone,
                        nonce          = v.nonce,
                        timestamp      = v.timestamp,
                        verified       = true,
                        status         = TipStatus.PENDING
                    )
                ).id
            }!!
        } catch (e: DataIntegrityViolationException) {
            return TipResult("DUPLICATE")
        }

        // ── 2. Charge (no DB connection held) ──
        val paymentIntent = try {
            stripeService.createPaymentIntentWithSavedMethod(
                amount                  = v.amount,
                receiverStripeAccountId = receiverStripeAccountId,
                senderId                = v.senderId,
                receiverId              = v.receiverId,
                tipNonce                = v.nonce,
                paymentMethodId         = paymentMethodId,
                senderCustomerId        = senderCustomerId
            )
        } catch (e: Exception) {
            log.error("❌ Stripe PaymentIntent failed for tip $tipId: ${e.message}")
            tips.markFailedIfPending(tipId, null, e.message?.take(255), Instant.now())
            declineAlerts.onDecline(v.receiverId, v.senderId)
            return TipResult("PAYMENT_FAILED")
        }

        // ── 3. Record the outcome (commits immediately) ──
        // Off-session confirm is synchronous for cards: record the outcome now
        // instead of leaving the tip PENDING until charge.succeeded arrives (or
        // forever, if that webhook is ever missed). The webhook still runs,
        // re-sets SUCCEEDED idempotently and sends the receiver's notification.
        val now = Instant.now()
        return when (paymentIntent.status) {
            "succeeded" -> {
                tips.recordPaymentOutcome(tipId, paymentIntent.id, paymentIntent.latestCharge,
                    TipStatus.SUCCEEDED.name, now)
                TipResult("CONFIRMED")
            }
            "requires_payment_method", "canceled" -> {
                // Declined without an exception (rare). Never report it as sent.
                val reason = paymentIntent.lastPaymentError?.message ?: "Payment ${paymentIntent.status}"
                tips.markFailedIfPending(tipId, paymentIntent.id, reason.take(255), now)
                declineAlerts.onDecline(v.receiverId, v.senderId)
                TipResult("PAYMENT_FAILED")
            }
            else -> {
                // processing / requires_action: keep PENDING, the webhook settles it.
                tips.recordPaymentOutcome(tipId, paymentIntent.id, null, TipStatus.PENDING.name, now)
                TipResult("CONFIRMED")
            }
        }
    }

    /**
     * Receiver hasn't linked a bank yet. Charge the sender on the platform
     * account and park the money in a HeldTip row; HeldTipService transfers it
     * once the receiver finishes Stripe onboarding (or refunds it on expiry).
     *
     * Returns "HELD" on success so the client can tell the sender the tip went
     * through but will be paid out once the recipient links their bank.
     *
     * The receiver row lock (which stops concurrent tips racing past the
     * holding cap) is held only for the cap check + insert, not across the
     * Stripe call. That is still race-safe: the new hold is AWAITING_PAYMENT,
     * which counts toward the cap, and it is committed before the lock is
     * released.
     */
    private fun chargeHeld(
        v: TipSecurityService.VerifiedInput,
        timezone: String,
        sender: AppUser,
        senderCustomerId: String,
        paymentMethodId: String
    ): TipResult {
        val feeBreakdown = stripeService.calculateFeeBreakdown(v.amount)

        // ── 1. Lock receiver, check caps, record tip + hold (one short tx) ──
        val reserved: HeldReservation = try {
            tx.execute {
                val receiver = users.findByIdForUpdate(v.receiverId)
                    ?: return@execute HeldReservation.Rejected("RECEIVER_UNAVAILABLE")
                heldTipService.rejectionReason(sender.id, receiver, feeBreakdown)
                    ?.let { return@execute HeldReservation.Rejected(it) }

                val now = Instant.now()
                val tip = tips.save(
                    Tip(
                        sender         = users.getReferenceById(sender.id),
                        receiver       = receiver,
                        amount         = v.amount,
                        netAmount      = feeBreakdown.receiverGets,
                        totalFees      = feeBreakdown.totalFee,
                        platformFee    = feeBreakdown.platformFee,
                        createdAt      = now,
                        createdAtLocal = now.atZone(ZoneId.of(timezone)).toLocalDate(),
                        timezone       = timezone,
                        nonce          = v.nonce,
                        timestamp      = v.timestamp,
                        verified       = true,
                        status         = TipStatus.PENDING
                    )
                )
                val held = heldTipService.createHold(tip, feeBreakdown, v.verifiedDeviceId)
                HeldReservation.Reserved(tip.id, held.id, held.transferGroup, receiver.id)
            }!!
        } catch (e: DataIntegrityViolationException) {
            return TipResult("DUPLICATE")
        }
        if (reserved is HeldReservation.Rejected) return TipResult(reserved.code)
        reserved as HeldReservation.Reserved

        // ── 2. Charge (no DB connection or lock held) ──
        val paymentIntent = try {
            stripeService.createHeldPaymentIntent(
                amount           = v.amount,
                senderId         = v.senderId,
                receiverId       = v.receiverId,
                tipId            = reserved.tipId,
                heldTipId        = reserved.heldId,
                tipNonce         = v.nonce,
                transferGroup    = reserved.transferGroup,
                paymentMethodId  = paymentMethodId,
                senderCustomerId = senderCustomerId
            )
        } catch (e: Exception) {
            log.error("❌ Held-tip PaymentIntent failed for tip ${reserved.tipId}: ${e.message}")
            val now = Instant.now()
            tips.markFailedIfPending(reserved.tipId, null, e.message?.take(255), now)
            declineAlerts.onDecline(v.receiverId, v.senderId)
            heldTips.markFailedIfAwaiting(reserved.heldId, e.message?.take(1000), now)
            return TipResult("PAYMENT_FAILED")
        }

        // ── 3. Record the outcome ──
        val now = Instant.now()
        if (paymentIntent.status == "requires_payment_method" || paymentIntent.status == "canceled") {
            val reason = paymentIntent.lastPaymentError?.message ?: "Payment ${paymentIntent.status}"
            tips.markFailedIfPending(reserved.tipId, paymentIntent.id, reason.take(255), now)
            declineAlerts.onDecline(v.receiverId, v.senderId)
            heldTips.markFailedIfAwaiting(reserved.heldId, reason.take(1000), now)
            return TipResult("PAYMENT_FAILED")
        }

        // Off-session confirm usually succeeds synchronously; record the
        // charge now. charge.succeeded will arrive later and is idempotent.
        val charge = paymentIntent.latestCharge.takeIf { paymentIntent.status == "succeeded" }
        tips.recordPaymentOutcome(
            reserved.tipId, paymentIntent.id, charge,
            if (charge != null) TipStatus.HELD.name else TipStatus.PENDING.name, now
        )
        heldTips.recordPaymentOutcome(reserved.heldId, paymentIntent.id, charge, charge != null, now)

        log.info("🅿️ Tip ${reserved.tipId} HELD for receiver ${reserved.receiverId} (${feeBreakdown.receiverGetsCents}¢ net)")
        return TipResult("HELD")
    }

    private sealed class HeldReservation {
        data class Rejected(val code: String) : HeldReservation()
        data class Reserved(
            val tipId: UUID,
            val heldId: UUID,
            val transferGroup: String,
            val receiverId: UUID
        ) : HeldReservation()
    }
}
