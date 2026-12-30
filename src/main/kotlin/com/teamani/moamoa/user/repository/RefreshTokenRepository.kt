package com.teamani.moamoa.user.repository

import com.teamani.moamoa.user.entity.RefreshToken
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.OffsetDateTime

interface RefreshTokenRepository : JpaRepository<RefreshToken, Long> {

    // 토큰의 주인 조회 (사용자를 잠그기 전에는 엔티티를 읽지 않아, 잠근 뒤 findByToken이 최신 상태를 읽음)
    @Query("select r.userId from RefreshToken r where $MATCHES_TOKEN")
    fun findUserIdByToken(tokenHash: String, sessionId: String?): Long?

    // 지금 쓰는 토큰과 이미 교체된 토큰 모두 그 로그인의 행을 조회
    @Query("select r from RefreshToken r where $MATCHES_TOKEN")
    fun findByToken(tokenHash: String, sessionId: String?): RefreshToken?

    // 로그인 순서대로 조회 (로그인 시각이 같으면 먼저 만든 토큰 먼저)
    fun findAllByUserIdOrderByCreatedAtAscIdAsc(userId: Long): List<RefreshToken>

    // 같은 기기에서 이 토큰보다 나중에 로그인한 토큰이 있는지 확인
    fun existsByUserIdAndDeviceIdAndIdGreaterThan(userId: Long, deviceId: String, id: Long): Boolean

    // 같은 기기에서 이 토큰보다 먼저 로그인한 토큰 삭제
    @Modifying(flushAutomatically = true)
    @Query("delete from RefreshToken r where r.userId = :userId and r.deviceId = :deviceId and r.id < :id")
    fun deleteOlderDeviceTokens(userId: Long, deviceId: String, id: Long): Int

    // 재발급: 새 토큰으로 교체 (사용자 잠금 없이 처리되는 로그아웃으로 이미 삭제됐으면 0)
    @Modifying(flushAutomatically = true)
    @Query(
        """
        update RefreshToken r
        set r.previousTokenHash = r.tokenHash, r.tokenHash = :newTokenHash, r.sessionId = :sessionId,
            r.deviceId = :deviceId, r.expiresAt = :expiresAt, r.refreshedAt = :refreshedAt
        where r.id = :id
        """
    )
    fun rotate(
        id: Long,
        newTokenHash: String,
        sessionId: String,
        deviceId: String?,
        expiresAt: OffsetDateTime,
        refreshedAt: OffsetDateTime
    ): Int

    // 로그아웃: 요청한 사용자의 토큰일 때만 삭제 (방금 재발급으로 교체된 토큰이어도 그 로그인을 삭제)
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from RefreshToken r where r.userId = :userId and ($MATCHES_TOKEN)")
    fun deleteByTokenAndUserId(tokenHash: String, sessionId: String?, userId: Long): Int

    // 비밀번호 재설정: 해당 사용자의 모든 기기 토큰 삭제 (잠근 사용자 엔티티가 계속 관리되도록 영속성 컨텍스트는 비우지 않음)
    @Modifying(flushAutomatically = true)
    @Query("delete from RefreshToken r where r.userId = :userId")
    fun deleteAllByUserId(userId: Long): Int

    companion object {
        private const val MATCHES_TOKEN =
            "r.tokenHash = :tokenHash or r.previousTokenHash = :tokenHash or r.sessionId = :sessionId"
    }
}
