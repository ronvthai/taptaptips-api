package com.taptaptips.server.service

import com.stripe.exception.InvalidRequestException
import com.stripe.exception.StripeException
import com.stripe.model.*
import com.stripe.net.RequestOptions
import com.stripe.param.*
import com.taptaptips.server.domain.AppUser
import com.taptaptips.server.repo.AppUserRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.*

@Service
class StripePaymentService(
    private val userRepository: AppUserRepository,

    @Value("\${app.base.url}")
    private val baseUrl: String,

    @Value("\${stripe.processing.fee.percent:2.9}")
    private val processingFeePercent: BigDecimal,

    @Value("\${stripe.processing.fee.fixed.cents:30}")
    private val processingFeeFixedCents: Long,

    @Value("\${stripe.platform.fee.fixed.cents:0}")
    private val platformFeeFixedCents: Long,

    @Value("\${stripe.platform.fee.percent:3.0}")
    private val platformFeePercent: BigDecimal,

    @Value("\${stripe.minimum.charge.cents:50}")
    private val minimumChargeCents: Long,

    // true  = the RECEIVER is the merchant on the tipper's card (on_behalf_of):
    //         the receiver's MCC and name reach the card network.
    // false = TapTapTips is the merchant (platform MCC, currently 4829).
    // Switch in Render with STRIPE_TIPS_ONBEHALFOF=false — no code change.
    @Value("\${stripe.tips.onBehalfOf:true}")
    private val chargeOnBehalfOfReceiver: Boolean
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Creates a tip PaymentIntent, charged on behalf of the receiver when
     * enabled. If Stripe refuses on_behalf_of for this receiver (e.g. their
     * card_payments capability isn't active yet), it retries once as a
     * platform charge so the tip still goes through. Card declines are NOT
     * retried — they're CardException, not InvalidRequestException.
     */
    private fun createTipIntent(
        receiverStripeAccountId: String,
        build: (onBehalfOf: String?) -> PaymentIntentCreateParams
    ): PaymentIntent {
        if (!chargeOnBehalfOfReceiver) return PaymentIntent.create(build(null))
        return try {
            PaymentIntent.create(build(receiverStripeAccountId))
        } catch (e: InvalidRequestException) {
            val aboutObo = e.param == "on_behalf_of" ||
                    (e.message ?: "").contains("on_behalf_of") ||
                    (e.message ?: "").contains("card_payments")
            if (!aboutObo) throw e
            logger.warn("⚠️ on_behalf_of refused for $receiverStripeAccountId (${e.message}) — charging as platform")
            PaymentIntent.create(build(null))
        }
    }

    // ── Receiver onboarding ──────────────────────────────────────────────────

    // No @Transactional on the methods below: each makes one or more Stripe
    // network calls, and a transaction would hold a pooled DB connection for
    // all of that time. They now write only their own columns, in one short
    // UPDATE, after Stripe has answered.
    fun createConnectedAccount(user: AppUser): String {
        if (user.stripeAccountId != null) {
            logger.info("User ${user.id} already has Stripe account: ${user.stripeAccountId}")
            return user.stripeAccountId!!
        }
        try {
            val nameParts = user.displayName.trim().split(" ", limit = 2)
            val account = Account.create(
                AccountCreateParams.builder()
                    .setType(AccountCreateParams.Type.EXPRESS)
                    .setEmail(user.email)
                    .setBusinessType(AccountCreateParams.BusinessType.INDIVIDUAL)
                    .setIndividual(
                        AccountCreateParams.Individual.builder()
                            .setEmail(user.email)
                            .setFirstName(nameParts.getOrNull(0) ?: user.displayName)
                            .setLastName(nameParts.getOrNull(1) ?: "")
                            .build()
                    )
                    .setCapabilities(
                        AccountCreateParams.Capabilities.builder()
                            .setCardPayments(
                                AccountCreateParams.Capabilities.CardPayments.builder().setRequested(true).build()
                            )
                            .setTransfers(
                                AccountCreateParams.Capabilities.Transfers.builder().setRequested(true).build()
                            )
                            .build()
                    )
                    .setBusinessProfile(
                        AccountCreateParams.BusinessProfile.builder()
                            // No MCC set here: 7299 is on Stripe's restricted list,
                            // and Stripe assigns/locks Express MCCs itself after
                            // review. Tips are charged on the PLATFORM (no
                            // on_behalf_of), so the receiver's MCC never reaches
                            // the tipper's card — see createPaymentIntent*.
                            .setProductDescription("In-person cashless tip from a customer to a service provider via TapTapTips marketplace")
                            .setUrl("https://taptaptips.com")
                            .build()
                    )
                    .setMetadata(mapOf(
                        "user_id"      to user.id.toString(),
                        "email"        to user.email,
                        "display_name" to user.displayName
                    ))
                    .build()
            )
            val now = Instant.now()
            if (userRepository.setStripeAccountIfAbsent(user.id, account.id, now) == 0) {
                // Another request created one first (double-tap). Keep theirs.
                val existing = userRepository.findById(user.id).orElse(null)?.stripeAccountId
                logger.warn("⚠️ User ${user.id} already got Stripe account $existing; ${account.id} is unused")
                if (existing != null) {
                    user.stripeAccountId = existing
                    return existing
                }
            }
            user.stripeAccountId  = account.id
            user.stripeOnboarded  = false
            user.stripeLastChecked = now
            user.updatedAt        = now
            logger.info("✅ Created Stripe account ${account.id} for user ${user.id}")
            return account.id
        } catch (e: StripeException) {
            logger.error("❌ Failed to create Stripe account for user ${user.id}", e)
            throw RuntimeException("Failed to create payment account: ${e.message}", e)
        }
    }

    fun createAccountLink(stripeAccountId: String): String {
        try {
            val link = AccountLink.create(
                AccountLinkCreateParams.builder()
                    .setAccount(stripeAccountId)
                    .setRefreshUrl("$baseUrl/stripe/onboarding/refresh")
                    .setReturnUrl("$baseUrl/stripe/onboarding/complete")
                    .setType(AccountLinkCreateParams.Type.ACCOUNT_ONBOARDING)
                    .setCollect(AccountLinkCreateParams.Collect.CURRENTLY_DUE)
                    .build()
            )
            logger.info("✅ Created onboarding link for account $stripeAccountId")
            return link.url
        } catch (e: StripeException) {
            logger.error("❌ Failed to create account link for $stripeAccountId", e)
            throw RuntimeException("Failed to create onboarding link: ${e.message}", e)
        }
    }

    fun checkAndUpdateOnboardingStatus(user: AppUser): Boolean {
        if (user.stripeAccountId == null) {
            logger.warn("⚠️ User ${user.id} has no Stripe account ID")
            return false
        }
        return try {
            val account     = Account.retrieve(user.stripeAccountId)
            val isOnboarded = account.chargesEnabled && account.payoutsEnabled

            user.stripeOnboarded  = isOnboarded
            user.stripeLastChecked = Instant.now()
            user.updatedAt        = Instant.now()

            if (isOnboarded && account.externalAccounts != null) {
                account.externalAccounts.data
                    .filterIsInstance<BankAccount>()
                    .firstOrNull()
                    ?.let { bank ->
                        user.bankLast4 = bank.last4
                        user.bankName  = bank.bankName
                    }
            }
            userRepository.setOnboardingStatus(
                user.id, isOnboarded, user.bankLast4, user.bankName, user.stripeLastChecked ?: Instant.now()
            )
            logger.info("✅ Onboarding status for ${user.id}: $isOnboarded")
            isOnboarded
        } catch (e: StripeException) {
            logger.error("❌ Failed to check onboarding status for ${user.stripeAccountId}", e)
            false
        }
    }

    // ── Sender / customer ────────────────────────────────────────────────────

    fun getOrCreateCustomer(user: AppUser): String {
        if (user.stripeCustomerId != null) return user.stripeCustomerId!!
        try {
            val customer = Customer.create(
                CustomerCreateParams.builder()
                    .setEmail(user.email)
                    .setName(user.displayName)
                    .putMetadata("user_id", user.id.toString())
                    .build()
            )
            val now = Instant.now()
            if (userRepository.setStripeCustomerIfAbsent(user.id, customer.id, now) == 0) {
                // Another request created one first. Use theirs so cards stay on one customer.
                val existing = userRepository.findStripeCustomerId(user.id)
                if (existing != null) {
                    logger.warn("⚠️ User ${user.id} already has customer $existing; ${customer.id} is unused")
                    user.stripeCustomerId = existing
                    return existing
                }
            }
            user.stripeCustomerId = customer.id
            user.updatedAt        = now
            logger.info("✅ Created Stripe customer ${customer.id} for user ${user.id}")
            return customer.id
        } catch (e: StripeException) {
            logger.error("❌ Failed to create Stripe customer for user ${user.id}", e)
            throw RuntimeException("Failed to create customer: ${e.message}", e)
        }
    }

    fun createSetupIntent(customerId: String): SetupIntent {
        try {
            return SetupIntent.create(
                SetupIntentCreateParams.builder()
                    .setCustomer(customerId)
                    .setAutomaticPaymentMethods(
                        SetupIntentCreateParams.AutomaticPaymentMethods.builder().setEnabled(true).build()
                    )
                    .build()
            )
        } catch (e: StripeException) {
            logger.error("❌ Failed to create setup intent for customer $customerId", e)
            throw RuntimeException("Failed to create setup intent: ${e.message}", e)
        }
    }

    fun listPaymentMethods(customerId: String): List<PaymentMethod> {
        try {
            return PaymentMethod.list(
                PaymentMethodListParams.builder()
                    .setCustomer(customerId)
                    .setType(PaymentMethodListParams.Type.CARD)
                    .build()
            ).data
        } catch (e: StripeException) {
            logger.error("❌ Failed to list payment methods for customer $customerId", e)
            throw RuntimeException("Failed to list payment methods: ${e.message}", e)
        }
    }

    fun attachPaymentMethod(paymentMethodId: String, customerId: String, user: AppUser): PaymentMethod {
        try {
            val paymentMethod = PaymentMethod.retrieve(paymentMethodId)
            paymentMethod.attach(PaymentMethodAttachParams.builder().setCustomer(customerId).build())

            Customer.retrieve(customerId).update(
                CustomerUpdateParams.builder()
                    .setInvoiceSettings(
                        CustomerUpdateParams.InvoiceSettings.builder()
                            .setDefaultPaymentMethod(paymentMethodId)
                            .build()
                    )
                    .build()
            )

            user.defaultPaymentMethodId = paymentMethodId
            user.updatedAt              = Instant.now()
            userRepository.setDefaultPaymentMethod(user.id, paymentMethodId, user.updatedAt)
            logger.info("✅ Attached + set default payment method $paymentMethodId for user ${user.id}")
            return paymentMethod
        } catch (e: StripeException) {
            logger.error("❌ Failed to attach payment method $paymentMethodId", e)
            throw RuntimeException("Failed to attach payment method: ${e.message}", e)
        }
    }

    enum class DetachResult { DETACHED, ALREADY_GONE, NOT_OWNER }

    /**
     * Detaches a payment method ONLY if it belongs to [customerId].
     * A card that no longer exists or is already detached counts as
     * ALREADY_GONE so the user doesn't see an error for a stale list entry.
     */
    fun detachPaymentMethodForCustomer(paymentMethodId: String, customerId: String?): DetachResult {
        val pm = try {
            PaymentMethod.retrieve(paymentMethodId)
        } catch (e: InvalidRequestException) {
            if (e.code == "resource_missing") return DetachResult.ALREADY_GONE
            logger.error("❌ Failed to retrieve payment method $paymentMethodId", e)
            throw RuntimeException("Failed to detach payment method: ${e.message}", e)
        } catch (e: StripeException) {
            logger.error("❌ Failed to retrieve payment method $paymentMethodId", e)
            throw RuntimeException("Failed to detach payment method: ${e.message}", e)
        }

        if (pm.customer == null) return DetachResult.ALREADY_GONE
        if (customerId == null || pm.customer != customerId) return DetachResult.NOT_OWNER

        try {
            pm.detach()
        } catch (e: StripeException) {
            logger.error("❌ Failed to detach payment method $paymentMethodId", e)
            throw RuntimeException("Failed to detach payment method: ${e.message}", e)
        }
        return DetachResult.DETACHED
    }

    // ── Account deletion helpers ─────────────────────────────────────────────

    /**
     * Deletes a Stripe Customer object, which automatically detaches all
     * saved payment methods.  Called during account deletion.
     *
     * Throws RuntimeException if Stripe rejects the deletion (e.g. open
     * invoices). The caller (UserController.deleteAccount) catches and logs
     * but does not abort the deletion flow.
     */
    fun deleteCustomer(customerId: String) {
        try {
            Customer.retrieve(customerId).delete()
            logger.info("✅ Deleted Stripe customer $customerId")
        } catch (e: StripeException) {
            logger.error("❌ Failed to delete Stripe customer $customerId: ${e.message}")
            throw RuntimeException("Failed to delete Stripe customer: ${e.message}", e)
        }
    }

    /**
     * Requests deletion of a Stripe Connect Express account.
     *
     * Stripe rejects this if the account has a non-zero balance or pending
     * payouts. In that case, we log and continue — Stripe will close the
     * account once outstanding payouts settle.  The user row is still
     * deleted on our side; Stripe will eventually close the account.
     */
    fun deleteConnectedAccount(stripeAccountId: String) {
        try {
            Account.retrieve(stripeAccountId).delete()
            logger.info("✅ Deleted Stripe Connect account $stripeAccountId")
        } catch (e: StripeException) {
            logger.error("❌ Failed to delete Stripe account $stripeAccountId: ${e.message}")
            throw RuntimeException("Failed to delete Stripe account: ${e.message}", e)
        }
    }

    // ── Fee calculation ──────────────────────────────────────────────────────

    fun calculateFeeBreakdown(amount: BigDecimal): FeeBreakdown {
        val amountCents = toCents(amount)

        val stripePercentCents = BigDecimal(amountCents)
            .multiply(processingFeePercent)
            .divide(BigDecimal("100"), 10, RoundingMode.HALF_UP)
            .setScale(0, RoundingMode.CEILING)
            .longValueExact()
        val stripeFeeCents = stripePercentCents + processingFeeFixedCents

        val platformPercentCents = BigDecimal(amountCents)
            .multiply(platformFeePercent)
            .divide(BigDecimal("100"), 10, RoundingMode.HALF_UP)
            .setScale(0, RoundingMode.CEILING)
            .longValueExact()
        val platformFeeCents = platformPercentCents + platformFeeFixedCents

        val totalAppFeeCents  = stripeFeeCents + platformFeeCents
        val receiverNetCents  = amountCents - totalAppFeeCents

        return FeeBreakdown(
            senderPaysCents   = amountCents,
            stripeFeeCents    = stripeFeeCents,
            platformFeeCents  = platformFeeCents,
            totalFeeCents     = totalAppFeeCents,
            receiverGetsCents = receiverNetCents,
            senderPays        = cents(amountCents),
            stripeFee         = cents(stripeFeeCents),
            platformFee       = cents(platformFeeCents),
            totalFee          = cents(totalAppFeeCents),
            receiverGets      = cents(receiverNetCents)
        )
    }

    // ── Payment intent ───────────────────────────────────────────────────────

    fun createPaymentIntentWithSavedMethod(
        amount: BigDecimal,
        receiverStripeAccountId: String,
        senderId: UUID,
        receiverId: UUID,
        tipNonce: String,
        paymentMethodId: String,
        senderCustomerId: String
    ): PaymentIntent {
        try {
            val breakdown = calculateFeeBreakdown(amount)
            val amountCents         = breakdown.senderPaysCents
            val applicationFeeCents = breakdown.totalFeeCents

            if (amountCents < minimumChargeCents)
                throw IllegalArgumentException("Tip is below minimum charge: $minimumChargeCents cents")
            if (applicationFeeCents >= amountCents)
                throw IllegalArgumentException("Computed fee ($applicationFeeCents) must be less than amount ($amountCents)")

            val paymentIntent = createTipIntent(receiverStripeAccountId) { obo ->
                PaymentIntentCreateParams.builder()
                    .apply { if (obo != null) setOnBehalfOf(obo) }
                    .setAmount(amountCents)
                    .setCurrency("usd")
                    .setCustomer(senderCustomerId)
                    .setPaymentMethod(paymentMethodId)
                    .setConfirm(true)
                    .setOffSession(true)
                    .setApplicationFeeAmount(applicationFeeCents)
                    // Statement-descriptor suffix is appended to the platform's
                    // descriptor on the cardholder's statement, producing e.g.
                    // "TAPTAPTIPS.COM* TIP". Tells the issuer this is a tip,
                    // not a P2P transfer / quasi-cash. Must be <= 22 chars
                    // (combined with platform prefix <= 22), alphanumeric +
                    // limited punctuation, no special chars like * < > ' " \\.
                    .setStatementDescriptorSuffix("TIP")
                    // Free-form description appears in dashboards and on some
                    // issuer-side risk signals. Reinforces marketplace context.
                    .setDescription("TapTapTips in-person tip to service provider")
                    .setTransferData(
                        PaymentIntentCreateParams.TransferData.builder()
                            .setDestination(receiverStripeAccountId)
                            .build()
                    )
                    // on_behalf_of (see createTipIntent): the RECEIVER is the
                    // merchant, so the card network sees the receiver's MCC
                    // (e.g. 7299 personal services) instead of the platform's
                    // 4829, which issuers treat as a cash advance.
                    // The tip goes to the receiver via transfer_data.
                    .putMetadata("sender_id",          senderId.toString())
                    .putMetadata("receiver_id",        receiverId.toString())
                    .putMetadata("tip_nonce",          tipNonce)
                    .putMetadata("gross_cents",        amountCents.toString())
                    .putMetadata("app_fee_cents",      applicationFeeCents.toString())
                    .putMetadata("receiver_net_cents", breakdown.receiverGetsCents.toString())
                    .putMetadata("charge_type",        "marketplace_tip")
                    .build()
            }
            logger.info("✅ PaymentIntent ${paymentIntent.id} status=${paymentIntent.status} onBehalfOf=${paymentIntent.onBehalfOf}")
            return paymentIntent
        } catch (e: StripeException) {
            logger.error("❌ Failed to create PaymentIntent: ${e.message}", e)
            throw RuntimeException("Failed to create payment intent: ${e.message}", e)
        }
    }

    fun createPaymentIntentUnconfirmed(
        amount: BigDecimal,
        receiverStripeAccountId: String,
        senderId: UUID,
        receiverId: UUID,
        tipNonce: String,
        paymentMethodId: String,
        senderCustomerId: String
    ): PaymentIntent {
        try {
            val breakdown = calculateFeeBreakdown(amount)
            val amountCents         = breakdown.senderPaysCents
            val applicationFeeCents = breakdown.totalFeeCents
 
            if (amountCents < minimumChargeCents)
                throw IllegalArgumentException("Tip is below minimum charge: $minimumChargeCents cents")
            if (applicationFeeCents >= amountCents)
                throw IllegalArgumentException("Computed fee ($applicationFeeCents) must be less than amount ($amountCents)")
 
            // confirm=false — client confirms via Stripe iOS SDK
            val paymentIntent = createTipIntent(receiverStripeAccountId) { obo ->
                PaymentIntentCreateParams.builder()
                    .apply { if (obo != null) setOnBehalfOf(obo) }
                    .setAmount(amountCents)
                    .setCurrency("usd")
                    .setCustomer(senderCustomerId)
                    .setPaymentMethod(paymentMethodId)
                    // confirm intentionally omitted (defaults to false)
                    .setApplicationFeeAmount(applicationFeeCents)
                    // See createPaymentIntentWithSavedMethod: suffix + description
                    // mark this as a tip; on_behalf_of (when enabled) makes the
                    // receiver the merchant of record.
                    .setStatementDescriptorSuffix("TIP")
                    .setDescription("TapTapTips in-person tip to service provider")
                    .setTransferData(
                        PaymentIntentCreateParams.TransferData.builder()
                            .setDestination(receiverStripeAccountId)
                            .build()
                    )
                    .putMetadata("sender_id",          senderId.toString())
                    .putMetadata("receiver_id",        receiverId.toString())
                    .putMetadata("tip_nonce",          tipNonce)
                    .putMetadata("gross_cents",        amountCents.toString())
                    .putMetadata("app_fee_cents",      applicationFeeCents.toString())
                    .putMetadata("receiver_net_cents", breakdown.receiverGetsCents.toString())
                    .putMetadata("charge_type",        "marketplace_tip")
                    .build()
            }
            logger.info("✅ Unconfirmed PaymentIntent ${paymentIntent.id} created for client confirmation (onBehalfOf=${paymentIntent.onBehalfOf})")
            return paymentIntent
        } catch (e: StripeException) {
            logger.error("❌ Failed to create unconfirmed PaymentIntent: ${e.message}", e)
            throw RuntimeException("Failed to create payment intent: ${e.message}", e)
        }
    }
 

    // ── Held tips (receiver not onboarded yet) ───────────────────────────────
    //
    // Uses Stripe "separate charges and transfers": the sender is charged on the
    // PLATFORM account (no transfer_data / on_behalf_of, because the receiver
    // has no usable connected account yet). Funds sit in the platform balance
    // until HeldTipService creates a Transfer with source_transaction = charge.
    // The platform is merchant of record for these charges, so Stripe fees,
    // refunds and chargebacks are debited from the platform balance.

    fun createHeldPaymentIntent(
        amount: BigDecimal,
        senderId: UUID,
        receiverId: UUID,
        tipId: UUID,
        heldTipId: UUID,
        tipNonce: String,
        transferGroup: String,
        paymentMethodId: String,
        senderCustomerId: String
    ): PaymentIntent {
        val breakdown = calculateFeeBreakdown(amount)
        if (breakdown.senderPaysCents < minimumChargeCents)
            throw IllegalArgumentException("Tip is below minimum charge: $minimumChargeCents cents")
        if (breakdown.receiverGetsCents <= 0)
            throw IllegalArgumentException("Tip is too small to cover fees")

        try {
            val paymentIntent = PaymentIntent.create(
                PaymentIntentCreateParams.builder()
                    .setAmount(breakdown.senderPaysCents)
                    .setCurrency("usd")
                    .setCustomer(senderCustomerId)
                    .setPaymentMethod(paymentMethodId)
                    .setConfirm(true)
                    .setOffSession(true)
                    .setStatementDescriptorSuffix("TIP")
                    .setDescription("TapTapTips in-person tip to service provider")
                    // Ties the charge to the later Transfer in the Dashboard/reports
                    .setTransferGroup(transferGroup)
                    .putMetadata("sender_id",          senderId.toString())
                    .putMetadata("receiver_id",        receiverId.toString())
                    .putMetadata("tip_id",             tipId.toString())
                    .putMetadata("held_tip_id",        heldTipId.toString())
                    .putMetadata("tip_nonce",          tipNonce)
                    .putMetadata("gross_cents",        breakdown.senderPaysCents.toString())
                    .putMetadata("app_fee_cents",      breakdown.totalFeeCents.toString())
                    .putMetadata("receiver_net_cents", breakdown.receiverGetsCents.toString())
                    .putMetadata("charge_type",        "held_tip")
                    .build(),
                // Same tip can never produce two charges, even if this call is retried
                idempotent("held-tip-pi-$tipId")
            )
            logger.info("✅ Held-tip PaymentIntent ${paymentIntent.id} status=${paymentIntent.status}")
            return paymentIntent
        } catch (e: StripeException) {
            logger.error("❌ Failed to create held-tip PaymentIntent: ${e.message}", e)
            throw RuntimeException("Failed to create payment intent: ${e.message}", e)
        }
    }

    /**
     * True only when the connected account can actually receive a Transfer AND
     * it belongs to [expectedUserId] (metadata.user_id is written by
     * createConnectedAccount). The ownership check means a tampered
     * app_user.stripe_account_id can't redirect held money to someone else.
     */
    fun isAccountReadyForTransfers(stripeAccountId: String, expectedUserId: UUID): Boolean {
        return try {
            val account = Account.retrieve(stripeAccountId)
            val transfersActive = account.capabilities?.transfers == "active"
            val payoutsEnabled  = account.payoutsEnabled == true
            val ownerMatches    = account.metadata?.get("user_id") == expectedUserId.toString()
            if (!ownerMatches) {
                logger.error("🚨 Connected account $stripeAccountId metadata.user_id does not match $expectedUserId")
            }
            transfersActive && payoutsEnabled && ownerMatches
        } catch (e: StripeException) {
            logger.error("❌ Could not verify connected account $stripeAccountId: ${e.message}")
            false
        }
    }

    fun createHeldTipTransfer(
        netCents: Long,
        destinationAccountId: String,
        sourceChargeId: String,
        transferGroup: String,
        heldTipId: UUID,
        tipId: UUID,
        receiverId: UUID
    ): Transfer {
        try {
            return Transfer.create(
                TransferCreateParams.builder()
                    .setAmount(netCents)
                    .setCurrency("usd")
                    .setDestination(destinationAccountId)
                    // Funds come from THIS charge only; also lets the transfer
                    // be created before the charge's funds become "available".
                    .setSourceTransaction(sourceChargeId)
                    .setTransferGroup(transferGroup)
                    .setDescription("TapTapTips held tip payout")
                    .putMetadata("held_tip_id", heldTipId.toString())
                    .putMetadata("tip_id",      tipId.toString())
                    .putMetadata("receiver_id", receiverId.toString())
                    .build(),
                // Key changes every hour. Stripe replays a key's FIRST result
                // for 24h — including a failure — so a fixed key kept
                // returning "insufficient capabilities" long after the
                // receiver's account became ready. Double payment is prevented
                // by the transfer-group check in HeldTipService.releaseOne.
                idempotent("held-tip-transfer-$heldTipId-${Instant.now().epochSecond / 3600}")
            )
        } catch (e: StripeException) {
            logger.error("❌ Held-tip transfer failed for $heldTipId: ${e.message}")
            throw RuntimeException("Transfer failed: ${e.message}", e)
        }
    }

    /** Recovery helper: did a transfer for this group already go out? */
    fun findTransferByGroup(transferGroup: String): Transfer? =
        try {
            Transfer.list(
                TransferListParams.builder().setTransferGroup(transferGroup).setLimit(1L).build()
            ).data.firstOrNull()
        } catch (e: StripeException) {
            logger.error("❌ Could not list transfers for $transferGroup: ${e.message}")
            throw RuntimeException("Transfer lookup failed: ${e.message}", e)
        }

    fun refundHeldCharge(chargeId: String, heldTipId: UUID, reason: String): Refund {
        try {
            return Refund.create(
                RefundCreateParams.builder()
                    .setCharge(chargeId)
                    .putMetadata("held_tip_id", heldTipId.toString())
                    .putMetadata("reason", reason)
                    .build(),
                idempotent("held-tip-refund-$heldTipId")
            )
        } catch (e: StripeException) {
            logger.error("❌ Refund failed for held tip $heldTipId: ${e.message}")
            throw RuntimeException("Refund failed: ${e.message}", e)
        }
    }

    /**
     * Pulls money back from a connected account after a released held tip is
     * refunded or disputed. May fail if the receiver's Stripe balance is too
     * low — the caller logs that for manual follow-up.
     */
    fun reverseTransfer(transferId: String, amountCents: Long, heldTipId: UUID): TransferReversal {
        try {
            return Transfer.retrieve(transferId).reversals.create(
                TransferReversalCollectionCreateParams.builder()
                    .setAmount(amountCents)
                    .putMetadata("held_tip_id", heldTipId.toString())
                    .build(),
                idempotent("held-tip-reversal-$heldTipId")
            )
        } catch (e: StripeException) {
            logger.error("❌ Transfer reversal failed for $transferId: ${e.message}")
            throw RuntimeException("Transfer reversal failed: ${e.message}", e)
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun idempotent(key: String): RequestOptions =
        RequestOptions.builder().setIdempotencyKey(key).build()

    fun toCents(amount: BigDecimal): Long =
        amount.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()

    private fun cents(c: Long): BigDecimal =
        BigDecimal(c).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
}

data class FeeBreakdown(
    val senderPaysCents: Long,
    val stripeFeeCents: Long,
    val platformFeeCents: Long,
    val totalFeeCents: Long,
    val receiverGetsCents: Long,
    val senderPays: BigDecimal,
    val stripeFee: BigDecimal,
    val platformFee: BigDecimal,
    val totalFee: BigDecimal,
    val receiverGets: BigDecimal
)