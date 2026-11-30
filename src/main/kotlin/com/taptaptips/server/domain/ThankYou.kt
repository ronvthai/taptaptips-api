package com.taptaptips.server.domain

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

/**
 * A thank-you a tip RECEIVER sends back to the tip SENDER: 1–3 emoji from a
 * fixed set (see ThankYouService.ALLOWED_EMOJI). One per tip.
 *
 *   fromUser = whoever received the tip and is saying thanks
 *   toUser   = whoever sent the tip and is being thanked
 */
enum class ThankYouStatus {
    /** First thank-you from this person: waiting for the tip sender's Accept / Block. */
    PENDING,
    /** Visible to the tip sender (accepted, or from someone already accepted). */
    SHOWN,
    /** The tip sender blocked this person. Never shown; the thanker isn't told. */
    HIDDEN
}

@Entity
@Table(
    name = "thank_you",
    indexes = [
        // One thank-you per tip — also the DB-level guard against double taps.
        Index(name = "ux_thank_you_tip", columnList = "tip_id", unique = true),
        // Inbox: "my pending + recent thank-yous", newest first.
        Index(name = "idx_thank_you_to_status_created", columnList = "to_user_id,status,created_at"),
        // Receiver side: "which of my tips have I already thanked?"
        Index(name = "idx_thank_you_from_created", columnList = "from_user_id,created_at")
    ]
)
open class ThankYou(
    @Id val id: UUID = UUID.randomUUID(),

    @Column(name = "tip_id", nullable = false)
    val tipId: UUID = UUID.randomUUID(),

    @ManyToOne(optional = false) @JoinColumn(name = "from_user_id")
    val fromUser: AppUser? = null,

    @ManyToOne(optional = false) @JoinColumn(name = "to_user_id")
    val toUser: AppUser? = null,

    /** Comma-separated, in the order picked, e.g. "🙏,❤️,🎉". */
    @Column(name = "emojis", nullable = false, length = 64)
    val emojis: String = "",

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    var status: ThankYouStatus = ThankYouStatus.PENDING,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    /** When the tip sender accepted / blocked (null while PENDING or auto-shown). */
    @Column(name = "decided_at")
    var decidedAt: Instant? = null
)

enum class ThankYouDecision { ACCEPTED, BLOCKED }

/**
 * The tip sender's standing decision about one person's thank-yous —
 * "ask once per person". No row = not decided yet (next thank-you is PENDING).
 * Unblocking deletes the row, so the next thank-you asks again.
 */
@Entity
@Table(
    name = "thank_you_contact",
    indexes = [Index(name = "ux_thank_you_contact_pair", columnList = "owner_id,other_id", unique = true)]
)
open class ThankYouContact(
    @Id val id: UUID = UUID.randomUUID(),

    /** The tip sender who made the decision. */
    @Column(name = "owner_id", nullable = false)
    val ownerId: UUID = UUID.randomUUID(),

    /** The person whose thank-yous it applies to. */
    @Column(name = "other_id", nullable = false)
    val otherId: UUID = UUID.randomUUID(),

    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, length = 16)
    var decision: ThankYouDecision = ThankYouDecision.ACCEPTED,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now()
)
