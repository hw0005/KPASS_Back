package com.example.kpass.global.client.ai;

/**
 * DDD의존성 역전 원칙 적용 위한 인터페이스
 * domain.ai 서비스는 Gemini의 구체적인 API 스펙 모름.
 * 나중에 OpentAI나 Claude로 교체해도구현체만 바꾸면 수정 X
 */
public interface AiClient {
	
	String requestJsonCompletion(String prompt);
}
