package com.example.backlogbe.assistant.screens.costmonitoring.dto;

import java.time.LocalDate;

// 1 dòng xuất kho (CostTool / CostRm) đúng như bảng nguồn, amount chưa chia 1000.
// returns: nhóm cùng vật tư + cost center có dòng trả kho trong kỳ (null = nhóm không có trả kho)
public record CostTransactionLineDto(
		LocalDate date,
		String code,
		String name,
		String category,
		Double qty,
		String qtyUnit,
		Double unitPrice,
		Double amount,
		String costCenter,
		String costCenterName,
		String machine,
		ReturnGroup returns
) {

	public CostTransactionLineDto(
			LocalDate date,
			String code,
			String name,
			String category,
			Double qty,
			String qtyUnit,
			Double unitPrice,
			Double amount,
			String costCenter,
			String costCenterName,
			String machine
	) {
		this(date, code, name, category, qty, qtyUnit, unitPrice, amount, costCenter, costCenterName, machine, null);
	}

	/*
	 * Cùng Code + tên cost center trong cả kỳ (không theo bộ lọc của bảng):
	 *   issuedQty / issuedAmount     : tổng dòng xuất (Amt > 0), $
	 *   returnedQty / returnedAmount : tổng dòng trả kho (Amt < 0), số dương, $
	 * Còn dùng = issued − returned (0 = đã trả hết).
	 */
	public record ReturnGroup(
			Double issuedQty,
			Double returnedQty,
			Double issuedAmount,
			Double returnedAmount
	) {
	}
}
