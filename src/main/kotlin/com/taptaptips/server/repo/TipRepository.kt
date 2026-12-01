package com.taptaptips.server.repo

import com.taptaptips.server.domain.Tip
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.*

interface TipRepository : JpaRepository<Tip, UUID> {

    fun existsBySender_IdAndNonce(senderId: UUID, nonce: String): Boolean

    // ── DEPRECATED: Instant-based queries (kept for backward compatibility) ──
    fun findByReceiver_IdAndCreatedAtBetween(
        receiverId: UUID,
        startDate: Instant,
        endDate: Instant
    ): List<Tip>

    fun findBySender_IdAndCreatedAtBetween(
        senderId: UUID,
        startDate: Instant,
        endDate: Instant
    ): List<Tip>

    // ── FIX: FETCH JOIN eliminates N+1 on sender/receiver display names ──
    // History lists (received / sent) leave out FAILED tips: the card was
    // declined, no money moved, and summing them made the Tip Summary total
    // wrong on every installed app version. The rows stay in the table for
    // auditing; they're just not shown as tips.
    @Query("""
        SELECT t FROM Tip t
        LEFT JOIN FETCH t.sender
        LEFT JOIN FETCH t.receiver
        WHERE t.receiver.id = :receiverId
          AND t.createdAtLocal BETWEEN :startDate AND :endDate
          AND t.status <> 'FAILED'
        ORDER BY t.createdAt DESC
    """)
    fun findByReceiver_IdAndCreatedAtLocalBetween(
        @Param("receiverId") receiverId: UUID,
        @Param("startDate") startDate: LocalDate,
        @Param("endDate") endDate: LocalDate,
        pageable: Pageable
    ): Page<Tip>

    @Query("""
        SELECT t FROM Tip t
        LEFT JOIN FETCH t.sender
        LEFT JOIN FETCH t.receiver
        WHERE t.sender.id = :senderId
          AND t.createdAtLocal BETWEEN :startDate AND :endDate
          AND t.status <> 'FAILED'
        ORDER BY t.createdAt DESC
    """)
    fun findBySender_IdAndCreatedAtLocalBetween(
        @Param("senderId") senderId: UUID,
        @Param("startDate") startDate: LocalDate,
        @Param("endDate") endDate: LocalDate,
        pageable: Pageable
    ): Page<Tip>

    @Query("""
        SELECT t FROM Tip t
        LEFT JOIN FETCH t.sender
        LEFT JOIN FETCH t.receiver
        WHERE t.receiver.id = :receiverId
          AND t.createdAtLocal = :date
          AND t.status <> 'FAILED'
        ORDER BY t.createdAt DESC
    """)
    fun findByReceiver_IdAndCreatedAtLocal(
        @Param("receiverId") receiverId: UUID,
        @Param("date") date: LocalDate,
        pageable: Pageable
    ): Page<Tip>

    // ── Webhook lookups ──
    @Query("SELECT t FROM Tip t LEFT JOIN FETCH t.sender LEFT JOIN FETCH t.receiver WHERE t.paymentIntentId = :id")
    fun findByPaymentIntentId(@Param("id") id: String): Tip?

    @Query("SELECT t FROM Tip t LEFT JOIN FETCH t.sender LEFT JOIN FETCH t.receiver WHERE t.chargeId = :id")
    fun findByChargeId(@Param("id") id: String): Tip?

    fun findByNonce(nonce: String): Tip?
    fun countBySender_Id(senderId: UUID): Long

    @Query("SELECT COUNT(t) FROM Tip t WHERE t.sender.id = :senderId AND t.status = 'DISPUTED'")
    fun countDisputesBySender(@Param("senderId") senderId: UUID): Long

    // ── Account deletion: null out FK references without deleting tip rows ──
    // Tip rows are financial records retained for Stripe disputes and tax
    // reporting. On account deletion, we strip the user FK so no PII is
    // reachable through the tip, but the amounts and timestamps remain.

    @Modifying
    @Query("UPDATE Tip t SET t.sender = NULL WHERE t.sender.id = :userId")
    fun nullifySenderReferences(@Param("userId") userId: UUID)

    @Modifying
    @Query("UPDATE Tip t SET t.receiver = NULL WHERE t.receiver.id = :userId")
    fun nullifyReceiverReferences(@Param("userId") userId: UUID)

    // ── Tip send: write the Stripe outcome without loading the row ────────────
    // TipController no longer holds a transaction open across the Stripe call,
    // so the charge.succeeded / payment_failed webhook can now reach the tip
    // before these run. They therefore only move a tip that is still PENDING,
    // and never overwrite ids the webhook already filled in.

    @Transactional
    @Modifying
    @Query(
        value = """
            UPDATE tip
               SET payment_intent_id = COALESCE(payment_intent_id, :pi),
                   charge_id         = COALESCE(charge_id, :chargeId),
                   status            = CASE WHEN status = 'PENDING' THEN :status ELSE status END,
                   updated_at        = :now
             WHERE id = :id
        """,
        nativeQuery = true
    )
    fun recordPaymentOutcome(
        @Param("id") id: UUID,
        @Param("pi") paymentIntentId: String,
        @Param("chargeId") chargeId: String?,
        @Param("status") status: String,
        @Param("now") now: Instant
    ): Int

    @Transactional
    @Modifying
    @Query(
        value = """
            UPDATE tip
               SET payment_intent_id = COALESCE(payment_intent_id, :pi),
                   status            = 'FAILED',
                   failure_reason    = :reason,
                   updated_at        = :now
             WHERE id = :id AND status = 'PENDING'
        """,
        nativeQuery = true
    )
    fun markFailedIfPending(
        @Param("id") id: UUID,
        @Param("pi") paymentIntentId: String?,
        @Param("reason") reason: String?,
        @Param("now") now: Instant
    ): Int
}
