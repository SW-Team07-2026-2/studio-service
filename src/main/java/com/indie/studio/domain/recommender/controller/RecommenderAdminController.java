package com.indie.studio.domain.recommender.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.indie.studio.global.auth.Permission;
import com.indie.studio.global.auth.RequirePermission;
import com.indie.studio.global.client.RecommenderNotifier;
import com.indie.studio.global.common.response.ApiResponse;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpMethod;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 추천 관리 (마스터) - 관리자 화면 -> Studio -> 관리자 터널 -> ai-service /api/recommender/admin.
 * ai-service 응답 JSON 을 result 에 그대로 담습니다. 학습은 끝날 때까지 기다립니다 (app.recommender.read-timeout-ms).
 */
@RestController
@RequestMapping("/api/studio/recommender")
public class RecommenderAdminController {

    private static final String ADMIN = "/api/recommender/admin";

    private final RecommenderNotifier recommender;

    public RecommenderAdminController(RecommenderNotifier recommender) {
        this.recommender = recommender;
    }

    /** 색인 준비 여부, 종류별 건수, 스냅샷 버전, 마지막 동기화와 백업 시각 */
    @GetMapping("/status")
    @RequirePermission(Permission.RECOMMENDER)
    public ApiResponse<JsonNode> status() {
        return ApiResponse.onSuccess(recommender.admin(HttpMethod.GET, ADMIN + "/status"));
    }

    /**
     * 자체 학습 (NumPy BPR) 뒤 색인 교체와 Redis 스냅샷 전파 - 범위는 ai-service 와 같습니다.
     *
     * @param epochs 학습 반복 수 (1~100)
     * @param lr 학습률 (0 초과 1 이하)
     * @param alpha 텍스트 투영 벡터와 학습 결과의 혼합 비율 (0~1)
     */
    @PostMapping("/train")
    @RequirePermission(Permission.RECOMMENDER)
    public ApiResponse<JsonNode> train(@RequestParam(defaultValue = "20") @Min(1) @Max(100) int epochs,
                                       @RequestParam(defaultValue = "0.05") @DecimalMin(value = "0", inclusive = false) @DecimalMax("1") double lr,
                                       @RequestParam(defaultValue = "0.55") @DecimalMin("0") @DecimalMax("1") double alpha) {
        return ApiResponse.onSuccess(recommender.admin(HttpMethod.POST,
                ADMIN + "/train?epochs=" + epochs + "&lr=" + lr + "&alpha=" + alpha));
    }

    /** Redis 중앙 스냅샷을 즉시 다시 읽기 - 스냅샷이 없으면 ai-service 404 */
    @PostMapping("/reload-artifact")
    @RequirePermission(Permission.RECOMMENDER)
    public ApiResponse<JsonNode> reloadArtifact() {
        return ApiResponse.onSuccess(recommender.admin(HttpMethod.POST, ADMIN + "/reload-artifact"));
    }

    /** Redis 에서 바뀐 회원 취향 벡터를 Member DB 로 즉시 백업 */
    @PostMapping("/flush-writeback")
    @RequirePermission(Permission.RECOMMENDER)
    public ApiResponse<JsonNode> flushWriteback() {
        return ApiResponse.onSuccess(recommender.admin(HttpMethod.POST, ADMIN + "/flush-writeback"));
    }

    /** 전 카테고리 인기 목록 캐시 초기화 */
    @PostMapping("/cache/clear")
    @RequirePermission(Permission.RECOMMENDER)
    public ApiResponse<JsonNode> clearCache() {
        return ApiResponse.onSuccess(recommender.admin(HttpMethod.POST, ADMIN + "/cache/clear"));
    }
}
