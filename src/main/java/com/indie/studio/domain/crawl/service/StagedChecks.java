package com.indie.studio.domain.crawl.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 승인 체크한 값 검사 - 체크할 때와 보내기 미리 보기에서 같은 규칙을 씁니다.
 * Catalog, Concert 가 다시 검사하므로 여기서는 빠지면 보내기가 중간에 멈출 값만 봅니다.
 */
final class StagedChecks {

    private StagedChecks() {}

    /**
     * 굿즈, 피지컬 앨범 옵션 판매가. 문제가 없으면 null
     *
     * @param products item.goods 또는 item.physical_albums
     * @param inCatalog 이미 Catalog 에 있는 후보면 true - 비운 판매가는 Catalog 저장 값을 그대로 둠
     */
    static String priceProblem(JsonNode products, boolean inCatalog) {
        for (JsonNode product : products) {
            for (JsonNode option : product.path("options")) {
                JsonNode price = option.get("price");
                boolean empty = price == null || price.isNull();
                if (empty && inCatalog) continue;
                if (empty || !price.canConvertToLong() || price.asLong() <= 0) {
                    return "판매가가 없는 옵션: " + product.path("name").asText("-") + " " + option.path("name").asText(option.path("size").asText(""));
                }
            }
        }
        return null;
    }

    /**
     * 공연 등록 본문 (Concert ConcertCreateRequest 와 같은 모양, 라인업은 artistIds 또는 lineupRefs)
     *
     * @param body 승인 체크할 공연 등록 본문
     * @return 문제 목록 (없으면 빈 목록)
     */
    static List<String> concertProblems(JsonNode body) {
        List<String> out = new ArrayList<>();
        if (!(body.path("venueId").canConvertToLong() && body.path("venueId").asLong() > 0)) out.add("공연장(venueId)이 없습니다");
        if (body.path("title").asText("").isBlank()) out.add("제목이 비어 있습니다");
        String type = body.path("type").asText("");
        if (!type.equals("SOLO") && !type.equals("FESTIVAL")) out.add("종류(type)는 SOLO 또는 FESTIVAL 입니다");
        int max = body.path("maxSeatsPerUser").asInt(0);
        if (max < 1 || max > 10) out.add("1인 최대 매수(maxSeatsPerUser)는 1~10 입니다");
        JsonNode sessions = body.path("sessions");
        boolean hasSessions = sessions.isArray() && !sessions.isEmpty();
        if (!hasSessions && body.path("startsAt").asText("").isBlank()) out.add("회차(sessions) 또는 시작(startsAt)이 필요합니다");
        if (hasSessions) {
            for (JsonNode s : sessions) if (s.path("startsAt").asText("").isBlank()) { out.add("비어 있는 회차 시각이 있습니다"); break; }
        }
        JsonNode ids = body.get("artistIds"), refs = body.get("lineupRefs");
        boolean hasIds = ids != null && !ids.isNull(), hasRefs = refs != null && !refs.isNull();
        int size = 0;
        if (hasIds == hasRefs) {
            out.add("라인업은 artistIds 또는 lineupRefs 중 하나로 넣습니다");
        } else if (hasIds) {
            if (!ids.isArray()) out.add("artistIds 는 배열입니다");
            else for (JsonNode id : ids) if (!(id.canConvertToLong() && id.asLong() > 0)) { out.add("artistIds 에 잘못된 id 가 있습니다"); break; }
            size = ids.size();
        } else {
            if (!refs.isArray()) out.add("lineupRefs 는 배열입니다");
            else for (JsonNode ref : refs) {
                if (!(positive(ref, "artistId") ^ positive(ref, "candidateId"))) {
                    out.add("lineupRefs 는 { artistId } 또는 { candidateId } 하나씩입니다");
                    break;
                }
            }
            size = refs.size();
        }
        if ((hasIds || hasRefs) && size == 0) out.add("라인업이 비어 있습니다");
        if (size > 100) out.add("라인업은 100팀까지입니다");
        if (type.equals("SOLO") && size > 1) out.add("단독 공연의 라인업은 1팀입니다");
        return out;
    }

    private static boolean positive(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.canConvertToLong() && v.asLong() > 0;
    }
}
