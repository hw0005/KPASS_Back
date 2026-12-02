package com.example.kpass.global.client.ai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.example.kpass.global.error.BusinessException;
import com.example.kpass.global.error.ErrorCode;

import tools.jackson.databind.JsonNode;
@Component
public class GeminiAiClient implements AiClient {
	
	//AiClient 실체 구현체, 프롬프트 보내고 순수 JSON 문자열만 반환
	
	private final RestClient geminiRestClient;
	private final String apiKey;
	private final String model;
	
	public GeminiAiClient(
			// 추후 결제/지도 등 다른 BEAN 추가되어도 충돌하지 않도록 @Qualifier로 지정
			@Qualifier("geminiRestClient") RestClient geminiRestClient,
			@Value("${ai.gemini.api-key}") String apiKey,
			@Value("${ai.gemini.model:gemini-2.5-flash}") String model
	) {
		this.geminiRestClient = geminiRestClient;
		this.apiKey = apiKey;
		this.model = model;
	}
	
	@Override
	public String requestJsonCompletion(String prompt) {
		// 프롬프트 텍스트 담기
		Map<String, Object> textPart = new HashMap<>();
		textPart.put("text", prompt);
		
		ArrayList partsList = new ArrayList<>();
		partsList.add(textPart);
		
		
		// contents배열 생성
		Map<String, Object> content = new HashMap<>();
		content.put("parts", partsList);
		
		ArrayList contentsList = new ArrayList<>();
		contentsList.add(content);
		
		// Json 응답 형식 옵션 설정
		Map<String, Object> generationConfig = new HashMap<>();
		generationConfig.put("responseMimeType", "application/type");
		generationConfig.put("temperature", 0.4);
		
		// 최종 요청 바디 조립
		Map<String, Object> requestBody = new HashMap<>();
		requestBody.put("contents", contentsList);
		requestBody.put("generationConfig", generationConfig);
		
		// Gemini API POST 요청
		JsonNode response = geminiRestClient.post()
				.uri("/v1beta/models/{model}:generateContent?key={apiKey}", model, apiKey)
				.contentType(MediaType.APPLICATION_JSON)
				.body(requestBody)
				.retrieve()
				.body(JsonNode.class);
		
		if(response == null) {
			throw new BusinessException(ErrorCode.AI_API_ERROR);
		}
		
		
		// 응답 JSON에서 텍스트 결과 추출
		String text = response.path("candidates")
				.path(0)
				.path("content")
				.path("parts")
				.path(0)
				.path("text")
				.asString("");
		
		if(text.isBlank()) {
			throw new BusinessException(ErrorCode.AI_API_ERROR);
		}
		return text;
	}
}
