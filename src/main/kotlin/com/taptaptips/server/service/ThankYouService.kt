package com.taptaptips.server.service

import com.taptaptips.server.domain.*
import com.taptaptips.server.repo.AppUserRepository
import com.taptaptips.server.repo.ThankYouContactRepository
import com.taptaptips.server.repo.ThankYouRepository
import com.taptaptips.server.repo.TipRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Emoji thank-yous from a tip's receiver back to its sender, with the sender
 * deciding once per person whether to accept or block them.
 *
 * Flow:
 *   1. Receiver: POST /thanks { tipId, emojis }  (1–3 from ALLOWED_EMOJI)
 *   2. Sender has no decision about this person → PENDING + push "sent you a thank-you"
 *      Sender ACCEPTED them before            → SHOWN   + push with the emoji
 *      Sender BLOCKED them                    → HIDDEN, no push, thanker isn't told
 *   3. Sender: Accept / Block on any PENDING one → applies to that person from now on.
 *      Unblock → decision removed, next thank-you asks again.
 *
 * Blocking only affects thank-yous — tipping in either direction still works.
 */
@Service
class ThankYouService(
    private val thanks: ThankYouRepository,
    private val contacts: ThankYouContactRepository,
    private val tips: TipRepository,
    private val users: AppUserRepository
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        /** Keep in sync with the apps (ThankYou.ALLOWED on Android / iOS). */
        val ALLOWED_EMOJI = listOf("🙏", "❤️", "😊", "🎉", "🔥", "👏", "🥰", "💯")
        const val MAX_EMOJI = 3

        /** A tip can be thanked for this long after it was sent. */
        val THANK_WINDOW: Duration = Duration.ofDays(30)

        /** The inbox shows this far back. */
        val INBOX_WINDOW: Duration = Duration.ofDays(90)
        const val INBOX_LIMIT = 100

        /** Tips that actually went through (money moved or is parked for payout). */
        private val THANKABLE = setOf(TipStatus.SUCCEEDED, TipStatus.HELD)

        // "❤" and "❤️" are the same heart; keyboards differ on the U+FE0F suffix.
        private fun key(e: String) = e.replace("️", "").trim()
        private val CANONICAL = ALLOWED_EMOJI.associateBy { key(it) }
    }

    /** What the push notifier needs after the transaction commits. */
    data class SendResult(val thankYou: ThankYou, val notify: Boolean)

    // ── Receiver side ────────────────────────────────────────────────────────

    @Transactional
    fun send(callerId: UUID, tipId: UUID, rawEmojis: List<String>): SendResult {
        val emojis = normalize(rawEmojis)

        val tip = tips.findById(tipId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Tip not found")
        }
        val receiver = tip.receiver
        val sender = tip.sender
        if (receiver?.id != callerId) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You can only thank tips you received")
        }
        if (sender == null) {
            // Guest tips (no TapTapTips account) have nobody to deliver to.
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "This tipper doesn't have an account")
        }
        if (tip.status !in THANKABLE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "This tip didn't go through")
        }
        if (tip.createdAt.isBefore(Instant.now().minus(THANK_WINDOW))) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "This tip is too old to thank")
        }
        if (thanks.existsByTipId(tipId)) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "You already thanked this tip")
        }

        val decision = contacts.findByOwnerIdAndOtherId(sender.id, receiver.id)?.decision
        val status = when (decision) {
            ThankYouDecision.ACCEPTED -> ThankYouStatus.SHOWN
            ThankYouDecision.BLOCKED -> ThankYouStatus.HIDDEN
            null -> ThankYouStatus.PENDING
        }

        val saved = try {
            thanks.saveAndFlush(
                ThankYou(
                    tipId = tipId,
                    fromUser = receiver,
                    toUser = sender,
                    emojis = emojis.joinToString(","),
                    status = status
                )
            )
        } catch (e: DataIntegrityViolationException) {
            // Two taps raced past existsByTipId — the unique index caught it.
            throw ResponseStatusException(HttpStatus.CONFLICT, "You already thanked this tip")
        }
        log.info("💌 Thank-you ${saved.id} for tip $tipId: ${receiver.id} → ${sender.id} ($status)")
        return SendResult(saved, notify = status != ThankYouStatus.HIDDEN)
    }

    /** tipId → emojis for tips the caller already thanked (so the app hides the button). */
    @Transactional(readOnly = true)
    fun given(callerId: UUID): Map<String, List<String>> =
        thanks.findByFromUser_IdAndCreatedAtAfter(callerId, Instant.now().minus(THANK_WINDOW + Duration.ofDays(1)))
            .associate { it.tipId.toString() to split(it.emojis) }

    // ── Tip-sender side ──────────────────────────────────────────────────────

    data class InboxItem(
        val id: String,
        val tipId: String,
        val fromUserId: String,
        val fromName: String,
        val emojis: List<String>,
        /** PENDING (show Accept / Block) or SHOWN */
        val status: String,
        val createdAt: String
    )

    data class Inbox(val pendingCount: Long, val items: List<InboxItem>)

    @Transactional(readOnly = true)
    fun inbox(callerId: UUID): Inbox {
        val items = thanks.findInbox(
            callerId,
            listOf(ThankYouStatus.PENDING, ThankYouStatus.SHOWN),
            Instant.now().minus(INBOX_WINDOW),
            PageRequest.of(0, INBOX_LIMIT)
        ).map { it.toItem() }
        return Inbox(
            pendingCount = thanks.countByToUser_IdAndStatus(callerId, ThankYouStatus.PENDING),
            items = items
        )
    }

    /** Accept this person: this and any other waiting thank-yous from them show, future ones too. */
    @Transactional
    fun accept(callerId: UUID, thankYouId: UUID): Int =
        decide(callerId, thankYouId, ThankYouDecision.ACCEPTED, ThankYouStatus.SHOWN)

    /** Block this person's thank-yous (tipping is unaffected). */
    @Transactional
    fun block(callerId: UUID, thankYouId: UUID): Int =
        decide(callerId, thankYouId, ThankYouDecision.BLOCKED, ThankYouStatus.HIDDEN)

    private fun decide(callerId: UUID, thankYouId: UUID, decision: ThankYouDecision, newStatus: ThankYouStatus): Int {
        val t = thanks.findById(thankYouId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Thank-you not found")
        }
        if (t.toUser?.id != callerId) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Thank-you not found")
        }
        return applyDecision(callerId, t.fromUser!!.id, decision, newStatus)
    }

    /**
     * Block thank-yous from a person directly — from the Tip Summary, before
     * or after they've ever sent one. Same effect as blocking from the inbox.
     */
    @Transactional
    fun blockUser(callerId: UUID, otherId: UUID): Int {
        if (callerId == otherId) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Can't block yourself")
        if (!users.existsById(otherId)) throw ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")
        return applyDecision(callerId, otherId, ThankYouDecision.BLOCKED, ThankYouStatus.HIDDEN)
    }

    private fun applyDecision(callerId: UUID, otherId: UUID, decision: ThankYouDecision, newStatus: ThankYouStatus): Int {
        val now = Instant.now()

        val contact = contacts.findByOwnerIdAndOtherId(callerId, otherId)
            ?: ThankYouContact(ownerId = callerId, otherId = otherId)
        contact.decision = decision
        contact.updatedAt = now
        contacts.save(contact)

        // Blocking from the inbox also hides ones already shown from that person.
        var changed = thanks.updateStatusFrom(callerId, otherId, ThankYouStatus.PENDING, newStatus, now)
        if (decision == ThankYouDecision.BLOCKED) {
            changed += thanks.updateStatusFrom(callerId, otherId, ThankYouStatus.SHOWN, ThankYouStatus.HIDDEN, now)
        }
        log.info("💌 $callerId ${decision.name.lowercase()} thank-yous from $otherId ($changed updated)")
        return changed
    }

    data class BlockedPerson(val userId: String, val name: String, val blockedAt: String)

    @Transactional(readOnly = true)
    fun blocked(callerId: UUID): List<BlockedPerson> {
        val rows = contacts.findByOwnerIdAndDecision(callerId, ThankYouDecision.BLOCKED)
        val names = users.findAllById(rows.map { it.otherId }).associate { it.id to it.displayName }
        return rows.sortedByDescending { it.updatedAt }.map {
            BlockedPerson(it.otherId.toString(), names[it.otherId] ?: "Unknown", it.updatedAt.toString())
        }
    }

    /**
     * Unblock: forget the decision, and put that person's hidden thank-yous
     * back in the inbox as new (Accept / Block), so an accidental block can
     * be fully undone. Their next thank-you asks again too.
     */
    @Transactional
    fun unblock(callerId: UUID, otherId: UUID) {
        contacts.deleteByOwnerIdAndOtherId(callerId, otherId)
        val restored = thanks.updateStatusFrom(callerId, otherId, ThankYouStatus.HIDDEN, ThankYouStatus.PENDING, Instant.now())
        log.info("💌 $callerId unblocked thank-yous from $otherId ($restored restored)")
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun normalize(raw: List<String>): List<String> {
        if (raw.isEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick at least one emoji")
        if (raw.size > MAX_EMOJI) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Up to $MAX_EMOJI emoji")
        val out = raw.map {
            CANONICAL[key(it)] ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "That emoji isn't available")
        }
        if (out.toSet().size != out.size) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Each emoji can be picked once")
        }
        return out
    }

    private fun split(s: String) = s.split(",").filter { it.isNotBlank() }

    private fun ThankYou.toItem() = InboxItem(
        id = id.toString(),
        tipId = tipId.toString(),
        fromUserId = fromUser?.id?.toString() ?: "",
        fromName = fromUser?.displayName?.takeIf { it.isNotBlank() } ?: "Someone",
        emojis = split(emojis),
        status = status.name,
        createdAt = createdAt.toString()
    )
}
