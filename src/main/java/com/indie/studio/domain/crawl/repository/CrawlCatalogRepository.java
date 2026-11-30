package com.indie.studio.domain.crawl.repository;

import com.indie.studio.domain.crawl.entity.CrawlCatalogEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface CrawlCatalogRepository extends JpaRepository<CrawlCatalogEntity, Long> {

    Optional<CrawlCatalogEntity> findByTypeAndSourceAndExternalId(CrawlCatalogEntity.Type type, String source, String externalId);

    /** 최신순 - type 이 null 이면 둘 다, staged 가 null 이면 승인 체크 여부와 상관없이, beforeId 보다 오래된 것부터 (커서) */
    @Query("select c from CrawlCatalogEntity c where c.status = :status and (:type is null or c.type = :type)"
            + " and (:staged is null or (:staged = true and c.stagedJson is not null) or (:staged = false and c.stagedJson is null))"
            + " and (:beforeId is null or c.id < :beforeId) order by c.id desc")
    List<CrawlCatalogEntity> page(CrawlCatalogEntity.Status status, CrawlCatalogEntity.Type type, Boolean staged, Long beforeId,
                                  Pageable pageable);

    /** 승인 체크한 것 - id 순 (아티스트는 굿즈를 기다리는 APPROVED 포함) */
    List<CrawlCatalogEntity> findByTypeAndStagedJsonIsNotNullOrderById(CrawlCatalogEntity.Type type);

    /** 승인 체크한 것 중 이 상태 - id 순 */
    List<CrawlCatalogEntity> findByTypeAndStatusAndStagedJsonIsNotNullOrderById(CrawlCatalogEntity.Type type, CrawlCatalogEntity.Status status);

    /** 관리자가 처리한 후보의 키, 상태만 (본문 없이) - 크롤러가 다시 찾지 않게 */
    @Query("select c.source as source, c.externalId as externalId, c.status as status from CrawlCatalogEntity c"
            + " where c.type = :type and c.status <> :pending")
    List<Reviewed> reviewed(CrawlCatalogEntity.Type type, CrawlCatalogEntity.Status pending);

    interface Reviewed {
        String getSource();
        String getExternalId();
        CrawlCatalogEntity.Status getStatus();
    }
}
