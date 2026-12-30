package com.teamani.moamoa.user.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.OffsetDateTime

// 기기마다 한 행 (토큰 원문이 아니라 해시를 저장)
@Entity
@Table(
    name = "refresh_token",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_refresh_token_token_hash", columnNames = ["token_hash"]),
        UniqueConstraint(name = "uk_refresh_token_session_id", columnNames = ["session_id"]),
    ],
    indexes = [
        Index(name = "idx_refresh_token_previous_token_hash", columnList = "previous_token_hash"),
    ],
)
class RefreshToken(
    // 토큰 소유자 ID
    @Column(nullable = false)
    val userId: Long,

    // 리프레시 토큰 해시
    @Column(nullable = false, length = 255)
    val tokenHash: String,

    // 로그인 구분용 ID (리프레시 토큰 앞부분에 넣어 이미 교체된 토큰이 어느 로그인의 것인지 찾음, 이 값이 생기기 전 로그인은 첫 재발급 때 저장)
    @Column(length = 36)
    val sessionId: String? = null,

    // 바로 전 리프레시 토큰 해시 (재발급한 적이 없으면 null)
    @Column(length = 255)
    val previousTokenHash: String? = null,

    // 로그인한 기기의 ID (앱이 만든 UUID, 기기 ID 없이 로그인했으면 null)
    @Column(length = 36)
    val deviceId: String? = null,

    // 만료 일시 (로그인·재발급 후 30일)
    @Column(nullable = false)
    val expiresAt: OffsetDateTime,

    // 로그인 일시
    @Column(nullable = false, updatable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    // 마지막 재발급 일시 (재발급한 적이 없으면 null)
    val refreshedAt: OffsetDateTime? = null,

    // 기본 키 (PK)
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null
)
