package com.example.backlogbe.repository.auth;

import com.example.backlogbe.dto.auth.PermAdminDto.AssignRow;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

// =========================================================
// GHI / ĐỌC F2_ProductionControl_RolePerm + F2_ProductionControl_Assign (màn Quản lý quyền)
//
// Hai bảng không có khóa riêng: RolePerm nhận diện bằng (AppCode, RoleCode, Feature);
// Assign nhận diện bằng toàn bộ cột (so sánh NULL-safe) – xóa 1 dòng = xóa mọi dòng giống hệt.
// So khớp RoleCode / Feature không phân biệt hoa thường, bỏ khoảng trắng đầu / cuối (giống view).
// =========================================================
@Repository
@RequiredArgsConstructor
public class ProductionControlPermAdminRepository {

	private final JdbcTemplate jdbcTemplate;

	public record RolePermDbRow(String roleCode, String feature, String actions) {
	}

	// =========================================================
	// ROLE PERM
	// =========================================================

	public List<RolePermDbRow> findRolePerms(String appCode) {

		String sql = """
				SELECT RoleCode, Feature, Actions
				FROM dbo.F2_ProductionControl_RolePerm
				WHERE AppCode = ?
				ORDER BY RoleCode, Feature
				""";

		return jdbcTemplate.query(
				sql,
				(rs, rowNum) -> new RolePermDbRow(
						trim(rs.getString("RoleCode")),
						trim(rs.getString("Feature")),
						trim(rs.getString("Actions"))
				),
				appCode
		);
	}

	public Optional<String> findActions(String appCode, String roleCode, String feature) {

		String sql = """
				SELECT TOP 1 Actions
				FROM dbo.F2_ProductionControl_RolePerm
				WHERE AppCode = ?
				  AND UPPER(LTRIM(RTRIM(RoleCode))) = ?
				  AND UPPER(LTRIM(RTRIM(Feature))) = ?
				""";

		List<String> rows = jdbcTemplate.query(
				sql,
				(rs, rowNum) -> rs.getString("Actions"),
				appCode, roleCode, feature
		);

		return rows.stream().findFirst();
	}

	public int updateActions(String appCode, String roleCode, String feature, String actions) {

		String sql = """
				UPDATE dbo.F2_ProductionControl_RolePerm
				SET Actions = ?
				WHERE AppCode = ?
				  AND UPPER(LTRIM(RTRIM(RoleCode))) = ?
				  AND UPPER(LTRIM(RTRIM(Feature))) = ?
				""";

		return jdbcTemplate.update(sql, actions, appCode, roleCode, feature);
	}

	public int insertRolePerm(String appCode, String roleCode, String feature, String actions) {

		String sql = """
				INSERT INTO dbo.F2_ProductionControl_RolePerm (AppCode, RoleCode, Feature, Actions)
				VALUES (?, ?, ?, ?)
				""";

		return jdbcTemplate.update(sql, appCode, roleCode, feature, actions);
	}

	public int deleteRolePerm(String appCode, String roleCode, String feature) {

		String sql = """
				DELETE FROM dbo.F2_ProductionControl_RolePerm
				WHERE AppCode = ?
				  AND UPPER(LTRIM(RTRIM(RoleCode))) = ?
				  AND UPPER(LTRIM(RTRIM(Feature))) = ?
				""";

		return jdbcTemplate.update(sql, appCode, roleCode, feature);
	}

	// =========================================================
	// ASSIGN
	// =========================================================

	public List<AssignRow> findAssigns(String appCode) {

		String sql = """
				SELECT RoleCode, EmpCode, Fac, Dept, Section, Line, Grp, MaxBand, ValidTo, Note
				FROM dbo.F2_ProductionControl_Assign
				WHERE AppCode = ?
				ORDER BY RoleCode, EmpCode, Fac, Dept, Section, Line, Grp
				""";

		return jdbcTemplate.query(sql, (rs, rowNum) -> mapAssign(rs), appCode);
	}

	public int insertAssign(String appCode, AssignRow row) {

		String sql = """
				INSERT INTO dbo.F2_ProductionControl_Assign
				    (AppCode, RoleCode, EmpCode, Fac, Dept, Section, Line, Grp, MaxBand, ValidTo, Note)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""";

		return jdbcTemplate.update(
				sql,
				new Object[]{
						appCode, row.roleCode(), row.empCode(), row.fac(), row.dept(), row.section(),
						row.line(), row.grp(), row.maxBand(), toSqlDate(row.validTo()), row.note()
				},
				new int[]{
						Types.VARCHAR, Types.VARCHAR, Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR,
						Types.NVARCHAR, Types.NVARCHAR, Types.INTEGER, Types.DATE, Types.NVARCHAR
				}
		);
	}

