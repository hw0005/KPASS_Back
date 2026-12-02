package com.example.kpass.domain.ai.repository;

import java.util.List;

import com.example.kpass.domain.ai.dto.AiPerformanceCandidateDto;

public interface AiRecommendRepositoryCustom {
	
	List<AiPerformanceCandidateDto> findCandidates(
			String region,
			Integer maxPrice,
			String category,
			int limit
	);
	
	List<AiPerformanceCandidateDto> findByIds(List<Long> performanceIds);
}
