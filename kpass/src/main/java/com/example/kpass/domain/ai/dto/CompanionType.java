package com.example.kpass.domain.ai.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
public enum CompanionType {
	
	// 동행자 유형 별로 한글 라벨과 AI에게 알려줄 추천 기준
	ALONE("혼자", "몰입감 높은 스토리, 연출 완성도, 깊은 여운이 남는 공연"),
	COUPLE("연인", "로맨틱한 분위기, 데이트하기 좋은 화제성, 감성적인 무대"),
	PARENTS("부모님", " 호불호 없는 대중적 감동, 웅장한 무대, 편안하고 품격 있는 관람"),
	FRIENDS("친구", "에너지 넘치는 현장감, 신나는 분위기, 함께 즐기기 좋은 재미");
	
	private final String label;
	private final String preferenceGuide;
	
	CompanionType(String label, String preferenceGuide) {
        this.label = label;
        this.preferenceGuide = preferenceGuide;
    }

    public static CompanionType findByCode(String code) {
        if (code == null || code.isBlank()) {
            return FRIENDS;
        }

        String upperCode = code.trim().toUpperCase();
        for (CompanionType type : CompanionType.values()) {
            if (type.name().equals(upperCode)) {
                return type;
            }
        }
        return FRIENDS;
    }
	
	

}
