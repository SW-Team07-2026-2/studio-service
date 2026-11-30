package com.indie.studio.domain.crawl.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishItem;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishRequest;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishRequest.Mode;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishResult;
import com.indie.studio.domain.crawl.dto.CrawlDtos.PublishStep;
import com.indie.studio.domain.crawl.entity.CrawlCatalogEntity;
import com.indie.studio.domain.crawl.entity.CrawlCatalogEntity.Status;
import com.indie.studio.domain.crawl.entity.CrawlCatalogEntity.Type;
import com.indie.studio.domain.crawl.entity.CrawlConcertEntity;
import com.indie.studio.domain.crawl.exception.CrawlErrorCode;
import com.indie.studio.domain.crawl.repository.CrawlCatalogRepository;
import com.indie.studio.domain.crawl.repository.CrawlConcertRepository;
import com.indie.studio.global.auth.AdminPrincipal;
import com.indie.studio.global.auth.Permission;
import com.indie.studio.global.client.ServiceClient;
import com.indie.studio.global.client.ServiceClient.Target;
import com.indie.studio.global.common.exception.CommonErrorCode;
import com.indie.studio.global.common.exception.GeneralException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 승인 체크한 아티스트, 공연, 앨범, 굿즈를 차례로 Catalog, Concert 에 보냅니다.
 * 부를 때마다 DB 에서 계획을 다시 세우므로 멈춘 곳부터 이어집니다 (화면은 remaining 이 0 이 될 때까지 다시 부름).
 * CHAIN - 고른 아티스트마다 아티스트 -> 그 팀이 들어간 공연 -> 앨범 -> 굿즈. CATEGORY - 아티스트 전부 -> 공연 전부 -> 앨범 전부 -> 굿즈 전부.
 * 미리 보기에서 문제가 하나라도 있으면 아무것도 보내지 않고, 보내다 실패하면 그 자리에서 멈춥니다.
 */
@Service
public class CrawlPublishService {

    private static final Logger log = LoggerFactory.getLogger(CrawlPublishService.class);
    private static final int DEFAULT_LIMIT = 20;
    /** 한 요청에서 보내는 시간 - Cloudflare 100초 제한 안에서 응답 */
    private static final Duration BUDGET = Duration.ofSeconds(60);

    private final CrawlCatalogRepository catalog;
    private final CrawlConcertRepository concerts;
    private final CrawlCatalogService catalogService;
    private final CrawlConcertService concertService;
    private final ServiceClient serviceClient;
    private final ObjectMapper objectMapper;
    /** Studio 는 KT 에 하나 - 두 관리자가 동시에 보내 같은 후보를 두 번 보내지 않게 */
    private final ReentrantLock lock = new ReentrantLock();

