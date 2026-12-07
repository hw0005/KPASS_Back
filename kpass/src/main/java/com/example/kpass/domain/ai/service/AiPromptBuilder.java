package com.example.kpass.domain.ai.service;

import java.util.List;

import org.springframework.stereotype.Component;

import com.example.kpass.domain.ai.dto.AiPerformanceCandidateDto;
import com.example.kpass.domain.ai.dto.CompanionType;
import com.example.kpass.global.error.BusinessException;
import com.example.kpass.global.error.ErrorCode;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class AiPromptBuilder {

	private final ObjectMapper objectMapper;
	
	public String buildRecommendPrompt(
			CompanionType companion,
			String region,
			Integer maxPrice,
			String category,
			List<AiPerformanceCandidateDto> candidates) {
		
		String candidatesJson = toJson(candidates);
		
		String regionText = (region != null && !region.isBlank() ? region : "전체");
		String priceText = (maxPrice != null) ? maxPrice + "원 이하" : "상관없음";
		String categoryText = (category != null && !category.isBlank()) ? category : "전체 장르";
		
		
		String instruction =
				"너는 한국 공연 예매 플랫폼 K-PASS의 전문 공연 큐레이터다.\n"
                + "아래 [사용자 조건]과 [후보 공연 목록]을 분석해서 가장 잘 어울리는 공연을 최대 3편 선정하라.\n\n"
                + "[규칙]\n"
                + "1. 반드시 [후보 공연 목록]에 존재하는 performanceId만 선택하라. 목록에 없는 ID를 절대 지어내지 마라.\n"
                + "2. 후보 공연이 3편 미만이면 있는 만큼만 선정하라.\n"
                + "3. 마크다운 코드블록(```json)이나 부가 설명 없이 순수 JSON 객체 하나만 반환하라.\n"
                + "4. summary는 전체 추천 한 줄 요약(한국어 1~2문장), reason은 동행자·조건에 맞춘 추천 이유(한국어 1~2문장)로 작성하라.\n\n";
		
		String outputSchema = 
				"[출력 JSON 스키마]\n"
                + "{\n"
                + "  \"summary\": \"전체 추천 요약 문장\",\n"
                + "  \"picks\": [\n"
                + "    {\n"
                + "      \"performanceId\": 1,\n"
                + "      \"reason\": \"추천 이유\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n\n";
		
		String userCondition =
                "[사용자 조건]\n"
                + "- 동행자: " + companion.getLabel() + " (" + companion.getPreferenceGuide() + ")\n"
                + "- 희망 지역: " + regionText + "\n"
                + "- 1인 예산 상한: " + priceText + "\n"
                + "- 희망 장르: " + categoryText + "\n\n";
		
		String candidateSection =
                "[후보 공연 목록 JSON]\n"
                + candidatesJson;

        return instruction + outputSchema + userCondition + candidateSection;
	}
	
	private String toJson(List<AiPerformanceCandidateDto> candidates) {
		try {
			return objectMapper.writeValueAsString(candidates);
		} catch (JacksonException e) {
			throw new BusinessException(ErrorCode.AI_RESPONSE_PARSE_ERROR);
		}
		
	}
	
}
