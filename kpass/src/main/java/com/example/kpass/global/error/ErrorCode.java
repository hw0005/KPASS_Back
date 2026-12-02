package com.example.kpass.global.error;

import org.springframework.http.HttpStatus;

import lombok.Getter;

@Getter
public enum ErrorCode {
	// Common
    INVALID_INPUT_VALUE(HttpStatus.BAD_REQUEST, "C001", "적절하지 않은 요청 값입니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "C002", "서버 내부 오류가 발생했습니다."),

    // Member
    DUPLICATE_EMAIL(HttpStatus.BAD_REQUEST, "M001", "이미 사용 중인 이메일입니다."),
    DUPLICATE_NICKNAME(HttpStatus.BAD_REQUEST, "M002", "이미 사용 중인 닉네임입니다."),
    MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND, "M003", "존재하지 않는 회원입니다."),
	INVALID_PASSWORD(HttpStatus.BAD_REQUEST, "M004", "비밀번호가 불일치합니다."),
	
	UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "A001", "로그인이 필요한 서비스입니다."),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "A002", "유효하지 않거나 만료된 토큰입니다."),
    LOGGED_OUT_TOKEN(HttpStatus.UNAUTHORIZED, "A003", "로그아웃된 토큰입니다."),
	
	
	// AI
    AI_API_ERROR(HttpStatus.BAD_GATEWAY, "AI001", "AI 추천 서비스 호출에 실패했습니다."),
    AI_RESPONSE_PARSE_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "AI002", "AI 응답 처리 중 오류가 발생했습니다.");
	
    private final HttpStatus status;
    private final String code;
    private final String message;

    ErrorCode(HttpStatus status, String code, String message) {
        this.status = status;
        this.code = code;
        this.message = message;
    }
}
