/* =====================================================================================
   f2_pc_permission_pc_document.sql
   Thêm quyền tab TÀI LIỆU (PC Training) cho role PC của app PCW, không cần chạy lại cả seed.
   - ADMIN đã có ('*','*') nên tự thấy.
   - Các role khác (PRO, USER, COST_VIEW) không thấy.
   Chạy lại được (chỉ INSERT khi chưa có). Hiệu lực sau tối đa 60s (cache quyền của BE)
   hoặc ngay khi NV đăng nhập lại.
   ===================================================================================== */
SET NOCOUNT ON;

IF NOT EXISTS (SELECT 1 FROM dbo.F2_ProductionControl_RolePerm
               WHERE AppCode = 'PCW' AND RoleCode = 'PC' AND Feature = 'PC_DOCUMENT')
    INSERT INTO dbo.F2_ProductionControl_RolePerm (AppCode, RoleCode, Feature, Actions)
    VALUES ('PCW', 'PC', 'PC_DOCUMENT', 'V');

-- Kiểm tra
SELECT AppCode, RoleCode, Feature, Actions
FROM dbo.F2_ProductionControl_RolePerm
WHERE AppCode = 'PCW' AND (Feature IN ('PC_DOCUMENT', '*'))
ORDER BY RoleCode;
