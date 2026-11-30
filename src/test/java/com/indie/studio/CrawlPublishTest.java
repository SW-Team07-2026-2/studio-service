package com.indie.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.indie.studio.support.IntegrationTest;
import com.indie.studio.support.StubServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 승인 체크(Studio 에만 저장) -> 보내기(아티스트, 공연, 앨범, 굿즈 차례로 Catalog, Concert) */
class CrawlPublishTest extends IntegrationTest {

    private static final String ARTISTS = "/internal/admin/catalog/ingest/artists";
    private static final String ALBUMS = "/internal/admin/catalog/ingest/albums";
    private static final String CONCERTS = "/internal/admin/concerts";

    @Autowired
    private JdbcTemplate jdbc;

    /** CATEGORY 는 체크한 것 전부를 보므로 다른 테스트가 남긴 체크를 지우고 시작 */
    @BeforeEach
    void clearStaged() {
        jdbc.update("update crawl_catalog set staged_json = null, staged_by = null, staged_at = null");
        jdbc.update("update crawl_concert set staged_json = null, staged_by = null, staged_at = null");
    }

    @Test
    void chainSendsChosenArtistsWithTheirConcertsAlbumsAndGoodsInOrder() throws Exception {
        String a = "pa-" + UUID.randomUUID(), b = "pb-" + UUID.randomUUID(), x = "px-" + UUID.randomUUID(), k = "pk-" + UUID.randomUUID();
        String goods = "[{\"external_id\":\"g-" + a + "\",\"category\":\"TSHIRT\",\"name\":\"티셔츠\",\"options\":[{\"name\":\"기본\",\"size\":\"M\",\"price\":%s}]}]";
        String artistA = "{\"source\":\"crawler\",\"external_id\":\"" + a + "\",\"source_hash\":\"h1\",\"name\":\"팀 A\",\"genres\":[\"ROCK\"],"
                + "\"evidence\":[{\"url\":\"https://x.test\"}],\"goods\":" + goods.formatted("null") + "}";
        long idA = intakeCatalog("artists", artistA);
        long idB = intakeCatalog("artists", "{\"source\":\"crawler\",\"external_id\":\"" + b + "\",\"source_hash\":\"h1\",\"name\":\"팀 B\"}");
        long idX = intakeCatalog("albums", "{\"source\":\"crawler\",\"external_id\":\"" + x + "\",\"source_hash\":\"h1\",\"title\":\"첫 앨범\",\"type\":\"EP\","
                + "\"artist_ref\":{\"source\":\"crawler\",\"external_id\":\"" + a + "\"}}");
        long idK = intakeConcert("{\"source\":\"kopis\",\"external_id\":\"" + k + "\",\"concert\":{\"title\":\"합동 공연\"}}");
        Session master = loginMaster();

        // 굿즈 판매가가 비면 체크할 수 없고, 넣으면 체크만 되고 Catalog 로는 아무것도 가지 않습니다
        mvc.perform(as(master, post("/api/studio/crawl/catalog/" + idA + "/stage")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("CRAWL_PRICE_REQUIRED"));
        String priced = artistA.replace(goods.formatted("null"), goods.formatted("30000"));
        mvc.perform(as(master, post("/api/studio/crawl/catalog/" + idA + "/stage")).contentType(MediaType.APPLICATION_JSON).content(priced))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.status").value("PENDING"))
                .andExpect(jsonPath("$.result.staged.goods[0].options[0].price").value(30000))
                .andExpect(jsonPath("$.result.item.goods[0].options[0].price").doesNotExist());
        JsonNode many = result(mvc.perform(as(master, post("/api/studio/crawl/catalog/stage")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + idB + "," + idX + "]}")).andExpect(status().isOk()).andReturn());
        assertThat(many.findValuesAsText("staged")).containsExactly("true", "true");

        // 공연은 아직 Catalog 에 없는 후보를 라인업에 넣어 체크 (KOPIS 포스터는 지금 옮김)
        String concert = "{\"venueId\":7,\"title\":\"합동 공연\",\"type\":\"FESTIVAL\",\"startsAt\":\"2027-01-15T19:00:00+09:00\",\"maxSeatsPerUser\":4,"
                + "\"posterUrl\":\"http://www.kopis.or.kr/upload/p-" + k + ".jpg\",\"lineupRefs\":[{\"candidateId\":" + idA + "},{\"candidateId\":" + idB + "}]}";
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idK + "/stage")).contentType(MediaType.APPLICATION_JSON)
                        .content(concert.replace("\"venueId\":7,", "")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CRAWL_STAGE_INVALID"));
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idK + "/stage")).contentType(MediaType.APPLICATION_JSON).content(concert))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.staged.lineupRefs[1].candidateId").value(idB));
        assertThat(imageStore.imported).contains("http://www.kopis.or.kr/upload/p-" + k + ".jpg");
        assertThat(STUB.received("POST", ARTISTS)).isEmpty();
        assertThat(STUB.received("POST", CONCERTS)).isEmpty();
        JsonNode stagedList = result(mvc.perform(as(master, get("/api/studio/crawl/catalog").param("type", "ARTIST").param("staged", "true")))
                .andExpect(status().isOk()).andReturn());
        assertThat(stagedList.findValuesAsText("externalId")).contains(a, b);

        // 크롤러가 다시 보내도 체크는 그대로 (미리 보기에 표시)
        clock.advance(java.time.Duration.ofMinutes(1));
        intakeCatalog("artists", artistA.replace("\"h1\"", "\"h2\""));

        // A 만 고르면 B 가 없는 공연은 기다림, 아티스트 -> 앨범 -> 굿즈
        JsonNode onlyA = publish(master, "{\"mode\":\"CHAIN\",\"artistCandidateIds\":[" + idA + "],\"dryRun\":true}");
        assertThat(steps(onlyA.get("items"))).containsExactly("ARTIST:" + idA, "ALBUM:" + idX, "GOODS:" + idA);
        assertThat(steps(onlyA.get("waiting"))).containsExactly("CONCERT:" + idK);
        assertThat(onlyA.at("/items/0/notes").toString()).contains("새 값");

        // 둘 다 고르면 공연은 라인업 마지막 팀 뒤, 미리 보기에서 공연장 확인
        STUB.ok("GET", "/api/concerts/venues/7", "{\"id\":7}");
        JsonNode both = publish(master, "{\"mode\":\"CHAIN\",\"artistCandidateIds\":[" + idB + "," + idA + "],\"dryRun\":true}");
        assertThat(steps(both.get("items"))).containsExactly("ARTIST:" + idA, "ALBUM:" + idX, "GOODS:" + idA, "ARTIST:" + idB, "CONCERT:" + idK);
        assertThat(both.get("problems")).isEmpty();
        assertThat(both.get("remaining").asInt()).isEqualTo(5);
        assertThat(STUB.received("POST", ARTISTS)).isEmpty();

        Map<String, Long> catalogIds = Map.of(a, 15L, b, 16L);
        STUB.route("POST", ARTISTS, r -> {
            String ext = read(r).at("/items/0/external_id").asText();
            return StubServer.success("{\"items\":[{\"external_id\":\"" + ext + "\",\"id\":" + catalogIds.get(ext) + ",\"result\":\"CREATED\"}]}");
        });
        STUB.ok("POST", ALBUMS, "{\"items\":[{\"external_id\":\"" + x + "\",\"id\":40,\"result\":\"CREATED\"}]}");
        AtomicInteger concertCalls = new AtomicInteger();
        STUB.route("POST", CONCERTS, r -> concertCalls.incrementAndGet() == 1   // 막 넣은 B 가 아직 Concert 에 복제되지 않음
                ? new StubServer.Reply(400, "{\"isSuccess\":false,\"code\":\"INVALID_REQUEST\",\"message\":\"Catalog 에 없는 아티스트입니다\",\"result\":{\"artistIds\":[16]}}")
                : StubServer.success("{\"id\":99}"));

        // 한 묶음 2건 - 아티스트 A 는 굿즈 없이, 해시 없이 (굿즈 단계가 건너뛰어지지 않게)
        JsonNode first = publish(master, "{\"mode\":\"CHAIN\",\"artistCandidateIds\":[" + idA + "," + idB + "],\"limit\":2}");
        assertThat(steps(first.get("items"))).containsExactly("ARTIST:" + idA, "ALBUM:" + idX);
        assertThat(first.get("remaining").asInt()).isEqualTo(3);
        JsonNode sentA = read(STUB.received("POST", ARTISTS).get(0)).at("/items/0");
        assertThat(sentA.has("goods")).isFalse();
        assertThat(sentA.get("source_hash").isNull()).isTrue();
        assertThat(sentA.has("evidence")).isFalse();
        assertThat(read(STUB.received("POST", ALBUMS).get(0)).at("/items/0/artist_id").asLong()).isEqualTo(15);
        JsonNode midA = find(list(master, "ARTIST", "APPROVED"), idA);
        assertThat(midA.get("catalogId").asLong()).isEqualTo(15);
        assertThat(midA.at("/staged/goods").size()).isEqualTo(1);   // 굿즈를 보낼 때까지 체크가 남음

        // 이어서 - 굿즈는 원래 해시로, 공연은 복제를 기다렸다가 Catalog id 로
        JsonNode rest = publish(master, "{\"mode\":\"CHAIN\",\"artistCandidateIds\":[" + idA + "," + idB + "]}");
        assertThat(steps(rest.get("items"))).containsExactly("GOODS:" + idA, "ARTIST:" + idB, "CONCERT:" + idK);
        assertThat(rest.get("remaining").asInt()).isZero();
        assertThat(rest.get("stopped").asBoolean()).isFalse();
        JsonNode sentGoods = read(STUB.received("POST", ARTISTS).get(1)).at("/items/0");
        assertThat(sentGoods.at("/goods/0/options/0/price").asInt()).isEqualTo(30000);
        assertThat(sentGoods.get("source_hash").asText()).isEqualTo("h1");
        assertThat(concertCalls.get()).isEqualTo(2);
        JsonNode sentConcert = read(STUB.received("POST", CONCERTS).get(1));
        assertThat(sentConcert.get("artistIds").toString()).isEqualTo("[15,16]");
        assertThat(sentConcert.has("lineupRefs")).isFalse();
        assertThat(sentConcert.get("externalId").asText()).isEqualTo(k);
        assertThat(sentConcert.get("posterUrl").asText()).startsWith("https://img.test/");

        assertThat(find(list(master, "ARTIST", "APPROVED"), idA).get("staged").isNull()).isTrue();
        assertThat(find(list(master, "ALBUM", "APPROVED"), idX).get("catalogId").asLong()).isEqualTo(40);
        JsonNode doneK = find(result(mvc.perform(as(master, get("/api/studio/crawl/concerts").param("status", "APPROVED"))).andReturn()), idK);
        assertThat(doneK.get("concertId").asLong()).isEqualTo(99);
        assertThat(doneK.get("staged").isNull()).isTrue();
        assertThat(publish(master, "{\"mode\":\"CHAIN\",\"artistCandidateIds\":[" + idA + "," + idB + "],\"dryRun\":true}").get("items")).isEmpty();
    }

    @Test
    void categoryStopsOnProblemsAndTreatsRegisteredConcertAsDone() throws Exception {
        String c = "qc-" + UUID.randomUUID(), d = "qd-" + UUID.randomUUID(), y = "qy-" + UUID.randomUUID(), z = "qz-" + UUID.randomUUID();
        String l = "ql-" + UUID.randomUUID(), m = "qm-" + UUID.randomUUID();
        long idC = intakeCatalog("artists", "{\"source\":\"crawler\",\"external_id\":\"" + c + "\",\"name\":\"팀 C\"}");
        long idD = intakeCatalog("artists", "{\"source\":\"crawler\",\"external_id\":\"" + d + "\",\"name\":\"팀 D\"}");
        long idY = intakeCatalog("albums", "{\"source\":\"crawler\",\"external_id\":\"" + y + "\",\"title\":\"Y\",\"type\":\"EP\","
                + "\"artist_ref\":{\"source\":\"crawler\",\"external_id\":\"" + c + "\"}}");
        long idZ = intakeCatalog("albums", "{\"source\":\"crawler\",\"external_id\":\"" + z + "\",\"title\":\"Z\",\"type\":\"EP\","
                + "\"artist_ref\":{\"source\":\"crawler\",\"external_id\":\"" + d + "\"}}");
        long idL = intakeConcert("{\"source\":\"kopis\",\"external_id\":\"" + l + "\",\"concert\":{\"title\":\"L\"}}");
        long idM = intakeConcert("{\"source\":\"kopis\",\"external_id\":\"" + m + "\",\"concert\":{\"title\":\"M\"}}");
        Session master = loginMaster();
        for (long id : List.of(idC, idY, idZ)) mvc.perform(as(master, post("/api/studio/crawl/catalog/" + id + "/stage"))).andExpect(status().isOk());
        String body = "{\"venueId\":%d,\"title\":\"%s\",\"type\":\"SOLO\",\"sessions\":[{\"startsAt\":\"2027-02-01T19:00:00+09:00\"}],\"maxSeatsPerUser\":2,%s}";
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idL + "/stage")).contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted(8, "L", "\"lineupRefs\":[{\"candidateId\":" + idC + "}]"))).andExpect(status().isOk());
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idM + "/stage")).contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted(8, "M", "\"artistIds\":[5]"))).andExpect(status().isOk());
        mvc.perform(as(master, post("/api/studio/crawl/catalog/" + idD + "/reject"))).andExpect(status().isOk());

        // 공연만 고르면 아직 Catalog 에 없는 C 의 공연은 기다림
        STUB.ok("GET", "/api/concerts/venues/8", "{\"id\":8}");
        JsonNode concertsOnly = publish(master, "{\"mode\":\"CATEGORY\",\"categories\":[\"CONCERT\"],\"dryRun\":true}");
        assertThat(steps(concertsOnly.get("items"))).containsExactly("CONCERT:" + idM);
        assertThat(steps(concertsOnly.get("waiting"))).containsExactly("CONCERT:" + idL);

        // 거절한 아티스트의 앨범이 체크돼 있으면 아무것도 보내지 않음
        JsonNode blocked = publish(master, "{\"mode\":\"CATEGORY\"}");
        assertThat(blocked.get("stopped").asBoolean()).isTrue();
        assertThat(blocked.get("items")).isEmpty();
        assertThat(steps(blocked.get("problems"))).containsExactly("ALBUM:" + idZ);
        assertThat(STUB.received("POST", ARTISTS)).isEmpty();
        mvc.perform(as(master, delete("/api/studio/crawl/catalog/" + idZ + "/stage"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.staged").doesNotExist());

        // 아티스트 전부 -> 공연 전부 -> 앨범 전부, 같은 출처로 이미 등록된 공연(409 + concertId)은 그 공연으로
        STUB.ok("POST", ARTISTS, "{\"items\":[{\"external_id\":\"" + c + "\",\"id\":21,\"result\":\"CREATED\"}]}");
        STUB.ok("POST", ALBUMS, "{\"items\":[{\"external_id\":\"" + y + "\",\"id\":41,\"result\":\"CREATED\"}]}");
        STUB.route("POST", CONCERTS, r -> read(r).get("externalId").asText().equals(m)
                ? new StubServer.Reply(409, "{\"isSuccess\":false,\"code\":\"CONFLICT\",\"message\":\"이미 등록된 수집 공연입니다\",\"result\":{\"concertId\":77}}")
                : StubServer.success("{\"id\":78}"));
        JsonNode all = publish(master, "{\"mode\":\"CATEGORY\"}");
        assertThat(steps(all.get("items"))).containsExactly("ARTIST:" + idC, "CONCERT:" + idL, "CONCERT:" + idM, "ALBUM:" + idY);
        assertThat(all.get("items").findValuesAsText("targetId")).containsExactly("21", "78", "77", "41");
        assertThat(read(STUB.received("POST", CONCERTS).get(0)).get("artistIds").toString()).isEqualTo("[21]");
        JsonNode approved = result(mvc.perform(as(master, get("/api/studio/crawl/concerts").param("status", "APPROVED"))).andReturn());
        assertThat(find(approved, idM).get("concertId").asLong()).isEqualTo(77);
    }

    @Test
    void failureStopsWithReasonAndPermissionsFollowSteps() throws Exception {
        String e = "re-" + UUID.randomUUID(), n = "rn-" + UUID.randomUUID();
        long idE = intakeCatalog("artists", "{\"source\":\"crawler\",\"external_id\":\"" + e + "\",\"name\":\"팀 E\"}");
        long idN = intakeConcert("{\"source\":\"kopis\",\"external_id\":\"" + n + "\",\"concert\":{\"title\":\"N\"}}");
        Session master = loginMaster();
        mvc.perform(as(master, post("/api/studio/crawl/catalog/" + idE + "/stage"))).andExpect(status().isOk());
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idN + "/stage")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"venueId\":9,\"title\":\"N\",\"type\":\"SOLO\",\"startsAt\":\"2027-03-01T19:00:00+09:00\",\"maxSeatsPerUser\":1,\"artistIds\":[5]}"))
                .andExpect(status().isOk());

        // 단계마다 권한 - 굿즈 관리자는 공연을 보낼 수 없고, 둘 다 없는 역할은 404
        JsonNode goodsAdmin = publish(newAdmin("GOODS"), "{\"mode\":\"CATEGORY\",\"categories\":[\"CONCERT\"],\"dryRun\":true}");
        assertThat(goodsAdmin.at("/problems/0/notes").toString()).contains("공연 관리자 권한");
        mvc.perform(as(newAdmin("CS"), post("/api/studio/crawl/publish")).contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"CATEGORY\"}"))
                .andExpect(status().isNotFound());

        // Catalog 가 거절하면 멈추고 체크는 남김 (사유는 lastError)
        STUB.ok("POST", ARTISTS, "{\"items\":[{\"external_id\":\"" + e + "\",\"result\":\"FAILED\",\"error\":\"장르 값이 틀립니다\"}]}");
        JsonNode failed = publish(master, "{\"mode\":\"CATEGORY\",\"categories\":[\"ARTIST\"]}");
        assertThat(failed.get("stopped").asBoolean()).isTrue();
        assertThat(failed.at("/items/0/ok").asBoolean()).isFalse();
        assertThat(failed.at("/items/0/code").asText()).isEqualTo("CRAWL_CATALOG_FAILED");
        assertThat(failed.get("remaining").asInt()).isEqualTo(1);
        JsonNode stillE = find(list(master, "ARTIST", "PENDING"), idE);
        assertThat(stillE.get("lastError").asText()).isEqualTo("장르 값이 틀립니다");
        assertThat(stillE.get("staged").isObject()).isTrue();

        // 바로 승인하면 체크는 지워짐
        STUB.ok("POST", ARTISTS, "{\"items\":[{\"external_id\":\"" + e + "\",\"id\":30,\"result\":\"CREATED\"}]}");
        mvc.perform(as(master, post("/api/studio/crawl/catalog/" + idE + "/approve"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.staged").doesNotExist());
        mvc.perform(as(master, post("/api/studio/crawl/concerts/" + idN + "/reject"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.staged").doesNotExist());
    }

    private JsonNode publish(Session session, String body) throws Exception {
        return result(mvc.perform(as(session, post("/api/studio/crawl/publish")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn());
    }

    private JsonNode list(Session session, String type, String status) throws Exception {
        return result(mvc.perform(as(session, get("/api/studio/crawl/catalog").param("type", type).param("status", status).param("size", "200")))
                .andExpect(status().isOk()).andReturn());
    }

    private static List<String> steps(JsonNode items) {
        return java.util.stream.StreamSupport.stream(items.spliterator(), false)
                .map(i -> i.get("step").asText() + ":" + i.get("candidateId").asLong()).toList();
    }

    private static JsonNode find(JsonNode list, long id) {
        for (JsonNode c : list) if (c.get("id").asLong() == id) return c;
        throw new AssertionError("id " + id + " not in list");
    }

    private JsonNode read(StubServer.Received r) {
        try {
            return objectMapper.readTree(r.bodyText());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private long intakeCatalog(String kind, String item) throws Exception {
        return result(mvc.perform(crawler(post("/internal/crawl/catalog/" + kind)).content("{\"items\":[" + item + "]}"))
                .andExpect(status().isOk()).andReturn()).at("/items/0/id").asLong();
    }

    private long intakeConcert(String item) throws Exception {
        return result(mvc.perform(crawler(post("/internal/crawl/concerts")).content("{\"items\":[" + item + "]}"))
                .andExpect(status().isOk()).andReturn()).at("/items/0/id").asLong();
    }

    private MockHttpServletRequestBuilder crawler(MockHttpServletRequestBuilder request) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .issuer("crawler").audience("studio").expirationTime(Date.from(clock.instant().plusSeconds(60))).build());
        jwt.sign(new MACSigner(CRAWLER_SECRET.getBytes(StandardCharsets.UTF_8)));
        return request.header("X-Internal-Token", jwt.serialize()).contentType(MediaType.APPLICATION_JSON);
    }
}
