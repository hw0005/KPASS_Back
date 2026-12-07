package com.example.kpass.domain.ai.dto;

import com.querydsl.core.types.dsl.*;

import com.querydsl.core.types.ConstructorExpression;
import javax.annotation.processing.Generated;

/**
 * com.example.kpass.domain.ai.dto.QAiPerformanceCandidateDto is a Querydsl
 * Projection type for AiPerformanceCandidateDto
 */
@Generated("com.querydsl.codegen.DefaultProjectionSerializer")
public class QAiPerformanceCandidateDto extends ConstructorExpression<AiPerformanceCandidateDto> {

	private static final long serialVersionUID = -1384973706L;

	public QAiPerformanceCandidateDto(com.querydsl.core.types.Expression<Long> performanceId,
			com.querydsl.core.types.Expression<String> title, com.querydsl.core.types.Expression<String> category,
			com.querydsl.core.types.Expression<String> region, com.querydsl.core.types.Expression<String> venue,
			com.querydsl.core.types.Expression<Integer> price, com.querydsl.core.types.Expression<String> posterUrl,
			com.querydsl.core.types.Expression<java.time.LocalDate> startDate,
			com.querydsl.core.types.Expression<java.time.LocalDate> endDate) {
		super(AiPerformanceCandidateDto.class,
				new Class<?>[] { long.class, String.class, String.class, String.class, String.class, int.class,
						String.class, java.time.LocalDate.class, java.time.LocalDate.class },
				performanceId, title, category, region, venue, price, posterUrl, startDate, endDate);
	}

}
