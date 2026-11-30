package com.indie.studio.domain.crawl.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 크롤러 <-> Studio 공연 후보. 크롤러 쪽 본문은 Catalog 수집 계약과 같이 snake_case 입니다 */
public final class CrawlDtos {

    private CrawlDtos() {}

    /** POST /internal/crawl/concerts - 한 요청 최대 100건 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ConcertBatch(@NotEmpty @Size(max = 100) List<@Valid @NotNull ConcertItem> items) {}

    /** concert - 크롤러가 모은 공연 값 (모양은 크롤러 계약 문서). Studio 는 그대로 보관해 관리자 화면에 보여 줍니다 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ConcertItem(@NotBlank @Size(max = 32) String source,
                              @NotBlank @Size(max = 128) String externalId,
                              @Size(max = 128) String sourceHash,
                              @NotNull JsonNode concert) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ItemResult(String externalId, long id, Result result) {
        /** REVIEWED - 관리자가 이미 처리한 후보라 바꾸지 않음, CHANGED - 등록한 공연이 출처에서 바뀌어 관리자 확인으로 (공연만) */
        public enum Result { CREATED, UPDATED, UNCHANGED, REVIEWED, CHANGED }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record BatchResult(List<ItemResult> items) {}

    /** GET /internal/crawl/reviewed - 관리자가 처리한 후보 (대기 중인 것은 뺌). 크롤러가 실행 처음에 한 번 불러 거절한 것은 다시 찾지 않음 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Reviewed(List<ReviewedKey> concerts, List<ReviewedKey> artists, List<ReviewedKey> albums) {}

    /** status - REJECTED, APPROVED (공연은 CHANGED 도: 등록한 뒤 출처에서 바뀜) */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ReviewedKey(String source, String externalId, String status) {}

    /** 관리자 화면 (camelCase) */
    /** previous - CHANGED 일 때 등록(또는 마지막 확인) 때의 값, 그 밖에는 null. staged - 승인 체크한 등록 본문 (없으면 null) */
    public record CandidateView(long id, String source, String externalId, String status, JsonNode concert, JsonNode previous,
                                Instant receivedAt, Long reviewedBy, Instant reviewedAt, Long concertId,
                                JsonNode staged, Long stagedBy, Instant stagedAt) {}

    /**
     * POST /internal/crawl/catalog/artists, albums - 한 요청 최대 500건. 항목은 Catalog 수집 계약 그대로 (snake_case)이고
     * 앨범만 artist_id 대신 artist_ref: { source, external_id } (크롤러는 Catalog id 를 모름, 승인할 때 Studio 가 바꿈).
     * 항목 안의 값 검사는 승인할 때 Catalog 가 합니다.
     */
    public record CatalogBatch(@NotEmpty @Size(max = 500) List<@NotNull ObjectNode> items) {}

    /** 관리자 화면 (camelCase) - item 은 받은 항목 그대로, catalogId 가 있으면 이미 Catalog 에 있는 것의 변경, staged 는 승인 체크한 항목 (없으면 null) */
    public record CatalogCandidateView(long id, String type, String source, String externalId, String status, JsonNode item,
                                       Instant receivedAt, Long reviewedBy, Instant reviewedAt, Long catalogId, String lastError,
                                       JsonNode staged, Long stagedBy, Instant stagedAt) {}

    /** 여러 건 승인 - 아티스트부터 처리합니다 */
    public record ApproveMany(@NotEmpty @Size(max = 100) List<@NotNull @Positive Long> ids) {}

    /** 여러 건 승인 결과 - 실패한 것은 code, message (나머지는 계속 처리) */
    public record ApproveResult(long id, boolean approved, Long catalogId, String code, String message) {}

    /** 여러 건 승인 체크 - 받은 값 그대로 */
    public record StageMany(@NotEmpty @Size(max = 100) List<@NotNull @Positive Long> ids) {}

    /** 여러 건 승인 체크 결과 - 실패한 것은 code, message (나머지는 계속 처리) */
    public record StageResult(long id, boolean staged, String code, String message) {}

    /** 보내는 차례 - 아티스트 -> 공연 -> 앨범 -> 굿즈 (굿즈는 아티스트 후보 안의 굿즈) */
    public enum PublishStep { ARTIST, CONCERT, ALBUM, GOODS }

    /**
     * 승인 체크한 것 보내기.
     *
     * @param mode CHAIN - 고른 아티스트와 그 공연, 앨범, 굿즈 / CATEGORY - 고른 종류의 체크한 것 전부
     * @param artistCandidateIds CHAIN 에서 고른 아티스트 후보 ID
     * @param categories CATEGORY 에서 보낼 종류 (비우면 전부)
     * @param dryRun true 면 검사만 하고 보내지 않음
     * @param limit 이번 요청에서 보낼 최대 건수 (기본 20)
     */
    public record PublishRequest(@NotNull Mode mode,
                                 @Size(max = 200) List<@NotNull @Positive Long> artistCandidateIds,
                                 @Size(max = 4) List<@NotNull PublishStep> categories,
                                 boolean dryRun,
                                 @Min(1) @Max(50) Integer limit) {
        public enum Mode { CHAIN, CATEGORY }
    }

    /**
     * 보낼 것 또는 보낸 결과 한 건.
     *
     * @param step 차례
     * @param candidateId 후보 ID (굿즈는 아티스트 후보 ID)
     * @param name 이름 또는 제목
     * @param notes 보내기 전 확인할 것 (막지는 않음) 또는 문제, 기다리는 이유
     * @param ok 보낸 결과 (보내기 전이면 null)
     * @param targetId 보낸 뒤 Catalog 아티스트, 앨범 id 또는 Concert 공연 id
     * @param code 실패 코드
     * @param message 실패 사유
     */
    public record PublishItem(PublishStep step, long candidateId, String name, List<String> notes, Boolean ok, Long targetId,
                              String code, String message) {}

    /**
     * 보내기 결과.
     *
     * @param dryRun 검사만 했는지
     * @param items 보낼 것 (dryRun) 또는 이번에 보낸 결과
     * @param problems 값이 모자라거나 틀린 것 - 하나라도 있으면 아무것도 보내지 않음
     * @param waiting 앞 차례(라인업 아티스트 등)가 준비되지 않아 이번 묶음에서 빠진 것
     * @param remaining 이번 요청 뒤 남은 보낼 것 수 (0 이 될 때까지 다시 부름)
     * @param stopped 문제나 실패로 멈췄는지
     */
    public record PublishResult(boolean dryRun, List<PublishItem> items, List<PublishItem> problems, List<PublishItem> waiting,
                                int remaining, boolean stopped) {}
}
