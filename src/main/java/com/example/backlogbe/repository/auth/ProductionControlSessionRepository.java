package com.example.backlogbe.repository.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

// =========================================================
// dbo.F2_ProductionControl_Session (TokenHash CHAR(64) PK = SHA-256 hex của token)
//
// Thời gian lưu theo giờ Việt Nam (UTC+7, không giờ mùa hè): DATEADD(HOUR, 7, SYSUTCDATETIME()),
// tính hoàn toàn trong SQL để không lệch múi giờ giữa máy BE (Docker) và SQL Server.
// dev_manager_be (IT PRO Dashboard) dùng chung bảng, cùng quy ước.
// Tham số TokenHash / EmpCode CAST sang kiểu VARCHAR/CHAR: JDBC gửi chuỗi dạng NVARCHAR,
// so trực tiếp với cột CHAR/VARCHAR sẽ ép kiểu cột và quét cả bảng.
// =========================================================
@Repository
@RequiredArgsConstructor
public class ProductionControlSessionRepository {

	private static final ZoneOffset VN_OFFSET = ZoneOffset.ofHours(7);

	private final JdbcTemplate jdbcTemplate;

	public record SessionRow(
			String empCode,
			Instant createdAt,
			Instant lastSeenAt,
			Instant expiresAt
	) {
	}

	private static final RowMapper<SessionRow> SESSION_MAPPER = (rs, rowNum) -> new SessionRow(
			rs.getString("EmpCode"),
			vnTime(rs.getTimestamp("CreatedAt")),
			vnTime(rs.getTimestamp("LastSeenAt")),
			vnTime(rs.getTimestamp("ExpiresAt"))
	);

	// Tạo session; trả ExpiresAt (= now + idleHours)
	public Instant insert(String tokenHash, String empCode, int idleHours) {

		String sql = """
				INSERT INTO dbo.F2_ProductionControl_Session
				    (TokenHash, EmpCode, CreatedAt, LastSeenAt, ExpiresAt, RevokedAt)
				OUTPUT INSERTED.ExpiresAt
				VALUES
				    (CAST(? AS CHAR(64)), ?, DATEADD(HOUR, 7, SYSUTCDATETIME()), DATEADD(HOUR, 7, SYSUTCDATETIME()),
				     DATEADD(HOUR, ?, DATEADD(HOUR, 7, SYSUTCDATETIME())), NULL)
				""";

		List<Instant> rows = jdbcTemplate.query(
				sql,
				(rs, rowNum) -> vnTime(rs.getTimestamp("ExpiresAt")),
				tokenHash, empCode, idleHours
		);

		return rows.isEmpty() ? null : rows.get(0);
	}

	// Session còn hiệu lực (chưa revoke, chưa hết hạn)
	public Optional<SessionRow> findActive(String tokenHash) {

		String sql = """
				SELECT EmpCode, CreatedAt, LastSeenAt, ExpiresAt
				FROM dbo.F2_ProductionControl_Session
				WHERE TokenHash = CAST(? AS CHAR(64))
				  AND RevokedAt IS NULL
				  AND ExpiresAt > DATEADD(HOUR, 7, SYSUTCDATETIME())
				""";

		return jdbcTemplate.query(sql, SESSION_MAPPER, tokenHash).stream().findFirst();
	}

	// Gia hạn trượt: ExpiresAt = min(now + idleHours, CreatedAt + maxDays); cập nhật LastSeenAt.
	// Session đã revoke / hết hạn -> không đổi, trả empty.
	public Optional<SessionRow> touch(String tokenHash, int idleHours, int maxDays) {

		String sql = """
				UPDATE dbo.F2_ProductionControl_Session
				SET LastSeenAt = DATEADD(HOUR, 7, SYSUTCDATETIME()),
				    ExpiresAt = CASE
				        WHEN DATEADD(HOUR, ?, DATEADD(HOUR, 7, SYSUTCDATETIME())) < DATEADD(DAY, ?, CreatedAt)
				            THEN DATEADD(HOUR, ?, DATEADD(HOUR, 7, SYSUTCDATETIME()))
				        ELSE DATEADD(DAY, ?, CreatedAt)
				    END
				OUTPUT INSERTED.EmpCode, INSERTED.CreatedAt, INSERTED.LastSeenAt, INSERTED.ExpiresAt
				WHERE TokenHash = CAST(? AS CHAR(64))
				  AND RevokedAt IS NULL
				  AND ExpiresAt > DATEADD(HOUR, 7, SYSUTCDATETIME())
				""";

		return jdbcTemplate.query(
				sql, SESSION_MAPPER,
				idleHours, maxDays, idleHours, maxDays, tokenHash
		).stream().findFirst();
	}

	public void revoke(String tokenHash) {

		String sql = """
				UPDATE dbo.F2_ProductionControl_Session
				SET RevokedAt = DATEADD(HOUR, 7, SYSUTCDATETIME())
				WHERE TokenHash = CAST(? AS CHAR(64))
				  AND RevokedAt IS NULL
				""";

		jdbcTemplate.update(sql, tokenHash);
	}

	// SSO: dùng ticket (F2_ProductionControl_SsoTicket, do IT PRO Dashboard cấp) đúng 1 lần.
	// UPDATE có điều kiện UsedAt IS NULL -> 2 request cùng lúc chỉ 1 cái nhận được EmpCode.
	// Ticket sai / hết hạn / đã dùng -> empty.
	public Optional<String> consumeSsoTicket(String ticketHash, String usedBy) {

		String sql = """
				UPDATE dbo.F2_ProductionControl_SsoTicket
				SET UsedAt = DATEADD(HOUR, 7, SYSUTCDATETIME()), UsedBy = ?
				OUTPUT INSERTED.EmpCode
				WHERE TicketHash = CAST(? AS CHAR(64))
				  AND UsedAt IS NULL
				  AND ExpiresAt > DATEADD(HOUR, 7, SYSUTCDATETIME())
				""";

		return jdbcTemplate.query(
				sql,
				(rs, rowNum) -> rs.getString("EmpCode"),
				usedBy, ticketHash
		).stream().findFirst();
	}

	// Cột lưu giờ Việt Nam không kèm múi giờ -> đọc giá trị "đồng hồ" rồi gắn UTC+7
	private static Instant vnTime(Timestamp value) {
		return value == null ? null : value.toLocalDateTime().toInstant(VN_OFFSET);
	}
}
