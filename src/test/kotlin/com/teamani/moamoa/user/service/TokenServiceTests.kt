package com.teamani.moamoa.user.service

import com.teamani.moamoa.global.auth.JwtTokenProvider
import com.teamani.moamoa.global.exception.ApiException
import com.teamani.moamoa.global.exception.ErrorCode
import com.teamani.moamoa.user.entity.AppUser
import com.teamani.moamoa.user.entity.RefreshToken
import com.teamani.moamoa.user.repository.AppUserRepository
import com.teamani.moamoa.user.repository.RefreshTokenRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.`when`
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

class TokenServiceTests : BehaviorSpec({

    val jwtTokenProvider: JwtTokenProvider = mock(JwtTokenProvider::class.java)
    val refreshTokenRepository: RefreshTokenRepository = mock(RefreshTokenRepository::class.java)
    val appUserRepository: AppUserRepository = mock(AppUserRepository::class.java)
    val tokenService = TokenService(jwtTokenProvider, refreshTokenRepository, appUserRepository, "test-secret")

    val userId = 7L

    fun token(id: Long, expiresAt: OffsetDateTime = OffsetDateTime.now().plusDays(1), deviceId: UUID? = null) =
        RefreshToken(id = id, userId = userId, tokenHash = "hash-$id", deviceId = deviceId?.toString(), expiresAt = expiresAt)

    fun user(deletedAt: OffsetDateTime? = null) = AppUser(
        id = userId,
        name = "김모아",
        email = "moa@example.com",
        password = "encoded",
        termsAgreedAt = OffsetDateTime.now(),
        deletedAt = deletedAt
    )

    beforeEach {
        reset(jwtTokenProvider, refreshTokenRepository, appUserRepository)
        `when`(jwtTokenProvider.createAccessToken(userId)).thenReturn("access")
        `when`(appUserRepository.findByIdForUpdate(userId)).thenReturn(user())
    }

    Given("토큰을 발급할 때") {
        When("사용자가 없거나 탈퇴했으면") {
            Then("401 UNAUTHORIZED이고 토큰을 조회·저장하지 않는다") {
                listOf(null, user(deletedAt = OffsetDateTime.now())).forEach { found ->
                    reset(refreshTokenRepository)
                    `when`(appUserRepository.findByIdForUpdate(userId)).thenReturn(found)

                    val exception = shouldThrow<ApiException> { tokenService.issueTokens(userId) }

                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                    verify(refreshTokenRepository, never()).findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                    verify(refreshTokenRepository, never()).save(any(RefreshToken::class.java))
                }
            }
        }

        When("토큰을 발급하면") {
            Then("사용자를 잠근 뒤 기존 토큰 수를 확인한다") {
                tokenService.issueTokens(userId)

                val order = inOrder(appUserRepository, refreshTokenRepository)
                order.verify(appUserRepository).findByIdForUpdate(userId)
                order.verify(refreshTokenRepository).findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
            }
        }

        When("기존 토큰이 최대 기기 수보다 적으면") {
            Then("리프레시 토큰은 해시만 30일 만료로 저장하고, 원문과 액세스 토큰을 반환한다") {
                `when`(refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)).thenReturn(listOf(token(1L), token(2L)))

                val tokens = tokenService.issueTokens(userId)

                val captor = ArgumentCaptor.forClass(RefreshToken::class.java)
                verify(refreshTokenRepository).save(captor.capture())
                val saved = captor.value
                saved.userId shouldBe userId
                saved.tokenHash shouldBe sha256(tokens.refreshToken)
                (Duration.between(OffsetDateTime.now().plusDays(30), saved.expiresAt).abs() < Duration.ofMinutes(1)) shouldBe true
                tokens.accessToken shouldBe "access"
                verify(refreshTokenRepository, never()).deleteAllByIdInBatch(anyList())
            }
        }

        When("이미 최대 기기 수(3개)만큼 토큰이 있으면") {
            Then("가장 오래된 토큰 1개를 삭제한 뒤 새 토큰을 저장한다") {
                `when`(refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId))
                    .thenReturn(listOf(token(1L), token(2L), token(3L)))

                tokenService.issueTokens(userId)

                val order = inOrder(refreshTokenRepository)
                order.verify(refreshTokenRepository).deleteAllByIdInBatch(listOf(1L))
                order.verify(refreshTokenRepository).save(any(RefreshToken::class.java))
            }
        }

        When("기기 ID 없이 로그인한 토큰을 포함해 3개가 있고 새 기기에서 로그인하면") {
            Then("기기 ID 없는 토큰도 1대로 세어 가장 오래된 토큰을 삭제한다") {
                `when`(refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId))
                    .thenReturn(listOf(token(1L), token(2L, deviceId = UUID.randomUUID()), token(3L)))

                tokenService.issueTokens(userId, UUID.randomUUID())

                verify(refreshTokenRepository).deleteAllByIdInBatch(listOf(1L))
            }
        }

        When("먼저 로그인했지만 최근에 재발급한 기기가 있으면") {
            Then("로그인 순서가 아니라 가장 오래 쓰지 않은 기기의 토큰을 삭제한다") {
                val now = OffsetDateTime.now()
                fun device(id: Long, createdAt: OffsetDateTime, refreshedAt: OffsetDateTime?) = RefreshToken(
                    id = id, userId = userId, tokenHash = "hash-$id", expiresAt = now.plusDays(1),
                    createdAt = createdAt, refreshedAt = refreshedAt
                )
                `when`(refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)).thenReturn(
                    listOf(
                        device(1L, now.minusDays(9), now.minusHours(1)),
                        device(2L, now.minusDays(8), now.minusDays(5)),
                        device(3L, now.minusDays(4), null)
                    )
                )

                tokenService.issueTokens(userId)

                verify(refreshTokenRepository).deleteAllByIdInBatch(listOf(2L))
            }
        }

        When("매번 발급하면") {
            Then("리프레시 토큰 원문이 서로 다르다") {
                val first = tokenService.issueTokens(userId).refreshToken
                val second = tokenService.issueTokens(userId).refreshToken

                (first == second) shouldBe false
            }
        }
    }

    Given("리프레시 토큰으로 재발급할 때") {
        val refreshToken = "old-refresh"
        val tokenHash = sha256(refreshToken)

        // 사용자를 잠그기 전에는 주인만, 잠근 뒤에는 토큰 행을 조회
        fun stored(token: RefreshToken?) {
            `when`(refreshTokenRepository.findUserIdByToken(tokenHash, null)).thenReturn(userId)
            `when`(refreshTokenRepository.findByToken(tokenHash, null)).thenReturn(token)
        }

        fun current(expiresAt: OffsetDateTime = OffsetDateTime.now().plusDays(1), deviceId: UUID? = null) =
            RefreshToken(id = 1L, userId = userId, tokenHash = tokenHash, deviceId = deviceId?.toString(), expiresAt = expiresAt)

        fun shouldRejectWithoutDelete(deviceId: UUID? = null) {
            shouldThrow<ApiException> { tokenService.reissueTokens(refreshToken, deviceId) }
                .errorCode shouldBe ErrorCode.UNAUTHORIZED
            verify(jwtTokenProvider, never()).createAccessToken(anyLong())
            verify(refreshTokenRepository, never()).deleteAllByIdInBatch(anyList())
        }

        When("저장된 토큰이 없으면") {
            Then("401 UNAUTHORIZED이고 액세스 토큰을 발급하지 않는다") {
                `when`(refreshTokenRepository.findUserIdByToken(tokenHash, null)).thenReturn(null)

                shouldRejectWithoutDelete()
            }
        }

        When("토큰 앞부분이 UUID 형식이 아니면") {
            Then("그 값을 조회에 쓰지 않고 401 UNAUTHORIZED이다") {
                listOf("\u0000.secret", "not-uuid.secret", ".secret").forEach { invalid ->
                    `when`(refreshTokenRepository.findUserIdByToken(sha256(invalid), null)).thenReturn(null)

                    shouldThrow<ApiException> { tokenService.reissueTokens(invalid) }
                        .errorCode shouldBe ErrorCode.UNAUTHORIZED

                    verify(refreshTokenRepository).findUserIdByToken(sha256(invalid), null)
                }
            }
        }

        When("토큰이 만료되었으면") {
            Then("401 UNAUTHORIZED이고 액세스 토큰을 발급하지 않는다") {
                stored(current(expiresAt = OffsetDateTime.now().minusMinutes(1)))

                shouldRejectWithoutDelete()
            }
        }

        When("사용자 잠금을 기다리는 사이 토큰이 삭제됐으면") {
            Then("401 UNAUTHORIZED이고 액세스 토큰을 발급하지 않는다") {
                stored(null)

                shouldRejectWithoutDelete()
            }
        }

        When("새 토큰으로 교체하기 직전에 로그아웃으로 토큰이 삭제됐으면") {
            Then("401 UNAUTHORIZED이고 액세스 토큰을 발급하지 않는다") {
                // mock의 rotate는 기본값 0(교체한 행 없음)을 반환
                stored(current())

                shouldRejectWithoutDelete()
            }
        }

        When("토큰 주인이 탈퇴했으면") {
            Then("401 UNAUTHORIZED이고 토큰 행을 조회하지 않는다") {
                stored(current())
                `when`(appUserRepository.findByIdForUpdate(userId)).thenReturn(user(deletedAt = OffsetDateTime.now()))

                shouldRejectWithoutDelete()
                verify(refreshTokenRepository, never()).findByToken(tokenHash, null)
            }
        }

        val deviceId = UUID.randomUUID()
        listOf("다른 기기 ID" to UUID.randomUUID(), "기기 ID 없음" to null).forEach { (case, requested) ->
            When("기기 ID가 저장된 토큰인데 요청이 '$case'이면") {
                Then("401 UNAUTHORIZED이고 토큰은 삭제하지 않는다") {
                    stored(current(deviceId = deviceId))

                    shouldRejectWithoutDelete(requested)
                }
            }
        }
    }

    Given("로그아웃으로 토큰을 폐기할 때") {
        When("이미 삭제됐거나 다른 사용자의 토큰이어도") {
            Then("예외 없이 요청한 사용자 기준으로 토큰 해시와 로그인 구분용 ID로 삭제를 요청한다") {
                val sessionId = UUID.randomUUID().toString()

                tokenService.revokeToken(userId, "$sessionId.secret")

                verify(refreshTokenRepository).deleteByTokenAndUserId(sha256("$sessionId.secret"), sessionId, userId)
            }
        }
    }
})
