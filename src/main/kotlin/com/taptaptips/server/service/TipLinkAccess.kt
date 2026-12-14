package com.taptaptips.server.service

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Which accounts' tip links (QR / NFC / tip.taptaptips.com/t/CODE) work.
 *
 *   Global — "On for all accounts" (RuntimeSettings GUEST_ALL_ACCOUNTS) on the
 *            admin Settings page. On: every account's link works. Off: only
 *            accounts turned on one by one.
 *   Per account — set on the user's page in the admin console:
 *            DEFAULT  follow the global switch (no row stored)
 *            ON       link works even when the global switch is off
 *            OFF      link is off even when the global switch is on
 *
 * "Tip by link on" (GUEST_ENABLED) stays the master switch over all of this:
 * when it's off, no tip page takes payments.
 *
 * Stored in its own small table, created here at startup (this database
 * doesn't get new tables from Hibernate).
 */
@Service
class TipLinkAccess(
    private val jdbc: JdbcTemplate,
    private val settings: RuntimeSettings
) {
    private val log = LoggerFactory.getLogger(javaClass)

    enum class Mode { DEFAULT, ON, OFF }

    /** True once the table exists. The admin Users list only joins it then. */
    @Volatile private var tableReady = false
    val ready: Boolean get() = tableReady

    @EventListener(ApplicationReadyEvent::class)
    fun ensureSchema() {
        try {
            jdbc.execute(
                """
                CREATE TABLE IF NOT EXISTS tip_link_access (
                    user_id    uuid         PRIMARY KEY,
                    enabled    boolean      NOT NULL,
                    updated_at timestamptz  NOT NULL,
                    updated_by varchar(100)
                )
                """.trimIndent()
            )
            tableReady = true
            log.info("✅ tip_link_access table ready")
        } catch (e: Exception) {
            log.error("❌ Could not create tip_link_access — per-account tip link switches won't work", e)
        }
    }

    /** "On for all accounts". */
    val allAccounts: Boolean get() = settings.bool(RuntimeSettings.GUEST_ALL_ACCOUNTS)

    fun mode(userId: UUID): Mode =
        try {
            jdbc.query(
                "SELECT enabled FROM tip_link_access WHERE user_id = ?",
                { rs, _ -> rs.getBoolean(1) }, userId
            ).firstOrNull()?.let { if (it) Mode.ON else Mode.OFF } ?: Mode.DEFAULT
        } catch (e: Exception) {
            // Table missing (startup failed): behave as before this feature.
            log.warn("⚠️ tip_link_access lookup failed: ${e.message}")
            Mode.DEFAULT
        }

    /** Whether this account's tip link works (ignoring the master switch). */
    fun allowed(userId: UUID): Boolean = when (mode(userId)) {
        Mode.ON -> true
        Mode.OFF -> false
        Mode.DEFAULT -> allAccounts
    }

    fun set(userId: UUID, mode: Mode, by: String) {
        when (mode) {
            Mode.DEFAULT -> jdbc.update("DELETE FROM tip_link_access WHERE user_id = ?", userId)
            Mode.ON, Mode.OFF -> jdbc.update(
                """
                INSERT INTO tip_link_access (user_id, enabled, updated_at, updated_by)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE
                   SET enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by
                """.trimIndent(),
                userId, mode == Mode.ON, Timestamp.from(Instant.now()), by.take(100)
            )
        }
        log.info("🔗 Tip link for $userId set to $mode by $by")
    }

    /** Accounts set to ON / OFF one by one (for the Settings page). */
    fun counts(): Map<String, Int> = try {
        jdbc.query("SELECT enabled, count(*) FROM tip_link_access GROUP BY enabled") { rs, _ ->
            (if (rs.getBoolean(1)) "on" else "off") to rs.getInt(2)
        }.toMap().let { mapOf("on" to (it["on"] ?: 0), "off" to (it["off"] ?: 0)) }
    } catch (e: Exception) {
        mapOf("on" to 0, "off" to 0)
    }

    /** Put every account back to "follow the global switch". Returns how many changed. */
    fun resetAll(by: String): Int {
        val n = jdbc.update("DELETE FROM tip_link_access")
        log.info("🔗 Tip link: $n per-account setting(s) cleared by $by")
        return n
    }
}