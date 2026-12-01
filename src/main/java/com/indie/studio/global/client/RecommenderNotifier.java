package com.indie.studio.global.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.indie.studio.global.common.exception.CommonErrorCode;
import com.indie.studio.global.common.exception.GeneralException;
import com.indie.studio.global.config.StudioProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Studio -> 관리자 터널 -> ai-service /api/recommender/admin.
 * 관리자 수정 성공 뒤 색인 반영은 요청 스레드와 따로 한 건씩 보내고 실패는 로그만 남깁니다 (ai-service 가 1시간마다 전체 동기화로 다시 맞춤).
 * 추천 관리 화면 요청(admin)은 응답을 기다려 그대로 돌려줍니다.
 * 주소(app.recommender.base-url)나 키(configtree recommender.admin-secret)가 비면 보내지 않습니다.
 */
@Component
public class RecommenderNotifier {

    static final String SECRET_HEADER = "X-Admin-Secret";
    private static final Logger log = LoggerFactory.getLogger(RecommenderNotifier.class);
    private static final Set<String> TARGET_TYPES = Set.of("ARTIST", "PHYSICAL_ALBUM", "GOODS", "CONCERT");
    private static final int QUEUE_SIZE = 100;

    private final RestClient client;
    private final String secret;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(QUEUE_SIZE), r -> {
                Thread t = new Thread(r, "recommender-notify");
                t.setDaemon(true);
                return t;
            });
    private final AtomicBoolean syncQueued = new AtomicBoolean();

    /**
     * @param props app.recommender 주소, 시간 제한
     * @param secret ai-service RECOMMENDER_ADMIN_SECRET 과 같은 값 (configtree 파일)
     */
    public RecommenderNotifier(StudioProperties props, @Value("${recommender.admin-secret:}") String secret) {
        StudioProperties.Recommender r = props.recommender();
        String baseUrl = r == null || r.baseUrl() == null ? "" : r.baseUrl().trim();
        this.secret = secret == null ? "" : secret.trim();
        this.client = baseUrl.isEmpty() || this.secret.isEmpty() ? null : build(baseUrl, r);
    }

    /**
     * 1건 반영 (등록, 수정).
     *
     * @param targetType ARTIST, PHYSICAL_ALBUM, GOODS, CONCERT
     * @param id 아티스트 ID, Catalog 상품 ID 또는 공연 ID
     */
    public void upsert(String targetType, long id) {
        if (client == null || !TARGET_TYPES.contains(targetType) || id <= 0) return;
        submit(() -> post("/api/recommender/admin/items/" + targetType + "/" + id + "/upsert"));
    }

    /**
     * 응답 본문의 id 로 1건 반영.
     *
     * @param targetType ARTIST 또는 CONCERT
     * @param result Catalog, Concert 응답의 result (아티스트 상세, 공연 상세)
     */
    public void upsert(String targetType, JsonNode result) {
        if (result != null) upsert(targetType, result.path("id").asLong(0));
    }

    /**
     * 상품 응답의 productType(PHYSICAL_ALBUM, GOODS)과 id 로 1건 반영.
     *
     * @param result Catalog 상품 상세 응답의 result
     */
    public void upsertProduct(JsonNode result) {
        if (result != null) upsert(result.path("productType").asText(""), result.path("id").asLong(0));
    }

    /** 전체 동기화 (앨범 수정, 수집 후보 보내기) - 이미 대기 중이면 한 번으로 합칩니다 */
    public void sync() {
        if (client == null || !syncQueued.compareAndSet(false, true)) return;
        if (!submit(() -> {
            syncQueued.set(false);
            post("/api/recommender/admin/sync");
        })) {
            syncQueued.set(false);
        }
    }

    /**
     * 추천 관리 화면 요청 - 응답 JSON 을 그대로 돌려줍니다.
     * 주소나 키가 없거나 닿지 않으면 503, ai-service 의 4xx 와 503 은 detail 을 메시지로 같은 상태, 키 거절과 그 밖의 5xx 는 502.
     *
     * @param method GET 또는 POST
     * @param path ai-service 경로와 쿼리 (/api/recommender/admin/...)
     */
    public JsonNode admin(HttpMethod method, String path) {
        if (client == null) {
            log.warn("recommender_admin_not_configured path={}", path);
            throw new GeneralException(CommonErrorCode.UPSTREAM_UNAVAILABLE);
        }
        try {
            return client.method(method).uri(path).header(SECRET_HEADER, secret).exchange((req, res) -> {
                int status = res.getStatusCode().value();
                JsonNode body = null;
                try {
                    body = res.bodyTo(JsonNode.class);
                } catch (RuntimeException ignored) {
                    // 본문이 JSON 이 아님 (터널 오류 페이지 등) - 상태 코드만으로 판단합니다
                }
                if (status < 300) return body;
                log.warn("recommender_admin_error path={} status={}", path, status);
                if (status == 401 || status == 403 || (status >= 500 && status != 503)) {
                    throw new GeneralException(CommonErrorCode.UPSTREAM_ERROR);
                }
                JsonNode detail = body == null ? null : body.get("detail");
                throw new GeneralException(new UpstreamError(HttpStatus.valueOf(status), "RECOMMENDER_" + status,
                        detail != null && detail.isTextual() ? detail.asText() : CommonErrorCode.UPSTREAM_ERROR.getMessage()));
            });
        } catch (ResourceAccessException e) {
            log.warn("recommender_admin_unreachable path={} error={}", path, e.getMessage());
            throw new GeneralException(CommonErrorCode.UPSTREAM_UNAVAILABLE);
        }
    }

    private boolean submit(Runnable task) {
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            log.warn("recommender_notify_dropped reason=queue_full");
            return false;
        }
    }

    private void post(String path) {
        try {
            client.post().uri(path).header(SECRET_HEADER, secret).retrieve().toBodilessEntity();
        } catch (Exception e) {
            log.warn("recommender_notify_failed path={} error={}", path, e.getMessage());
        }
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    private static RestClient build(String baseUrl, StudioProperties.Recommender r) {
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(r.connectTimeoutMs()))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(r.readTimeoutMs()));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }
}
