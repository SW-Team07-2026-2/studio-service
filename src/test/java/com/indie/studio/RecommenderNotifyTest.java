package com.indie.studio;

import com.indie.studio.support.IntegrationTest;
import com.indie.studio.support.StubServer.Received;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 관리자 등록, 수정 성공 뒤 추천 색인 반영 요청 - 1건 upsert, 앨범과 보내기는 전체 동기화, 실패는 관리자 응답과 무관 */
class RecommenderNotifyTest extends IntegrationTest {

    private static final String SECRET = "test-recommender-admin-secret";
    private static final String ITEMS = "/api/recommender/admin/items/";
    private static final String SYNC = "/api/recommender/admin/sync";

    @DynamicPropertySource
    static void recommender(DynamicPropertyRegistry registry) {
        registry.add("app.recommender.base-url", STUB::url);
        registry.add("recommender.admin-secret", () -> SECRET);
    }

    @Test
    void successfulEditsRequestReindex() throws Exception {
        Session goods = newAdmin("GOODS");
        Session concert = newAdmin("CONCERT");
        STUB.ok("PATCH", "/internal/admin/catalog/artists/7", "{\"id\":7}");
        STUB.ok("POST", "/internal/admin/catalog/products", "{\"id\":31,\"productType\":\"GOODS\"}");
        STUB.ok("PUT", "/internal/admin/catalog/products/32/options", "{\"id\":32,\"productType\":\"PHYSICAL_ALBUM\"}");
        STUB.ok("PATCH", "/internal/admin/catalog/albums/9", "{\"id\":9}");
        STUB.ok("POST", "/internal/admin/concerts", "{\"id\":5}");
        STUB.ok("PUT", "/internal/admin/concerts/6/lineup", "{\"id\":6}");

        mvc.perform(as(goods, patch("/api/studio/products/artists/7")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"gender\":\"MALE\"}")).andExpect(status().isOk());
        mvc.perform(as(goods, post("/api/studio/products")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"productType\":\"GOODS\"}")).andExpect(status().isOk());
        mvc.perform(as(goods, put("/api/studio/products/32/options")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"options\":[]}")).andExpect(status().isOk());
        mvc.perform(as(goods, patch("/api/studio/products/albums/9")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"t\"}")).andExpect(status().isOk());
        mvc.perform(as(concert, post("/api/studio/concerts")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"t\"}")).andExpect(status().isOk());
        mvc.perform(as(concert, put("/api/studio/concerts/6/lineup")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"artistIds\":[7]}")).andExpect(status().isOk());

        for (String path : List.of(ITEMS + "ARTIST/7/upsert", ITEMS + "GOODS/31/upsert", ITEMS + "PHYSICAL_ALBUM/32/upsert",
                SYNC, ITEMS + "CONCERT/5/upsert", ITEMS + "CONCERT/6/upsert")) {
            List<Received> sent = awaitReceived("POST", path);
            assertThat(sent).as(path).hasSize(1);
            assertThat(sent.get(0).headers().get("x-admin-secret")).isEqualTo(SECRET);
        }
    }

    /** 회차 취소, 연기 - Concert 로 그대로 중계하고 공연 색인 반영 */
    @Test
    void sessionCancelRelaysAndRequestsReindex() throws Exception {
        Session concert = newAdmin("CONCERT");
        STUB.ok("POST", "/internal/admin/concerts/14/sessions/21/cancel", "{\"sessionId\":21,\"openBookings\":3}");

        mvc.perform(as(concert, post("/api/studio/concerts/14/sessions/21/cancel")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"CANCEL\",\"title\":\"t\",\"body\":\"b\"}")).andExpect(status().isOk());

        assertThat(STUB.received("POST", "/internal/admin/concerts/14/sessions/21/cancel")).hasSize(1);
        assertThat(awaitReceived("POST", ITEMS + "CONCERT/14/upsert")).hasSize(1);
    }

    @Test
    void recommenderFailureDoesNotChangeAdminResponse() throws Exception {
        Session concert = newAdmin("CONCERT");
        STUB.ok("PATCH", "/internal/admin/concerts/8", "{\"id\":8}");
        STUB.reply("POST", ITEMS + "CONCERT/8/upsert", 503, "{\"detail\":\"down\"}");

        mvc.perform(as(concert, patch("/api/studio/concerts/8")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"t\"}")).andExpect(status().isOk());
        assertThat(awaitReceived("POST", ITEMS + "CONCERT/8/upsert")).hasSize(1);
    }

    @Test
    void failedEditDoesNotRequestReindex() throws Exception {
        Session goods = newAdmin("GOODS");
        STUB.reply("PATCH", "/internal/admin/catalog/artists/12", 400,
                "{\"isSuccess\":false,\"code\":\"INVALID_REQUEST\",\"message\":\"잘못된 요청\",\"result\":null}");
        STUB.ok("PATCH", "/internal/admin/catalog/artists/13", "{\"id\":13}");

        mvc.perform(as(goods, patch("/api/studio/products/artists/12")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"gender\":\"MALE\"}")).andExpect(status().isBadRequest());
        mvc.perform(as(goods, patch("/api/studio/products/artists/13")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"gender\":\"MALE\"}")).andExpect(status().isOk());

        awaitReceived("POST", ITEMS + "ARTIST/13/upsert");   // 한 줄로 보내므로 13 이 왔으면 12 는 보내지 않은 것
        assertThat(STUB.received("POST", ITEMS + "ARTIST/12/upsert")).isEmpty();
    }

    private static List<Received> awaitReceived(String method, String path) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            List<Received> sent = STUB.received(method, path);
            if (!sent.isEmpty()) return sent;
            Thread.sleep(50);
        }
        return STUB.received(method, path);
    }
}
