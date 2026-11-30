package com.taptaptips.server.service

import com.google.firebase.messaging.*
import com.taptaptips.server.domain.ThankYou
import com.taptaptips.server.domain.ThankYouStatus
import com.taptaptips.server.repo.FcmTokenRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Push for a new thank-you, to the tip SENDER's devices. Same delivery and
 * bad-token cleanup as FcmNotificationService.sendTipNotification.
 *
 *   PENDING (first from this person): "Maya sent you a thank-you 💌"  → app opens Accept / Block
 *   SHOWN   (already accepted):       "Maya: 🙏❤️🎉"
 *
 * data.type = "thank_you" so the apps can route the tap to the thank-you inbox.
 */
@Service
class ThankYouNotifier(
    private val fcmTokenRepository: FcmTokenRepository
) {
    private val logger = LoggerFactory.getLogger(ThankYouNotifier::class.java)

    @Transactional
    fun notifyNewThankYou(t: ThankYou): Boolean {
        val to = t.toUser ?: return false
        val from = t.fromUser ?: return false
        val tokens = fcmTokenRepository.findByUser_IdAndIsActiveTrue(to.id)
        if (tokens.isEmpty()) return false

        val name = from.displayName.ifBlank { "Someone" }
        val emojis = t.emojis.split(",").filter { it.isNotBlank() }.joinToString("")
        val pending = t.status == ThankYouStatus.PENDING
        val title = if (pending) "$name sent you a thank-you 💌" else "$name says thanks"
        val body = if (pending) "Tap to see it" else emojis

        var ok = 0
        tokens.forEach { fcmToken ->
            try {
                val message = Message.builder()
                    .setToken(fcmToken.token)
                    .setNotification(Notification.builder().setTitle(title).setBody(body).build())
                    .putData("type", "thank_you")
                    .putData("thankYouId", t.id.toString())
                    .putData("tipId", t.tipId.toString())
                    .putData("fromUserId", from.id.toString())
                    .putData("fromName", name)
                    .putData("status", t.status.name)
                    // Emoji only go in the payload once the person is accepted.
                    .putData("emojis", if (pending) "" else t.emojis)
                    .setAndroidConfig(
                        AndroidConfig.builder()
                            .setPriority(AndroidConfig.Priority.HIGH)
                            .setNotification(
                                AndroidNotification.builder()
                                    .setSound("default")
                                    .setChannelId("tip_notifications")
                                    // App in the background: tapping opens the thank-you
                                    // inbox (intent-filter on ThankYouInboxActivity).
                                    .setClickAction("com.app.taptaptips.OPEN_THANKS")
                                    .build()
                            )
                            .build()
                    )
                    .setApnsConfig(
                        ApnsConfig.builder()
                            .setAps(Aps.builder().setSound("default").build())
                            .build()
                    )
                    .build()
                FirebaseMessaging.getInstance().send(message)
                fcmToken.lastUsed = Instant.now()
                fcmTokenRepository.save(fcmToken)
                ok++
            } catch (e: FirebaseMessagingException) {
                when (e.messagingErrorCode) {
                    MessagingErrorCode.INVALID_ARGUMENT,
                    MessagingErrorCode.UNREGISTERED -> fcmTokenRepository.deactivateToken(fcmToken.token)
                    else -> logger.error("❌ Thank-you push failed for token ${fcmToken.id}: ${e.message}")
                }
            } catch (e: Exception) {
                logger.error("❌ Unexpected error sending thank-you push", e)
            }
        }
        return ok > 0
    }
}
