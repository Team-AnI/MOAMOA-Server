package com.teamani.moamoa.user.service

import com.teamani.moamoa.global.auth.JwtTokenProvider
import com.teamani.moamoa.global.exception.ApiException
import com.teamani.moamoa.global.exception.ErrorCode
import com.teamani.moamoa.user.entity.RefreshToken
import com.teamani.moamoa.user.repository.AppUserRepository
import com.teamani.moamoa.user.repository.RefreshTokenRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// 액세스·리프레시 토큰 쌍
data class IssuedTokens(
    val accessToken: String,
    val refreshToken: String
)

@Service
class TokenService(
    private val jwtTokenProvider: JwtTokenProvider,
    private val refreshTokenRepository: RefreshTokenRepository,
    private val appUserRepository: AppUserRepository,
    @Value("\${jwt.secret}") secret: String
) {

    private val refreshTokenKey = SecretKeySpec(secret.toByteArray(), HMAC_ALGORITHM)

    // 리프레시 토큰은 해시만 저장하고 원문은 응답으로만 전달
    @Transactional
    fun issueTokens(userId: Long, deviceId: UUID? = null): IssuedTokens {
        lockActiveUser(userId)
        return createTokens(userId, deviceId?.toString())
    }

    // 그 기기의 리프레시 토큰과 액세스 토큰을 새로 발급 (없거나 만료된 토큰, 다른 기기의 토큰, 탈퇴한 사용자의 토큰은 401)
    // 이미 교체된 토큰이 다시 오면 유출로 보고 그 기기를 로그아웃. 401을 던져도 이 삭제는 저장되도록 롤백하지 않음
    @Transactional(noRollbackFor = [ApiException::class])
    fun reissueTokens(refreshToken: String, deviceId: UUID? = null): IssuedTokens {
        val tokenHash = sha256(refreshToken)
        val sessionId = sessionIdOf(refreshToken)
        val userId = refreshTokenRepository.findUserIdByToken(tokenHash, sessionId) ?: throw invalidRefreshToken()

        // 잠금 순서는 발급과 같이 사용자 → 토큰
        lockActiveUser(userId)

        // 잠금을 기다리는 사이 비밀번호 재설정이나 다른 기기 로그인으로 토큰이 삭제됐으면 401
        val token = refreshTokenRepository.findByToken(tokenHash, sessionId) ?: throw invalidRefreshToken()
        val tokenId = checkNotNull(token.id) { "리프레시 토큰 식별자가 없습니다." }
        val now = OffsetDateTime.now()

        // 동시 요청이나 응답 유실로 바로 전 토큰이 다시 온 경우는 잠시 허용
        val retried = token.previousTokenHash == tokenHash &&
            token.refreshedAt?.plusSeconds(REUSE_GRACE_SECONDS)?.isAfter(now) == true
        if (token.tokenHash != tokenHash && !retried) {
            refreshTokenRepository.deleteAllByIdInBatch(listOf(tokenId))
            throw invalidRefreshToken()
        }

        // 기기 ID가 저장된 토큰은 로그인한 기기에서만 재발급
        val requestedDeviceId = deviceId?.toString()
        if (token.expiresAt.isBefore(now) || (token.deviceId != null && token.deviceId != requestedDeviceId)) {
            throw invalidRefreshToken()
        }

        // 새 토큰은 이전 토큰으로 계산하므로 다시 온 요청에도 처음과 같은 토큰을 응답
        val newSessionId = token.sessionId ?: UUID.randomUUID().toString()
        val newRefreshToken = nextRefreshToken(newSessionId, refreshToken)
        if (!retried) {
            if (token.deviceId == null && requestedDeviceId != null) {
                claimDevice(userId, requestedDeviceId, tokenId)
            }
            val rotated = refreshTokenRepository.rotate(
                id = tokenId,
                newTokenHash = sha256(newRefreshToken),
                sessionId = newSessionId,
                deviceId = requestedDeviceId,
                expiresAt = now.plusDays(REFRESH_TOKEN_DAYS),
                refreshedAt = now
            )
            if (rotated == 0) {
                throw invalidRefreshToken()
            }
        }

        return IssuedTokens(
            accessToken = jwtTokenProvider.createAccessToken(userId),
            refreshToken = newRefreshToken
        )
    }

    // 요청한 사용자의 토큰만 삭제. 이미 삭제됐거나 다른 사용자의 토큰이어도 예외 없이 처리 (토큰 존재 여부를 알리지 않음)
    @Transactional
    fun revokeToken(userId: Long, refreshToken: String) {
        refreshTokenRepository.deleteByTokenAndUserId(sha256(refreshToken), sessionIdOf(refreshToken), userId)
    }

    // 기기 ID 없이 로그인한 토큰을 처음 받은 기기 ID의 토큰으로 정함 (기기마다 토큰 1개, 나중에 로그인한 토큰만 유지)
    private fun claimDevice(userId: Long, deviceId: String, tokenId: Long) {
        if (refreshTokenRepository.existsByUserIdAndDeviceIdAndIdGreaterThan(userId, deviceId, tokenId)) {
            throw invalidRefreshToken()
        }
        refreshTokenRepository.deleteOlderDeviceTokens(userId, deviceId, tokenId)
    }

    // 같은 사용자의 발급을 한 번에 하나씩 처리해 최대 기기 수를 지키고, 없거나 탈퇴한 사용자는 401
    private fun lockActiveUser(userId: Long) {
        val user = appUserRepository.findByIdForUpdate(userId)
        if (user == null || user.deletedAt != null) {
            throw ApiException(ErrorCode.UNAUTHORIZED)
        }
    }

    // 사용자 잠금을 얻은 뒤에만 호출
    private fun createTokens(userId: Long, deviceId: String?): IssuedTokens {
        deleteReplacedTokens(userId, deviceId)

        val sessionId = UUID.randomUUID().toString()
        val refreshToken = generateRefreshToken(sessionId)

        refreshTokenRepository.save(
            RefreshToken(
                userId = userId,
                tokenHash = sha256(refreshToken),
                sessionId = sessionId,
                deviceId = deviceId,
                expiresAt = OffsetDateTime.now().plusDays(REFRESH_TOKEN_DAYS)
            )
        )

        return IssuedTokens(
            accessToken = jwtTokenProvider.createAccessToken(userId),
            refreshToken = refreshToken
        )
    }

    // 같은 기기의 이전 토큰을 삭제하고, 새 토큰을 넣어도 최대 기기 수를 넘지 않도록 다른 기기 중 가장 오래 쓰지 않은 기기의 토큰부터 삭제
    private fun deleteReplacedTokens(userId: Long, deviceId: String?) {
        val (sameDevice, others) = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
            .partition { deviceId != null && it.deviceId == deviceId }
        val overLimit = (others.size - MAX_DEVICES + 1).coerceAtLeast(0)
        val replaced = sameDevice + others.sortedBy { it.refreshedAt ?: it.createdAt }.take(overLimit)
        if (replaced.isNotEmpty()) {
            refreshTokenRepository.deleteAllByIdInBatch(replaced.mapNotNull { it.id })
        }
    }

    // 리프레시 토큰은 "로그인 구분용 ID.비밀 값" 형식 (이 형식이 되기 전에 발급한 토큰은 구분용 ID 없음)
    // 요청 값을 그대로 DB 조회에 쓰지 않도록 UUID 형식이 아니면 없는 것으로 봄
    private fun sessionIdOf(refreshToken: String): String? =
        runCatching { UUID.fromString(refreshToken.substringBefore('.', "")).toString() }.getOrNull()

    private fun invalidRefreshToken() = ApiException(ErrorCode.UNAUTHORIZED, INVALID_REFRESH_TOKEN_MESSAGE)

    private fun generateRefreshToken(sessionId: String): String {
        val bytes = ByteArray(REFRESH_TOKEN_BYTES)
        secureRandom.nextBytes(bytes)
        return "$sessionId.${encode(bytes)}"
    }

    // 원문을 저장하지 않고도 같은 토큰을 다시 응답할 수 있게, 이전 토큰을 서버 비밀 키로 계산(HMAC)해 다음 토큰을 만듦
    private fun nextRefreshToken(sessionId: String, refreshToken: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM).apply { init(refreshTokenKey) }
        return "$sessionId.${encode(mac.doFinal("refresh-token:$refreshToken".toByteArray()))}"
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        private const val REFRESH_TOKEN_DAYS = 30L
        private const val REFRESH_TOKEN_BYTES = 32
        // 앱이 응답을 기다리는 시간(10초)이 지난 뒤 다시 요청해도 허용되도록 더 길게 둠
        private const val REUSE_GRACE_SECONDS = 60L
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val MAX_DEVICES = 3
        private const val INVALID_REFRESH_TOKEN_MESSAGE = "리프레시 토큰이 유효하지 않습니다."
        private val secureRandom = SecureRandom()
    }
}

// SHA-256 해시를 소문자 16진수 문자열로 변환 (리프레시 토큰, 탈퇴 이메일 비교용)
internal fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
