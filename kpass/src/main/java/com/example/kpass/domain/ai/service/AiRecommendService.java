package com.example.kpass.domain.ai.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.example.kpass.domain.ai.dto.AiPerformanceCandidateDto;
import com.example.kpass.domain.ai.dto.AiRawResultDto;
import com.example.kpass.domain.ai.dto.AiRecommendRequest;
import com.example.kpass.domain.ai.dto.AiRecommendResponse;
import com.example.kpass.domain.ai.dto.CompanionType;
import com.example.kpass.domain.ai.repository.AiRecommendRepositoryCustom;
import com.example.kpass.global.client.ai.AiClient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiRecommendService {
	
	private static final int CANDIDATE_LIMIT = 20;
	private static final int MAX_RECOMMEND_COUNT = 3;
	
	private final AiRecommendRepositoryCustom aiRecommendRepositoryCustom;
	private final AiPromptBuilder aiPromptBuilder;
	private final AiClient aiClient;
	private final ObjectMapper objectMapper;
	
	public AiRecommendResponse recommend(AiRecommendRequest request) {
		// 1. 동행자 문자열 enum 변환
		CompanionType companion = CompanionType.findByCode(request.getCompanion());
		
		// 2. QueryDSL로 예매 가능 후보 공연 최대 20건 조회
		List<AiPerformanceCandidateDto> candidates = aiRecommendRepositoryCustom.findCandidates(
				request.getRegion(),
				request.getMaxPrice(),
				request.getCategory(),
				CANDIDATE_LIMIT);
		
		// 조건 맞는 공연 없으면 AI 호출 X, 바로 안내 메시지 반환
		if(candidates.isEmpty()) {
			return new AiRecommendResponse(
					"선택하신 조건에 맞는 예매 가능한 공연이 없습니다. 조건을 넓혀보세요.",
					new ArrayList<>()
			);
		}
		
		// 프롬프트 생성 및 AI 호출
		String prompt = aiPromptBuilder.buildRecommendPrompt(
				companion,
				request.getRegion(), 
				request.getMaxPrice(), 
				request.getCategory(),
				candidates);
		
		AiRawResultDto aiResult = callAndParseAi(prompt);
		
		// AI 호출 실패 결과 비어있으면 DB인기순 상위 3개  대체응답
		if(aiResult == null || aiResult.getPicks() == null || aiResult.getPicks().isEmpty()) {
			return buildFallBackResponse(companion, candidates);
		}
		
		// ai가 고른 공연 id 목록 추출
		List<Long> pickedIds = new ArrayList<>();
		for (AiRawResultDto.AiPick pick : aiResult.getPicks()) {
			Long id = pick.getPerformanceId();
			if(id != null && !pickedIds.contains(id)) {
				pickedIds.add(id);
			}
		}
		
		// 실제 DB 존재하는 공연인지 재조회 후 Map에 저장
		List<AiPerformanceCandidateDto> verifiedList = aiRecommendRepositoryCustom.findByIds(pickedIds);
		Map<Long, AiPerformanceCandidateDto> verifiedMap = new HashMap<>();
		for (AiPerformanceCandidateDto dto : verifiedList) {
			verifiedMap.put(dto.getPerformanceId(), dto);
		}
		
		// AI 추천 순서대로 최종 응답 리스트 조립
		List<AiRecommendResponse.Item> items = new ArrayList<>();
		for (AiRawResultDto.AiPick pick : aiResult.getPicks()) {
			if(items.size() >= MAX_RECOMMEND_COUNT) {
				break;
			}
			
			
			Long id = pick.getPerformanceId();
			if (id== null) {
				continue;
			}
			
			AiPerformanceCandidateDto verified = verifiedMap.get(id);
			if(verified == null) {
				continue; // ai가 없는 id 지어낸 경우 무시
			}
			
			AiRecommendResponse.Item item = new AiRecommendResponse.Item(
					verified.getPerformanceId(),
					verified.getTitle(),
					verified.getCategory(),
					verified.getRegion(),
					verified.getVenue(),
					verified.getPrice(),
					verified.getPosterUrl(),
					pick.getReason(),
					verified.getStartDate(),
			        verified.getEndDate()
			);
			items.add(item);
		}
		
		// 검증 통과한 공연 하나도 없으면 대체 응답 반환
		if(items.isEmpty()) {
			return buildFallBackResponse(companion, candidates);
		}
		
		// 요약 문구 정리 후 최종 응답 반환
		String summary = aiResult.getSummary();
		if (summary == null || summary.isBlank()) {
			summary = companion.getLabel() + " 함께 즐기기 좋은 K-PASS 맞춤 공연입니다.";
		}
		
		return new AiRecommendResponse(summary, items);
	}
	
	private AiRawResultDto callAndParseAi(String prompt) {
		try {
			String rawJson = aiClient.requestJsonCompletion(prompt);
			String cleanedJson = removeMarkdownCodeBlock(rawJson);
			
			return objectMapper.readValue(cleanedJson, AiRawResultDto.class);
		} catch (Exception e) {
			log.warn("AI 호출 또는 JSON 파싱실패 - 기본 추천으로 전환합니다. 원인 = {}", e.getMessage());
			return null;
		}
	}
	
	// AI가 붙이는 json....제거
	private String removeMarkdownCodeBlock(String raw) {
		if (raw == null) {
			return "";
		}
		
		String text = raw.trim();
		
		if(text.startsWith("```json")) {
			text = text.substring(7);
		}
		else if(text.startsWith("```")) {
			text = text.substring(3);
		}
		
		if(text.endsWith("```")) {
			text = text.substring(0, text.length() - 3);
		}
		
		return text.trim();
	}
	
	// AI 장애 시 조건 일치 후보 중 인기순 상위 3편 반환
	private AiRecommendResponse buildFallBackResponse(
			CompanionType companion,
			List<AiPerformanceCandidateDto> candidates) {
		
		List<AiRecommendResponse.Item> fallbackItems = new ArrayList<>();
		for (int i=0; i<candidates.size() && i<MAX_RECOMMEND_COUNT; i++) {
			AiPerformanceCandidateDto c = candidates.get(i);
			String defaultReason = companion.getLabel() + " 함께 관리하기 좋은 조건 맞춤형 추천 공연입니다.";
			
			AiRecommendResponse.Item item = new AiRecommendResponse.Item(
					c.getPerformanceId(),
					c.getTitle(),
					c.getCategory(),
					c.getRegion(),
					c.getVenue(),
					c.getPrice(),
					c.getPosterUrl(),
					defaultReason,
					c.getStartDate(),
			        c.getEndDate()
			);
			fallbackItems.add(item);
		}
		
		return new AiRecommendResponse(
				"선택하신 지역, 예산, 장르 조건에 가장 잘 맞는 K-PASS 추천 공연을 골라드렸습니다.",
				fallbackItems
		);
	}
	
	
}
