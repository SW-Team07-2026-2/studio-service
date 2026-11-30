package com.indie.studio.domain.crawl.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * 크롤러가 넘긴 공연 후보 한 건. PENDING(확인 대기) -> APPROVED(Concert 에 등록), REJECTED(등록 안 함).
 * 등록한 공연이 출처(KOPIS)에서 바뀌어 다시 오면 CHANGED - 관리자가 공연 수정, 변경 공지로 반영한 뒤 확인하면 APPROVED 로.
 * 승인 체크(staged_json) - 관리자가 채운 등록 본문을 보내기 전까지 둡니다. 상태는 PENDING 그대로입니다.
 * 값을 바꾸면 V2__studio_values.sql 의 ck_crawl_concert_status 도 함께 고칩니다.
 */
@Entity
@Table(name = "crawl_concert")
public class CrawlConcertEntity {

    public enum Status { PENDING, APPROVED, REJECTED, CHANGED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String source;
    private String externalId;
    private String sourceHash;
    @Column(columnDefinition = "MEDIUMTEXT")
    private String payloadJson;
    @Column(columnDefinition = "MEDIUMTEXT")
    private String previousJson;
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private Status status;
    private Instant receivedAt;
    private Long reviewedBy;
    private Instant reviewedAt;
    private Long concertId;
    @Column(columnDefinition = "MEDIUMTEXT")
    private String stagedJson;
    private Long stagedBy;
    private Instant stagedAt;

    protected CrawlConcertEntity() {}

    public CrawlConcertEntity(String source, String externalId, String sourceHash, String payloadJson, Instant now) {
        this.source = source;
        this.externalId = externalId;
        this.sourceHash = sourceHash;
        this.payloadJson = payloadJson;
        this.status = Status.PENDING;
        this.receivedAt = now;
    }

    /** 확인 전에 다시 받은 값 */
    public void received(String sourceHash, String payloadJson, Instant now) {
        this.sourceHash = sourceHash;
        this.payloadJson = payloadJson;
        this.receivedAt = now;
    }

    /** 등록한 공연이 출처에서 바뀜 - 비교 기준(등록, 마지막 확인 때 값)은 처음 바뀔 때 한 번만 남깁니다 */
    public void changed(String sourceHash, String payloadJson, Instant now) {
        if (this.status != Status.CHANGED) this.previousJson = this.payloadJson;
        this.status = Status.CHANGED;
        this.sourceHash = sourceHash;
        this.payloadJson = payloadJson;
        this.receivedAt = now;
    }

    /** 바뀐 내용을 반영했음 (공연 수정, 공지는 따로) - 지금 값이 다음 비교 기준 */
    public void changeChecked(long adminId, Instant now) {
        this.status = Status.APPROVED;
        this.previousJson = null;
        this.reviewedBy = adminId;
        this.reviewedAt = now;
    }

    public void approved(long concertId, long adminId, Instant now) {
        this.status = Status.APPROVED;
        this.concertId = concertId;
        this.reviewedBy = adminId;
        this.reviewedAt = now;
    }

    public void rejected(long adminId, Instant now) {
        this.status = Status.REJECTED;
        this.reviewedBy = adminId;
        this.reviewedAt = now;
        unstaged();
    }

    /**
     * 승인 체크 - 보낼 등록 본문을 저장해 둡니다 (받은 값 payload_json 은 그대로)
     *
     * @param stagedJson 공연 등록 본문 (라인업은 artistIds 또는 lineupRefs)
     * @param adminId 체크한 관리자 ID
     * @param now 체크한 시각
     */
    public void staged(String stagedJson, long adminId, Instant now) {
        this.stagedJson = stagedJson;
        this.stagedBy = adminId;
        this.stagedAt = now;
    }

    /** 승인 체크를 풀거나 보냄 */
    public void unstaged() {
        this.stagedJson = null;
        this.stagedBy = null;
        this.stagedAt = null;
    }

    public Long getId() { return id; }
    public String getSource() { return source; }
    public String getExternalId() { return externalId; }
    public String getSourceHash() { return sourceHash; }
    public String getPayloadJson() { return payloadJson; }
    public String getPreviousJson() { return previousJson; }
    public Status getStatus() { return status; }
    public Instant getReceivedAt() { return receivedAt; }
    public Long getReviewedBy() { return reviewedBy; }
    public Instant getReviewedAt() { return reviewedAt; }
    public Long getConcertId() { return concertId; }
    public String getStagedJson() { return stagedJson; }
    public Long getStagedBy() { return stagedBy; }
    public Instant getStagedAt() { return stagedAt; }
}
