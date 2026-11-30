package com.taptaptips.server.repo

import com.taptaptips.server.domain.ThankYou
import com.taptaptips.server.domain.ThankYouContact
import com.taptaptips.server.domain.ThankYouDecision
import com.taptaptips.server.domain.ThankYouStatus
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface ThankYouRepository : JpaRepository<ThankYou, UUID> {

    fun existsByTipId(tipId: UUID): Boolean

    /** Tip sender's inbox: pending + shown (never HIDDEN), newest first. */
    @Query("""
        SELECT t FROM ThankYou t
        JOIN FETCH t.fromUser
        WHERE t.toUser.id = :me
          AND t.status IN :statuses
          AND t.createdAt >= :since
        ORDER BY t.createdAt DESC
    """)
    fun findInbox(
        @Param("me") me: UUID,
        @Param("statuses") statuses: Collection<ThankYouStatus>,
        @Param("since") since: Instant,
        pageable: Pageable
    ): List<ThankYou>

    fun countByToUser_IdAndStatus(toUserId: UUID, status: ThankYouStatus): Long

    /** Receiver side: what I've already thanked (any status — a block is never revealed). */
    fun findByFromUser_IdAndCreatedAtAfter(fromUserId: UUID, since: Instant): List<ThankYou>

    /** Apply a decision to everything still waiting from one person. */
    @Modifying
    @Query("""
        UPDATE ThankYou t SET t.status = :newStatus, t.decidedAt = :now
        WHERE t.toUser.id = :me AND t.fromUser.id = :from AND t.status = :oldStatus
    """)
    fun updateStatusFrom(
        @Param("me") me: UUID,
        @Param("from") from: UUID,
        @Param("oldStatus") oldStatus: ThankYouStatus,
        @Param("newStatus") newStatus: ThankYouStatus,
        @Param("now") now: Instant
    ): Int
}

interface ThankYouContactRepository : JpaRepository<ThankYouContact, UUID> {
    fun findByOwnerIdAndOtherId(ownerId: UUID, otherId: UUID): ThankYouContact?
    fun findByOwnerIdAndDecision(ownerId: UUID, decision: ThankYouDecision): List<ThankYouContact>

    /** Derived delete — runs inside ThankYouService.unblock's transaction. */
    fun deleteByOwnerIdAndOtherId(ownerId: UUID, otherId: UUID): Long
}
