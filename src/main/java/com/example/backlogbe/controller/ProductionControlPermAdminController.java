package com.example.backlogbe.controller;

import com.example.backlogbe.auth.CurrentUser;
import com.example.backlogbe.auth.Perm;
import com.example.backlogbe.auth.ProductionControlPermissionService;
import com.example.backlogbe.auth.RequirePerm;
import com.example.backlogbe.dto.auth.PermAdminDto.AssignRow;
import com.example.backlogbe.dto.auth.PermAdminDto.EmpAccess;
import com.example.backlogbe.dto.auth.PermAdminDto.Overview;
import com.example.backlogbe.dto.auth.PermAdminDto.RolePermSaveRequest;
import com.example.backlogbe.service.auth.ProductionControlPermAdminService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/*
 * QUẢN LÝ QUYỀN app PCW (FE: Setting › Admin › Phân quyền › Quản lý quyền)
 *
 *   GET  /api/production-control/admin/permissions                 -> { rolePerms, assigns, roles, actions }
 *   PUT  /api/production-control/admin/permissions/role-perm        -> lưu Actions của (role, feature); actions [] = xóa
 *   POST /api/production-control/admin/permissions/assign           -> thêm 1 dòng gán role
 *   POST /api/production-control/admin/permissions/assign/delete    -> xóa dòng gán (gửi lại nguyên dòng)
 *   GET  /api/production-control/admin/permissions/employees/{emp}  -> quyền hiệu lực của 1 NV (đọc thẳng view)
 *
 * Quyền: feature PERMISSION (V xem, E sửa). ADMIN có sẵn qua ('*','*').
 * Khác các API khác: LUÔN chặn kể cả khi auth.enforce=false (đây là API ghi bảng phân quyền) –
 * phải có phiên Bearer hợp lệ và đủ quyền, không chấp nhận X-Employee-Id.
 * Lỗi: { status, message } (ProductionControlAuthExceptionHandler); dữ liệu sai -> 400 { message }.
 */
@RestController
@RequestMapping("/api/production-control/admin/permissions")
@RequiredArgsConstructor
@RequirePerm(feature = Perm.PERMISSION, action = Perm.VIEW)
public class ProductionControlPermAdminController {

	private final ProductionControlPermAdminService service;
	private final ProductionControlPermissionService permissionService;

	@GetMapping
	public ResponseEntity<Overview> overview(HttpServletRequest request) {
		require(request, Perm.VIEW);
		return ResponseEntity.ok(service.overview());
	}

	@GetMapping("/employees/{empCode}")
	public ResponseEntity<EmpAccess> employee(@PathVariable String empCode, HttpServletRequest request) {
		require(request, Perm.VIEW);
		return ResponseEntity.ok(service.empAccess(empCode));
	}

	@PutMapping("/role-perm")
	@RequirePerm(feature = Perm.PERMISSION, action = Perm.EDIT)
	public ResponseEntity<Void> saveRolePerm(@RequestBody RolePermSaveRequest body, HttpServletRequest request) {
		String by = require(request, Perm.EDIT);
		service.saveRolePerm(body, by);
		return ResponseEntity.noContent().build();
	}

	@PostMapping("/assign")
	@RequirePerm(feature = Perm.PERMISSION, action = Perm.EDIT)
	public ResponseEntity<Void> addAssign(@RequestBody AssignRow body, HttpServletRequest request) {
		String by = require(request, Perm.EDIT);
		service.addAssign(body, by);
		return ResponseEntity.status(HttpStatus.CREATED).build();
	}

	@PostMapping("/assign/delete")
	@RequirePerm(feature = Perm.PERMISSION, action = Perm.EDIT)
	public ResponseEntity<Void> deleteAssign(@RequestBody AssignRow body, HttpServletRequest request) {
		String by = require(request, Perm.EDIT);
		service.deleteAssign(body, by);
		return ResponseEntity.noContent().build();
	}

	// Kiểm quyền bắt buộc (không phụ thuộc auth.enforce). Trả mã NV người thao tác.
	private String require(HttpServletRequest request, String action) {

		CurrentUser user = CurrentUser.of(request)
				.filter(CurrentUser::tokenAuthenticated)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login is required."));

		if (!permissionService.has(user.empCode(), Perm.PERMISSION, action)) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN,
					"Bạn không có quyền " + Perm.PERMISSION + "/" + action + ". Liên hệ IT nếu cần cấp quyền.");
		}

		return user.empCode();
	}
}
