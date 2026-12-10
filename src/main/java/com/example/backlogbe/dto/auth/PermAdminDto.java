package com.example.backlogbe.dto.auth;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

// =========================================================
// DTO quản lý quyền (Setting › Admin › Phân quyền › Quản lý quyền)
// Chỉ AppCode = 'PCW'.
// =========================================================
public final class PermAdminDto {

	private PermAdminDto() {
	}

	// Một dòng F2_ProductionControl_RolePerm; actions = ["V","E"] hoặc ["*"]
	public record RolePermRow(
			String roleCode,
			String feature,
			List<String> actions,
			boolean locked
	) {
	}

	// Lưu (thêm / sửa) quyền của 1 role trên 1 feature. actions rỗng = xóa dòng.
	public record RolePermSaveRequest(
			String roleCode,
			String feature,
			List<String> actions
	) {
	}

	// Một dòng F2_ProductionControl_Assign
	public record AssignRow(
			String roleCode,
			String empCode,
			String fac,
			String dept,
			String section,
			String line,
			String grp,
			Integer maxBand,
			LocalDate validTo,
			String note
	) {
	}

	public record Overview(
			List<RolePermRow> rolePerms,
			List<AssignRow> assigns,
			List<String> roles,
			List<String> actions
	) {
	}

	// Quyền hiệu lực của 1 NV (đọc thẳng view, không qua cache)
	public record EmpAccess(
			String empCode,
			List<String> roles,
			Map<String, List<String>> perms
	) {
	}
}
