package com.example.kpass.domain.ai.dto;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class AiRawResultDto {
	// gemini가 반환한 순순 JSON응답을 위한 것
	
	private String summary;
	private List<AiPick> picks;
	
	@Getter
	@NoArgsConstructor
	@AllArgsConstructor
	public static class AiPick {
		private Long performanceId;
		private String reason;
	}
	
}
