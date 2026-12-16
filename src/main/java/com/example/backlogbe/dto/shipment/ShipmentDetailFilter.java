package com.example.backlogbe.dto.shipment;


import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDate;

public record ShipmentDetailFilter(

		String cusId,

		String shipBy,

		@DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
		LocalDate exportDate

) {
}