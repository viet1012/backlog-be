package com.example.backlogbe.assistant.core.llm.claude;

import com.example.backlogbe.assistant.core.config.AssistantProperties;
import com.example.backlogbe.logging.RequestTiming;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;

// =========================================================
// AUDIT BẮT BUỘC KHI GỌI CLAUDE (docs/assistant/07_Audit_Log_Guide)
//
//   start : EXEC claude.CLAUDE_LOG_START (Status = SENT) TRƯỚC khi gọi Claude; lỗi -> ném, KHÔNG được gọi Claude.
//   end   : EXEC claude.CLAUDE_LOG_END đúng 1 lần / LogId (lần 2 -> lỗi 50003).
// Chỉ EXEC 2 procedure này, không đọc / ghi trực tiếp bảng claude.audit_log. Log chỉ làm bằng chứng audit:
// không dùng để debug, làm báo cáo, theo dõi nhân viên (theo dõi chi phí: ClaudeUsageRepository).
//
// DataSource riêng, tạo khi dùng lần đầu, KHÔNG khai báo bean (bean DataSource thứ hai làm Spring Boot bỏ cấu hình
// datasource chính). Autocommit: dòng START phải lưu ngay, không phụ thuộc transaction nào.
// =========================================================
@Slf4j
@Component
class ClaudeAuditLog {

	static final String STATUS_OK = "OK";
	static final String STATUS_ERROR = "ERROR";

	private static final String START = "{call claude.CLAUDE_LOG_START(?, ?, ?, ?, ?, ?, ?)}";
	private static final String END = "{call claude.CLAUDE_LOG_END(?, ?, ?, ?, ?, ?, ?)}";

	private static final int QUERY_TIMEOUT_SECONDS = 10;
	private static final long CONNECTION_TIMEOUT_MS = 5_000;
	private static final int MAX_ERROR_MESSAGE = 1000;

	private final AssistantProperties.Claude config;
	private HikariDataSource dataSource;

	ClaudeAuditLog(AssistantProperties properties) {
		this.config = properties.getClaude();
	}

	/**
	 * @param prompt toàn bộ nội dung text gửi Claude
	 * @return LogId để gọi end
	 */
	long start(String userId, String model, String prompt) throws SQLException {

		try (Connection connection = dataSource().getConnection();
			 CallableStatement call = connection.prepareCall(START)) {

			call.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
			call.setString(1, config.getWorkspace());
			call.setString(2, config.getAppCode());
			call.setString(3, userId);
			call.setString(4, model);
			call.setNString(5, prompt);
			// Trợ lý không gửi file
			call.setNull(6, Types.NVARCHAR);
			call.registerOutParameter(7, Types.BIGINT);

			executeAll(call);

			long logId = call.getLong(7);

			if (call.wasNull() || logId <= 0) {
				throw new SQLException("CLAUDE_LOG_START returned no LOG_ID");
			}

			return logId;
		}
	}

	// Không ném lỗi: Claude đã trả lời rồi, ghi END lỗi chỉ WARN kèm logId để IT đối chiếu (dòng còn Status = SENT)
	void endQuietly(long logId, String status, String response, String error, Integer inputTokens, Integer outputTokens) {

		try (Connection connection = dataSource().getConnection();
			 CallableStatement call = connection.prepareCall(END)) {

			call.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
			call.setString(1, config.getWorkspace());
			call.setLong(2, logId);
			call.setString(3, status);
			call.setNString(4, response);
			call.setNString(5, cut(error));
			call.setObject(6, inputTokens, Types.INTEGER);
			call.setObject(7, outputTokens, Types.INTEGER);

			executeAll(call);

		} catch (SQLException | RuntimeException e) {
			log.warn("Claude audit: END failed rid={} logId={} status={} error={} code={}",
					RequestTiming.rid(), logId, status, e.getClass().getSimpleName(),
					e instanceof SQLException sql ? sql.getErrorCode() : "-");
		}
	}

	// Đọc hết result set / update count: START có SELECT LogId, và lỗi THROW có thể chỉ hiện ở kết quả sau
	private static void executeAll(CallableStatement call) throws SQLException {

		boolean resultSet = call.execute();

		while (resultSet || call.getUpdateCount() != -1) {
			resultSet = call.getMoreResults();
		}
	}

	private synchronized HikariDataSource dataSource() {

		if (dataSource == null) {

			AssistantProperties.AuditDb db = config.getAuditDb();
			HikariDataSource ds = new HikariDataSource();

			ds.setPoolName("claude-audit");
			ds.setJdbcUrl(db.getUrl());
			ds.setUsername(db.getUsername());
			ds.setPassword(db.getPassword());
			ds.setMaximumPoolSize(4);
			ds.setMinimumIdle(0);
			ds.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
			ds.setInitializationFailTimeout(-1);
			ds.setAutoCommit(true);

			dataSource = ds;
		}

		return dataSource;
	}

	@PreDestroy
	synchronized void close() {
		if (dataSource != null) {
			dataSource.close();
		}
	}

	private static String cut(String text) {
		return text == null || text.length() <= MAX_ERROR_MESSAGE ? text : text.substring(0, MAX_ERROR_MESSAGE);
	}
}
