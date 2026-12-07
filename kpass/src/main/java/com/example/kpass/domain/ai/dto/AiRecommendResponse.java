package com.example.kpass.domain.ai.dto;

import java.time.LocalDate;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class AiRecommendResponse {
	
	// 프론트엔드 결과 캐러셀 최종 응답 DTO
	private String summary;
	private List<Item> items;
	
	@Getter
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Item {
		private Long performanceId;
		private String title;
		private String category;
		private String region;
		private String venue;
		private Integer price;
		private String posterUrl;
		private String reason;
		private LocalDate startDate;
	    private LocalDate endDate;
	}
}
