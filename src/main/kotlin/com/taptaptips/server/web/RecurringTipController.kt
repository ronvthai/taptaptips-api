package com.taptaptips.server.web

import com.taptaptips.server.service.RecurringTipDto
import com.taptaptips.server.service.RecurringTipService
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.util.UUID

/**
 * Monthly tips (signed in).
 *
 *   POST /tips/recurring                {tip, baseAmount, coverFees, startDate?} → {status, recurring}
 *        tip = a normal signed CreateTipRequest, but the signed message ends
 *        in "|MONTHLY" (or "|MONTHLY|<startDate>" when startDate is sent).
 *        No startDate: the first tip is charged now. startDate (yyyy-MM-dd,
 *        tomorrow up to 60 days out): nothing is charged now; the first tip
 *        goes out on that date.
 *   GET  /tips/recurring                → my ACTIVE and PAUSED monthly tips
 *   POST /tips/recurring/{id}/pause     → {status, recurring}
 *   POST /tips/recurring/{id}/resume    → {status, recurring}
 *   POST /tips/recurring/{id}/cancel    → {status}
 *
 * status on setup: CONFIRMED | HELD (first tip sent, monthly is on),
 * SCHEDULED (nothing charged yet, first tip on startDate), or the same
 * failure codes as POST /tips, plus ALREADY_MONTHLY | MONTHLY_LIMIT |
 * MONTHLY_UNAVAILABLE | BAD_START_DATE. When charging now, nothing is set up
 * unless the first tip went through.
 */
@RestController
@RequestMapping("/tips/recurring")
class RecurringTipController(private val service: RecurringTipService) {

    private fun me(): UUID = UUID.fromString(SecurityContextHolder.getContext().authentication.name)

    data class CreateRecurringTipRequest(
        val tip: CreateTipRequest,
        /** What the sender picked, before covering fees (display only). */
        val baseAmount: BigDecimal? = null,
        val coverFees: Boolean = false,
        /** First charge date (yyyy-MM-dd, sender's time zone). Null = charge now. */
        val startDate: String? = null
    )

    data class RecurringTipResult(val status: String, val recurring: RecurringTipDto? = null)

    @PostMapping
    fun create(@RequestBody req: CreateRecurringTipRequest): RecurringTipResult =
        service.create(req.tip, me(), req.baseAmount, req.coverFees, req.startDate).let { RecurringTipResult(it.status, it.recurring) }

    @GetMapping
    fun list(): List<RecurringTipDto> = service.listForSender(me())

    @PostMapping("/{id}/pause")
    fun pause(@PathVariable id: UUID): RecurringTipResult =
        service.pause(id, me()).let { RecurringTipResult(it.status, it.recurring) }

    @PostMapping("/{id}/resume")
    fun resume(@PathVariable id: UUID): RecurringTipResult =
        service.resume(id, me()).let { RecurringTipResult(it.status, it.recurring) }

    @PostMapping("/{id}/cancel")
    fun cancel(@PathVariable id: UUID): RecurringTipResult =
        service.cancel(id, me()).let { RecurringTipResult(it.status, it.recurring) }
}
