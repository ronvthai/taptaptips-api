package com.taptaptips.server.repo

import com.taptaptips.server.domain.AppUser
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.*

interface AppUserRepository : JpaRepository<AppUser, UUID> {
    fun existsByEmail(email: String): Boolean

    /** Leverages the citext UNIQUE index — O(log n) instead of a table scan. */
    fun findByEmail(email: String): AppUser?

    fun findByStripeAccountId(stripeAccountId: String): AppUser?

    /**
     * SELECT ... FOR UPDATE on the receiver row. Used only on the held-tip
     * path so two simultaneous tips can't both slip under the per-receiver
     * holding cap. Must be called inside a transaction.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM AppUser u WHERE u.id = :id")
    fun findByIdForUpdate(@Param("id") id: UUID): AppUser?

    /** Just the suspended flag — used on every authenticated request (see SuspensionGuard). */
    @Query("SELECT u.suspended FROM AppUser u WHERE u.id = :id")
    fun findSuspendedById(@Param("id") id: UUID): Boolean?

    // ── Targeted writes ──────────────────────────────────────────────────────
    // These replace `userRepository.save(user)` on the Stripe paths. save()
    // rewrites every column of the row, so it (a) re-sent the profile photo
    // to Postgres on every Stripe update and (b) could overwrite a newer value
    // written by someone else in between — e.g. a suspension set by the
    // dispute webhook. Each statement below touches only its own columns and
    // runs in its own short transaction (or joins the caller's, if any).

    /** Only every user's Stripe account id — not whole rows (see StripeAccountHygiene). */
    @Query("SELECT DISTINCT u.stripeAccountId FROM AppUser u WHERE u.stripeAccountId IS NOT NULL")
    fun findAllStripeAccountIds(): List<String>

    /** Sets the connected account only if the user doesn't have one yet. Returns rows updated. */
    @Transactional
    @Modifying
    @Query("""
        UPDATE AppUser u SET u.stripeAccountId = :accountId, u.stripeOnboarded = false,
               u.stripeLastChecked = :now, u.updatedAt = :now
         WHERE u.id = :id AND u.stripeAccountId IS NULL
    """)
    fun setStripeAccountIfAbsent(@Param("id") id: UUID, @Param("accountId") accountId: String, @Param("now") now: Instant): Int

    @Transactional
    @Modifying
    @Query("""
        UPDATE AppUser u SET u.stripeOnboarded = :onboarded, u.stripeLastChecked = :now, u.updatedAt = :now,
               u.bankLast4 = COALESCE(:bankLast4, u.bankLast4), u.bankName = COALESCE(:bankName, u.bankName)
         WHERE u.id = :id
    """)
    fun setOnboardingStatus(
        @Param("id") id: UUID,
        @Param("onboarded") onboarded: Boolean,
        @Param("bankLast4") bankLast4: String?,
        @Param("bankName") bankName: String?,
        @Param("now") now: Instant
    ): Int

    /** Sets the Stripe customer only if the user doesn't have one yet. Returns rows updated. */
    @Transactional
    @Modifying
    @Query("""
        UPDATE AppUser u SET u.stripeCustomerId = :customerId, u.updatedAt = :now
         WHERE u.id = :id AND u.stripeCustomerId IS NULL
    """)
    fun setStripeCustomerIfAbsent(@Param("id") id: UUID, @Param("customerId") customerId: String, @Param("now") now: Instant): Int

    @Query("SELECT u.stripeCustomerId FROM AppUser u WHERE u.id = :id")
    fun findStripeCustomerId(@Param("id") id: UUID): String?

    @Transactional
    @Modifying
    @Query("UPDATE AppUser u SET u.defaultPaymentMethodId = :pm, u.updatedAt = :now WHERE u.id = :id")
    fun setDefaultPaymentMethod(@Param("id") id: UUID, @Param("pm") paymentMethodId: String?, @Param("now") now: Instant): Int

    /** Profile edits — leaves suspension, Stripe and photo columns alone. */
    @Transactional
    @Modifying
    @Query("""
        UPDATE AppUser u SET u.email = :email, u.displayName = :displayName,
               u.passwordHash = :passwordHash, u.updatedAt = :now
         WHERE u.id = :id
    """)
    fun updateProfileFields(
        @Param("id") id: UUID,
        @Param("email") email: String,
        @Param("displayName") displayName: String,
        @Param("passwordHash") passwordHash: String,
        @Param("now") now: Instant
    ): Int
}
