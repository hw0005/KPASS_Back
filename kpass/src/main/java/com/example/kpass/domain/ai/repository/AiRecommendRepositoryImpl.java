package com.example.kpass.domain.ai.repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.example.kpass.domain.ai.dto.AiPerformanceCandidateDto;
import com.example.kpass.domain.ai.dto.QAiPerformanceCandidateDto;
import com.example.kpass.domain.performance.entity.QPerformance;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AiRecommendRepositoryImpl implements AiRecommendRepositoryCustom{
	// Qperformance 엔티티 테이블 접근, 예매 가능 공연 조회 CandidateDto로 반환
	private final JPAQueryFactory jpaQueryFactory;
	private final QPerformance p = QPerformance.performance;
	
	@Override
	public List<AiPerformanceCandidateDto> findCandidates(
			String region,
			Integer maxPrice,
			String category,
			int limit) {
		return jpaQueryFactory
				.select(new QAiPerformanceCandidateDto(
						p.id,
						p.title,
						p.category,
						p.region,
						p.venue,
						p.price,
						p.posterUrl,
						p.startDate,
						p.endDate
				))
				.from(p)
				.where(
						isBookable(),
						regionEq(region),
						priceLoe(maxPrice),
						categoryEq(category)
				)
				.orderBy(
						p.likeCount.desc(),
						p.viewCount.desc(),
						p.id.desc()
				)
				.limit(limit)
				.fetch();
	}
	
	// 종료일 오늘 이후, 잔여 좌석 1석 이상
	private BooleanExpression isBookable() {
		return p.endDate
				.goe(LocalDate.now())
				.and(p.stockQuantity.gt(0));
	}
	private BooleanExpression regionEq(String region) {
		if(region == null || region.isBlank()) {
			return null;
		}
		return p.region.equalsIgnoreCase(region.trim());
	}
	private BooleanExpression priceLoe(Integer maxPrice) {
		if(maxPrice == null) {
			return null;
		}
		return p.price.loe(maxPrice);
	}
	private BooleanExpression categoryEq(String category) {
		if(category == null || category.isBlank()) {
			return null;
		}
		return p.category.equalsIgnoreCase(category.trim());
	}
	
	
	@Override
	public List<AiPerformanceCandidateDto> findByIds(List<Long> performanceIds) {
		if(performanceIds == null || performanceIds.isEmpty()) {
			return new ArrayList<>();
		}
		return jpaQueryFactory
				.select(new QAiPerformanceCandidateDto(
						p.id,
						p.title,
						p.category,
						p.region,
						p.venue,
						p.price,
						p.posterUrl,
						p.startDate,
						p.endDate
				))
				.from(p)
				.where(p.id.in(performanceIds))
				.fetch();
	}
	
	

}
