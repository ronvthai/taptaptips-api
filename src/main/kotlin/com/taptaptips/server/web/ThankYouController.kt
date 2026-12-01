package com.taptaptips.server.web

import com.taptaptips.server.service.ThankYouNotifier
import com.taptaptips.server.service.ThankYouService
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.*
import java.util.UUID

/**
 * Emoji thank-yous (receiver → tip sender) with Accept / Block on the sender's side.
 *
 * Receiver (the person who got the tip):
 *   GET  /thanks/options            → { emojis: [...8], max: 3 }
 *   POST /thanks                    { tipId, emojis: ["🙏","❤️"] } → { status: "SENT" }
 *   GET  /thanks/given              → { thanked: { tipId: ["🙏","❤️"] } }
 *
 * Tip sender (the person being thanked):
 *   GET  /thanks/inbox              → { pendingCount, items: [...] }
 *   POST /thanks/{id}/accept        → { updated: n }
 *   POST /thanks/{id}/block         → { updated: n }
 *   GET  /thanks/blocked            → { blocked: [{ userId, name, blockedAt }] }
 *   DELETE /thanks/blocked/{userId} → { status: "UNBLOCKED" }
 *
 * All endpoints need a signed-in user (covered by anyRequest().authenticated()).
 */
@RestController
@RequestMapping("/thanks")
class ThankYouController(
    private val service: ThankYouService,
    private val notifier: ThankYouNotifier
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class SendThanksRequest(val tipId: UUID, val emojis: List<String> = emptyList())

    private fun authUserId(): UUID =
        UUID.fromString(SecurityContextHolder.getContext().authentication.name)

    @GetMapping("/options")
    fun options(): Map<String, Any> =
        mapOf("emojis" to ThankYouService.ALLOWED_EMOJI, "max" to ThankYouService.MAX_EMOJI)

    @PostMapping
    fun send(@RequestBody req: SendThanksRequest): Map<String, Any> {
        val result = service.send(authUserId(), req.tipId, req.emojis)
        // After the save has committed. A push failure never fails the request.
        if (result.notify) {
            runCatching { notifier.notifyNewThankYou(result.thankYou) }
                .onFailure { log.warn("Thank-you push failed: ${it.message}") }
        }
        // Same answer whether or not the tip sender has blocked this person.
        return mapOf("status" to "SENT")
    }

    @GetMapping("/given")
    fun given(): Map<String, Any> = mapOf("thanked" to service.given(authUserId()))

    @GetMapping("/inbox")
    fun inbox(): ThankYouService.Inbox = service.inbox(authUserId())

    @PostMapping("/{id}/accept")
    fun accept(@PathVariable id: UUID): Map<String, Any> =
        mapOf("updated" to service.accept(authUserId(), id))

    @PostMapping("/{id}/block")
    fun block(@PathVariable id: UUID): Map<String, Any> =
        mapOf("updated" to service.block(authUserId(), id))

    @GetMapping("/blocked")
    fun blocked(): Map<String, Any> = mapOf("blocked" to service.blocked(authUserId()))

    /** Block a person's thank-yous by user id (Tip Summary → Sent → expand). */
    @PostMapping("/blocked/{userId}")
    fun blockUser(@PathVariable userId: UUID): Map<String, Any> =
        mapOf("updated" to service.blockUser(authUserId(), userId))

    @DeleteMapping("/blocked/{userId}")
    fun unblock(@PathVariable userId: UUID): Map<String, Any> {
        service.unblock(authUserId(), userId)
        return mapOf("status" to "UNBLOCKED")
    }
}
