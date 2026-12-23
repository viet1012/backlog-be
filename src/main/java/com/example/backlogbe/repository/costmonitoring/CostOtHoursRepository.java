package com.example.backlogbe.repository.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostOtHoursResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Types;
import java.time.LocalDate;
import java.util.List;

/*
 * [F2Database].[dbo].[vw_HR_OT_Daily] – giờ OT theo ngày × bộ phận (ngay, div, ttl_ot), chỉ đọc.
 * div trong view: Press | Mold | Guide. View do bên ngoài repo quản lý.
 */
@Repository
@RequiredArgsConstructor
public class CostOtHoursRepository {

	private final NamedParameterJdbcTemplate jdbcTemplate;

	// from, to: gồm cả 2 đầu
	public List<CostOtHoursResponse.Day> findDaily(
			String viewDiv,
			LocalDate from,
			LocalDate to
	) {

		String sql = """
				SELECT [ngay] AS D, SUM([ttl_ot]) AS Hours
				FROM [F2Database].[dbo].[vw_HR_OT_Daily]
				WHERE [div] = :div AND [ngay] >= :fromD AND [ngay] <= :toD
				  AND [ttl_ot] IS NOT NULL
				GROUP BY [ngay]
				ORDER BY [ngay]
				""";

		return jdbcTemplate.query(
				sql,
				new MapSqlParameterSource()
						.addValue("div", viewDiv, Types.NVARCHAR)
						.addValue("fromD", Date.valueOf(from), Types.DATE)
						.addValue("toD", Date.valueOf(to), Types.DATE),
				(rs, rowNum) -> new CostOtHoursResponse.Day(
						rs.getDate("D").toLocalDate(),
						rs.getDouble("Hours")
				)
		);
	}
}
