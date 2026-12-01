package com.taptaptips.server.web

import com.taptaptips.server.repo.AppUserRepository
import com.taptaptips.server.repo.BankAccountRepository
import com.taptaptips.server.repo.DeviceRepository
import com.taptaptips.server.repo.FcmTokenRepository
import com.taptaptips.server.repo.PasswordResetTokenRepository
import com.taptaptips.server.repo.TipRepository
import com.taptaptips.server.repo.HeldTipRepository
import com.taptaptips.server.service.DisplayNameModerator
import com.taptaptips.server.service.HeldTipService
import com.taptaptips.server.service.StripePaymentService
import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.time.Duration
import java.util.*

@RestController
@RequestMapping("/users")
class UserController(
    private val users: AppUserRepository,
    private val devices: DeviceRepository,
    private val fcmTokens: FcmTokenRepository,
    private val bankAccounts: BankAccountRepository,
    private val passwordResetTokens: PasswordResetTokenRepository,
    private val tips: TipRepository,
    private val stripeService: StripePaymentService,
    private val heldTipService: HeldTipService,
    private val heldTips: HeldTipRepository,
    private val nameModerator: DisplayNameModerator,
    private val refreshTokens: com.taptaptips.server.security.RefreshTokenService,
    private val avatars: com.taptaptips.server.service.AvatarStore
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val encoder = BCryptPasswordEncoder()

    data class UserStatusResponse(
        val suspended: Boolean,
        val suspensionReason: String?,
        val suspendedAt: String?
    )


    /** Returns the verified caller UUID from the JWT (set by JwtAuthFilter). */
    private fun authUserId(): UUID =
        UUID.fromString(SecurityContextHolder.getContext().authentication.name)

    // ============================================
    // Account Deletion (Apple Guideline 5.1.1)
    // ============================================

    /**
     * DELETE /users/{id}
     *
     * Permanently deletes the caller's account and all associated data.
     * Requires the caller's current password for confirmation so that a stolen
     * JWT alone cannot trigger deletion.
     *
     * Cascade order:
     *   1. Password verification (abort early on mismatch)
     *   2. FCM tokens       — stops push delivery immediately
     *   3. BLE token        — removes from in-memory map
     *   4. Devices          — clears Ed25519 public keys
     *   5. Password reset tokens
     *   6. Bank accounts
     *   7. Tips             — null out sender/receiver FK to preserve dispute
     *                         records for Stripe/tax purposes; raw amounts remain
     *   8. Stripe Customer  — detaches all saved cards
     *   9. Stripe Connect account — queued for deletion by Stripe
     *  10. app_user row     — hard delete
     *
     * Tip rows are NOT deleted: they are financial records that Stripe and the
     * platform may need for disputes and 1099-K reporting. Instead, the sender
     * and receiver FK columns are set to NULL so no PII can be retrieved through
     * the tip. If your jurisdiction requires full erasure, swap the null-out for
     * a hard delete after confirming no open disputes exist.
     */
    @DeleteMapping("/{id}")
    @Transactional
    fun deleteAccount(
        @PathVariable id: UUID,
        @RequestBody body: DeleteAccountRequest
    ): ResponseEntity<Any> {
        // IDOR: callers may only delete their own account
        val callerId = authUserId()
        if (callerId != id) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You may only delete your own account")
        }

        val user = users.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")
        }

        // Require current password — a stolen JWT alone must not be enough
        if (!encoder.matches(body.currentPassword, user.passwordHash)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Incorrect password")
        }

        log.info("🗑️ Account deletion requested for user $id")

        // 1. FCM tokens — stop push delivery before anything else
        fcmTokens.deleteByUser_Id(id)
        log.info("   ✓ FCM tokens deleted")

        // 2. Sign-in sessions (refresh tokens) — no device can renew access
        refreshTokens.deleteAllForUser(id)
        log.info("   ✓ Sign-in sessions deleted")

        // 3. Devices (Ed25519 public keys)
        val userDevices = devices.findAllByUser_Id(id)
        devices.deleteAll(userDevices)
        log.info("   ✓ Devices deleted (${userDevices.size})")

        // 4. Password reset tokens
        val resetTokens = passwordResetTokens.findByUser(user)
        passwordResetTokens.deleteAll(resetTokens)
        log.info("   ✓ Password reset tokens deleted")

        // 4b. Held tips — money parked for this user who never linked a bank.
        //     Refund each one to its sender before the account disappears.
        //     If this user was a SENDER of held tips, those still pay out to
        //     the receiver; we only drop the sender id.
        val refunded = heldTipService.refundAllForReceiver(id, "RECEIVER_ACCOUNT_DELETED")
        heldTips.nullifySender(id)
        log.info("   ✓ Held tips refunded to senders ($refunded)")

        // 5. Bank account records
        val banks = bankAccounts.findAllByUserId(id)
        bankAccounts.deleteAll(banks)
        log.info("   ✓ Bank account records deleted")

        // 6. Null out tip FK references — preserve financial records, strip PII
        //    Tips where this user was the sender
        val sentTips = tips.findBySender_IdAndCreatedAtBetween(
            id,
            java.time.Instant.EPOCH,
            java.time.Instant.now()
        )
        sentTips.forEach { it.sender?.let { _ -> /* sender is a val — handled via JPQL below */ } }

        // Use a bulk JPQL update to null out the FK without loading every tip entity
        tips.nullifySenderReferences(id)
        tips.nullifyReceiverReferences(id)
        log.info("   ✓ Tip FK references nullified (${sentTips.size} sent)")

        // 7. Stripe Customer — detach saved cards, then delete customer
        val stripeCustomerId = user.stripeCustomerId
        if (stripeCustomerId != null) {
            try {
                stripeService.deleteCustomer(stripeCustomerId)
                log.info("   ✓ Stripe customer $stripeCustomerId deleted")
            } catch (e: Exception) {
                // Log but don't abort — we still want the account row gone
                log.warn("   ⚠️ Stripe customer deletion failed (continuing): ${e.message}")
            }
        }

        // 8. Stripe Connect account — queue for deletion (Express accounts can
        //    only be deleted after all pending payouts settle; Stripe will reject
        //    if a balance remains. Log and continue in that case.)
        val stripeAccountId = user.stripeAccountId
        if (stripeAccountId != null) {
            try {
                stripeService.deleteConnectedAccount(stripeAccountId)
                log.info("   ✓ Stripe Connect account $stripeAccountId deleted")
            } catch (e: Exception) {
                log.warn("   ⚠️ Stripe Connect account deletion failed (continuing): ${e.message}")
            }
        }

        // 9. Delete the user row — foreign-key cascades handle any remaining child rows
        users.delete(user)
        log.info("✅ Account $id fully deleted")

        return ResponseEntity.noContent().build()
    }

    data class DeleteAccountRequest(
        val currentPassword: String
    )

    // ============================================
    // Avatar Endpoints
    // ============================================

    @PutMapping("/{id}/avatar", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadAvatar(
        @PathVariable id: UUID,
        @RequestParam("file") file: MultipartFile
    ): ResponseEntity<Any> {
        if (authUserId() != id) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You may only update your own avatar")
        }

        if (file.isEmpty) return ResponseEntity.badRequest().body("empty file")
        if (file.size > 2_000_000) return ResponseEntity.badRequest().body("file too large")

        // Straight UPDATE of the photo column — no need to load the user row
        // (and its old photo) just to replace it. avatar_hash follows via trigger.
        if (!avatars.save(id, file.bytes)) throw ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")
        return ResponseEntity.ok(mapOf("status" to "OK"))
    }

    @GetMapping("/{id}/avatar")
    fun getAvatar(
        @PathVariable id: UUID,
        @RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?
    ): ResponseEntity<ByteArray> {
        // Read the hash first; the photo itself is only read when the app
        // doesn't already have this version. The ETag is the md5 of the
        // bytes, exactly as before, so copies apps already cached stay valid.
        val meta = avatars.meta(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")
        if (!meta.hasAvatar) return ResponseEntity.notFound().build()

        val cache = CacheControl.maxAge(Duration.ofDays(7)).cachePublic()
        val etag = meta.hash
        if (etag != null && ifNoneMatch != null && etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(cache).eTag(etag).build()
        }

        val bytes = avatars.bytes(id) ?: return ResponseEntity.notFound().build()
        val finalTag = etag ?: MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        return ResponseEntity.ok()
            .contentType(MediaType.IMAGE_JPEG)
            .cacheControl(cache)
            .eTag(finalTag)
            .header(HttpHeaders.CONTENT_LENGTH, bytes.size.toString())
            .body(bytes)
    }

    /** If-None-Match may be `"abc"`, `W/"abc"`, a comma list, or `*`. */
    private fun etagMatches(header: String, etag: String): Boolean =
        header.split(',').any {
            val t = it.trim().removePrefix("W/").trim('"')
            t == "*" || t.equals(etag, ignoreCase = true)
        }

    // ============================================
    // Public Key DTOs & Endpoints
    // ============================================

    data class PublicKeyResponse(
        val userId: String,
        val publicKey: String,
        val deviceId: String,
        val deviceName: String
    )

    data class PublicKeyBatchRequest(
        val userIds: List<String>
    )

    @GetMapping("/{userId}/publicKey")
    fun getPublicKey(@PathVariable userId: UUID): ResponseEntity<PublicKeyResponse> {
        users.findById(userId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: $userId")
        }

        val userDevices = devices.findAllByUser_Id(userId)

        if (userDevices.isEmpty()) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "No devices registered for user: $userId")
        }

        val device = userDevices
            .filter { it.isActive }
            .maxByOrNull { it.updatedAt }
            ?: userDevices.maxByOrNull { it.updatedAt }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No valid device found")

        if (device.publicKey.isEmpty()) {
            throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Device has no public key registered")
        }

        if (device.publicKey.size != 32) {
            throw ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Invalid public key size: ${device.publicKey.size} bytes (expected 32)"
            )
        }

        val publicKeyB64 = java.util.Base64.getEncoder().encodeToString(device.publicKey)

        return ResponseEntity.ok()
            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(30)).cachePublic())
            .body(PublicKeyResponse(
                userId = userId.toString(),
                publicKey = publicKeyB64,
                deviceId = device.id.toString(),
                deviceName = device.deviceName ?: "Unknown"
            ))
    }

    @GetMapping("/me/status")
    fun getMyStatus(@AuthenticationPrincipal userIdStr: String): UserStatusResponse {
        val userId = UUID.fromString(userIdStr)
        val user = users.findById(userId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")
        }

        return UserStatusResponse(
            suspended = user.suspended,
            suspensionReason = user.suspensionReason,
            suspendedAt = user.suspendedAt?.toString()
        )
    }

    @PostMapping("/publicKeys")
    fun getPublicKeys(@RequestBody request: PublicKeyBatchRequest): ResponseEntity<Map<String, PublicKeyResponse>> {
        val results = mutableMapOf<String, PublicKeyResponse>()

        request.userIds.forEach { userIdStr ->
            try {
                val userId = UUID.fromString(userIdStr)
                val userDevices = devices.findAllByUser_Id(userId)
                if (userDevices.isEmpty()) return@forEach

                val device = userDevices
                    .filter { it.isActive }
                    .maxByOrNull { it.updatedAt }
                    ?: userDevices.maxByOrNull { it.updatedAt }
                    ?: return@forEach

                if (device.publicKey.isNotEmpty() && device.publicKey.size == 32) {
                    val publicKeyB64 = java.util.Base64.getEncoder().encodeToString(device.publicKey)
                    results[userIdStr] = PublicKeyResponse(
                        userId = userIdStr,
                        publicKey = publicKeyB64,
                        deviceId = device.id.toString(),
                        deviceName = device.deviceName ?: "Unknown"
                    )
                }
            } catch (e: Exception) {
                // Skip invalid user IDs
            }
        }

        return ResponseEntity.ok()
            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(30)).cachePublic())
            .body(results)
    }

    // ============================================
    // User Profile Updates
    // ============================================

    data class UpdateUserReq(
        val email: String?,
        /** Display name — max 100 chars enforced below. */
        val displayName: String?,
        val password: String?,
        /**
         * Required when changing password.
         * A stolen JWT alone must not be sufficient to lock out the real owner.
         */
        val currentPassword: String?
    )

    @PatchMapping("/{id}")
    fun updateUser(
        @PathVariable id: UUID,
        @RequestBody body: UpdateUserReq
    ): ResponseEntity<Any> {
        if (authUserId() != id) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You may only update your own profile")
        }

        // ── Input length limits ──────────────────────────────────────────────
        if (body.email != null && body.email.length > 254) {
            return ResponseEntity.badRequest().body(mapOf("error" to "Email too long (max 254 chars)"))
        }
        if (body.displayName != null && body.displayName.length > 100) {
            return ResponseEntity.badRequest().body(mapOf("error" to "Display name too long (max 100 chars)"))
        }
        if (body.displayName != null && body.displayName.isBlank()) {
            return ResponseEntity.badRequest().body(mapOf("error" to "Please enter a display name"))
        }

        // ── Word filter ──────────────────────────────────────────────────────
        val nameCheck = body.displayName?.let { nameModerator.check(it) }
        if (nameCheck is DisplayNameModerator.Result.Blocked) {
            log.warn("🚫 Name change rejected for $id: matched '${nameCheck.term}'")
            return ResponseEntity.badRequest().body(mapOf("error" to nameModerator.rejectionMessage))
        }

        // ── Password change requires current password ────────────────────────
        val u = users.findById(id).orElseThrow()

        if (body.password != null) {
            if (body.password.length < 8) {
                return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body(mapOf("error" to "Password must be at least 8 characters long"))
            }
            if (body.currentPassword.isNullOrBlank()) {
                return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body(mapOf("error" to "currentPassword is required to change your password"))
            }
            if (!encoder.matches(body.currentPassword, u.passwordHash)) {
                return ResponseEntity
                    .status(HttpStatus.FORBIDDEN)
                    .body(mapOf("error" to "Incorrect current password"))
            }
        }

        var changed = false
        body.email?.let {
            if (u.email != it && users.existsByEmail(it)) {
                return ResponseEntity.status(409).body("email exists")
            }
            changed = true
        }
        body.displayName?.let { changed = true }
        body.password?.let { changed = true }

        if (!changed) return ResponseEntity.ok(mapOf("status" to "NOOP"))

        // Update only the edited columns. This used to build a fresh AppUser
        // and save() it, which (a) rewrote every column including the photo
        // and (b) left out suspended / suspension_reason / suspended_at, so
        // any profile edit silently lifted a suspension.
        val newDisplayName = body.displayName?.trim() ?: u.displayName
        users.updateProfileFields(
            id           = u.id,
            email        = body.email ?: u.email,
            displayName  = newDisplayName,
            passwordHash = body.password?.let { encoder.encode(it) } ?: u.passwordHash,
            now          = java.time.Instant.now()
        )
        if (nameCheck is DisplayNameModerator.Result.Review) {
            nameModerator.flag(id, newDisplayName, nameCheck.term)
        }
        return ResponseEntity.ok(mapOf("status" to "OK"))
    }
}
