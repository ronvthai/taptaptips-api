package com.taptaptips.server.web

import com.taptaptips.server.service.TipHistoryQueries
import com.taptaptips.server.service.HeldTipService
import com.taptaptips.server.service.TipChargeService
import com.taptaptips.server.service.TipSecurityService
import com.taptaptips.server.service.TipSecurityService.AlreadyProcessed
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

@RestController
@RequestMapping("/tips")
class TipController(
    private val security: TipSecurityService,
    private val charger: TipChargeService,
    private val heldTipService: HeldTipService,
    private val history: TipHistoryQueries
) {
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
     * POST /tips — verify the signed request, then charge it.
     *
     * The charging steps (save PENDING → Stripe → record outcome, or the held
     * flow when the receiver hasn't linked a bank) live in TipChargeService so
     * monthly tips charge through exactly the same code.
     */
    @PostMapping
    fun create(@RequestBody req: CreateTipRequest): TipResult {
        val v = try { security.verifyRequest(req, authUserId()) }
                catch (e: AlreadyProcessed) { return TipResult("DUPLICATE") }
        return charger.charge(v, req.timezone)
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
