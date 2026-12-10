package com.example.backlogbe.service.auth;

import com.example.backlogbe.auth.Perm;
import com.example.backlogbe.auth.ProductionControlPermissionService;
import com.example.backlogbe.dto.auth.PermAdminDto.AssignRow;
import com.example.backlogbe.dto.auth.PermAdminDto.EmpAccess;
import com.example.backlogbe.dto.auth.PermAdminDto.Overview;
import com.example.backlogbe.dto.auth.PermAdminDto.RolePermRow;
import com.example.backlogbe.dto.auth.PermAdminDto.RolePermSaveRequest;
import com.example.backlogbe.repository.auth.ProductionControlPermAdminRepository;
import com.example.backlogbe.repository.auth.ProductionControlPermAdminRepository.RolePermDbRow;
import com.example.backlogbe.repository.auth.ProductionControlPermRepository;
import com.example.backlogbe.repository.auth.ProductionControlPermRepository.PermRow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

// =========================================================
// QUẢN LÝ QUYỀN app PCW (RolePerm + Assign) từ màn Setting › Admin › Phân quyền.
//
// Quy tắc an toàn:
// - Chỉ đụng AppCode = 'PCW' (không bao giờ ghi SPATROL).
// - Không sửa / xóa dòng RolePerm Feature = '*' (toàn quyền, vd ADMIN '*','*'); không tạo Feature '*' qua API.
// - Không xóa dòng Assign ADMIN còn hiệu lực cuối cùng (tránh tự khóa).
// - Gán role cho "mọi người" (không điều kiện) chỉ cho phép với role USER.
// - Mỗi thao tác ghi log INFO "PermAdmin" (ai, làm gì, giá trị).
// - Ghi xong xóa cache quyền của instance này; instance khác hiệu lực sau ≤ 60s.
// =========================================================
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductionControlPermAdminService {

	private static final String APP = Perm.APP_CODE;
	private static final String ANY = "*";
	private static final String ADMIN_ROLE = "ADMIN";
	private static final String USER_ROLE = "USER";

	/** Thứ tự chuẩn khi lưu Actions */
	private static final List<String> ACTION_ORDER = List.of(
			Perm.VIEW, Perm.CREATE, Perm.EDIT, Perm.DELETE, Perm.EXPORT_IMPORT
	);

	private static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,50}");
	private static final Pattern EMP_CODE = Pattern.compile("[A-Za-z0-9_-]{1,20}");
	private static final int MAX_TEXT = 100;
	private static final int MAX_NOTE = 500;

	private final ProductionControlPermAdminRepository repository;
	private final ProductionControlPermRepository permRepository;
	private final ProductionControlPermissionService permissionService;

	// =========================================================
	// ĐỌC
	// =========================================================

	public Overview overview() {

		List<RolePermRow> rolePerms = repository.findRolePerms(APP).stream()
				.map(row -> new RolePermRow(
						row.roleCode(),
						row.feature(),
						splitActions(row.actions()),
						isLocked(row)
				))
				.toList();

		List<AssignRow> assigns = repository.findAssigns(APP);

		Set<String> roles = new TreeSet<>();
		rolePerms.forEach(r -> addRole(roles, r.roleCode()));
		assigns.forEach(a -> addRole(roles, a.roleCode()));

		return new Overview(rolePerms, assigns, List.copyOf(roles), ACTION_ORDER);
	}

	public EmpAccess empAccess(String rawEmpCode) {

		String empCode = requireEmpCode(rawEmpCode);

		Set<String> roles = new LinkedHashSet<>();
		Map<String, Set<String>> perms = new LinkedHashMap<>();

		for (PermRow row : permRepository.findByEmp(empCode, APP)) {
			if (row.roleCode() != null && !row.roleCode().isBlank()) {
				roles.add(row.roleCode().trim());
			}
			if (row.feature() != null && !row.feature().isBlank()
					&& row.actionCode() != null && !row.actionCode().isBlank()) {
				perms.computeIfAbsent(row.feature().trim(), k -> new LinkedHashSet<>()).add(row.actionCode().trim());
			}
		}

		Map<String, List<String>> result = new LinkedHashMap<>();
		perms.forEach((feature, actions) -> result.put(feature, List.copyOf(actions)));

		return new EmpAccess(empCode, List.copyOf(roles), result);
	}

	// =========================================================
	// ROLE PERM
	// =========================================================

	@Transactional
	public void saveRolePerm(RolePermSaveRequest request, String by) {

		if (request == null) {
			throw new IllegalArgumentException("Thiếu dữ liệu.");
		}

		String role = requireCode(request.roleCode(), "RoleCode");
		String feature = requireCode(request.feature(), "Feature");
		String actions = joinActions(request.actions());

		String current = repository.findActions(APP, role, feature).orElse(null);

		if (actions.isEmpty()) {
			if (current == null) {
				return;
			}
			repository.deleteRolePerm(APP, role, feature);
			log.info("PermAdmin: by={} delete RolePerm role={} feature={} oldActions={}", by, role, feature, current);
		} else if (current == null) {
			repository.insertRolePerm(APP, role, feature, actions);
			log.info("PermAdmin: by={} add RolePerm role={} feature={} actions={}", by, role, feature, actions);
		} else {
			repository.updateActions(APP, role, feature, actions);
			log.info("PermAdmin: by={} update RolePerm role={} feature={} {} -> {}", by, role, feature, current, actions);
		}

		permissionService.evictAll();
	}

	// =========================================================
	// ASSIGN
	// =========================================================

	@Transactional
	public void addAssign(AssignRow raw, String by) {

		AssignRow row = normalizeAssign(raw);

		boolean noCondition = row.empCode() == null && row.fac() == null && row.dept() == null
				&& row.section() == null && row.line() == null && row.grp() == null && row.maxBand() == null;

		if (noCondition && !USER_ROLE.equals(row.roleCode())) {
			throw new IllegalArgumentException(
					"Phải có ít nhất 1 điều kiện (MSNV, tổ chức hoặc Band). Gán cho mọi người chỉ áp dụng cho role USER.");
		}

		if (repository.countSameAssign(APP, row) > 0) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Dòng gán quyền này đã tồn tại.");
		}

		repository.insertAssign(APP, row);
		log.info("PermAdmin: by={} add Assign {}", by, describe(row));

		permissionService.evictAll();
	}

	@Transactional
	public void deleteAssign(AssignRow raw, String by) {

		AssignRow row = normalizeAssign(raw);

		if (ADMIN_ROLE.equals(row.roleCode()) && repository.countActiveAssigns(APP, ADMIN_ROLE) <= 1) {
			throw new ResponseStatusException(HttpStatus.CONFLICT,
					"Không thể xóa dòng gán ADMIN còn hiệu lực cuối cùng.");
		}

		int deleted = repository.deleteAssign(APP, row);

		if (deleted == 0) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND,
					"Không tìm thấy dòng gán quyền (có thể đã bị người khác sửa). Tải lại danh sách.");
		}

		log.info("PermAdmin: by={} delete Assign ({} row) {}", by, deleted, describe(row));

		permissionService.evictAll();
	}

	// =========================================================
	// VALIDATE / NORMALIZE
	// =========================================================

	private String requireCode(String value, String field) {

		String code = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);

		// '*' = toàn quyền (vd ADMIN '*','*'): chỉ sửa trực tiếp trong DB / seed
		if (ANY.equals(code)) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Giá trị '*' (toàn quyền) chỉ sửa trực tiếp trong DB.");
		}

		if (!CODE.matcher(code).matches()) {
			throw new IllegalArgumentException(field + " chỉ gồm A-Z, 0-9, _ (tối đa 50 ký tự).");
		}

		return code;
	}

	private String requireEmpCode(String value) {

		String code = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);

		if (!EMP_CODE.matcher(code).matches()) {
			throw new IllegalArgumentException("MSNV không hợp lệ.");
		}

		return code;
	}

	private String joinActions(List<String> actions) {

		if (actions == null || actions.isEmpty()) {
			return "";
		}

		Set<String> picked = new LinkedHashSet<>();

		for (String action : actions) {
			String a = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
			if (a.isEmpty()) {
				continue;
			}
			if (!ACTION_ORDER.contains(a)) {
				throw new IllegalArgumentException("Action không hợp lệ: " + a + " (chỉ " + String.join(", ", ACTION_ORDER) + ").");
			}
			picked.add(a);
		}

		return String.join(",", ACTION_ORDER.stream().filter(picked::contains).toList());
	}

	private AssignRow normalizeAssign(AssignRow raw) {

		if (raw == null) {
			throw new IllegalArgumentException("Thiếu dữ liệu.");
		}

		String empCode = blankToNull(raw.empCode());

		if (empCode != null) {
			empCode = requireEmpCode(empCode);
		}

		Integer maxBand = raw.maxBand();

		if (maxBand != null && (maxBand < 1 || maxBand > 20)) {
			throw new IllegalArgumentException("MaxBand phải trong khoảng 1–20.");
		}

		String note = blankToNull(raw.note());

		if (note != null && note.length() > MAX_NOTE) {
			throw new IllegalArgumentException("Ghi chú tối đa " + MAX_NOTE + " ký tự.");
		}

		return new AssignRow(
				requireCode(raw.roleCode(), "RoleCode"),
				empCode,
				text(raw.fac(), "Fac"),
				text(raw.dept(), "Dept"),
				text(raw.section(), "Section"),
				text(raw.line(), "Line"),
				text(raw.grp(), "Group"),
				maxBand,
				raw.validTo(),
				note
		);
	}

	private static String text(String value, String field) {

		String v = blankToNull(value);

		if (v != null && v.length() > MAX_TEXT) {
			throw new IllegalArgumentException(field + " tối đa " + MAX_TEXT + " ký tự.");
		}

		return v;
	}

	private static String blankToNull(String value) {
		if (value == null) {
			return null;
		}
		String v = value.trim();
		return v.isEmpty() ? null : v;
	}

	private static boolean isLocked(RolePermDbRow row) {
		return row.feature() != null && ANY.equals(row.feature().trim());
	}

	private static List<String> splitActions(String actions) {
		if (actions == null || actions.isBlank()) {
			return List.of();
		}
		List<String> result = new ArrayList<>();
		Arrays.stream(actions.split(","))
				.map(a -> a.trim().toUpperCase(Locale.ROOT))
				.filter(a -> !a.isEmpty())
				.forEach(result::add);
		return List.copyOf(result);
	}

	private static void addRole(Set<String> roles, String role) {
		if (role != null && !role.isBlank()) {
			roles.add(role.trim().toUpperCase(Locale.ROOT));
		}
	}

	private static String describe(AssignRow row) {
		return "role=" + row.roleCode()
				+ " emp=" + row.empCode()
				+ " fac=" + row.fac()
				+ " dept=" + row.dept()
				+ " section=" + row.section()
				+ " line=" + row.line()
				+ " grp=" + row.grp()
				+ " maxBand=" + row.maxBand()
				+ " validTo=" + row.validTo();
	}
}
