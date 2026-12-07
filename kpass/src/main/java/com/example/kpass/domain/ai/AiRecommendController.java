package com.example.kpass.domain.ai;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.kpass.domain.ai.dto.AiRecommendRequest;
import com.example.kpass.domain.ai.dto.AiRecommendResponse;
import com.example.kpass.domain.ai.service.AiRecommendService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/ai")
@RequiredArgsConstructor
public class AiRecommendController {
	
	private final AiRecommendService aiRecommendService;
	
	@PostMapping("/recommend")
	public ResponseEntity<AiRecommendResponse> recommend(
			@RequestBody AiRecommendRequest request) {
		AiRecommendResponse response = aiRecommendService.recommend(request);
		return ResponseEntity.ok(response);
	}
	
	
}
