package com.taptaptips.server.config

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.stereotype.Component
import java.util.concurrent.Executors

/**
 * Makes sure the indexes the app depends on actually exist in Postgres.
 *
 * The `@Index` lines on the entities only become real indexes if Hibernate's
 * auto-DDL happened to create them, which it doesn't always do for tables
 * that already existed. This runs once after startup, in the background:
 *
 *  - Plain (non-unique) indexes that are missing are created with
 *    CREATE INDEX CONCURRENTLY, which doesn't block reads or writes on the
 *    table while it builds. A half-built (INVALID) index left by an earlier
 *    failed attempt is dropped and rebuilt.
 *  - Missing UNIQUE indexes are only reported, never created automatically:
 *    if duplicate rows already exist the build would fail, and that needs a
 *    person to look at the data first.
 *
 * The log line "🗂️ DB indexes: …" lists what it did. Safe to run on every
 * deploy; once everything exists it's a single catalog query.
 */
@Component
class DbIndexes(private val jdbc: JdbcTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)

    private data class Idx(val name: String, val table: String, val columns: String, val unique: Boolean = false)

    private val wanted = listOf(
        // ── New: lookups that had no usable index ──
        // Stripe payment_failed / canceled webhooks look tips up by nonce alone;
        // idx_tip_sender_nonce starts with sender_id so it can't serve that.
        Idx("idx_tip_nonce", "tip", "nonce"),
        // Admin console "last 30 days" figures and top-senders/receivers.
        Idx("idx_tip_created_at", "tip", "created_at"),
        // Account deletion and "invalidate old reset links" (by user).
        Idx("idx_password_reset_token_user", "password_reset_token", "user_id"),
        // Card-testing check on every guest tip: failed tips to one receiver lately.
        Idx("idx_guest_tip_receiver_status_created", "guest_tip", "receiver_id, status, created_at"),

        // ── Already declared on the entities; created here if auto-DDL never did ──
        Idx("idx_tip_sender_nonce", "tip", "sender_id, nonce"),
        Idx("idx_tip_receiver_created_local", "tip", "receiver_id, created_at_local"),
        Idx("idx_tip_sender_created_local", "tip", "sender_id, created_at_local"),
        Idx("idx_held_tip_receiver_status", "held_tip", "receiver_id, status"),
        Idx("idx_held_tip_sender_created", "held_tip", "sender_id, created_at"),
        Idx("idx_held_tip_status_expires", "held_tip", "status, expires_at"),
        Idx("idx_thank_you_to_status_created", "thank_you", "to_user_id, status, created_at"),
        Idx("idx_thank_you_from_created", "thank_you", "from_user_id, created_at"),
        Idx("idx_device_user", "device", "user_id"),
        Idx("idx_device_user_active", "device", "user_id, is_active"),
        Idx("idx_fcm_user", "fcm_token", "user_id"),
        Idx("idx_referral_referrer_status", "referral", "referrer_id, status"),
        Idx("idx_referral_status_qualified", "referral", "status, qualified_at"),
        Idx("idx_referral_card_fp", "referral", "card_fingerprint"),
        Idx("idx_guest_tip_status_created", "guest_tip", "status, created_at"),
        Idx("idx_user_signal_type_value", "user_signal", "type, value"),
        Idx("idx_display_name_flag_reviewed", "display_name_flag", "reviewed, created_at"),

        // Unique — reported if missing, not created.
        Idx("idx_tip_payment_intent_id", "tip", "payment_intent_id", unique = true),
        Idx("idx_tip_charge_id", "tip", "charge_id", unique = true),
        Idx("idx_held_tip_payment_intent", "held_tip", "payment_intent_id", unique = true),
        Idx("idx_held_tip_charge", "held_tip", "charge_id", unique = true),
        Idx("ux_guest_tip_pi", "guest_tip", "payment_intent_id", unique = true),
        Idx("ux_thank_you_tip", "thank_you", "tip_id", unique = true),
        Idx("ux_thank_you_contact_pair", "thank_you_contact", "owner_id, other_id", unique = true),
        Idx("ux_user_signal_user_type_value", "user_signal", "user_id, type, value", unique = true),
        Idx("ux_banned_identifier_type_value", "banned_identifier", "type, value", unique = true),
        Idx("idx_fcm_token", "fcm_token", "token", unique = true),
    )

    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        // Off the startup thread: an index build on a big table can take a while.
        Executors.newSingleThreadExecutor { r -> Thread(r, "db-indexes").apply { isDaemon = true } }
            .execute { runCatching { ensure() }.onFailure { log.error("❌ DB index check failed", it) } }
    }

    fun ensure() {
        // name → valid?   (only indexes in the current schema)
        val existing = HashMap<String, Boolean>()
        jdbc.query(
            """
            SELECT c.relname, i.indisvalid
              FROM pg_index i
              JOIN pg_class c ON c.oid = i.indexrelid
              JOIN pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = current_schema()
            """,
            RowCallbackHandler { rs -> existing[rs.getString(1)] = rs.getBoolean(2) }
        )

        val tables = jdbc.queryForList(
            "SELECT tablename FROM pg_tables WHERE schemaname = current_schema()", String::class.java
        ).toSet()

        val created = mutableListOf<String>()
        val missingUnique = mutableListOf<String>()
        val failed = mutableListOf<String>()

        for (idx in wanted) {
            if (idx.table !in tables) continue
            val valid = existing[idx.name]
            if (valid == true) continue
            // An index with the same columns but a different name also counts.
            if (valid == null && hasEquivalent(idx)) continue

            if (idx.unique) {
                missingUnique += "${idx.name} ON ${idx.table}(${idx.columns})"
                continue
            }
            try {
                if (valid == false) jdbc.execute("DROP INDEX CONCURRENTLY IF EXISTS ${idx.name}")
                jdbc.execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS ${idx.name} ON ${idx.table} (${idx.columns})")
                created += idx.name
            } catch (e: Exception) {
                failed += "${idx.name}: ${e.message}"
            }
        }

        log.info("🗂️ DB indexes: created ${created.ifEmpty { "none" }}")
        if (missingUnique.isNotEmpty()) {
            log.warn("⚠️ UNIQUE indexes missing (not auto-created — check for duplicate rows first): $missingUnique")
        }
        if (failed.isNotEmpty()) log.error("❌ DB index builds failed: $failed")
    }

    /** True if [idx.table] already has a valid index on exactly these leading columns. */
    private fun hasEquivalent(idx: Idx): Boolean {
        val cols = idx.columns.split(',').map { it.trim() }
        val defs = jdbc.queryForList(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema() AND tablename = ?",
            String::class.java, idx.table
        )
        val wantedSig = cols.joinToString(", ")
        return defs.any { def ->
            val inside = def.substringAfter("(", "").substringBeforeLast(")", "")
            inside.replace("\"", "").trim() == wantedSig &&
                (!idx.unique || def.contains("UNIQUE", ignoreCase = true))
        }
    }
}
