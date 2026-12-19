//package com.example.kpass.domain.payment;
//
//import java.util.HashMap;
//import java.util.Map;
//
//import org.springframework.context.annotation.Profile;
//import org.springframework.web.bind.annotation.PathVariable;
//import org.springframework.web.bind.annotation.PostMapping;
//import org.springframework.web.bind.annotation.RequestBody;
//import org.springframework.web.bind.annotation.RequestMapping;
//import org.springframework.web.bind.annotation.RestController;
//
//@Profile("loadtest")
//@RestController
//@RequestMapping("/mock-toss")
//public class MockTossController {
//
//	@PostMapping("/confirm")
//    public Map<String, Object> mockConfirm(@RequestBody Map<String, Object> body) throws InterruptedException {
//        Thread.sleep(1000); // 토스 API 1초 지연
//        Map<String, Object> response = new HashMap<>();
//        response.put("method", "카드");
//        return response;
//    }
//
//    @PostMapping("/{paymentKey}/cancel")
//    public void mockCancel(@PathVariable String paymentKey) {
//        // 보상 트랜잭션 호출 시 200 OK 반환
//    }
//}

// k6 위한 테스트
