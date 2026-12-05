package com.example.backlogbe.dto.machinelocator;

import java.util.List;

// Kết quả POST /api/machine-locator/export-spatrol
public record SpatrolExportResultDto(
		String outDir,
		List<Layout> layouts
) {

	public record Layout(
			String id,
			String name,
			int machines,
			List<Integer> imageSize,
			List<Integer> overviewSize,
			int version
	) {
	}
}
