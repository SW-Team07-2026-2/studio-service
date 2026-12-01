package com.indie.studio.domain.crawl.controller;

import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishRequest;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishResult;
import com.indie.studio.domain.crawl.service.CrawlPublishService;
import com.indie.studio.global.auth.AdminPrincipal;
import com.indie.studio.global.auth.Permission;
import com.indie.studio.global.auth.RequirePermission;
import com.indie.studio.global.client.RecommenderNotifier;
import com.indie.studio.global.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 관리자 화면 보내기 -> 승인 체크한 아티스트, 공연, 앨범, 굿즈를 Catalog, Concert 내부 API 로 묶어 보냄. 하나라도 보내면 추천 전체 동기화를 요청합니다. */
@RestController
public class CrawlPublishController {

    private final CrawlPublishService crawlPublishService;
    private final RecommenderNotifier recommender;

    public CrawlPublishController(CrawlPublishService crawlPublishService, RecommenderNotifier recommender) {
        this.crawlPublishService = crawlPublishService;
        this.recommender = recommender;
    }

    /**
     * dryRun=true 면 보낼 것, 문제, 기다리는 것만 돌려줍니다. 아니면 limit 건까지 보내고 remaining 이 0 이 될 때까지 다시 부릅니다.
     * 권한은 단계마다 - 아티스트, 앨범, 굿즈는 PRODUCT, 공연은 CONCERT (없는 단계는 problems). 둘 다 없으면 404.
     * 409 CRAWL_PUBLISH_BUSY = 다른 관리자가 보내는 중
     *
     * @param request 방식(CHAIN, CATEGORY), 고른 아티스트 후보 ID 또는 종류, 미리 보기 여부, 이번 묶음 건수
     * @param admin 요청한 관리자와 권한 정보
     */
    @PostMapping("/api/studio/crawl/publish")
    @RequirePermission(Permission.SELF)
    public ApiResponse<PublishResult> publish(@Valid @RequestBody PublishRequest request,
                                              @RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        PublishResult result = crawlPublishService.publish(request, admin);
        if (!result.dryRun() && result.items().stream().anyMatch(i -> Boolean.TRUE.equals(i.ok()))) recommender.sync();
        return ApiResponse.onSuccess(result);
    }
}
