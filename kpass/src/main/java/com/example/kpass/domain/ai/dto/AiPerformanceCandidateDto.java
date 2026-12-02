package com.example.kpass.domain.ai.dto;

import com.example.kpass.domain.performance.entity.Performance;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class AiPerformanceCandidateDto {
	
	// DB에서 후보 공연 조회 시 DTO 담기(화면출력)
	
	private Long performanceId;
	private String title;
	private String category;
	private String region;
	private String venue;
	private Integer price;
	private String posterUrl;
	
}
