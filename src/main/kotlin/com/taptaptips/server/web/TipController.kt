package com.taptaptips.server.web

import com.taptaptips.server.domain.Tip
import com.taptaptips.server.service.TipHistoryQueries
import com.taptaptips.server.domain.TipStatus
import com.taptaptips.server.domain.HeldTipStatus
import com.taptaptips.server.repo.HeldTipRepository
import com.taptaptips.server.service.HeldTipService
import com.taptaptips.server.repo.AppUserRepository
import com.taptaptips.server.repo.TipRepository
import com.taptaptips.server.service.TipSecurityService
import com.taptaptips.server.service.TipSecurityService.AlreadyProcessed
import com.taptaptips.server.service.NotificationService
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RestController
@RequestMapping("/tips")
class TipController(
    private val tips: TipRepository,
    private val users: AppUserRepository,
    private val security: TipSecurityService,
    private val stripeService: com.taptaptips.server.service.StripePaymentService,
    private val notificationService: NotificationService,
    private val heldTipService: HeldTipService,
    private val heldTips: HeldTipRepository,
    private val history: TipHistoryQueries,
    txManager: PlatformTransactionManager
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Short transactions for the steps around the Stripe call — see create(). */
    private val tx = TransactionTemplate(txManager)

    companion object {
        private const val DEFAULT_PAGE_SIZE = 50
        /**
         * Every history request returns up to this many tips, whatever size the
         * app asks for. Installed apps only ever read page 0 of a date range
         * (Android even asks for size=50), so a week with more than 50 tips
         * showed an incomplete list and total. totalPages is computed from this
         * size, so apps that DO page (the home-screen daily total) still work.
         */
        private const val PAGE_SIZE         = 1000
    }

    private fun authUserId(): UUID =
        UUID.fromString(SecurityContextHolder.getContext().authentication.name)

    /**
     * POST /tips
     *
     * FIX — Orphan tip on Stripe failure:
     *   Tip is saved as PENDING, then Stripe is called inside a try/catch.
     *   On any Stripe exception the tip is immediately marked FAILED — no orphan
     *   PENDING rows that will never settle.
     *
     * FIX — Double FCM notification:
     *   The immediate notifyTipReceived() call has been removed.
     *   StripeWebhookController.handleChargeSucceeded() is the single notification
     *   path. It fires after Stripe confirms funds are captured — the correct moment
     *   to tell the receiver money is on the way. The old pre-confirm notification
     *   fired on tips that could still fail (declined cards, etc.).
     */
    @PostMapping
    fun create(@RequestBody req: CreateTipRequest): TipResult {
        // No @Transactional here on purpose. The Stripe call below takes
        // 0.5–3 s; holding a pooled DB connection (and, on the held path, a row
        // lock on the receiver) for that long meant ~10 simultaneous tips could
        // drain the connection pool and stall every other request. Each DB step
        // now commits on its own:
        //   1. save the PENDING tip (+ AWAITING_PAYMENT hold)  — short tx
        //   2. call Stripe                                     — no tx
        //   3. record the outcome with a conditional UPDATE    — short tx
        val auth = authUserId()
        val v = try { security.verifyRequest(req, auth) }
                catch (e: AlreadyProcessed) { return TipResult("DUPLICATE") }

        val sender   = users.findById(v.senderId).orElseThrow()
        val receiver = users.findById(v.receiverId).orElseThrow()

        val senderCustomerId = sender.stripeCustomerId
            ?: return TipResult("SENDER_NOT_SETUP")
        val paymentMethodId = sender.defaultPaymentMethodId
            ?: return TipResult("NO_PAYMENT_METHOD")

        // Receiver fully onboarded → existing destination-charge flow (money
        // goes straight to their connected account). Otherwise → held flow.
        // NOTE: previously this only checked stripeAccountId != null, but an
        // Express account exists as soon as registration starts onboarding, so
        // half-onboarded receivers fell into the destination path and failed.
        val receiverStripeAccountId = receiver.stripeAccountId
        if (!receiver.stripeOnboarded || receiverStripeAccountId == null) {
            return createHeldTip(req, v, sender, senderCustomerId, paymentMethodId)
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
                        createdAtLocal = now.atZone(ZoneId.of(req.timezone)).toLocalDate(),
                        timezone       = req.timezone,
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
     * holding cap) is now held only for the cap check + insert, not across the
     * Stripe call. That is still race-safe: the new hold is AWAITING_PAYMENT,
     * which counts toward the cap, and it is committed before the lock is
     * released.
     */
    private fun createHeldTip(
        req: CreateTipRequest,
        v: TipSecurityService.VerifiedInput,
        sender: com.taptaptips.server.domain.AppUser,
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
                        createdAtLocal = now.atZone(ZoneId.of(req.timezone)).toLocalDate(),
                        timezone       = req.timezone,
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
            heldTips.markFailedIfAwaiting(reserved.heldId, e.message?.take(1000), now)
            return TipResult("PAYMENT_FAILED")
        }

        // ── 3. Record the outcome ──
        val now = Instant.now()
        if (paymentIntent.status == "requires_payment_method" || paymentIntent.status == "canceled") {
            val reason = paymentIntent.lastPaymentError?.message ?: "Payment ${paymentIntent.status}"
            tips.markFailedIfPending(reserved.tipId, paymentIntent.id, reason.take(255), now)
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

    /** GET /tips/held/summary — what's waiting for the caller once they link a bank. */
    @GetMapping("/held/summary")
    fun heldSummary(): HeldTipService.HeldSummary = heldTipService.summaryFor(authUserId())

    @GetMapping("/received")
    fun getReceivedTips(
        @RequestParam(required = false) date: String?,
        @RequestParam(required = false) startDate: String?,
        @RequestParam(required = false) endDate: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "$DEFAULT_PAGE_SIZE") size: Int
    ): TipPageResult {
        val (start, end) = range(date, startDate, endDate)
        val result = history.received(authUserId(), start, end, page.coerceAtLeast(0), PAGE_SIZE)
        return pageResult(result.rows, result.total, page)
    }

    /**
     * GET /tips/received/total?date=YYYY-MM-DD   (or startDate & endDate)
     *
     * The home-screen "today" figure as one SUM — the apps used to page through
     * every tip of the day and add them up on the phone.
     */
    @GetMapping("/received/total")
    fun getReceivedTotal(
        @RequestParam(required = false) date: String?,
        @RequestParam(required = false) startDate: String?,
        @RequestParam(required = false) endDate: String?
    ): TipTotalResult {
        val (start, end) = range(date, startDate, endDate)
        val t = history.receivedTotal(authUserId(), start, end)
        return TipTotalResult(
            netTotal  = t.netTotal,
            count     = t.count,
            startDate = start.toString(),
            endDate   = end.toString()
        )
    }

    @GetMapping("/sent")
    fun getSentTips(
        @RequestParam(required = false) startDate: String?,
        @RequestParam(required = false) endDate: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "$DEFAULT_PAGE_SIZE") size: Int
    ): TipPageResult {
        val start = startDate?.let { LocalDate.parse(it) } ?: LocalDate.now().withDayOfMonth(1)
        val end   = endDate?.let   { LocalDate.parse(it) } ?: LocalDate.now()
        val result = history.sent(authUserId(), start, end, page.coerceAtLeast(0), PAGE_SIZE)
        return pageResult(result.rows, result.total, page)
    }

    private fun range(date: String?, startDate: String?, endDate: String?): Pair<LocalDate, LocalDate> =
        if (startDate != null && endDate != null) {
            LocalDate.parse(startDate) to LocalDate.parse(endDate)
        } else {
            val d = date?.let { LocalDate.parse(it) } ?: LocalDate.now()
            d to d
        }

    private fun pageResult(rows: List<Any>, total: Long, page: Int) = TipPageResult(
        tips          = rows,
        totalElements = total,
        totalPages    = ((total + PAGE_SIZE - 1) / PAGE_SIZE).toInt(),
        page          = page,
        size          = rows.size
    )
}

