# Cost Monitoring – backlog-be

Tài liệu cho dev BE / FE và người vận hành dữ liệu (IT). Mô tả số liệu trên màn hình Cost Monitoring lấy từ đâu,
tính thế nào, API trả gì và cần làm gì khi dữ liệu nguồn thay đổi.

> Viết theo code và script trong `sql/` ngày 2026-12-16. Định nghĩa trên DB thật có thể khác nếu script chưa được chạy lại.
> Chỗ ghi **(cần xác nhận)** nằm ngoài repo hoặc chưa kiểm chứng được từ code.
>
> Trợ lý AI của màn hình này có tài liệu riêng: [docs/assistant/README.md](../assistant/README.md#5-cost-monitoring).

## Mục lục

1. [Tổng quan](#1-tổng-quan)
2. [Thuật ngữ](#2-thuật-ngữ)
3. [Nguồn dữ liệu](#3-nguồn-dữ-liệu)
4. [Công thức](#4-công-thức)
5. [API](#5-api)
6. [Nạp Actual OT](#6-nạp-actual-ot)
7. [Quyền](#7-quyền)
8. [Cache và độ trễ số liệu](#8-cache-và-độ-trễ-số-liệu)
9. [Cấu hình](#9-cấu-hình)
10. [Cài đặt / cập nhật SQL](#10-cài-đặt--cập-nhật-sql)
11. [Việc cần làm khi dữ liệu nguồn đổi](#11-việc-cần-làm-khi-dữ-liệu-nguồn-đổi)
12. [Xử lý sự cố](#12-xử-lý-sự-cố)
13. [Giới hạn đã biết](#13-giới-hạn-đã-biết)
14. [Code liên quan](#14-code-liên-quan)

---

## 1. Tổng quan

Màn hình thay cho file Excel "KVH Cost Monitoring": theo dõi chi phí trong tháng so với target, đơn vị **K$**.

Có 9 **khung** = 3 bộ phận × 3 loại chi phí:

| | `OT` (tăng ca) | `T&SL` (dụng cụ, vật tư tiêu hao) | `RM` (nguyên liệu) |
|---|---|---|---|
| `PR` (Press) | ✓ | ✓ | ✓ |
| `MO` (Mold) | ✓ | ✓ | ✓ |
| `Guide` (P.Guide + M.Guide) | ✓ | ✓ | ✓ |

Người dùng xem lưới 9 chart theo ngày, bấm vào 1 khung để mở drawer chi tiết (KPI, chi theo ngày, từng dòng xuất kho).

```mermaid
flowchart LR
    TOOL[(CostTool)] --> FN[fn_CostActualDaily]
    RM[(CostRm)] --> FN
    XLSX[File Excel OT] -- "import" --> OT[(CostOtDaily)]
    OT --> FN
    FN --> SP[sp_CostMonitoringChart]
    TGT[(F2_PL_TGT)] --> SP
    WD[(F2_Working_Date)] --> SP
    SP --> CACHE[Cache snapshot]
    CACHE --> CHART["/chart"]
    CACHE --> DETAIL["/detail"]
    CACHE --> AI[Trợ lý AI]
    TOOL --> TX["/detail/transactions"]
    RM --> TX
```

`/chart`, `/detail` và trợ lý AI đọc chung một cache, nên 3 nơi luôn cùng số.

---

## 2. Thuật ngữ

| Trên màn hình | Trong code / API | Nghĩa |
|---|---|---|
| FC | `fcTgt`, `fc` | Target gốc của tháng |
| FC+Inven | `fluctTgt`, `fluct` (Fluctuating TGT) | **Target chính**: FC điều chỉnh theo doanh số và tồn kho |
| PL Simu | `plTgt` | Kế hoạch theo tuần Simulation (`Simu_W1`..`Simu_W5`) |
| BP | `bp` | Business plan |
| Ratio | `ratioPct` | Tỷ lệ Sale & Inven của bộ phận, dùng để tính FC+Inven |
| Actual | `actMtd` | Chi thực tế lũy kế từ ngày 1 |
| Estimate | `estMtd`, `estMonthEnd` | Actual nối tiếp theo kế hoạch tới cuối tháng |

**"Vượt"** luôn nghĩa là vượt **FC+Inven**, không phải FC hay PL.

---

## 3. Nguồn dữ liệu

### 3.1. Số nào lấy từ bảng nào

| Số trên màn hình | Bảng | Cột |
|---|---|---|
| FC, BP | `F2_PL_TGT` | `KUsd`, với `DataType` = `FC` / `BP` |
| PL Simu | `F2_PL_TGT` | `KUsd`, với `DataType` = `Simu_W1`..`Simu_W5` |
| Ratio | `F2_Working_Date` | `Adj_Ratio_PR` / `Adj_Ratio_MO` / `Adj_Ratio_GU` |
| FC+Inven | `F2_PL_TGT` + `F2_Working_Date` | FC × (1 + Ratio) |
| PL lũy kế | `F2_PL_TGT` + `F2_Working_Date` | PL chia theo ngày làm việc `WD_All` |
| Actual T&SL | `CostTool` + `CostCenterMaster` | `Amount` theo `UsedDate`; bộ phận tra từ `PLcostcentername` |
| Actual RM | `CostRm` + `CostCenterMaster` + `CostCodeMaster` | `Amount` theo `UsedDate`; bộ phận tra từ `PLcostcentername`, rồi `Code` |
| Actual OT | `CostOtDaily` | `AmtKUsd` theo `D`, `SubDiv` |
| Giờ OT theo ngày | `vw_HR_OT_Daily` | `ttl_ot` theo `ngay`, `div` (`Press` / `Mold` / `Guide`) |
| Estimate | Các bảng của Actual + PL (không có PL thì FC) | Tính ra, không có cột sẵn |
| Target theo ngày làm việc, ngày nghỉ | `F2_PL_TGT` + `F2_Working_Date` | FC, FC+Inven chia theo `WD_Office` |
| Bảng giao dịch (drawer, Excel) | `CostTool` (T&SL), `CostRm` (RM) | Xem bảng dưới |

Cột của bảng giao dịch:

| Field API | Cột nguồn |
|---|---|
| `date` | `UsedDate` (`yyyyMMdd`) |
| `code`, `name`, `category` | `Code`, `Text`, `Category` |
| `qty`, `qtyUnit` | `Qty`, `QtyUnit` |
| `unitPrice` | `CostTool.EnddingUnitPrice` (tên cột trên DB viết 2 chữ "d"), `CostRm.EndingUnitPrice` |
| `amount`, `amountK` | `Amount`, `Amount` / 1000 |
| `costCenter`, `costCenterName` | `PLcostcenter`, `PLcostcentername` |
| `machine` | `Machine` |
| `share` | Tỷ lệ phân bổ của dòng chi phí chung ([mục 4](#4-công-thức)), không có cột nguồn |

### 3.2. API nào đọc bảng nào

| API | Đọc từ |
|---|---|
| `/chart` | `sp_CostMonitoringChart` → `F2_PL_TGT`, `F2_Working_Date` và `fn_CostActualDaily` → `CostTool`, `CostRm`, `CostOtDaily`, 2 bảng master |
| `/detail` | Như `/chart`, thêm đọc trực tiếp `F2_Working_Date` (Ratio, ngày nghỉ) và `CostTool` / `CostRm` (giao dịch) |
| `/detail/transactions`, `/facets`, `/export` | T&SL: `CostTool` + `CostCenterMaster`. RM: `CostRm` + `CostCenterMaster` + `CostCodeMaster`. OT: không đọc bảng nào |
| `/months`, `/pl-weeks` | `F2_PL_TGT` |
| `/ot/status` | `CostOtDaily` |
| `/ot/hours` | `vw_HR_OT_Daily` |
| `/ot/import`, `/ot/import-from-share` | Đọc file Excel, **ghi** vào `CostOtDaily` (bảng duy nhất BE ghi) |

### 3.3. Danh sách bảng

| Bảng | Nội dung | Ai cập nhật |
|---|---|---|
| `[F2Database].dbo.F2_PL_TGT` | FC, BP, PL Simu theo tháng (`Month` dạng `2026.10`) | Ngoài repo (cần xác nhận) |
| `[F2Database].dbo.F2_Working_Date` | Lịch làm việc (`WD_All`, `WD_Office`), Ratio theo ngày (`Adj_Ratio_PR/_MO/_GU`) | Ngoài repo (cần xác nhận) |
| `[F2Database].dbo.vw_HR_OT_Daily` | Giờ OT theo ngày × bộ phận (view HR) | Ngoài repo (cần xác nhận) |
| `[KVH].dbo.CostTool` | Dòng xuất kho T&SL | Ngoài repo (cần xác nhận) |
| `[KVH].dbo.CostRm` | Dòng xuất kho RM | Ngoài repo (cần xác nhận) |
| `[KVH].dbo.CostOtDaily` | OT theo ngày × `PR` / `MO` / `PG` / `MG` | BE nạp từ file Excel ([mục 6](#6-nạp-actual-ot)) |
| `[KVH].dbo.CostCenterMaster`, `CostCodeMaster` | Tên cost center / mã RM → cost center | Chạy `sql/01_cost_master.sql` |

BE luôn gọi bằng tên đầy đủ `[KVH].[dbo]...` / `[F2Database].[dbo]...`.

---

## 4. Công thức

Phần 4.1–4.3 tính trong SQL (`fn_CostActualDaily`, `sp_CostMonitoringChart`). Phần 4.4–4.5 tính trong Java.

### 4.1. Actual theo ngày

| | `T&SL` | `RM` | `OT` |
|---|---|---|---|
| Nguồn | `CostTool` | `CostRm` | `CostOtDaily` |
| Lọc | Factory `612*`, GL `570300` / `570400` | Factory `612K`; bỏ GL `580000` và Movingtype `551` / `552` | – |
| Số âm (trả kho) | Trừ vào tổng | Trừ vào tổng | Tính là 0 |
| Đơn vị nguồn | $ (chia 1000) | $ (chia 1000) | K$ (giữ nguyên) |
| Tính tới ngày | Hôm qua | Ngày cuối có dòng RM (≤ hôm qua), chung 3 bộ phận | Ngày cuối có dòng OT (≤ hôm qua), riêng từng bộ phận |

Sau mốc "tính tới ngày", `actMtd = null` (chưa có số), không phải 0.

**Dòng xuất kho thuộc bộ phận nào** – tra theo tên cost center trong `CostCenterMaster`:

| Cost center | Bộ phận |
|---|---|
| `614100` | PR |
| `614200` | MO |
| `614600`, `614700` | Guide |

Trường hợp đặc biệt:

| Trường hợp | `T&SL` | `RM` |
|---|---|---|
| Tên cost center trống | Coi là chi phí chung `F2` | Không tính |
| Tên không có trong master | **Không tính vào bộ phận nào** | Tra tiếp theo mã trong `CostCodeMaster`; vẫn không có → **PR** |
| Tên chứa `CAC` và Category chứa `MO` | – | Luôn tính cho MO |

**Phân bổ chi phí chung** (chỉ `T&SL`). Tỷ lệ ghi cứng **theo ngày hiệu lực** trong CTE `R` của `sql/02_fn_cost_actual_daily.sql`, lấy từ Excel `TTL!F2:J4`:

| Áp dụng | Nhóm | PR | MO | Guide |
|---|---|---|---|---|
| Đến 30/11/2026 | `HT2` | 76,26% | 23,74% | 0% |
| | `F2` | 47,26% | 24,44% | 28,30% |
| | `HT-G` | 0% | 0% | 100% |
| Từ 01/12/2026 (ngày bắt đầu cần xác nhận) | `HT2` | 62,98% | 37,02% | 0% |
| | `F2` | 44,24% | 23,72% | 32,04% |
| | `HT-G` | 0% | 0% | 100% |

### 4.2. Target

Tên trong `F2_PL_TGT` khác với API: `PR` / `MO` / `Guide` ↔ `Div` = `PRESS` / `MOLD` / `GUIDE`; `OT` / `T&SL` / `RM` ↔ `Cate` = `OverTime` / `Tools` / `RM`.
Loại target nằm ở `DataType`: `FC`, `BP`, `Simu_W1`..`Simu_W5`.

- **PL Simu**: không truyền `simuWeek` thì lấy tuần mới nhất có số khác 0, **riêng từng khung**. Các khung có thể đang dùng tuần khác nhau;
  `/pl-weeks` báo điều này qua `latestMixed`.
- **PL lũy kế** = PL × (ngày làm việc tới ngày đó / tổng ngày làm việc), theo `WD_All`. Ngày không có dòng trong `F2_Working_Date` tính là ngày làm việc.
- **FC+Inven** (ngày d) = FC × (1 + Ratio của ngày d). Từ hôm nay trở đi dùng Ratio của hôm qua.
  Giá trị "cả tháng" là giá trị khác `null` cuối cùng trên đường này.

### 4.3. Estimate

```
Estimate(d) = Actual cuối + (Kế hoạch lũy kế tại d − Kế hoạch lũy kế tại ngày Actual cuối)
```

- Kế hoạch = PL Simu; không có PL thì dùng FC.
- Bắt đầu từ ngày có Actual cuối (bằng Actual ngày đó). Trước ngày này là `null`.
- Chưa có Actual thì không có Estimate.

### 4.4. Dự báo cuối tháng và trạng thái

Có **hai** cách dự báo. N = số ngày trong tháng, D = ngày có Actual mới nhất của chính khung đó.

| | Cách tính | Dùng để |
|---|---|---|
| **Chính** – `estimate*` | Estimate ngày cuối tháng; không có thì Actual + FC+Inven × phần ngày làm việc còn lại (`WD_Office`) | Quyết định trạng thái, đếm "N khung dự báo vượt" |
| **Phụ** – `projected*` | Actual / ngày làm việc đến D × ngày làm việc cả tháng (`WD_Office`; trước 2026-12-17 theo ngày lịch) | Tham khảo. Màn hình phải ghi rõ "theo tốc độ chi hiện tại" |

Trạng thái `forecast.status`:

| Giá trị | Điều kiện |
|---|---|
| `NO_DATA` | Thiếu Actual hoặc FC+Inven |
| `OVER` | Actual > FC+Inven |
| `WILL_EXCEED` | Chưa vượt, nhưng dự báo chính > FC+Inven |
| `WITHIN` | Còn lại |

Tháng đã kết thúc chỉ có `OVER` / `WITHIN` theo Actual (hoặc `NO_DATA`), các field dự báo của `/chart` là `null`.

**Làm tròn**: so sánh vượt / không vượt dùng số gốc; phần chênh hiển thị tính từ số đã làm tròn 1 chữ số.
Vì vậy khi sát ngưỡng có thể thấy "vượt +0.0 K$".

### 4.5. Target theo ngày làm việc (`pace` của `/detail`)

Giống sheet "Tools Cost By Day" của báo cáo Asakai:

- Target lũy kế (d) = FC+Inven của ngày d × ngày làm việc tới d / tổng ngày làm việc.
- Target ngày (d) = target lũy kế (d) − target lũy kế (d − 1). Có thể **âm** khi Ratio giảm.
- Ngày sau Actual cuối dùng FC+Inven mới nhất.

> Phần này dùng lịch **văn phòng** (`WD_Office`), còn PL và Estimate dùng lịch **nhà máy** (`WD_All`).
> Hai lịch khác nhau thì số ngày làm việc ở hai nơi khác nhau.

---

## 5. API

Base path: `/api/cost-monitoring`. Quyền V / X: xem [mục 7](#7-quyền).

| Method | Path | Mô tả | Quyền |
|---|---|---|---|
| GET | `/chart` | 9 chart của tháng + dự báo | V |
| GET | `/detail` | Chi tiết 1 khung (drawer) | V |
| GET | `/detail/transactions` | Dòng xuất kho theo khoảng ngày: tìm, lọc, sắp xếp, phân trang | V |
| GET | `/detail/transactions/facets` | Giá trị cho dropdown lọc 1 cột | V |
| GET | `/detail/transactions/export` | Xuất `.xlsx` | X |
| GET | `/pl-weeks` | Các tuần Simu có số trong tháng | V |
| GET | `/months` | Các tháng có target, mới nhất trước | V |
| GET | `/ot/status` | Tình trạng OT đã nạp | V |
| GET | `/ot/hours` | Giờ OT theo ngày của 1 bộ phận | V |
| POST | `/ot/import` | Nạp OT từ file upload | X |
| POST | `/ot/import-from-share` | Nạp OT từ file BE đọc được | X |

Quy ước chung:

- `T&SL` trên URL phải encode: `chart=T%26SL`.
- `div`, `chart` không phân biệt hoa thường.
- `month` dạng `yyyy-MM`, bỏ trống = tháng hiện tại (riêng `/ot/import*`: bỏ trống = mọi tháng trong file).
  `/months` trả dạng `2026.10`; **`/pl-weeks` không nhận dạng có dấu chấm**, FE cần đổi sang `2026-10`.
- Mọi số có thể `null` = chưa có dữ liệu. BE không đổi `null` thành 0.

**Lỗi** luôn có dạng `{ "status": 400, "message": "..." }`:

| Mã | Khi nào |
|---|---|
| 400 | Tham số thiếu / sai; file Excel không đúng |
| 401, 403 | Chưa đăng nhập, thiếu quyền |
| 503 | Không đọc được file OT trên share, hoặc chưa cấu hình đường dẫn |
| 500 | Lỗi khác (vd SQL). Message chung, chi tiết chỉ có trong log |

### 5.1. `GET /chart`

| Tham số | Ý nghĩa |
|---|---|
| `month` | Tháng xem |
| `simuWeek` | `Simu_W1`..`Simu_W5`; bỏ trống = mới nhất |
| `refresh` | `true` = bỏ qua cache, đọc lại DB |

Ví dụ rút gọn, số minh họa:

```json
{
  "month": "2026-11", "simuWeek": null, "unit": "K$",
  "charts": [
    {
      "div": "PR", "chart": "T&SL",
      "fcTgt": 200.0, "plTgt": 198.0, "bp": 210.0,
      "actMtdLatest": 118.4, "estMonthEnd": 213.44,
      "points": [
        { "date": "2026-11-16", "plMtd": 102.96, "actMtd": 118.4, "estMtd": 118.4, "fluctTgt": 206.0 }
      ],
      "forecast": {
        "status": "WILL_EXCEED", "actualPctOfFluct": 57.4757,
        "estimateBase": "PL", "estimateEom": 213.44, "estimateOver": 7.4, "estimateOverFc": 13.4,
        "estimatePctOfFluct": 103.5922, "estimateOverPct": 3.6,
        "projectedEom": 227.6923, "projectedOver": 21.7, "projectedOverFc": 27.7,
        "projectedPctOfFluct": 110.534, "projectedOverPct": 10.5
      }
    }
  ]
}
```

- `charts` luôn đủ 9 phần tử, thứ tự PR, MO, Guide × OT, T&SL, RM.
- `simuWeek` trả lại đúng giá trị đã gửi. Muốn biết tuần đang dùng, gọi `/pl-weeks`.
- `*Over` / `*OverFc`: dương = vượt. `estimateBase`: `PL`, `FC` (không có PL) hoặc `Fluct` (không có Estimate).
- FE dùng `forecast` để hiện badge / banner, không tự tính lại.

### 5.2. `GET /detail`

| Tham số | Ý nghĩa |
|---|---|
| `div`, `chart` | Bắt buộc |
| `month`, `simuWeek`, `refresh` | Như `/chart` |
| `date` | `yyyy-MM-dd` trong tháng. Chỉ lọc `transactions`, không ảnh hưởng KPI |
| `page`, `size` | `page` từ 0; `size` 1..1000, mặc định 50 |
| `transactions` | `false` = không truy vấn giao dịch, `transactions` trả `null`. Màn hình dùng cách này để hiện KPI / chart trước, rồi gọi 5.3 cho bảng. Mặc định `true` |

```json
{
  "month": "2026-11", "div": "PR", "chart": "T&SL", "simuWeek": null, "unit": "K$",
  "daysInMonth": 30, "asOfDate": "2026-11-16", "monthClosed": false,
  "kpi": {
    "fc": 200.0, "fluct": 206.0, "ratioPct": 3.0, "actMtd": 118.4,
    "estimateEom": 213.4, "estimateNote": null, "pctOfFluct": 57.5,
    "currentRate": 9.11, "projectedEom": 227.7, "projectedOver": 21.7, "projectedOverFc": 27.7,
    "status": "OK"
  },
  "daily": [
    { "date": "2026-11-16", "daily": 8.2, "cumulative": 118.4, "ratioPct": 3.0, "fluct": 206.0, "diff": -87.6 }
  ],
  "transactions": {
    "from": "2026-11-01", "to": "2026-11-16", "page": 0, "size": 50,
    "totalElements": 1240, "totalPages": 25, "totalAmountK": 118.38, "allocationK": 0.02,
    "items": [
      {
        "date": "2026-11-10", "code": "ABC-001", "name": "END MILL", "category": "PR CT CT1",
        "qty": 10.0, "qtyUnit": "ST", "unitPrice": 125.5, "amount": 1255.0, "amountK": 1.255,
        "costCenter": "614100", "costCenterName": "Press ALL", "machine": "M-01",
        "returns": { "issuedQty": 10.0, "returnedQty": 4.0, "issuedK": 1.255, "returnedK": 0.502, "netK": 0.753, "fullyReturned": false },
        "share": null
      }
    ]
  },
  "nonWorkingDays": ["2026-11-01", "2026-11-08", "2026-11-15", "2026-11-22", "2026-11-29"],
  "pace": {
    "workingDays": 25, "workingDaysElapsed": 13, "fcMtd": 104.0, "fluctMtd": 107.12, "actVsFluctMtdPct": 110.5,
    "days": [ { "date": "2026-11-16", "working": true, "dayTarget": 8.24, "fcCum": 104.0, "fluctCum": 107.12 } ]
  }
}
```

- `asOfDate`: ngày có Actual mới nhất của khung. `null` = chưa có Actual; khi đó `daily` và (nếu không lọc `date`) `transactions` rỗng.
- `kpi.status` chỉ có `OVER` / `OK` / `null`, so Actual với FC+Inven. Trạng thái dự báo lấy từ `/chart`.
- `kpi.estimateNote` = `"(theo FC)"` khi Estimate tính theo FC vì không có PL.
- `kpi.currentRate` = Actual / số ngày **làm việc** đến `asOfDate` (K$/ngày làm việc); `projectedEom` = `currentRate` × `pace.workingDays`.
- Tháng đã kết thúc: `projectedEom` = Actual cả tháng.
- Tổng `daily` đúng bằng `kpi.actMtd`. `daily` âm = trả kho / điều chỉnh nhiều hơn xuất.
- `pace.days` có đủ mọi ngày trong tháng, kể cả ngày chưa tới.
- `transactions`: cost center trực tiếp của bộ phận. `T&SL` có thêm dòng của cost center dùng chung (`F2`, `HT2`, `HT-G`): `share` = tỷ lệ bộ phận
  chịu (0–1), `amount` / `amountK` / `returns` **đã nhân** tỷ lệ, `qty` / `unitPrice` giữ như nguồn. Dòng trực tiếp: `share` = `null`.
- `allocationK` = Actual − `totalAmountK`. Bình thường chỉ là chênh lệch làm tròn (dưới 0,1); lớn hơn là bảng và Actual đang tính khác nhau
  (xem [mục 11](#11-việc-cần-làm-khi-dữ-liệu-nguồn-đổi)). `null` khi lọc theo `date`.
- OT không có dòng xuất kho nên `transactions` luôn rỗng.

**`returns`**: khác `null` khi dòng xuất đã bị trả kho một phần hoặc toàn bộ (hoặc chính dòng đó là dòng trả). BE ghép mỗi dòng trả với dòng xuất
gần nhất trước đó có cùng mã và tên cost center, ưu tiên cùng máy. Số trong `returns` là của cả cặp. Dòng trả nằm ngay dưới dòng xuất của nó.

### 5.3. `GET /detail/transactions`

Trả cùng cấu trúc với `transactions` ở trên, nhưng không chạy SP nên nhẹ hơn. `allocationK` luôn `null`.

Trang đầu không tìm / lọc / sắp xếp được BE nhớ lại (xem [mục 8](#8-cache-và-độ-trễ-số-liệu)); `refresh=true` = đọc lại DB.

| Tham số | Ý nghĩa |
|---|---|
| `div`, `chart`, `from`, `to` | Bắt buộc. `from` ≤ `to`, **cùng một tháng** |
| `page`, `size` | Như `/detail` |
| `q` | Từ khóa, tối đa 10 từ / 200 ký tự. Dòng phải chứa **mọi** từ; tìm trong mã, tên, category, cost center, máy. Không phân biệt hoa thường và dấu |
| `sort` | `date`, `qty`, `unitPrice` hoặc `amountK`, kèm `,asc` / `,desc` (mặc định `desc`). Bỏ trống = thành tiền giảm dần |
| `date`, `code`, `name`, `category`, `costCenter`, `machine` | Lọc theo giá trị, lặp lại được: `category=A&category=B`. Tối đa 500 giá trị / cột |

- Nhiều giá trị trong 1 cột: thỏa **một** là được. Giữa các cột: phải thỏa **tất cả**.
- Giá trị rỗng (`machine=`) = lọc ô trống.
- `costCenter` so theo **tên** (`costCenterName`), không phải mã.
- `totalElements`, `totalAmountK` tính theo bộ lọc.
- 5.3, 5.4, 5.5 nhận cả `POST` (`application/x-www-form-urlencoded`, cùng tham số) khi bộ lọc quá dài cho URL. Vẫn chỉ đọc.

### 5.4. `GET /detail/transactions/facets`

Giá trị cho dropdown lọc kiểu Excel. Tham số như 5.3 (không có `page`, `size`, `sort`), thêm:

| Tham số | Ý nghĩa |
|---|---|
| `column` | Bắt buộc: `date`, `code`, `name`, `category`, `costCenter` hoặc `machine` |
| `facetQ` | Tìm trong danh sách giá trị |
| `limit` | 1..3000, mặc định 500 |

```json
{ "column": "costCenter", "from": "2026-11-01", "to": "2026-11-18", "total": 23, "truncated": false,
  "values": [ { "value": "Press ALL", "label": "Press ALL", "count": 214 }, { "value": "", "label": "", "count": 12 } ] }
```

Áp dụng bộ lọc của các cột khác, bỏ bộ lọc của chính cột đang hỏi. `truncated = true` khi còn giá trị chưa trả hết.

### 5.5. `GET /detail/transactions/export`

Tham số như 5.3 (không có `page`, `size`). File `cost_transactions_PR_TSL_20261101-20261116.xlsx`, cùng bộ lọc và thứ tự với bảng.
Tối đa **50.000 dòng**; nhiều hơn → 400, cần thu hẹp khoảng ngày. Khung OT ra file không có dòng dữ liệu.

### 5.6. `GET /pl-weeks`

```json
{ "month": "2026-11", "weeks": ["Simu_W1", "Simu_W2"], "latestWeek": "Simu_W2", "latestMixed": true }
```

`latestMixed = true`: có khung chưa có số của `latestWeek` nên đang dùng tuần cũ hơn.

### 5.7. `GET /ot/hours`

Giờ OT theo ngày, cho chart dưới "Chi tiết theo ngày" của khung OT. `div` bắt buộc, `month` như các API khác.

```json
{ "month": "2026-12", "div": "PR", "unit": "h", "firstDate": "2026-12-01", "lastDate": "2026-12-02",
  "totalHours": 1136.37, "avgHours": 568.19,
  "days": [ { "date": "2026-12-01", "hours": 528.69 }, { "date": "2026-12-02", "hours": 607.68 } ] }
```

- Lấy từ view HR, **độc lập** với Actual OT (K$) nạp từ Excel, nên hai chart có thể dừng ở ngày khác nhau.
- Chỉ trả tới **hôm qua**: view trả 0 cho hôm nay khi chưa có số. Số của vài ngày gần nhất có thể còn tăng (cần xác nhận).
- `firstDate` sau ngày 1: view chỉ có một phần tháng, `totalHours` không phải cả tháng. Ngày 2026-12-23 view có số từ 2026-11-18;
  view giữ bao nhiêu ngày: cần xác nhận.
- `avgHours` = `totalHours` / số ngày có OT > 0. Đơn vị giờ suy từ tên cột `ttl_ot` (cần xác nhận).

---

## 6. Nạp Actual OT

OT không có trong hệ thống nguồn như T&SL / RM, nên phải nạp từ file "FY.. Daily Cost monitoning.xlsx".

### 6.1. Ba cách nạp

| Cách | Khi dùng |
|---|---|
| `POST /ot/import` (multipart: `file`, `month`, `dryRun`) | Người dùng chọn file `.xlsx` / `.xlsm` trên màn hình, tối đa 20 MB |
| `POST /ot/import-from-share` (`month`, `dryRun`) | BE tự đọc file tại `cost-monitoring.ot.share-path` |
| Job tự động | Theo `cost-monitoring.ot.share-cron`. Bỏ qua nếu file chưa đổi từ lần nạp trước |

`dryRun=true` chỉ đọc file và trả tóm tắt, không ghi DB. Nên gọi trước để người dùng kiểm tra.

BE chạy trong Docker không đọc được đường dẫn mạng `//server/...`. Cách cấu hình:
[Import OT từ share khi chạy Docker](../assistant/README.md#import-ot-từ-share-khi-chạy-docker).

### 6.2. File phải có gì

| Sheet | Ghi vào | Bộ phận |
|---|---|---|
| `PressCOGS` | `PR` | PR |
| `MoldCOGS` | `MO` | MO |
| `PG+DP-COGS` | `PG` | Guide |
| `MG-COGS` | `MG` | Guide |

- Thiếu 1 trong 4 sheet → 400, không nạp gì.
- BE tự dò cột: ô `Actual` trong 15 dòng đầu, rồi ô `OT` ở 1–2 dòng dưới; cột ngày trong A–D. Chèn thêm dòng không ảnh hưởng.
- Ô công thức lấy kết quả Excel đã tính sẵn, nên file **phải được lưu bằng Excel** sau khi tính.
- Ô trống: bỏ qua. Ô lỗi hoặc chữ: bỏ qua và báo trong `warnings`. Ngày sau hôm nay: bỏ qua.

### 6.3. Nạp lại

Với mỗi cặp (tháng, sheet) **có số trong file**, BE xóa dữ liệu cũ rồi ghi lại, tất cả trong 1 transaction. Nạp lại nhiều lần không bị cộng trùng.
Cặp không có số nào trong file thì giữ nguyên dữ liệu cũ.

Bỏ trống `month` sẽ thay số của **mọi tháng** có trong file. Muốn sửa 1 tháng thì truyền `month`.

Nạp xong BE xóa cache snapshot, màn hình thấy số mới ngay.

### 6.4. Kết quả

Ví dụ rút gọn (`summaries` có 1 dòng cho mỗi cặp tháng × sheet), số minh họa:

```json
{
  "source": "FY26 Daily Cost monitoning_FY26.xlsx", "dryRun": false, "importedAt": "2026-11-17T09:15:02", "rowsWritten": 64,
  "summaries": [
    { "month": "2026-11", "subDiv": "PR", "div": "PR", "sheet": "PressCOGS", "days": 16,
      "firstDate": "2026-11-01", "lastDate": "2026-11-16", "totalK": 24.5 }
  ],
  "warnings": []
}
```

`GET /ot/status?month=` luôn trả 4 dòng `PR` / `MO` / `PG` / `MG` với số ngày, ngày cuối, tổng, thời điểm nạp và nguồn. `lastDate = null` = chưa nạp.
`shareImportEnabled = true` khi BE đã cấu hình đường dẫn share (chưa chắc đọc được file).

---

## 7. Quyền

Feature `COST_MONITORING`, header `Authorization: Bearer <token>`. Chi tiết: [docs/auth/README.md](../auth/README.md).

| Action | Cho phép |
|---|---|
| `V` | Xem chart, chi tiết, giao dịch, tình trạng OT |
| `X` | Xuất Excel giao dịch, nạp OT (kể cả `dryRun`) |

Hiện `auth.enforce=false`: thiếu quyền vẫn cho qua, chỉ ghi log `Auth would-deny`. Riêng nạp OT **luôn** cần mã nhân viên
(từ phiên đăng nhập, hoặc header `X-Employee-Id` trong giai đoạn chuyển tiếp); không có → 401. Mã này lưu vào `CostOtDaily.LoadedBy`, job tự động để `NULL`.

---

## 8. Cache và độ trễ số liệu

| Cache | Dùng cho | Thời gian | Xóa bằng |
|---|---|---|---|
| Snapshot (kết quả SP) | `/chart`, `/detail`, trợ lý AI | 180 giây | `refresh=true`, hoặc tự xóa khi nạp OT |
| Trang đầu bảng giao dịch (không tìm / lọc / sắp xếp) | `/detail`, `/detail/transactions` | 5 phút; **6 giờ** với kỳ thuộc tháng trước | `refresh=true` (nút ↻ trên màn hình), hết hạn hoặc restart BE |
| Tổng tiền giao dịch | Trợ lý AI | 5 phút; **6 giờ** với kỳ thuộc tháng trước | Hết hạn hoặc restart BE. `refresh=true` **không** xóa |

- Cache nằm trong bộ nhớ của từng instance BE.
- Nhiều người mở cùng tháng một lúc: SP chỉ chạy 1 lần, các request khác chờ và dùng chung kết quả.
- Sửa dữ liệu tháng cũ trong DB: file export và bảng khi có tìm / lọc / sắp xếp đổi ngay; trang đầu của bảng đổi sau khi bấm ↻ (hoặc tối đa 6 giờ); câu trả lời của trợ lý AI có thể trễ tới 6 giờ.

---

## 9. Cấu hình

Trong `application.properties`, hoặc biến môi trường cùng tên (vd `COST_MONITORING_OT_SHARE_PATH`).

| Key | Mặc định trong code | Ý nghĩa |
|---|---|---|
| `cost-monitoring.snapshot-cache-ttl-seconds` | `180` | Thời gian cache snapshot. ≤ 0 = tắt |
| `cost-monitoring.ot.share-path` | trống (tắt) | File OT, theo đường dẫn nhìn từ **máy / container chạy BE** |
| `cost-monitoring.ot.share-cron` | `-` (tắt) | Lịch nạp tự động (cron Spring, 6 trường) |
| `cost-monitoring.ot.refresh-url` | trống (tắt) | BE chạy Docker: URL Cost OT agent (`tools/cost-ot-agent`) chạy `copy.cmd` trước khi đọc file, vd `http://host.docker.internal:9110/copy`. Gọi ở bước xem trước của "Lấy từ server" và ở job tự động; agent lỗi vẫn đọc bản copy đang có + cảnh báo |
| `cost-monitoring.ot.refresh-timeout-ms` | `60000` | Thời gian chờ agent copy xong |
| `spring.servlet.multipart.max-file-size`, `max-request-size` | – | Đang đặt `20MB`, đủ cho file OT |

---

## 10. Cài đặt / cập nhật SQL

Chạy **đúng thứ tự** (function cần bảng OT có trước):

| Thứ tự | File | Tạo |
|---|---|---|
| 1 | [01_cost_master.sql](../../sql/01_cost_master.sql) | `CostCenterMaster`, `CostCodeMaster` |
| 2 | [07_cost_ot_daily.sql](../../sql/07_cost_ot_daily.sql) | `CostOtDaily` |
| 3 | [02_fn_cost_actual_daily.sql](../../sql/02_fn_cost_actual_daily.sql) | `fn_CostActualDaily` |
| 4 | [04_sp_cost_monitoring_chart.sql](../../sql/04_sp_cost_monitoring_chart.sql) | `sp_CostMonitoringChart` |
| 5 | [05_cost_monitoring_indexes.sql](../../sql/05_cost_monitoring_indexes.sql) | Index tăng tốc chart và bảng giao dịch. Chạy lại được: index cũ thiếu cột thì tạo lại. Đọc lưu ý đầu file trước khi chạy trên production |

> `01_cost_master.sql` **xóa sạch rồi nạp lại** 2 bảng master. Dòng nào thêm tay trên DB mà chưa có trong file sẽ mất.

Kiểm tra nhanh:

```sql
EXEC [KVH].dbo.sp_CostMonitoringChart @MonthStart = '2026-11-01', @SimuWeek = NULL;
```

---

## 11. Việc cần làm khi dữ liệu nguồn đổi

| Thay đổi | Cần làm |
|---|---|
| Thêm / đổi tên cost center, mã RM (sheet `MasterCost`) | Sửa `01_cost_master.sql`, chạy lại |
| Đổi tỷ lệ phân bổ (`TTL!F2:J4`) | Trong CTE `R` của `02_fn_cost_actual_daily.sql`: sửa `ToD` của dòng cuối, thêm dòng mới theo ngày bắt đầu, chạy lại. Không sửa tỷ lệ của dòng cũ. Sửa **giống hệt** trong `ShareR` của `CostTopItemsRepository` (bảng giao dịch), không thì tổng bảng lệch Actual |
| Đổi điều kiện lọc (Factory, GL, Movingtype) hoặc cách xếp bộ phận | Sửa **cả 2 nơi**: `02_fn_cost_actual_daily.sql` và `TSL_BASE` / `RM_BASE` trong `CostTopItemsRepository`. Sửa một nơi thì tổng giao dịch lệch Actual |
| Đổi mã cost center của bộ phận | Như trên, thêm `CostMonitoringSnapshot.DIV_COST_CENTERS` |
| Năm tài chính mới, đổi tên file OT | Cập nhật `cost-monitoring.ot.share-path` và script copy file (nếu chạy Docker) |
| Đổi tên sheet OT | Sửa `SHEET_SUBDIV` trong `CostOtExcelParser` |

---

## 12. Xử lý sự cố

| Hiện tượng | Kiểm tra |
|---|---|
| Khung OT không có Actual | `GET /ot/status`: `lastDate = null` là chưa nạp tháng đó |
| OT dừng sớm hơn T&SL | Bình thường: OT chỉ tới ngày cuối đã nạp. Nạp file mới hơn |
| RM trễ hơn T&SL | Bình thường: RM dừng ở ngày cuối có dữ liệu trong `CostRm` |
| T&SL đi ngang những ngày gần nhất | `CostTool` có thể chưa có dữ liệu ngày đó. T&SL luôn tính tới hôm qua, ngày thiếu dữ liệu coi như chi 0 |
| Không có FC+Inven, trạng thái `NO_DATA` | `F2_Working_Date` thiếu Ratio; hoặc đang là ngày 1 của tháng ([mục 13](#13-giới-hạn-đã-biết)) |
| T&SL thấp hơn Excel | Tìm tên cost center chưa có trong `CostCenterMaster` (câu SQL bên dưới) |
| Số chưa đổi sau khi sửa DB | Gọi `/chart?refresh=true`; bảng giao dịch / trợ lý AI xem [mục 8](#8-cache-và-độ-trễ-số-liệu) |
| Nạp từ share trả 503 | Đường dẫn sai, hoặc tài khoản / container chạy BE không đọc được file. Log: `share read failed (...)` |
| API chậm | Log `Cost monitoring snapshot: ... spMs=` (thời gian SP) và `cost-monitoring detail: ... step=... durationMs=` (từng bước) |

Tìm tên cost center T&SL đang bị bỏ sót:

```sql
SELECT LTRIM(RTRIM(t.PLcostcentername)) AS Ten, COUNT(*) AS SoDong
FROM [KVH].dbo.CostTool t
LEFT JOIN [KVH].dbo.CostCenterMaster m ON m.PLCostCenterName = LTRIM(RTRIM(t.PLcostcentername))
WHERE t.Factory LIKE '612%'
  AND TRY_CONVERT(INT, t.GLAccount) IN (570300, 570400)
  AND t.UsedDate >= '20261101' AND t.UsedDate < '20261201'
  AND NULLIF(LTRIM(RTRIM(t.PLcostcentername)), '') IS NOT NULL
  AND m.PLCostCenterName IS NULL
GROUP BY LTRIM(RTRIM(t.PLcostcentername))
ORDER BY SoDong DESC;
```

---

## 13. Giới hạn đã biết

- **Ngày 1 hằng tháng chưa có FC+Inven.** SP lấy Ratio của hôm qua nhưng chỉ đọc `F2_Working_Date` trong tháng đang xem, nên ngày 1
  (và mọi tháng tương lai) đường FC+Inven là `null`. Suy ra từ SQL, chưa chạy thử.
- **Bỏ sót không có cảnh báo.** Dòng T&SL có tên cost center lạ bị loại khỏi mọi bộ phận; dòng RM lạ dồn vào PR. Màn hình không báo.
- **Ratio (`Adj_Ratio_*`) do file Excel ghi.** Nút Update (macro `UpdateToSQL`) trong "KVH Cost Monitoring.xlsb" ghi Ratio cả tháng vào `F2_Working_Date`
  (`UpdID = 'Auto'` là chữ do macro điền). Không bấm thì FC+Inven còn theo Ratio cũ, màn hình không báo; xem `UpdDT` để biết lần ghi cuối.
  Có tiến trình khác cùng ghi hay không: cần xác nhận.
- **Tỷ lệ phân bổ không tự cập nhật.** Excel đổi tỷ lệ mà chưa thêm dòng trong SQL thì Actual T&SL lệch Excel, dù tổng 3 bộ phận vẫn khớp
  (đã gặp 2026-12-17: PRESS 103.1 so với Excel 101.3).
- **OT âm tính là 0**, theo công thức Excel `IF(K>0,K,0)` (cần xác nhận với người giữ file).
- **Điều kiện lọc viết ở 2 nơi** (SQL và Java), phải sửa cùng nhau ([mục 11](#11-việc-cần-làm-khi-dữ-liệu-nguồn-đổi)).

---

## 14. Code liên quan

Gốc: `src/main/java/com/example/backlogbe/`.

| Phần | File |
|---|---|
| API | [CostMonitoringController](../../src/main/java/com/example/backlogbe/controller/CostMonitoringController.java) |
| Chart, tháng, tuần Simu | [CostMonitoringService](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostMonitoringService.java) → [CostMonitoringRepository](../../src/main/java/com/example/backlogbe/repository/costmonitoring/CostMonitoringRepository.java) |
| Drawer, giao dịch, bộ lọc | [CostMonitoringDetailService](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostMonitoringDetailService.java) |
| Xuất Excel | [CostMonitoringTransactionExcelService](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostMonitoringTransactionExcelService.java) |
| Nạp OT | [CostOtImportService](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostOtImportService.java), [CostOtExcelParser](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostOtExcelParser.java), [CostOtRepository](../../src/main/java/com/example/backlogbe/repository/costmonitoring/CostOtRepository.java) |
| Giờ OT theo ngày | [CostOtHoursService](../../src/main/java/com/example/backlogbe/service/costmonitoring/CostOtHoursService.java) → [CostOtHoursRepository](../../src/main/java/com/example/backlogbe/repository/costmonitoring/CostOtHoursRepository.java) |
| Cache snapshot | [CostMonitoringSnapshotLoader](../../src/main/java/com/example/backlogbe/assistant/screens/costmonitoring/CostMonitoringSnapshotLoader.java) |
| Dự báo, trạng thái | [CostMonitoringAssessment](../../src/main/java/com/example/backlogbe/assistant/screens/costmonitoring/CostMonitoringAssessment.java), [CostChartForecasts](../../src/main/java/com/example/backlogbe/assistant/screens/costmonitoring/CostChartForecasts.java) |
| Truy vấn dòng xuất kho | [CostTopItemsRepository](../../src/main/java/com/example/backlogbe/assistant/screens/costmonitoring/repository/CostTopItemsRepository.java) |
| Response | [dto/costmonitoring/](../../src/main/java/com/example/backlogbe/dto/costmonitoring/) |
| Lỗi | [CostMonitoringExceptionHandler](../../src/main/java/com/example/backlogbe/exception/CostMonitoringExceptionHandler.java) |

Cache, dự báo và truy vấn giao dịch nằm trong `assistant/screens/costmonitoring/` nhưng màn hình chính cũng dùng.
Sửa các file này ảnh hưởng **cả** màn hình lẫn trợ lý AI.
