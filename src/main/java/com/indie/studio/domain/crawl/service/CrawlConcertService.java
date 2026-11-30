package com.indie.studio.domain.crawl.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.indie.studio.domain.crawl.dto.CrawlDtos.CandidateView;
import com.indie.studio.domain.crawl.dto.CrawlDtos.ConcertItem;
import com.indie.studio.domain.crawl.dto.CrawlDtos.ItemResult;
import com.indie.studio.domain.crawl.dto.CrawlDtos.ReviewedKey;
import com.indie.studio.domain.crawl.entity.CrawlConcertEntity;
import com.indie.studio.domain.crawl.exception.CrawlErrorCode;
import com.indie.studio.domain.crawl.repository.CrawlConcertRepository;
import com.indie.studio.domain.image.ImageGuard;
import com.indie.studio.global.auth.AdminPrincipal;
import com.indie.studio.global.client.ServiceClient;
import com.indie.studio.global.client.ServiceClient.Target;
import com.indie.studio.global.common.exception.GeneralException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * 수집한 공연 후보를 저장하고 관리자가 보완한 값으로 Concert에 등록합니다.
 * 등록 후 출처가 바뀌면 CHANGED로 표시해 관리자가 수정과 변경 공지를 확인하도록 합니다.
 * 승인 체크(stage) -> 보내기(CrawlPublishService 가 라인업을 Catalog id 로 바꿔 publish 를 부름)로 묶어 보낼 수도 있습니다.
 */
@Service
public class CrawlConcertService {

    private static final Logger log = LoggerFactory.getLogger(CrawlConcertService.class);
    /** 라인업 복제를 기다리는 횟수 - 기다림은 lagWaitMs, 2배씩 (기본 1+2+4+8 = 15초) */
    private static final int LAG_RETRIES = 4;

    private final CrawlConcertRepository candidates;
    private final ServiceClient serviceClient;
    private final ImageGuard images;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long lagWaitMs;

    /**
     * @param lagWaitMs Catalog 에 막 넣은 아티스트가 Concert 에 복제(artist.updated)되기를 처음 기다리는 시간
     */
    public CrawlConcertService(CrawlConcertRepository candidates, ServiceClient serviceClient, ImageGuard images, ObjectMapper objectMapper,
                               Clock clock, @Value("${app.crawl.publish-lag-wait-ms:1000}") long lagWaitMs) {
        this.candidates = candidates;
        this.serviceClient = serviceClient;
        this.images = images;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.lagWaitMs = lagWaitMs;
    }

    /**
     * 공연 후보 수집 항목을 저장하고 항목별 결과를 반환합니다.
     *
     * @param items 수집 후보 항목 목록
     */
    @Transactional
    public List<ItemResult> receive(List<ConcertItem> items) {
        List<ItemResult> results = new ArrayList<>();
        for (ConcertItem item : items) {
            String payload = item.concert().toString();
            CrawlConcertEntity found = candidates.findBySourceAndExternalId(item.source(), item.externalId()).orElse(null);
            ItemResult.Result result;
            if (found == null) {
                found = candidates.save(new CrawlConcertEntity(item.source(), item.externalId(), item.sourceHash(), payload, clock.instant()));
                result = ItemResult.Result.CREATED;
            } else if (found.getStatus() == CrawlConcertEntity.Status.REJECTED) {
                result = ItemResult.Result.REVIEWED;
            } else if (item.sourceHash() != null && item.sourceHash().equals(found.getSourceHash())) {
                result = ItemResult.Result.UNCHANGED;
            } else if (found.getStatus() != CrawlConcertEntity.Status.PENDING) {   // 등록한 공연이 바뀜 (APPROVED, CHANGED)
                found.changed(item.sourceHash(), payload, clock.instant());
                result = ItemResult.Result.CHANGED;
            } else {
                found.received(item.sourceHash(), payload, clock.instant());
                result = ItemResult.Result.UPDATED;
            }
            results.add(new ItemResult(item.externalId(), found.getId(), result));
        }
        return results;
    }

    /**
     * 공연 후보 목록을 조회합니다.
     *
     * @param status 조회할 후보 상태
     * @param staged true 면 승인 체크한 것만, false 면 안 한 것만, null 이면 전부
     * @param beforeId 이 ID보다 이전 항목부터 조회
     * @param size 페이지당 조회 개수
     */
    @Transactional(readOnly = true)
    public List<CandidateView> list(CrawlConcertEntity.Status status, Boolean staged, Long beforeId, int size) {
        return candidates.page(status, staged, beforeId, PageRequest.of(0, size)).stream().map(this::view).toList();
    }

