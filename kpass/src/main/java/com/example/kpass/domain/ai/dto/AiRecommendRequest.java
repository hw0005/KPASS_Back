package com.example.kpass.domain.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class AiRecommendRequest {
	// 프론트에서 넘어오는 추천조건 요청 DTO
	
	private String companion; // ALONE, COUPLE, PARENTS, FRIENDS
	private String region; // PerformanceRegion Enum 이름 (null이면 전체 지역)
	private Integer maxPrice; // 1인 최대 예산 (null이면 예산 무관)
	private String category; // PerformanceCategory Enum 이름 (null이면 전체 장르)
	
	
}