    public CrawlPublishService(CrawlCatalogRepository catalog, CrawlConcertRepository concerts, CrawlCatalogService catalogService,
                               CrawlConcertService concertService, ServiceClient serviceClient, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.concerts = concerts;
        this.catalogService = catalogService;
        this.concertService = concertService;
        this.serviceClient = serviceClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 미리 보기(dryRun) 또는 보내기 한 묶음.
     *
     * @param request 방식, 고른 아티스트 또는 종류, 미리 보기 여부, 이번 묶음 건수
     * @param admin 요청한 관리자 - 아티스트, 앨범, 굿즈는 PRODUCT, 공연은 CONCERT 권한
     */
    public PublishResult publish(PublishRequest request, AdminPrincipal admin) {
        if (!admin.role().has(Permission.PRODUCT) && !admin.role().has(Permission.CONCERT)) throw new GeneralException(CommonErrorCode.NOT_FOUND);
        if (request.mode() == Mode.CHAIN && (request.artistCandidateIds() == null || request.artistCandidateIds().isEmpty())) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "보낼 아티스트를 고르세요");
        }
        if (!lock.tryLock()) throw new GeneralException(CrawlErrorCode.CRAWL_PUBLISH_BUSY);
        try {
            Plan plan = new Planner(request, admin).plan();
            List<PublishItem> planned = plan.steps.stream().map(s -> s.item(null, null, null, null)).toList();
            if (request.dryRun() || !plan.problems.isEmpty()) {   // 문제가 있으면 보낸 것 없이 문제만
                return new PublishResult(request.dryRun(), request.dryRun() ? planned : List.of(), plan.problems, plan.waiting,
                        plan.steps.size(), !plan.problems.isEmpty());
            }
            return run(plan, request.limit() == null ? DEFAULT_LIMIT : request.limit(), admin);
        } finally {
            lock.unlock();
        }
    }

    private PublishResult run(Plan plan, int limit, AdminPrincipal admin) {
        long started = System.nanoTime();
        List<PublishItem> done = new ArrayList<>();
        int ok = 0;
        boolean stopped = false;
        for (Step step : plan.steps) {
            if (done.size() >= limit || System.nanoTime() - started > BUDGET.toNanos()) break;
            try {
                long target = switch (step.step) {
                    case ARTIST -> catalogService.publishArtist(step.candidateId, admin);
                    case GOODS -> catalogService.publishGoods(step.candidateId, admin);
                    case ALBUM -> catalogService.publishAlbum(step.candidateId, admin);
                    case CONCERT -> concertService.publish(step.candidateId, lineup(step.candidateId), admin);
                };
                done.add(step.item(true, target, null, null));
                ok++;
            } catch (GeneralException e) {
                log.warn("crawl_publish_failed step={} candidate={} code={} message={}", step.step, step.candidateId,
                        e.getErrorCode().getCode(), e.getMessage());
                done.add(step.item(false, null, e.getErrorCode().getCode(), e.getMessage()));
                stopped = true;
                break;
            }
        }
        log.info("crawl_publish_chunk sent={} stopped={} remaining={}", ok, stopped, plan.steps.size() - ok);
        return new PublishResult(false, done, List.of(), plan.waiting, plan.steps.size() - ok, stopped);
    }

    /** 보내기 직전 라인업 - 아티스트 후보는 지금의 Catalog id 로 (앞 단계에서 막 보낸 것 포함) */
    private List<Long> lineup(long concertCandidateId) {
        CrawlConcertEntity c = concerts.findById(concertCandidateId).orElseThrow(() -> new GeneralException(CrawlErrorCode.CRAWL_CONCERT_NOT_FOUND));
        JsonNode body = concertService.stagedBody(c);
        if (body == null) throw new GeneralException(CrawlErrorCode.CRAWL_STAGE_CHANGED);
        Set<Long> ids = new LinkedHashSet<>();
        if (body.hasNonNull("artistIds")) {
            body.get("artistIds").forEach(id -> ids.add(id.asLong()));
            return List.copyOf(ids);
        }
        for (JsonNode ref : body.path("lineupRefs")) {
            if (ref.path("artistId").asLong() > 0) {
                ids.add(ref.get("artistId").asLong());
                continue;
            }
            Long catalogId = catalog.findById(ref.path("candidateId").asLong()).map(CrawlCatalogEntity::getCatalogId).orElse(null);
            if (catalogId == null) {
                throw new GeneralException(CrawlErrorCode.CRAWL_ARTIST_NOT_APPROVED).with("artistCandidateId", ref.path("candidateId").asLong());
            }
            ids.add(catalogId);
        }
        return List.copyOf(ids);
    }

    private record Step(PublishStep step, long candidateId, String name, List<String> notes) {
        PublishItem item(Boolean ok, Long targetId, String code, String message) {
            return new PublishItem(step, candidateId, name, notes, ok, targetId, code, message);
        }
    }

    private record Plan(List<Step> steps, List<PublishItem> problems, List<PublishItem> waiting) {}

    /** 아티스트가 보낼 때 준비됐는지 - READY(Catalog 에 있음), PLANNED(이번 계획에서 먼저 보냄), WAIT, PROBLEM */
    private enum Ready { READY, PLANNED, WAIT, PROBLEM }

    /** 한 번 부를 때의 계획 - 승인 체크한 것과 그 연결만 읽습니다 */
    private final class Planner {

        private final PublishRequest request;
        private final AdminPrincipal admin;
        private final boolean product;
        private final boolean concert;
        private final Map<Long, Optional<CrawlCatalogEntity>> byId = new HashMap<>();
        private final Map<String, Optional<CrawlCatalogEntity>> byKey = new HashMap<>();
        private final Map<Long, Boolean> venues = new HashMap<>();
        private final List<PublishItem> problems = new ArrayList<>();
        private final List<PublishItem> waiting = new ArrayList<>();
        /** 이번 계획에서 ARTIST 단계로 보내는 아티스트 후보 ID */
        private final Set<Long> planned = new LinkedHashSet<>();

        Planner(PublishRequest request, AdminPrincipal admin) {
            this.request = request;
            this.admin = admin;
            this.product = admin.role().has(Permission.PRODUCT);
            this.concert = admin.role().has(Permission.CONCERT);
        }

        Plan plan() {
            List<CrawlCatalogEntity> stagedArtists = catalog.findByTypeAndStagedJsonIsNotNullOrderById(Type.ARTIST);
            stagedArtists.forEach(this::remember);
            List<CrawlCatalogEntity> stagedAlbums = catalog.findByTypeAndStatusAndStagedJsonIsNotNullOrderById(Type.ALBUM, Status.PENDING);
            List<CrawlConcertEntity> stagedConcerts = concerts.findByStatusAndStagedJsonIsNotNullOrderById(CrawlConcertEntity.Status.PENDING);

            List<CrawlCatalogEntity> anchors;   // CHAIN 은 고른 아티스트, CATEGORY 는 체크한 아티스트 전부
            Set<PublishStep> kinds;
            if (request.mode() == Mode.CHAIN) {
                anchors = chosen();
                kinds = EnumSet.allOf(PublishStep.class);
            } else {
                anchors = stagedArtists;
                kinds = request.categories() == null || request.categories().isEmpty() ? EnumSet.allOf(PublishStep.class)
                        : EnumSet.copyOf(request.categories());
            }
            if (kinds.contains(PublishStep.ARTIST)) {
                anchors.stream().filter(a -> a.getStatus() == Status.PENDING && a.getStagedJson() != null).forEach(a -> planned.add(a.getId()));
            }

            Map<Long, List<Step>> concertSteps = new LinkedHashMap<>(), albumSteps = new LinkedHashMap<>();
            List<Step> concertList = new ArrayList<>(), albumList = new ArrayList<>();
            if (kinds.contains(PublishStep.CONCERT)) {
                for (CrawlConcertEntity c : stagedConcerts) {
                    Step step = concertStep(c, anchors);
                    if (step == null) continue;
                    concertList.add(step);
                    concertSteps.computeIfAbsent(anchorOf(c, anchors), k -> new ArrayList<>()).add(step);
                }
            }
            if (kinds.contains(PublishStep.ALBUM)) {
                for (CrawlCatalogEntity album : stagedAlbums) {
                    Step step = albumStep(album, anchors);
                    if (step == null) continue;
                    albumList.add(step);
                    albumSteps.computeIfAbsent(albumAnchor(album, anchors), k -> new ArrayList<>()).add(step);
                }
            }

            List<Step> steps = new ArrayList<>();
            if (request.mode() == Mode.CHAIN) {
                for (CrawlCatalogEntity a : anchors) {
                    if (planned.contains(a.getId())) steps.add(artistStep(a));
                    steps.addAll(concertSteps.getOrDefault(a.getId(), List.of()));
                    steps.addAll(albumSteps.getOrDefault(a.getId(), List.of()));
                    Step goods = goodsStep(a);
                    if (goods != null) steps.add(goods);
                }
            } else {
                for (CrawlCatalogEntity a : anchors) if (planned.contains(a.getId())) steps.add(artistStep(a));
                steps.addAll(concertList);
                steps.addAll(albumList);
                if (kinds.contains(PublishStep.GOODS)) {
                    for (CrawlCatalogEntity a : anchors) {
                        Step goods = goodsStep(a);
                        if (goods != null) steps.add(goods);
                    }
                }
            }
            return new Plan(steps, problems, waiting);
        }

        /** CHAIN 에서 고른 아티스트 - 체크했거나 이미 Catalog 에 있어야 함 (Catalog 에만 있는 팀은 그 팀의 공연, 앨범만 보냄) */
        private List<CrawlCatalogEntity> chosen() {
            List<CrawlCatalogEntity> out = new ArrayList<>();
            for (long id : new LinkedHashSet<>(request.artistCandidateIds())) {
                CrawlCatalogEntity a = artist(id).orElse(null);
                if (a == null) problems.add(new PublishItem(PublishStep.ARTIST, id, null, List.of("아티스트 후보가 없습니다"), null, null, null, null));
                else if (a.getStatus() == Status.REJECTED) problems.add(note(PublishStep.ARTIST, a, "거절한 아티스트입니다"));
                else if (a.getStagedJson() == null && a.getCatalogId() == null) problems.add(note(PublishStep.ARTIST, a, "승인 체크하지 않은 아티스트입니다"));
                else out.add(a);
            }
            out.sort(Comparator.comparing(CrawlCatalogEntity::getId));
            return out;
        }

        private Step artistStep(CrawlCatalogEntity a) {
            List<String> notes = new ArrayList<>();
            if (!product) problems.add(note(PublishStep.ARTIST, a, "상품 관리자 권한이 필요합니다"));
            if (a.getCatalogId() != null) notes.add("Catalog #" + a.getCatalogId() + " 의 값을 바꿈");
            if (CrawlCatalogService.hasGoods(staged(a))) notes.add("굿즈는 마지막 단계에서 따로 보냄");
            changedSince(a.getReceivedAt(), a.getStagedAt(), notes);
            return new Step(PublishStep.ARTIST, a.getId(), name(a), notes);
        }

        /** 굿즈 - 아티스트가 Catalog 에 있거나 이번에 먼저 보낼 때 */
        private Step goodsStep(CrawlCatalogEntity a) {
            if (a.getStagedJson() == null || !CrawlCatalogService.hasGoods(staged(a))) return null;
            Ready ready = ready(a);
            if (ready == Ready.WAIT || ready == Ready.PROBLEM) {
                waiting.add(note(PublishStep.GOODS, a, "아티스트를 먼저 보내야 합니다"));
                return null;
            }
            if (!product) problems.add(note(PublishStep.GOODS, a, "상품 관리자 권한이 필요합니다"));
            String price = StagedChecks.priceProblem(staged(a).path("goods"), a.getCatalogId() != null);
            if (price != null) problems.add(note(PublishStep.GOODS, a, price));
            return new Step(PublishStep.GOODS, a.getId(), name(a), List.of("굿즈 " + staged(a).path("goods").size() + "개"));
        }

        private Step albumStep(CrawlCatalogEntity album, List<CrawlCatalogEntity> anchors) {
            JsonNode item = staged(album);
            long directId = item.path("artist_id").asLong();
            Optional<CrawlCatalogEntity> artist = artistOf(album);
            if (request.mode() == Mode.CHAIN && albumAnchor(album, anchors) == 0L) return null;
            String name = item.path("title").asText(null);
            List<String> notes = new ArrayList<>();
            if (directId <= 0) {
                if (artist.isEmpty()) {
                    problems.add(new PublishItem(PublishStep.ALBUM, album.getId(), name, List.of("artist_ref 의 아티스트 후보가 없습니다"), null, null, null, null));
                    return null;
                }
                Ready ready = ready(artist.get());
                if (ready == Ready.PROBLEM) {
                    problems.add(new PublishItem(PublishStep.ALBUM, album.getId(), name, List.of("아티스트를 거절했습니다 - 앨범도 거절"), null, null, null, null));
                    return null;
                }
                if (ready == Ready.WAIT) {
                    waiting.add(new PublishItem(PublishStep.ALBUM, album.getId(), name,
                            List.of("아티스트 " + name(artist.get()) + " (후보 #" + artist.get().getId() + ") 를 먼저 보내야 합니다"), null, null, null, null));
                    return null;
                }
                notes.add("아티스트 " + name(artist.get()));
            }
            if (!product) problems.add(new PublishItem(PublishStep.ALBUM, album.getId(), name, List.of("상품 관리자 권한이 필요합니다"), null, null, null, null));
            String price = StagedChecks.priceProblem(item.path("physical_albums"), album.getCatalogId() != null);
            if (price != null) problems.add(new PublishItem(PublishStep.ALBUM, album.getId(), name, List.of(price), null, null, null, null));
            changedSince(album.getReceivedAt(), album.getStagedAt(), notes);
            return new Step(PublishStep.ALBUM, album.getId(), name, notes);
        }

        private Step concertStep(CrawlConcertEntity c, List<CrawlCatalogEntity> anchors) {
            JsonNode body = concertService.stagedBody(c);
            String name = body.path("title").asText(null);
            if (request.mode() == Mode.CHAIN && anchorOf(c, anchors) == 0L) return null;
            List<String> bad = new ArrayList<>(StagedChecks.concertProblems(body)), wait = new ArrayList<>(), notes = new ArrayList<>();
            if (!concert) bad.add("공연 관리자 권한이 필요합니다");
            for (JsonNode ref : refs(body)) {
                if (ref.path("artistId").asLong() > 0) continue;
                long candidateId = ref.path("candidateId").asLong();
                CrawlCatalogEntity a = artist(candidateId).orElse(null);
                if (a == null) {
                    bad.add("라인업 아티스트 후보 #" + candidateId + " 가 없습니다");
                    continue;
                }
                switch (ready(a)) {
                    case PROBLEM -> bad.add("라인업 " + name(a) + " (후보 #" + a.getId() + ") 은 거절한 아티스트입니다");
                    case WAIT -> wait.add("라인업 " + name(a) + " (후보 #" + a.getId() + ") 이 아직 Catalog 에 없고 이번 보내기에도 없습니다");
                    case PLANNED -> notes.add("라인업 " + name(a) + " 을 먼저 보냄");
                    case READY -> { }
                }
            }
            if (request.dryRun() && bad.isEmpty() && wait.isEmpty()) {
                long venueId = body.path("venueId").asLong();
                if (!venueExists(venueId)) bad.add("공연장 #" + venueId + " 이 Concert 에 없습니다");
            }
            if (!bad.isEmpty()) {
                problems.add(new PublishItem(PublishStep.CONCERT, c.getId(), name, bad, null, null, null, null));
                return null;
            }
            if (!wait.isEmpty()) {
                waiting.add(new PublishItem(PublishStep.CONCERT, c.getId(), name, wait, null, null, null, null));
                return null;
            }
            changedSince(c.getReceivedAt(), c.getStagedAt(), notes);
            return new Step(PublishStep.CONCERT, c.getId(), name, notes);
        }

        /**
         * 공연이 어느 고른 아티스트 뒤에 갈지 - 라인업 중 이번에 보내는 팀이 있으면 그중 마지막 팀 뒤, 없으면 라인업에 든 첫 고른 팀 뒤.
         * 고른 팀이 라인업에 없으면 0 (CHAIN 에서 빠짐, CATEGORY 는 순서만 쓰지 않음)
         */
        private long anchorOf(CrawlConcertEntity c, List<CrawlCatalogEntity> anchors) {
            JsonNode body = concertService.stagedBody(c);
            Set<Long> candidateIds = new LinkedHashSet<>(), catalogIds = new LinkedHashSet<>();
            for (JsonNode ref : refs(body)) {
                if (ref.path("artistId").asLong() > 0) catalogIds.add(ref.get("artistId").asLong());
                else candidateIds.add(ref.path("candidateId").asLong());
            }
            long first = 0L, last = 0L;
            for (CrawlCatalogEntity a : anchors) {
                boolean in = candidateIds.contains(a.getId()) || (a.getCatalogId() != null && catalogIds.contains(a.getCatalogId()));
                if (!in) continue;
                if (first == 0L) first = a.getId();
                if (planned.contains(a.getId())) last = a.getId();
            }
            return last != 0L ? last : first;
        }

        /** 앨범의 아티스트 (artist_ref 후보, 또는 artist_id 가 같은 고른 팀) - 없으면 0 */
        private long albumAnchor(CrawlCatalogEntity album, List<CrawlCatalogEntity> anchors) {
            long directId = staged(album).path("artist_id").asLong();
            Optional<CrawlCatalogEntity> artist = directId > 0 ? Optional.empty() : artistOf(album);
            for (CrawlCatalogEntity a : anchors) {
                if (artist.map(x -> x.getId().equals(a.getId())).orElse(false) || (directId > 0 && Long.valueOf(directId).equals(a.getCatalogId()))) {
                    return a.getId();
                }
            }
            return 0L;
        }

        /** artistIds 는 { artistId } 로 바꿔 한 모양으로 */
        private List<JsonNode> refs(JsonNode body) {
            List<JsonNode> out = new ArrayList<>();
            if (body.hasNonNull("artistIds")) body.get("artistIds").forEach(id -> out.add(objectMapper.createObjectNode().put("artistId", id.asLong())));
            else body.path("lineupRefs").forEach(out::add);
            return out;
        }

        private Ready ready(CrawlCatalogEntity a) {
            if (a.getCatalogId() != null) return Ready.READY;
            if (planned.contains(a.getId())) return Ready.PLANNED;
            return a.getStatus() == Status.REJECTED ? Ready.PROBLEM : Ready.WAIT;
        }

        private Optional<CrawlCatalogEntity> artistOf(CrawlCatalogEntity album) {
            JsonNode ref = staged(album).path("artist_ref");
            if (!ref.isObject()) return Optional.empty();
            String key = ref.path("source").asText() + "\n" + ref.path("external_id").asText();
            Optional<CrawlCatalogEntity> found = byKey.get(key);
            if (found == null) {
                found = catalog.findByTypeAndSourceAndExternalId(Type.ARTIST, ref.path("source").asText(), ref.path("external_id").asText());
                byKey.put(key, found);
                found.ifPresent(this::remember);
            }
            return found;
        }

        private Optional<CrawlCatalogEntity> artist(long candidateId) {
            Optional<CrawlCatalogEntity> found = byId.get(candidateId);
            if (found == null) {
                found = catalog.findById(candidateId).filter(a -> a.getType() == Type.ARTIST);
                byId.put(candidateId, found);
                found.ifPresent(this::remember);
            }
            return found;
        }

        private CrawlCatalogEntity remember(CrawlCatalogEntity a) {
            byId.put(a.getId(), Optional.of(a));
            byKey.put(a.getSource() + "\n" + a.getExternalId(), Optional.of(a));
            return a;
        }

        /** 미리 보기에서만 - 공연장마다 Concert 에 한 번 */
        private boolean venueExists(long venueId) {
            return venues.computeIfAbsent(venueId, id -> {
                try {
                    serviceClient.get(Target.CONCERT, "/api/concerts/venues/" + id, null, admin);
                    return true;
                } catch (GeneralException e) {
                    if (e.getErrorCode().getStatus().value() == 404) return false;
                    throw e;
                }
            });
        }

        private PublishItem note(PublishStep step, CrawlCatalogEntity a, String text) {
            return new PublishItem(step, a.getId(), name(a), List.of(text), null, null, null, null);
        }

        private String name(CrawlCatalogEntity a) {
            return staged(a).path("name").asText(null);
        }

        /** 승인 체크한 항목 - 체크 안 한 후보(Catalog 에만 있는 고른 팀)는 받은 값 */
        private JsonNode staged(CrawlCatalogEntity a) {
            try {
                return objectMapper.readTree(a.getStagedJson() != null ? a.getStagedJson() : a.getPayloadJson());
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("crawl_catalog " + a.getId() + " staged", e);
            }
        }

        private static void changedSince(java.time.Instant received, java.time.Instant stagedAt, List<String> notes) {
            if (stagedAt != null && received != null && received.isAfter(stagedAt)) notes.add("승인 체크 뒤 크롤러가 새 값을 보냄 (체크한 값으로 보냄)");
        }
    }
}