    /** 공연 후보 검수 완료 후보를 조회합니다. */
    @Transactional(readOnly = true)
    public List<ReviewedKey> reviewed() {
        return candidates.reviewed(CrawlConcertEntity.Status.PENDING).stream()
                .map(r -> new ReviewedKey(r.getSource(), r.getExternalId(), r.getStatus().name())).toList();
    }

    /**
     * Concert 호출은 트랜잭션 밖 - 결과를 받은 뒤 상태만 바꿉니다
     *
     * @param id 공연 후보 ID
     * @param concert 검수한 공연 등록 본문
     * @param admin 요청한 관리자와 권한 정보
     */
    public JsonNode approve(long id, ObjectNode concert, AdminPrincipal admin) {
        CrawlConcertEntity candidate = pending(id);
        concert.put("source", candidate.getSource());
        concert.put("externalId", candidate.getExternalId());
        images.importConcertImages(concert);   // KOPIS 포스터, 소개 이미지 -> 우리 버킷 (못 받으면 400 - 관리자가 직접 올림)
        JsonNode created = serviceClient.send(Target.CONCERT, HttpMethod.POST, "/internal/admin/concerts", concert, admin);
        candidate.approved(created.path("id").asLong(), admin.id(), clock.instant());
        candidate.unstaged();   // 바로 등록했으면 승인 체크는 필요 없음
        candidates.save(candidate);
        return created;
    }

    /**
     * 승인 체크 - Concert 로는 보내지 않고 등록 본문만 저장합니다 (보내기에서 묶어서 보냄).
     * 라인업은 artistIds(Catalog id) 또는 lineupRefs([{ artistId } | { candidateId: 아티스트 후보 ID }]) - 후보는 보낼 때 Catalog id 로 바꿉니다.
     * KOPIS 포스터, 소개 이미지는 지금 우리 버킷으로 옮깁니다.
     *
     * @param id 공연 후보 ID
     * @param concert 공연 등록 본문 (공연 등록과 같은 모양)
     * @param admin 요청한 관리자와 권한 정보
     */
    public CandidateView stage(long id, ObjectNode concert, AdminPrincipal admin) {
        CrawlConcertEntity candidate = pending(id);
        List<String> problems = StagedChecks.concertProblems(concert);
        if (!problems.isEmpty()) throw new GeneralException(CrawlErrorCode.CRAWL_STAGE_INVALID, String.join(", ", problems));
        concert.put("source", candidate.getSource());
        concert.put("externalId", candidate.getExternalId());
        images.importConcertImages(concert);
        candidate.staged(concert.toString(), admin.id(), clock.instant());
        return view(candidates.save(candidate));
    }

    /**
     * 승인 체크 풀기
     *
     * @param id 공연 후보 ID
     */
    @Transactional
    public CandidateView unstage(long id) {
        CrawlConcertEntity candidate = candidates.findById(id).orElseThrow(() -> new GeneralException(CrawlErrorCode.CRAWL_CONCERT_NOT_FOUND));
        candidate.unstaged();
        return view(candidate);
    }

    /**
     * 보내기 - 승인 체크한 등록 본문 (라인업은 부르는 쪽이 Catalog id 로 바꿔 줌)
     *
     * @param id 공연 후보 ID
     * @param artistIds 라인업 Catalog 아티스트 ID (순서대로, 첫 팀이 헤드라이너)
     * @param admin 요청한 관리자와 권한 정보
     * @return Concert 공연 ID
     */
    public long publish(long id, List<Long> artistIds, AdminPrincipal admin) {
        CrawlConcertEntity candidate = candidates.findById(id).orElseThrow(() -> new GeneralException(CrawlErrorCode.CRAWL_CONCERT_NOT_FOUND));
        if (candidate.getStatus() != CrawlConcertEntity.Status.PENDING || candidate.getStagedJson() == null) {
            throw new GeneralException(CrawlErrorCode.CRAWL_STAGE_CHANGED);
        }
        ObjectNode body = (ObjectNode) json(candidate, candidate.getStagedJson());
        body.remove("lineupRefs");
        body.set("artistIds", objectMapper.valueToTree(artistIds));
        body.put("source", candidate.getSource());
        body.put("externalId", candidate.getExternalId());
        images.importConcertImages(body);   // 체크할 때 옮겨 둔 주소 - 확인만
        long concertId = register(body, admin);
        candidate.approved(concertId, admin.id(), clock.instant());
        candidate.unstaged();
        candidates.save(candidate);
        log.info("crawl_concert_published id={} concert_id={} artists={}", id, concertId, artistIds);
        return concertId;
    }

