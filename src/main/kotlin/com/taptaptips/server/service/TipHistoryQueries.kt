package com.taptaptips.server.service

import com.taptaptips.server.web.SentTipSummaryDto
import com.taptaptips.server.web.TipSummaryDto
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

/**
 * Read-only queries behind the Tip Summary / history screens and the
 * home-screen "today" total.
 *
 * These used to go through JPA (`SELECT t FROM Tip t JOIN FETCH t.sender
 * JOIN FETCH t.receiver`), which loaded the whole user row for both sides of
 * every tip, profile photo included, for up to 1,000 tips a page, plus a
 * second COUNT query. Here we select only the columns the apps display, the
 * page and its total come back in one query, and the daily total is a single
 * SUM instead of downloading every tip to add them up on the phone.
 *
 * Uses idx_tip_receiver_created_local / idx_tip_sender_created_local.
 */
@Component
class TipHistoryQueries(private val jdbc: NamedParameterJdbcTemplate) {

    data class PageOf<T>(val rows: List<T>, val total: Long)

    data class Total(val netTotal: BigDecimal, val count: Long)

    fun received(me: UUID, start: LocalDate, end: LocalDate, page: Int, size: Int): PageOf<TipSummaryDto> =
        page(
            """
            SELECT t.id, t.sender_id AS other_id, u.display_name AS other_name, u.stripe_onboarded AS other_onboarded,
                   t.amount, t.net_amount, t.total_fees, t.platform_fee, t.created_at, t.created_at_local,
                   t.timezone, t.status, t.nonce, count(*) OVER () AS total_rows
              FROM tip t
              LEFT JOIN app_user u ON u.id = t.sender_id
             WHERE t.receiver_id = :me
               AND t.created_at_local BETWEEN :start AND :end
               AND t.status <> 'FAILED'
             ORDER BY t.created_at DESC, t.id
             LIMIT :limit OFFSET :offset
            """,
            "SELECT count(*) FROM tip WHERE receiver_id = :me AND created_at_local BETWEEN :start AND :end AND status <> 'FAILED'",
            me, start, end, page, size
        ) { rs ->
            val status = rs.getString("status") ?: "SUCCEEDED"
            val nonce = rs.getString("nonce") ?: ""
            TipSummaryDto(
                id              = rs.getString("id"),
                senderId        = rs.getString("other_id") ?: "",
                senderName      = rs.getString("other_name")
                    ?: if (nonce.startsWith("guest-")) "Guest" else "Unknown",
                senderOnboarded = rs.getBoolean("other_onboarded"),
                amount          = rs.getBigDecimal("amount"),
                netAmount       = rs.getBigDecimal("net_amount"),
                totalFees       = rs.getBigDecimal("total_fees"),
                platformFee     = rs.getBigDecimal("platform_fee"),
                createdAt       = rs.getTimestamp("created_at").toInstant().toString(),
                createdAtLocal  = rs.getDate("created_at_local").toLocalDate().toString(),
                timezone        = rs.getString("timezone") ?: "",
                status          = status,
                pendingPayout   = status == "HELD"
            )
        }

    fun sent(me: UUID, start: LocalDate, end: LocalDate, page: Int, size: Int): PageOf<SentTipSummaryDto> =
        page(
            """
            SELECT t.id, t.receiver_id AS other_id, u.display_name AS other_name,
                   t.amount, t.net_amount, t.total_fees, t.platform_fee, t.created_at, t.created_at_local,
                   t.timezone, t.status, count(*) OVER () AS total_rows
              FROM tip t
              LEFT JOIN app_user u ON u.id = t.receiver_id
             WHERE t.sender_id = :me
               AND t.created_at_local BETWEEN :start AND :end
               AND t.status <> 'FAILED'
             ORDER BY t.created_at DESC, t.id
             LIMIT :limit OFFSET :offset
            """,
            "SELECT count(*) FROM tip WHERE sender_id = :me AND created_at_local BETWEEN :start AND :end AND status <> 'FAILED'",
            me, start, end, page, size
        ) { rs ->
            val status = rs.getString("status") ?: "SUCCEEDED"
            SentTipSummaryDto(
                id             = rs.getString("id"),
                recipientId    = rs.getString("other_id") ?: "",
                recipientName  = rs.getString("other_name") ?: "Unknown",
                amount         = rs.getBigDecimal("amount"),
                netAmount      = rs.getBigDecimal("net_amount"),
                totalFees      = rs.getBigDecimal("total_fees"),
                platformFee    = rs.getBigDecimal("platform_fee"),
                createdAt      = rs.getTimestamp("created_at").toInstant().toString(),
                createdAtLocal = rs.getDate("created_at_local").toLocalDate().toString(),
                timezone       = rs.getString("timezone") ?: "",
                status         = status,
                pendingPayout  = status == "HELD"
            )
        }

    /**
     * What the receiver actually gets for the range: SUCCEEDED + HELD tips,
     * after fees (falls back to the gross amount for rows that predate
     * net_amount). Same rule the apps used when they summed it themselves.
     */
    fun receivedTotal(me: UUID, start: LocalDate, end: LocalDate): Total {
        val p = MapSqlParameterSource("me", me).addValue("start", start).addValue("end", end)
        return jdbc.queryForObject(
            """
            SELECT count(*) AS n, COALESCE(sum(COALESCE(net_amount, amount)), 0) AS net
              FROM tip
             WHERE receiver_id = :me
               AND created_at_local BETWEEN :start AND :end
               AND (status IS NULL OR status IN ('SUCCEEDED', 'HELD'))
            """,
            p
        ) { rs, _ -> Total(rs.getBigDecimal("net"), rs.getLong("n")) }!!
    }

    private fun <T> page(
        sql: String,
        countSql: String,
        me: UUID,
        start: LocalDate,
        end: LocalDate,
        page: Int,
        size: Int,
        map: (ResultSet) -> T
    ): PageOf<T> {
        val p = MapSqlParameterSource("me", me)
            .addValue("start", start)
            .addValue("end", end)
            .addValue("limit", size)
            .addValue("offset", page.toLong() * size)
        var total = 0L
        val rows = jdbc.query(sql, p) { rs, _ ->
            total = rs.getLong("total_rows")
            map(rs)
        }
        // A page past the end has no rows to carry the window count.
        if (rows.isEmpty() && page > 0) {
            total = jdbc.queryForObject(countSql, p, Long::class.java) ?: 0L
        }
        return PageOf(rows, total)
    }
}
