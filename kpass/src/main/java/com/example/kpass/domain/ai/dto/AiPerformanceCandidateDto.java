package com.example.kpass.domain.ai.dto;

import java.time.LocalDate;

import com.querydsl.core.annotations.QueryProjection;

import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public class AiPerformanceCandidateDto {
	
	// DB에서 후보 공연 조회 시 DTO 담기(화면출력)
	
	private Long performanceId;
	private String title;
	private String category;
	private String region;
	private String venue;
	private Integer price;
	private String posterUrl;
	private LocalDate startDate;
	private LocalDate endDate;
	

	@QueryProjection
	public AiPerformanceCandidateDto(Long performanceId, String title, String category, String region, String venue,
			Integer price, String posterUrl, LocalDate startDate, LocalDate endDate) {
		this.performanceId = performanceId;
		this.title = title;
		this.category = category;
		this.region = region;
		this.venue = venue;
		this.price = price;
		this.posterUrl = posterUrl;
		this.startDate = startDate;
		this.endDate = endDate;
	}
	
	
}
