package com.taptaptips.server.repo

import com.taptaptips.server.domain.RecurringTip
import com.taptaptips.server.domain.RecurringTipStatus
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

interface RecurringTipRepository : JpaRepository<RecurringTip, UUID> {

    fun findAllBySenderIdAndStatusInOrderByCreatedAtAsc(
        senderId: UUID, statuses: Collection<RecurringTipStatus>
    ): List<RecurringTip>

    fun countBySenderIdAndStatusIn(senderId: UUID, statuses: Collection<RecurringTipStatus>): Long

    fun existsBySenderIdAndReceiverIdAndStatusIn(
        senderId: UUID, receiverId: UUID, statuses: Collection<RecurringTipStatus>
    ): Boolean

    fun findByIdAndSenderId(id: UUID, senderId: UUID): RecurringTip?

    /** Monthly tips due now, oldest first. */
    @Query(
        value = """
            SELECT id FROM recurring_tip
             WHERE status = 'ACTIVE' AND next_charge_at <= :now
             ORDER BY next_charge_at
             LIMIT :limit
        """,
        nativeQuery = true
    )
    fun findDueIds(@Param("now") now: Instant, @Param("limit") limit: Int): List<UUID>

    /**
     * Claim a due row for this server instance: pushes next_charge_at out to
     * [lease] so no other instance (or the next sweep) picks it up while it's
     * being charged. Returns 1 if this caller won the claim.
     *
     * If the server dies mid-charge, the row comes back after the lease and
     * RecurringTipService finds the tip it already created (same nonce)
     * instead of charging twice.
     */
    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE recurring_tip
               SET next_charge_at = :lease, updated_at = :now
             WHERE id = :id AND status = 'ACTIVE' AND next_charge_at <= :now
        """,
        nativeQuery = true
    )
    fun claim(@Param("id") id: UUID, @Param("now") now: Instant, @Param("lease") lease: Instant): Int

    /** Sender pause / resume / cancel: a state change only if the row is in [from]. */
    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE recurring_tip
               SET status = :to, paused_reason = :reason, updated_at = :now,
                   canceled_at = CASE WHEN :to = 'CANCELED' THEN :now ELSE canceled_at END
             WHERE id = :id AND sender_id = :senderId AND status IN (:from)
        """,
        nativeQuery = true
    )
    fun transition(
        @Param("id") id: UUID,
        @Param("senderId") senderId: UUID,
        @Param("from") from: Collection<String>,
        @Param("to") to: String,
        @Param("reason") reason: String?,
        @Param("now") now: Instant
    ): Int
}
