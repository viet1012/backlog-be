# Đăng nhập & phân quyền – backlog-be

Tài liệu cho dev BE / FE và người cấp quyền (IT). Mô tả cách backlog-be xác thực người dùng, kiểm quyền,
và các bảng / view DB liên quan.

> Không dùng Spring Security. Toàn bộ là 1 filter + 1 interceptor + các bảng `F2_ProductionControl_*`.
> Chỗ ghi **(cần xác nhận)** là phần nằm ngoài repo (định nghĩa view trên DB) – mô tả theo giả định, cần đối chiếu DB thật.

## Mục lục

1. [Tổng quan](#1-tổng-quan)
2. [Các bảng / view DB](#2-các-bảng--view-db)
3. [Flow đăng nhập](#3-flow-đăng-nhập)
4. [Flow mỗi request API](#4-flow-mỗi-request-api)
5. [Session: token, hết hạn, gia hạn](#5-session-token-hết-hạn-gia-hạn)
6. [Phân quyền: role, feature, action](#6-phân-quyền-role-feature-action)
7. [API auth](#7-api-auth)
8. [Bảng quyền theo API](#8-bảng-quyền-theo-api)
9. [Cấu hình](#9-cấu-hình)
10. [Cấp / đổi quyền (cho IT)](#10-cấp--đổi-quyền-cho-it)
11. [Thêm quyền cho API mới (cho dev)](#11-thêm-quyền-cho-api-mới-cho-dev)
12. [Xử lý sự cố](#12-xử-lý-sự-cố)
13. [Code liên quan](#13-code-liên-quan)

---

## 1. Tổng quan

| Thành phần | Nguồn |
|---|---|
| Tài khoản + mật khẩu | `HSE_Patrol_Account` (dùng chung với S-Patrol) |
| Tên, tổ chức, còn làm hay đã nghỉ | `vw_F2_ProductionControl_Employee` |
| Phiên đăng nhập (token) | `F2_ProductionControl_Session` |
| Role, quyền | `F2_ProductionControl_RolePerm` + `F2_ProductionControl_Assign` → `vw_F2_ProductionControl_EmpPerm` |

```mermaid
flowchart LR
    FE[FE] -- "POST /login" --> BE[backlog-be]
    BE -- "kiểm mật khẩu" --> ACC[(HSE_Patrol_Account)]
    BE -- "tên + tổ chức" --> EMP[(vw_F2_ProductionControl_Employee)]
    BE -- "roles / perms" --> PERM[(vw_F2_ProductionControl_EmpPerm)]
    BE -- "tạo session" --> SES[(F2_ProductionControl_Session)]
    BE -- "token" --> FE
    FE -- "API + Authorization: Bearer token" --> BE
```

Hai chế độ (`auth.enforce`):

| | `auth.enforce=false` (hiện tại – chuyển tiếp) | `auth.enforce=true` (đích) |
|---|---|---|
| Thiếu / sai token | Cho qua; tạm lấy mã NV từ header `X-Employee-Id` (chưa xác thực) | 401 |
| Thiếu quyền | Cho qua, log WARN `Auth would-deny` | 403 |
| Lỗi đọc session (DB) | Cho qua | 503 |

---

## 2. Các bảng / view DB

```mermaid
erDiagram
    HSE_Patrol_Account ||--o{ F2_ProductionControl_Session : "Account = EmpCode"
    vw_F2_ProductionControl_Employee ||--o{ vw_F2_ProductionControl_EmpPerm : "EmpCode"
    F2_ProductionControl_App ||--o{ F2_ProductionControl_RolePerm : "AppCode"
    F2_ProductionControl_App ||--o{ F2_ProductionControl_Assign : "AppCode"
    F2_ProductionControl_RolePerm }o--o{ F2_ProductionControl_Assign : "AppCode + RoleCode"
    F2_ProductionControl_Assign }o--o{ vw_F2_ProductionControl_Employee : "khớp EmpCode / tổ chức / band"
```

### 2.1. `HSE_Patrol_Account` – tài khoản (bảng của S-Patrol)

| Cột | Dùng cho |
|---|---|
| `Account` | Mã NV. So khớp `UPPER(LTRIM(RTRIM(Account)))` |
| `Pass` | Mật khẩu **chưa hash** (chung S-Patrol). So bằng `MessageDigest.isEqual` |
| `NewDT`, `UpdDT` | Ghi khi register |
| `Last_Login` | Cập nhật mỗi lần login đúng |

Đổi mật khẩu / hash mật khẩu phải phối hợp với S-Patrol (dùng chung bảng).

### 2.2. `vw_F2_ProductionControl_Employee` – nhân viên

Nguồn: `DATASPC` + `F2_ProductionControl_ExtEmployee` (NV ngoài) **(cần xác nhận định nghĩa view)**.

| Cột | Dùng cho |
|---|---|
| `EmpCode` | Khóa tra cứu (so `CAST(? AS VARCHAR(50))`) |
| `Name`, `Fac`, `Dept`, `Section`, `Line`, `Grp` | Trả trong login response và `/me` (`Grp` → field `group`) |
| `IsActive` | Register chỉ cho NV có `IsActive = 1` |

Không có NV trong view: **vẫn login được**, các field tên / tổ chức = `null`.

### 2.3. `F2_ProductionControl_Session` – phiên đăng nhập

| Cột | Ý nghĩa |
|---|---|
| `TokenHash` CHAR(64) PK | SHA-256 hex của token. **Không lưu token gốc** |
| `EmpCode` | Mã NV |
| `CreatedAt` | Lúc login (giờ VN) |
| `LastSeenAt` | Lần dùng cuối được ghi (giờ VN) |
| `ExpiresAt` | Hết hạn (giờ VN) |
| `RevokedAt` | Lúc logout (giờ VN); `NULL` = còn hiệu lực |

Session hợp lệ: `RevokedAt IS NULL AND ExpiresAt > DATEADD(HOUR, 7, SYSUTCDATETIME())`.
Thời gian lưu **giờ Việt Nam (UTC+7)** = `DATEADD(HOUR, 7, SYSUTCDATETIME())` (VN không có giờ mùa hè),
tính trong SQL để không lệch giờ giữa máy BE (Docker) và SQL Server. dev_manager_be (IT PRO Dashboard) dùng chung bảng,
cùng quy ước – đổi quy ước thì phải đổi cả 2 app. Dữ liệu cũ (UTC) chuyển bằng `sql/session_time_to_vn.sql` của dev_manager_be.

Chưa có job dọn session cũ – dòng hết hạn / đã revoke vẫn nằm lại. Có thể xóa định kỳ:
```sql
DELETE FROM dbo.F2_ProductionControl_Session
WHERE ExpiresAt < DATEADD(DAY, -30, DATEADD(HOUR, 7, SYSUTCDATETIME()))
   OR RevokedAt < DATEADD(DAY, -30, DATEADD(HOUR, 7, SYSUTCDATETIME()));
```

### 2.4. `F2_ProductionControl_App`

Danh sách app dùng chung hệ thống quyền: `PCW` (backlog-be – app này), `SPATROL` (patrol_be).
backlog-be chỉ đọc quyền `AppCode = 'PCW'`.

### 2.5. `F2_ProductionControl_RolePerm` – role được làm gì

| Cột | Ý nghĩa |
|---|---|
| `AppCode` | `PCW` |
| `RoleCode` | vd `ADMIN`, `PC`, `PRO`, `USER`, `COST_VIEW` |
| `Feature` | Màn hình / nhóm chức năng (xem [mục 6](#6-phân-quyền-role-feature-action)); `*` = mọi feature |
| `Actions` | Danh sách action cách nhau dấu phẩy, vd `V,E,X`; `*` = mọi action |

### 2.6. `F2_ProductionControl_Assign` – ai có role nào

| Cột | Ý nghĩa |
|---|---|
| `AppCode`, `RoleCode` | Role được gán |
| `EmpCode` | Gán cho 1 NV cụ thể; `NULL` = theo tổ chức |
| `Fac`, `Dept`, `Section`, `Line`, `Grp` | Điều kiện tổ chức; `NULL` = không lọc cột đó |
| `MaxBand` | Chỉ NV có band ≤ giá trị này (vd `3` = Band1–3) |
| `ValidTo` | Hết hạn gán quyền; `NULL` = vô thời hạn |
| `Note` | Ghi chú |

Cách view so khớp các cột này (NULL = mọi giá trị, so bằng hay so chứa, band lấy từ đâu) **(cần xác nhận định nghĩa view)**.

### 2.7. `vw_F2_ProductionControl_EmpPerm` – quyền hiệu lực của từng NV

Ghép Assign (khớp NV) × RolePerm (tách `Actions` thành từng dòng). Cột BE đọc:

| Cột | Ý nghĩa |
|---|---|
| `EmpCode`, `AppCode` | Lọc theo NV + `PCW` |
| `RoleCode` | → `roles` trong login / `/me` |
| `Feature`, `ActionCode` | → `perms`; `*` = mọi giá trị |

```sql
-- Quyền hiện tại của 1 NV
SELECT RoleCode, Feature, ActionCode
FROM dbo.vw_F2_ProductionControl_EmpPerm
WHERE AppCode = 'PCW' AND EmpCode = '<MSNV>';
```

Dữ liệu ban đầu: [`sql/f2_pc_permission_seed.sql`](../../sql/f2_pc_permission_seed.sql) (chạy theo hướng dẫn đầu file).

---

## 3. Flow đăng nhập

```mermaid
sequenceDiagram
    autonumber
    participant FE
    participant BE as backlog-be
    participant RL as LoginRateLimiter (RAM)
    participant DB as SQL Server

    FE->>BE: POST /api/production-control/auth/login {employeeId, password}
    BE->>BE: employeeId = trim + UPPER
    BE->>RL: isBlocked(employeeId + IP)?
    alt >= 5 lần sai trong 5 phút
        BE-->>FE: 429 {status, message}
    end
    BE->>DB: SELECT Account, Pass FROM HSE_Patrol_Account
    alt không có tài khoản / sai mật khẩu
        BE->>RL: recordFailure
        BE-->>FE: 400 "Invalid Employee ID or password."
    end
    BE->>RL: reset
    BE->>DB: SELECT Name, Fac, Dept, Section, Line, Grp FROM vw_F2_ProductionControl_Employee
    BE->>BE: xóa cache quyền của NV
    BE->>DB: SELECT RoleCode, Feature, ActionCode FROM vw_F2_ProductionControl_EmpPerm (PCW)
    BE->>BE: token = 32 byte SecureRandom (base64url)
    BE->>DB: INSERT F2_ProductionControl_Session (SHA-256(token), EmpCode, ExpiresAt = now + 30 ngày)
    BE->>DB: UPDATE HSE_Patrol_Account SET Last_Login
    BE-->>FE: 200 {employeeId, name, org…, roles, token, expiresAt}
```

- Rate limit theo (mã NV + IP `remoteAddr`), giữ trong RAM: restart BE / nhiều instance thì đếm riêng.
- Token chỉ trả 1 lần trong response; DB và log không chứa token gốc.

### Register (`POST /register`)

Mặc định **tắt** (`auth.register.enabled=false` → 403 "Đăng ký tạm khóa, liên hệ IT"). Khi bật:

1. Mã NV phải có trong `vw_F2_ProductionControl_Employee` với `IsActive = 1`.
2. Chưa có dòng trong `HSE_Patrol_Account`.
3. `INSERT HSE_Patrol_Account (Account, Pass, NewDT, UpdDT)` – mật khẩu lưu nguyên (chung S-Patrol).

Register **không** gán role – quyền đến từ `F2_ProductionControl_Assign`.

### Logout (`POST /logout`)

`UPDATE F2_ProductionControl_Session SET RevokedAt = now` theo hash của token, xóa cache session → 204
(kể cả token không hợp lệ). Không qua filter nên token hết hạn vẫn logout được.

---

## 4. Flow mỗi request API

```mermaid
flowchart TD
    A[Request /api/**] --> B{OPTIONS hoặc<br/>đường dẫn public?}
    B -- có --> Z[Controller]
    B -- không --> C[CorsFilter]
    C --> D[ProductionControlAuthFilter]
    D --> E{Có Bearer token?}
    E -- có --> F[SHA-256 → tra Session<br/>cache 60s]
    F --> G{Session hợp lệ?}
    G -- có --> H[CurrentUser = EmpCode<br/>tokenAuthenticated = true]
    G -- không --> P[problem = invalid-token]
    E -- không --> Q[problem = missing-token]
    P --> R{auth.enforce?}
    Q --> R
    R -- true --> S[401 / 503]
    R -- false --> T[CurrentUser = X-Employee-Id nếu có<br/>tokenAuthenticated = false]
    H --> I[RequirePermInterceptor]
    T --> I
    I --> J{@RequirePerm?}
    J -- không --> Z
    J -- có --> K{Có quyền Feature/Action?<br/>cache 60s}
    K -- có --> Z
    K -- không --> L{auth.enforce?}
    L -- true --> M[403]
    L -- false --> N[log WARN would-deny] --> Z
```

Thứ tự: `CorsFilter` (HIGHEST_PRECEDENCE) → `ProductionControlAuthFilter` (HIGHEST_PRECEDENCE + 10) → `RequirePermInterceptor` → controller.
CORS chạy trước nên response 401 / 403 vẫn có header CORS (FE đọc được status).

**Đường dẫn public** (không kiểm token, không kiểm quyền): `/api/production-control/auth/login`, `/register`, `/logout`,
`/api/health`, mọi request `OPTIONS`, mọi đường dẫn ngoài `/api/`.

**Controller lấy mã NV**: `CurrentUser.empCodeOrNull(request)` – không đọc mã NV từ body / header nữa
(riêng PATCH Fac Confirm: khi `enforce=false` và không có phiên thì tạm lấy `employeeId` trong body).

---

## 5. Session: token, hết hạn, gia hạn

| Hạng mục | Giá trị |
|---|---|
| Token | 32 byte `SecureRandom`, base64url không padding (~43 ký tự) |
| Lưu DB | SHA-256 hex (`TokenHash`) |
| Hết hạn | Cố định `CreatedAt + 30 ngày` (`IDLE_HOURS = MAX_DAYS * 24` → không hết hạn do không dùng) |
| Ghi `LastSeenAt` | Chỉ khi lần ghi trước cách > 5 phút (giảm UPDATE) |
| Cache session | 60 giây / instance BE |
| Tối đa | 30 ngày kể từ login → phải login lại |

Hệ quả:
- Không dùng bao lâu cũng không hết hạn, trừ khi đã quá 30 ngày kể từ login hoặc đã logout.
- Token bị revoke từ nơi khác (instance khác, sửa DB tay) còn dùng được tối đa 60s.
- FE không cần refresh token; chỉ xử lý 401.

---

## 6. Phân quyền: role, feature, action

**Role** là nhóm người; **quyền** = cặp (Feature, Action). BE kiểm **quyền**, không kiểm role.

### Feature (`auth/Perm.java`)

| Feature | Màn hình |
|---|---|
| `BACKLOG` | Backlog, Remain PO, Sale follow |
| `FAC_CONFIRM` | Fac Confirm |
| `ODBF` | ODBF |
| `SHIPMENT` | Shipment, Packing list |
| `COST_MONITORING` | Cost Monitoring |
| `MACHINE_LOCATOR` | Machine Locator |
| `ASSISTANT_LOG` | Nhật ký trợ lý AI (admin) |
| `GENERAL` | SPH, Asakai, PC training, Sales status, Management, Machine Monitor |
| `PDF2CAD` | Setting › PDF → CAD |

### Action

| Mã | Nghĩa |
|---|---|
| `V` | Xem |
| `C` | Tạo |
| `E` | Sửa |
| `D` | Xóa |
| `X` | Import / export |

### Quy tắc khớp

- Không phân biệt hoa thường, bỏ khoảng trắng đầu / cuối.
- `Feature = '*'` khớp mọi feature; `ActionCode = '*'` khớp mọi action.
- NV có nhiều role → hợp tất cả quyền của các role.
- Cache quyền 60s / instance: đổi quyền trong DB có hiệu lực sau ≤ 60s (hoặc ngay khi NV login lại).

### Role trong seed hiện tại (PCW)

| Role | Gán cho | Quyền |
|---|---|---|
| `ADMIN` | Dept `K Common`, Section `PE IT` | `*` / `*` |
| `PC` | PC Fac_2 (K Common/PC, Guide PC, KM PC, KP PC) | BACKLOG `V,X`; FAC_CONFIRM `V,E,X`; ODBF `V`; SHIPMENT `V,X` |
| `PRO` | KP Pro, KM Pro, Guide Pro, PRO PE | FAC_CONFIRM `V,E,X`; ODBF `V`; SHIPMENT `V,X` |
| `USER` | Mọi người | MACHINE_LOCATOR `V`; GENERAL `V` |
| `COST_VIEW` | Band ≤ 3 | COST_MONITORING `V` |

Giá trị chính xác xem trong [`sql/f2_pc_permission_seed.sql`](../../sql/f2_pc_permission_seed.sql) – seed là nguồn đúng.

---

## 7. API auth

Base: `/api/production-control/auth`. Lỗi xác thực / phân quyền: `{ "status": <code>, "message": "..." }`.

| Method | Path | Cần token | Kết quả |
|---|---|---|---|
| POST | `/login` | – | 200 thông tin NV + `roles` + `token` + `expiresAt`; 400 sai thông tin; 429 sai quá nhiều |
| GET | `/me` | Có (kể cả `enforce=false`) | 200 `{employeeId, name, fac, dept, section, line, group, roles, perms}`; 401 |
| POST | `/logout` | Gửi kèm | 204 |
| POST | `/register` | – | 403 khi tắt; 200 khi bật |

Login response:
```json
{
  "accountId": null, "employeeId": "12345", "name": "...",
  "fac": "...", "dept": "...", "section": "...", "line": "...", "group": "...",
  "status": "ACTIVE", "roles": ["PC"],
  "token": "…", "expiresAt": "2026-11-27T12:00:00Z"
}
```

`/me` – `perms` giữ nguyên `*` như DB:
```json
{ "employeeId": "12345", "name": "...", "roles": ["PC", "USER"],
  "perms": { "BACKLOG": ["V", "X"], "GENERAL": ["V"] } }
```

---

## 8. Bảng quyền theo API

`@RequirePerm` ở class = mặc định cho mọi endpoint của controller; ở method = ghi đè.
API không có `@RequirePerm` chỉ cần đăng nhập.

| Base path | Mặc định | Endpoint cần quyền khác |
|---|---|---|
| `/api/backlogs` | BACKLOG `V` | export Excel: `X` |
| `/api/fac-confirm` (`FacConfirmController`) | FAC_CONFIRM `V` | lưu process time: `E`; export Excel: `X` |
| `/api/fac-confirm` (`FacConfirmDebugController`) | chỉ cần đăng nhập | – |
| `/api/odbf` | ODBF `V` | – |
| `/api/shipment-fulfillment` | SHIPMENT `V` | – |
| `/api/cost-monitoring` | COST_MONITORING `V` | export transactions, import OT (upload / share): `X` |
| `/api/machine-locator` | MACHINE_LOCATOR `V` | lưu / đổi tên / confirm / revert / bulk: `E`; xóa: `D`; import layout: `X` |
| `/api/machine-monitor` | GENERAL `V` | – |
| `/api/admin/assistant-logs` | ASSISTANT_LOG `V` | export: `X` |
| `/api/pdf2cad` | PDF2CAD `V` | bot, tạo job, dạy bot: `C`; dừng job: `D`; tải DXF / zip: `X` |
| `/api/assistant` (chat, eval) | chỉ cần đăng nhập | – |
| `/api/production-control/auth` | xem [mục 7](#7-api-auth) | – |

---

## 9. Cấu hình

`src/main/resources/application.properties`:

| Key | Mặc định | Ý nghĩa |
|---|---|---|
| `auth.enforce` | `false` | `false`: không chặn, log `would-deny`; `true`: 401 / 403 |
| `auth.register.enabled` | `false` | `false`: `/register` trả 403 |
| `app.cors.allowed-origins` | trống | Origin FE, cách nhau dấu phẩy, nhận pattern (`http://192.168.0.*:5173`). Trống = chặn cross-origin |

Hằng số trong code (đổi phải sửa Java): hết hạn cố định 30 ngày / ghi DB mỗi 5 phút
(`ProductionControlSessionService`), cache 60s (session, quyền), rate limit 5 lần / 5 phút (`LoginRateLimiter`).

### Trước khi bật `auth.enforce=true`

1. FE gửi `Authorization: Bearer <token>` cho **mọi** request `/api/**` (kể cả tải file, upload).
2. Chạy một thời gian với `false`, xem log:
   ```
   Auth would-deny: reason=... path=... empCode=... feature=... action=...
   ```
   - `reason=missing-token` / `invalid-token`: FE chưa gửi token / token cũ.
   - `reason=no-permission`: thiếu RolePerm / Assign → bổ sung ([mục 10](#10-cấp--đổi-quyền-cho-it)).
3. Hết `would-deny` cần xử lý → đặt `auth.enforce=true`, restart BE.
   Từ đó `X-Employee-Id` và `employeeId` trong body bị bỏ qua.

---

## 10. Cấp / đổi quyền (cho IT)

Không cần restart BE. Hiệu lực sau ≤ 60s (hoặc khi NV login lại).

**Cách khuyến nghị: màn hình** Setting › Admin › Phân quyền › **Quản lý quyền** (FE `/settings/admin?tab=auth&section=manage`),
không cần SQL. API `/api/production-control/admin/permissions` (feature `PERMISSION`: V xem, E sửa; ADMIN có sẵn qua `*`):

| Method | Path | Việc |
|---|---|---|
| GET | `/admin/permissions` | `{ rolePerms[], assigns[], roles[], actions[] }` (chỉ PCW) |
| PUT | `/admin/permissions/role-perm` | `{ roleCode, feature, actions[] }` – lưu Actions; `actions: []` = xóa dòng |
| POST | `/admin/permissions/assign` | Thêm 1 dòng Assign (`roleCode, empCode, fac, dept, section, line, grp, maxBand, validTo, note`) |
| POST | `/admin/permissions/assign/delete` | Xóa dòng Assign (gửi lại nguyên dòng; khớp mọi cột trừ Note) |
| GET | `/admin/permissions/employees/{empCode}` | Quyền hiệu lực của 1 NV (đọc thẳng view, không cache) |

Quy tắc: luôn yêu cầu phiên Bearer + quyền kể cả khi `auth.enforce=false`; không tạo / sửa / xóa dòng `*`;
không xóa dòng Assign ADMIN còn hiệu lực cuối cùng; gán không điều kiện chỉ cho role `USER`;
ghi log INFO `PermAdmin: by=<MSNV> ...`; ghi xong xóa cache quyền của instance đó (instance khác ≤ 60s).

SQL tay (khi không vào được màn hình):

```sql
-- Gán role cho 1 NV
INSERT INTO dbo.F2_ProductionControl_Assign
    (AppCode, RoleCode, EmpCode, Fac, Dept, Section, Line, Grp, MaxBand, ValidTo, Note)
VALUES ('PCW', 'PC', '<MSNV>', NULL, NULL, NULL, NULL, NULL, NULL, NULL, N'Lý do / người duyệt');

-- Gán role theo tổ chức (vd cả Section)
INSERT INTO dbo.F2_ProductionControl_Assign
    (AppCode, RoleCode, EmpCode, Fac, Dept, Section, Line, Grp, MaxBand, ValidTo, Note)
VALUES ('PCW', 'PRO', NULL, NULL, NULL, N'<Section>', NULL, NULL, NULL, NULL, N'...');

-- Gán tạm, tự hết hạn
INSERT INTO dbo.F2_ProductionControl_Assign
    (AppCode, RoleCode, EmpCode, Fac, Dept, Section, Line, Grp, MaxBand, ValidTo, Note)
VALUES ('PCW', 'ADMIN', '<MSNV>', NULL, NULL, NULL, NULL, NULL, NULL, '2026-12-31', N'Tạm thời');

-- Thêm quyền cho role
INSERT INTO dbo.F2_ProductionControl_RolePerm (AppCode, RoleCode, Feature, Actions)
VALUES ('PCW', 'PC', 'MACHINE_LOCATOR', 'V');

-- Kiểm tra kết quả
SELECT RoleCode, Feature, ActionCode
FROM dbo.vw_F2_ProductionControl_EmpPerm
WHERE AppCode = 'PCW' AND EmpCode = '<MSNV>';

-- Đá 1 NV ra (thu hồi mọi phiên)
UPDATE dbo.F2_ProductionControl_Session
SET RevokedAt = DATEADD(HOUR, 7, SYSUTCDATETIME())
WHERE EmpCode = '<MSNV>' AND RevokedAt IS NULL;
```

Lưu ý: chạy lại `sql/f2_pc_permission_seed.sql` sẽ **xóa** toàn bộ RolePerm / Assign của PCW và SPATROL rồi nạp lại –
quyền thêm tay ngoài seed (kể cả thêm qua màn Quản lý quyền) sẽ mất. Đừng chạy lại seed trên DB đang dùng;
nếu buộc phải chạy, xuất lại RolePerm / Assign trước.

---

## 11. Thêm quyền cho API mới (cho dev)

1. Feature mới → thêm hằng số vào `auth/Perm.java` (giá trị trùng DB).
2. Gắn `@RequirePerm(feature = Perm.X, action = Perm.VIEW)` ở class controller; method cần quyền khác thì gắn ở method.
3. Cần mã NV (ghi lịch sử, chủ dữ liệu) → `CurrentUser.empCodeOrNull(request)`. Không đọc mã NV từ body / header.
4. Thêm dòng RolePerm vào `sql/f2_pc_permission_seed.sql` (ADMIN đã có `*`).
5. Cập nhật [mục 8](#8-bảng-quyền-theo-api) và báo FE feature / action mới (FE ẩn / hiện menu theo `perms`).
6. Không thêm `@CrossOrigin` – CORS cấu hình chung ở `CorsConfig`.

---

## 12. Xử lý sự cố

| Hiện tượng | Nguyên nhân thường gặp | Xử lý |
|---|---|---|
| Login 400 dù đúng mật khẩu | Mã NV có khoảng trắng / khác hoa thường trong `HSE_Patrol_Account` (đã trim + UPPER) hoặc sai mật khẩu S-Patrol | Kiểm tra dòng `HSE_Patrol_Account` |
| Login 429 | Sai ≥ 5 lần / 5 phút (mã NV + IP) | Chờ 5 phút hoặc restart BE |
| Login được nhưng `name` / tổ chức = null | NV không có trong `vw_F2_ProductionControl_Employee` | Kiểm tra DATASPC / ExtEmployee |
| `roles` rỗng | Không khớp dòng Assign nào | Kiểm tra Assign + view EmpPerm |
| 401 liên tục | FE không gửi `Authorization`, token hết hạn (quá 30 ngày kể từ login), đã logout | Login lại; kiểm tra Network |
| 403 | Thiếu (Feature, Action) | [Mục 10](#10-cấp--đổi-quyền-cho-it) |
| Đổi quyền chưa thấy hiệu lực | Cache 60s | Chờ 1 phút hoặc login lại |
| Lỗi CORS trên FE | Origin FE không có trong `app.cors.allowed-origins` | Thêm origin, restart BE |
| 503 "Không kiểm tra được phiên đăng nhập" | Lỗi đọc DB khi tra session | Kiểm tra kết nối SQL Server |

---

## 13. Code liên quan

| File | Vai trò |
|---|---|
| `controller/ProductionControlAuthController` | `/login`, `/logout`, `/me`, `/register` |
| `service/auth/ProductionControlAuthService` | Logic login / register / me |
| `repository/auth/ProductionControlAuthRepository` | `HSE_Patrol_Account`, `vw_F2_ProductionControl_Employee` |
| `repository/auth/ProductionControlSessionRepository` | `F2_ProductionControl_Session` |
| `repository/auth/ProductionControlPermRepository` | `vw_F2_ProductionControl_EmpPerm` |
| `auth/ProductionControlSessionService` | Tạo / tra / gia hạn / thu hồi session, cache |
| `auth/ProductionControlPermissionService` | Đọc + cache quyền, so khớp `*` |
| `auth/ProductionControlAuthFilter` | Đọc Bearer token → `CurrentUser` |
| `auth/RequirePermInterceptor` + `auth/RequirePerm` | Kiểm quyền theo annotation |
| `auth/CurrentUser` | Người dùng hiện tại (request attribute) |
| `auth/Perm` | Hằng số Feature / Action, `APP_CODE = "PCW"` |
| `auth/AuthPaths` | Đường dẫn public, đọc Bearer |
| `auth/LoginRateLimiter` | Giới hạn login sai |
| `auth/AuthProperties` | `auth.enforce`, `auth.register.enabled` |
| `auth/AuthErrorWriter` | Ghi body lỗi `{status, message}` từ filter / interceptor |
| `config/CorsConfig` | CORS chung |
| `config/AuthWebConfig` | Đăng ký interceptor |
| `exception/ProductionControlAuthExceptionHandler` | Body lỗi của `/api/production-control/auth` |
| `sql/f2_pc_permission_seed.sql` | Seed App / RolePerm / Assign + truy vấn đối chiếu |
