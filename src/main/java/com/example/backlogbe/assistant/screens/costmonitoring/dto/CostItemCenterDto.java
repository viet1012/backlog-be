package com.example.backlogbe.assistant.screens.costmonitoring.dto;

// Tiền (K$) của 1 vật tư tại 1 cost center (costCenter = PLcostcentername)
public record CostItemCenterDto(
		String code,
		String name,
		String costCenter,
		Double amountK
) {
}
