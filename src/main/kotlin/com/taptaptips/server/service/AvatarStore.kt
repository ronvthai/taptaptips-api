package com.taptaptips.server.service

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Profile photos without loading user entities.
 *
 * Photos live in `app_user.profile_picture` (bytea). `@Basic(fetch = LAZY)`
 * on that field only works with Hibernate bytecode enhancement, so any
 * `users.findById()` / `findAllById()` may pull the photo along with the row.
 * Every hot path that only needs "does this user have a photo, and which
 * version is it?" now comes here instead and reads plain columns.
 *
 * `app_user.avatar_hash` (md5 hex of the photo — the same value the avatar
 * endpoint has always used as its ETag) is added on startup, back-filled once,
 * and kept current by a trigger, so it stays right however the photo is
 * written (sign-up, profile edit, admin tools). That lets:
 *   - /ble/resolve tell apps the photo version, so they re-download only
 *     when it changes, and
 *   - GET /users/{id}/avatar answer 304 Not Modified without reading the photo.
 *
 * Like LastActiveTracker / ReferralSchema, every DDL statement is idempotent.
 * If any of it fails, `ready` stays false and the queries fall back to
 * computing md5 in SQL, which is slower but correct.
 */
@Component
class AvatarStore(
    private val jdbc: JdbcTemplate,
    private val named: NamedParameterJdbcTemplate
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile var ready = false
        protected set

    data class Profile(
        val id: UUID,
        val displayName: String,
        val hasAvatar: Boolean,
        /** md5 hex of the photo, null when there's no photo. */
        val avatarVersion: String?
    )

    /** null = no such user. */
    data class Meta(val hasAvatar: Boolean, val hash: String?)

    @EventListener(ApplicationReadyEvent::class)
    fun ensureSchema() {
        try {
            jdbc.execute("ALTER TABLE app_user ADD COLUMN IF NOT EXISTS avatar_hash varchar(32)")
            jdbc.execute(
                """
                CREATE OR REPLACE FUNCTION app_user_avatar_hash() RETURNS trigger AS $$
                BEGIN
                    IF TG_OP = 'INSERT' OR NEW.profile_picture IS DISTINCT FROM OLD.profile_picture THEN
                        NEW.avatar_hash := CASE WHEN NEW.profile_picture IS NULL THEN NULL
                                                ELSE md5(NEW.profile_picture) END;
                    END IF;
                    RETURN NEW;
                END
                $$ LANGUAGE plpgsql
                """.trimIndent()
            )
            jdbc.execute(
                """
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'trg_app_user_avatar_hash') THEN
                        CREATE TRIGGER trg_app_user_avatar_hash
                            BEFORE INSERT OR UPDATE OF profile_picture ON app_user
                            FOR EACH ROW EXECUTE FUNCTION app_user_avatar_hash();
                    END IF;
                END
                $$
                """.trimIndent()
            )
            val filled = jdbc.update(
                "UPDATE app_user SET avatar_hash = md5(profile_picture) " +
                    "WHERE profile_picture IS NOT NULL AND avatar_hash IS NULL"
            )
            jdbc.update("UPDATE app_user SET avatar_hash = NULL WHERE profile_picture IS NULL AND avatar_hash IS NOT NULL")
            ready = true
            log.info("✅ avatar_hash ready (back-filled $filled photo hash(es))")
        } catch (e: Exception) {
            log.error("❌ Could not set up app_user.avatar_hash — avatar versions computed per request", e)
        }
    }

    /** Name + photo flag + photo version for each id. Ids with no user are absent. */
    fun profiles(ids: Collection<UUID>): Map<UUID, Profile> {
        if (ids.isEmpty()) return emptyMap()
        val hashCol = if (ready) "avatar_hash" else "md5(profile_picture)"
        return named.query(
            "SELECT id, display_name, profile_picture IS NOT NULL AS has_avatar, $hashCol AS avatar_hash " +
                "FROM app_user WHERE id IN (:ids)",
            MapSqlParameterSource("ids", ids)
        ) { rs, _ ->
            Profile(
                id            = rs.getObject("id", UUID::class.java),
                displayName   = rs.getString("display_name"),
                hasAvatar     = rs.getBoolean("has_avatar"),
                avatarVersion = rs.getString("avatar_hash")
            )
        }.associateBy { it.id }
    }

    fun meta(id: UUID): Meta? {
        val hashCol = if (ready) "avatar_hash" else "md5(profile_picture)"
        return jdbc.query(
            "SELECT profile_picture IS NOT NULL AS has_avatar, $hashCol AS avatar_hash FROM app_user WHERE id = ?",
            RowMapper { rs, _ -> Meta(rs.getBoolean("has_avatar"), rs.getString("avatar_hash")) },
            id
        ).firstOrNull()
    }

    fun bytes(id: UUID): ByteArray? =
        jdbc.query(
            "SELECT profile_picture FROM app_user WHERE id = ?",
            RowMapper { rs, _ -> rs.getBytes("profile_picture") },
            id
        ).firstOrNull()

    /** Replaces the photo. Returns false if the user doesn't exist. */
    fun save(id: UUID, bytes: ByteArray): Boolean =
        jdbc.update(
            "UPDATE app_user SET profile_picture = ?, updated_at = now() WHERE id = ?",
            bytes, id
        ) == 1
}