	public int countSameAssign(String appCode, AssignRow row) {

		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM dbo.F2_ProductionControl_Assign " + matchAssign(),
				assignArgs(appCode, row),
				ASSIGN_ARG_TYPES,
				Integer.class
		);

		return count == null ? 0 : count;
	}

	public int deleteAssign(String appCode, AssignRow row) {

		return jdbcTemplate.update(
				"DELETE FROM dbo.F2_ProductionControl_Assign " + matchAssign(),
				assignArgs(appCode, row),
				ASSIGN_ARG_TYPES
		);
	}

	// Số dòng Assign còn hiệu lực của 1 role (chống xóa ADMIN cuối cùng)
	public int countActiveAssigns(String appCode, String roleCode) {

		String sql = """
				SELECT COUNT(*)
				FROM dbo.F2_ProductionControl_Assign
				WHERE AppCode = ?
				  AND UPPER(LTRIM(RTRIM(RoleCode))) = ?
				  AND (ValidTo IS NULL OR CAST(ValidTo AS DATE) >= CAST(GETDATE() AS DATE))
				""";

		Integer count = jdbcTemplate.queryForObject(sql, Integer.class, appCode, roleCode);

		return count == null ? 0 : count;
	}

	// =========================================================
	// HELPERS
	// =========================================================

	private static final int[] ASSIGN_ARG_TYPES = {
			Types.VARCHAR, Types.VARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.NVARCHAR, Types.NVARCHAR,
			Types.INTEGER, Types.INTEGER,
			Types.DATE, Types.DATE,
	};

	// WHERE so khớp NULL-safe từng cột (mỗi cột 2 tham số)
	private static String matchAssign() {
		return """
				WHERE AppCode = ?
				  AND UPPER(LTRIM(RTRIM(RoleCode))) = ?
				  AND ((EmpCode IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(EmpCode)) = CAST(? AS NVARCHAR(200)))
				  AND ((Fac     IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(Fac))     = CAST(? AS NVARCHAR(200)))
				  AND ((Dept    IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(Dept))    = CAST(? AS NVARCHAR(200)))
				  AND ((Section IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(Section)) = CAST(? AS NVARCHAR(200)))
				  AND ((Line    IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(Line))    = CAST(? AS NVARCHAR(200)))
				  AND ((Grp     IS NULL AND CAST(? AS NVARCHAR(200)) IS NULL) OR LTRIM(RTRIM(Grp))     = CAST(? AS NVARCHAR(200)))
				  AND ((MaxBand IS NULL AND CAST(? AS INT) IS NULL) OR MaxBand = CAST(? AS INT))
				  AND ((ValidTo IS NULL AND CAST(? AS DATE) IS NULL) OR CAST(ValidTo AS DATE) = CAST(? AS DATE))
				""";
	}

	private static Object[] assignArgs(String appCode, AssignRow row) {
		Date validTo = toSqlDate(row.validTo());
		return new Object[]{
				appCode, row.roleCode(),
				row.empCode(), row.empCode(),
				row.fac(), row.fac(),
				row.dept(), row.dept(),
				row.section(), row.section(),
				row.line(), row.line(),
				row.grp(), row.grp(),
				row.maxBand(), row.maxBand(),
				validTo, validTo,
		};
	}

	private static AssignRow mapAssign(ResultSet rs) throws SQLException {
		int band = rs.getInt("MaxBand");
		Integer maxBand = rs.wasNull() ? null : band;
		Date validTo = rs.getDate("ValidTo");
		return new AssignRow(
				trim(rs.getString("RoleCode")),
				trim(rs.getString("EmpCode")),
				trim(rs.getString("Fac")),
				trim(rs.getString("Dept")),
				trim(rs.getString("Section")),
				trim(rs.getString("Line")),
				trim(rs.getString("Grp")),
				maxBand,
				validTo == null ? null : validTo.toLocalDate(),
				rs.getString("Note")
		);
	}

	private static Date toSqlDate(LocalDate date) {
		return date == null ? null : Date.valueOf(date);
	}

	private static String trim(String value) {
		return value == null ? null : value.trim();
	}
}
