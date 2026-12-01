package com.indie.studio;

import com.indie.studio.support.IntegrationTest;
import com.indie.studio.support.StubServer.Received;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 추천 관리 (마스터) - ai-service 관리자 API 5개를 키와 함께 중계, 응답 그대로, 오류 상태와 메시지 */
class RecommenderAdminTest extends IntegrationTest {

    private static final String SECRET = "test-recommender-admin-secret";
    private static final String ADMIN = "/api/recommender/admin";

    @DynamicPropertySource
    static void recommender(DynamicPropertyRegistry registry) {
        registry.add("app.recommender.base-url", STUB::url);
        registry.add("recommender.admin-secret", () -> SECRET);
    }

    @Test
    void masterReachesAllFiveWithSecret() throws Exception {
        Session master = loginMaster();
        STUB.reply("GET", ADMIN + "/status", 200, "{\"ready\":true,\"version\":22,\"counts_by_type\":{\"ARTIST\":36}}");
        STUB.reply("POST", ADMIN + "/train", 200, "{\"ok\":true,\"index_version\":23}");
        STUB.reply("POST", ADMIN + "/reload-artifact", 200, "{\"ok\":true,\"version\":23}");
        STUB.reply("POST", ADMIN + "/flush-writeback", 200, "{\"ok\":true,\"flushed\":3}");
        STUB.reply("POST", ADMIN + "/cache/clear", 200, "{\"ok\":true}");

        mvc.perform(as(master, get("/api/studio/recommender/status"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.version").value(22))
                .andExpect(jsonPath("$.result.counts_by_type.ARTIST").value(36));
        mvc.perform(as(master, post("/api/studio/recommender/train")).param("epochs", "5").param("lr", "0.1").param("alpha", "0.5"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.index_version").value(23));
        mvc.perform(as(master, post("/api/studio/recommender/reload-artifact"))).andExpect(status().isOk());
        mvc.perform(as(master, post("/api/studio/recommender/flush-writeback"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.flushed").value(3));
        mvc.perform(as(master, post("/api/studio/recommender/cache/clear"))).andExpect(status().isOk());

        for (String[] call : List.of(new String[]{"GET", "/status"}, new String[]{"POST", "/train"}, new String[]{"POST", "/reload-artifact"},
                new String[]{"POST", "/flush-writeback"}, new String[]{"POST", "/cache/clear"})) {
            List<Received> sent = STUB.received(call[0], ADMIN + call[1]);
            assertThat(sent).as(call[1]).hasSize(1);
            assertThat(sent.get(0).headers().get("x-admin-secret")).isEqualTo(SECRET);
        }
        assertThat(STUB.received("POST", ADMIN + "/train").get(0).query()).isEqualTo("epochs=5&lr=0.1&alpha=0.5");
    }

    @Test
    void trainUsesDefaultsAndRejectsOutOfRange() throws Exception {
        Session master = loginMaster();
        STUB.reply("POST", ADMIN + "/train", 200, "{\"ok\":true}");

        mvc.perform(as(master, post("/api/studio/recommender/train"))).andExpect(status().isOk());
        assertThat(STUB.received("POST", ADMIN + "/train").get(0).query()).isEqualTo("epochs=20&lr=0.05&alpha=0.55");

        mvc.perform(as(master, post("/api/studio/recommender/train")).param("epochs", "0")).andExpect(status().isBadRequest());
        mvc.perform(as(master, post("/api/studio/recommender/train")).param("lr", "0")).andExpect(status().isBadRequest());
        mvc.perform(as(master, post("/api/studio/recommender/train")).param("alpha", "1.5")).andExpect(status().isBadRequest());
        assertThat(STUB.received("POST", ADMIN + "/train")).hasSize(1);
    }

    @Test
    void upstreamErrorsKeepDetailOrBecomeBadGateway() throws Exception {
        Session master = loginMaster();
        STUB.reply("POST", ADMIN + "/reload-artifact", 404, "{\"detail\":\"Redis 스냅샷이 없습니다\"}");
        STUB.reply("POST", ADMIN + "/train", 503, "{\"detail\":\"색인이 준비되지 않았습니다\"}");
        STUB.reply("GET", ADMIN + "/status", 403, "{\"detail\":\"forbidden\"}");
        STUB.reply("POST", ADMIN + "/cache/clear", 500, "Internal Server Error");

        mvc.perform(as(master, post("/api/studio/recommender/reload-artifact"))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECOMMENDER_404"))
                .andExpect(jsonPath("$.message").value("Redis 스냅샷이 없습니다"));
        mvc.perform(as(master, post("/api/studio/recommender/train"))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("색인이 준비되지 않았습니다"));
        mvc.perform(as(master, get("/api/studio/recommender/status"))).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("UPSTREAM_ERROR"));
        mvc.perform(as(master, post("/api/studio/recommender/cache/clear"))).andExpect(status().isBadGateway());
    }

    @Test
    void otherRolesCannotSeeIt() throws Exception {
        for (String role : List.of("STAGE", "CONCERT", "GOODS", "CS", "CHECKER")) {
            Session session = newAdmin(role);
            mvc.perform(as(session, get("/api/studio/recommender/status"))).andExpect(status().isNotFound());
            mvc.perform(as(session, post("/api/studio/recommender/cache/clear"))).andExpect(status().isNotFound());
        }
        assertThat(STUB.received("GET", ADMIN + "/status")).isEmpty();
        assertThat(STUB.received("POST", ADMIN + "/cache/clear")).isEmpty();
    }
}