data class TipTotalResult(
    /** SUCCEEDED + HELD tips, after fees — what the receiver actually gets. */
    val netTotal: BigDecimal,
    val count: Long,
    val startDate: String,
    val endDate: String
)

data class TipPageResult(
    val tips: List<Any>,
    val totalElements: Long,
    val totalPages: Int,
    val page: Int,
    val size: Int
)

data class TipSummaryDto(
    val id: String,
    val senderId: String,
    val senderName: String,
    /**
     * Whether the sender can currently receive tips (has completed Stripe
     * Connect onboarding). Used by the client's Received tab to gate the
     * "Send Tip Back" button — no point offering the button if the tip
     * would end up held (see HeldTip) instead of paid out right away.
     *
     * Read from the cached `stripeOnboarded` flag on the User entity — no
     * live Stripe API call, so this is cheap to include per row.
     */
    val senderOnboarded: Boolean = false,
    val amount: BigDecimal,
    val netAmount: BigDecimal?   = null,
    val totalFees: BigDecimal?   = null,
    val platformFee: BigDecimal? = null,
    val createdAt: String,
    val createdAtLocal: String,
    val timezone: String,
    /** TipStatus name — PENDING | HELD | SUCCEEDED | FAILED | DISPUTED | REFUNDED */
    val status: String = "SUCCEEDED",
    /** True while the money is parked waiting for the receiver to link a bank. */
    val pendingPayout: Boolean = false
)

data class SentTipSummaryDto(
    val id: String,
    val recipientId: String,
    val recipientName: String,
    val amount: BigDecimal,
    val netAmount: BigDecimal?   = null,
    val totalFees: BigDecimal?   = null,
    val platformFee: BigDecimal? = null,
    val createdAt: String,
    val createdAtLocal: String,
    val timezone: String,
    /** TipStatus name — PENDING | HELD | SUCCEEDED | FAILED | DISPUTED | REFUNDED */
    val status: String = "SUCCEEDED",
    /** True while the money is parked waiting for the receiver to link a bank. */
    val pendingPayout: Boolean = false
)