    /** 승인 체크한 등록 본문 (보내기 계획용) - 체크 안 했으면 null */
    JsonNode stagedBody(CrawlConcertEntity candidate) {
        return candidate.getStagedJson() == null ? null : json(candidate, candidate.getStagedJson());
    }

    /**
     * Concert 등록. 409 + concertId = 앞서 등록됐지만 응답을 못 받은 것 (같은 출처 키) -> 그 공연으로.
     * 400 + artistIds = 막 넣은 아티스트가 아직 Concert 에 복제되지 않음 -> 잠깐 기다렸다 다시.
     */
    private long register(ObjectNode body, AdminPrincipal admin) {
        for (int attempt = 0; ; attempt++) {
            try {
                return serviceClient.send(Target.CONCERT, HttpMethod.POST, "/internal/admin/concerts", body, admin).path("id").asLong();
            } catch (GeneralException e) {
                int status = e.getErrorCode().getStatus().value();
                Object existing = e.getData().get("concertId");
                if (status == 409 && existing != null) return existing instanceof JsonNode n ? n.asLong() : Long.parseLong(String.valueOf(existing));
                if (status != 400 || !e.getData().containsKey("artistIds") || attempt >= LAG_RETRIES) throw e;
                log.info("crawl_concert_lineup_lag externalId={} attempt={} missing={}", body.path("externalId").asText(), attempt + 1,
                        e.getData().get("artistIds"));
                try {
                    Thread.sleep(lagWaitMs << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * 바뀐 공연을 반영했음 - 공연 수정, 변경 공지는 관리자가 따로 합니다 (화면은 previous 와 concert 를 비교해 보여 줌)
     *
     * @param id 공연 후보 ID
     * @param admin 요청한 관리자와 권한 정보
     */
    @Transactional
    public CandidateView changeChecked(long id, AdminPrincipal admin) {
        CrawlConcertEntity candidate = candidates.findById(id).orElseThrow(() -> new GeneralException(CrawlErrorCode.CRAWL_CONCERT_NOT_FOUND));
        if (candidate.getStatus() != CrawlConcertEntity.Status.CHANGED) throw new GeneralException(CrawlErrorCode.CRAWL_CONCERT_REVIEWED);
        candidate.changeChecked(admin.id(), clock.instant());
        return view(candidate);
    }

    /**
     * 공연 후보 후보를 적재하지 않도록 처리합니다.
     *
     * @param id 공연 후보 ID
     * @param admin 요청한 관리자와 권한 정보
     */
    @Transactional
    public CandidateView reject(long id, AdminPrincipal admin) {
        CrawlConcertEntity candidate = pending(id);
        candidate.rejected(admin.id(), clock.instant());
        return view(candidate);
    }

    private CrawlConcertEntity pending(long id) {
        CrawlConcertEntity candidate = candidates.findById(id).orElseThrow(() -> new GeneralException(CrawlErrorCode.CRAWL_CONCERT_NOT_FOUND));
        if (candidate.getStatus() != CrawlConcertEntity.Status.PENDING) throw new GeneralException(CrawlErrorCode.CRAWL_CONCERT_REVIEWED);
        return candidate;
    }

    private CandidateView view(CrawlConcertEntity c) {
        return new CandidateView(c.getId(), c.getSource(), c.getExternalId(), c.getStatus().name(), json(c, c.getPayloadJson()),
                c.getPreviousJson() == null ? null : json(c, c.getPreviousJson()), c.getReceivedAt(), c.getReviewedBy(), c.getReviewedAt(),
                c.getConcertId(), stagedBody(c), c.getStagedBy(), c.getStagedAt());
    }

    private JsonNode json(CrawlConcertEntity c, String text) {
        try {
            return objectMapper.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("crawl_concert " + c.getId() + " payload", e);   // 받을 때 JSON 으로 받아 저장해 일어나지 않음
        }
    }
}
