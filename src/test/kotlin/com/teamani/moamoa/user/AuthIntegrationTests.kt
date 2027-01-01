package com.teamani.moamoa.user

import com.teamani.moamoa.global.exception.ApiException
import com.teamani.moamoa.global.exception.ErrorCode
import com.teamani.moamoa.user.dto.LoginRequest
import com.teamani.moamoa.user.dto.LogoutRequest
import com.teamani.moamoa.user.dto.TokenRefreshRequest
import com.teamani.moamoa.user.dto.UserSignUpRequest
import com.teamani.moamoa.user.entity.RefreshToken
import com.teamani.moamoa.user.repository.AppUserRepository
import com.teamani.moamoa.user.repository.RefreshTokenRepository
import com.teamani.moamoa.user.service.AuthService
import com.teamani.moamoa.user.service.UserService
import com.teamani.moamoa.user.service.sha256
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// 실제 DB(H2)에서 로그인·재발급·로그아웃과 기기 수 제한을 검증
@SpringBootTest
@ActiveProfiles("test")
class AuthIntegrationTests : BehaviorSpec() {

    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var authService: AuthService

    @Autowired
    lateinit var userService: UserService

    @Autowired
    lateinit var appUserRepository: AppUserRepository

    @Autowired
    lateinit var refreshTokenRepository: RefreshTokenRepository

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    init {
        Given("가입한 사용자가 있을 때") {
            val email = "login-user@example.com"
            signUp(email)

            When("맞는 이메일과 비밀번호로 로그인하면") {
                val response = authService.login(LoginRequest(email, PASSWORD))

                Then("토큰을 발급한다") {
                    response.accessToken shouldNotBe ""
                    stored(response.refreshToken) shouldNotBe null
                }
            }

            When("대소문자만 다른 이메일로 로그인하면") {
                val response = authService.login(LoginRequest(email.uppercase(), PASSWORD))

                Then("같은 계정으로 로그인된다") {
                    response.accessToken shouldNotBe ""
                }
            }

            When("비밀번호가 틀리면") {
                val exception = shouldThrow<ApiException> { authService.login(LoginRequest(email, "wrong1234")) }

                Then("UNAUTHORIZED 예외가 발생한다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }

            When("72자를 넘는 비밀번호로 로그인하면") {
                val exception = shouldThrow<ApiException> {
                    authService.login(LoginRequest(email, "a1" + "b".repeat(100)))
                }

                Then("서버 오류 없이 UNAUTHORIZED 예외가 발생한다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }

            When("없는 이메일이면") {
                val exception = shouldThrow<ApiException> {
                    authService.login(LoginRequest("none@example.com", PASSWORD))
                }

                Then("비밀번호가 틀린 경우와 같은 응답이다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                    exception.message shouldBe "이메일 또는 비밀번호가 올바르지 않습니다."
                }
            }
        }

        Given("탈퇴한 사용자가 있을 때") {
            val email = "login-withdrawn@example.com"
            val user = appUserRepository.findById(signUp(email)).orElseThrow()
            user.deletedAt = OffsetDateTime.now()
            appUserRepository.save(user)

            When("로그인하면") {
                val exception = shouldThrow<ApiException> { authService.login(LoginRequest(email, PASSWORD)) }

                Then("UNAUTHORIZED 예외가 발생한다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }
        }

        Given("가입으로 기기 1대가 등록된 사용자가 3번 더 로그인할 때") {
            val email = "login-devices@example.com"
            val userId = signUp(email)
            val signUpToken = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).single()

            When("4번째 기기로 로그인하면") {
                repeat(3) { authService.login(LoginRequest(email, PASSWORD)) }

                Then("기기는 3대로 유지되고 가장 오래된 기기의 토큰이 삭제된다") {
                    val tokens = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)

                    tokens.size shouldBe 3
                    tokens.none { it.id == signUpToken.id } shouldBe true
                }
            }
        }

        Given("유효한 리프레시 토큰이 있을 때") {
            val email = "refresh-user@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val before = checkNotNull(stored(login.refreshToken))
            jdbcTemplate.update(
                "update refresh_token set expires_at = ? where id = ?", OffsetDateTime.now().plusDays(1), before.id
            )

            When("재발급하면") {
                val reissued = authService.refresh(TokenRefreshRequest(login.refreshToken))

                Then("두 토큰을 새로 발급하고, 같은 행에서 토큰만 교체되며 만료 일시가 30일 뒤로 늘어난다") {
                    reissued.accessToken shouldNotBe ""
                    reissued.refreshToken shouldNotBe login.refreshToken
                    stored(login.refreshToken) shouldBe null
                    val after = checkNotNull(stored(reissued.refreshToken))
                    after.id shouldBe before.id
                    after.expiresAt.isAfter(OffsetDateTime.now().plusDays(29)) shouldBe true
                }

                Then("응답을 받지 못해 바로 전 토큰으로 다시 요청하면 같은 새 토큰을 응답한다") {
                    authService.refresh(TokenRefreshRequest(login.refreshToken)).refreshToken shouldBe reissued.refreshToken
                }

                Then("앱의 응답 대기 시간(10초)이 지난 뒤 다시 요청해도 같은 새 토큰을 응답한다") {
                    setRefreshedSecondsAgo(userId, 50)

                    authService.refresh(TokenRefreshRequest(login.refreshToken)).refreshToken shouldBe reissued.refreshToken
                }

                Then("새 토큰으로 이어서 재발급할 수 있다") {
                    authService.refresh(TokenRefreshRequest(reissued.refreshToken)).refreshToken shouldNotBe reissued.refreshToken
                }
            }
        }

        Given("두 기기에서 로그인해 한 기기가 재발급한 뒤") {
            listOf(
                "허용 시간(60초)이 지나 바로 전 토큰이 다시 오면" to 1,
                "두 번 전 토큰이 다시 오면" to 2
            ).forEachIndexed { index, (case, refreshCount) ->
                When(case) {
                    val email = "refresh-reuse-$index@example.com"
                    val userId = signUp(email)
                    val login = authService.login(LoginRequest(email, PASSWORD))
                    val otherLogin = authService.login(LoginRequest(email, PASSWORD))
                    val latest = (1..refreshCount).fold(login.refreshToken) { token, _ ->
                        authService.refresh(TokenRefreshRequest(token)).refreshToken
                    }
                    if (refreshCount == 1) setRefreshedSecondsAgo(userId, 61)

                    val exception = shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest(login.refreshToken)) }

                    Then("401이고 그 기기만 로그아웃되며 다른 기기의 로그인은 유지된다") {
                        exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                        stored(latest) shouldBe null
                        shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest(latest)) }
                            .errorCode shouldBe ErrorCode.UNAUTHORIZED
                        authService.refresh(TokenRefreshRequest(otherLogin.refreshToken)).accessToken shouldNotBe ""
                    }
                }
            }
        }

        Given("로그인 구분용 ID가 생기기 전에 발급된 리프레시 토큰이 있을 때") {
            val userId = signUp("refresh-legacy@example.com")
            refreshTokenRepository.save(
                RefreshToken(userId = userId, tokenHash = sha256("legacy-token"), expiresAt = OffsetDateTime.now().plusDays(1))
            )

            When("재발급하면") {
                val reissued = authService.refresh(TokenRefreshRequest("legacy-token")).refreshToken

                Then("로그인이 유지된 채 새 형식의 토큰으로 바뀐다") {
                    stored(reissued)?.sessionId shouldBe reissued.substringBefore('.')
                }

                Then("허용 시간이 지나 이전 토큰이 다시 오면 그 기기를 로그아웃한다") {
                    setRefreshedSecondsAgo(userId, 61)

                    shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest("legacy-token")) }
                        .errorCode shouldBe ErrorCode.UNAUTHORIZED
                    stored(reissued) shouldBe null
                }
            }
        }

        Given("유효한 리프레시 토큰을 가진 사용자가 탈퇴했을 때") {
            val email = "refresh-withdrawn@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val user = appUserRepository.findById(userId).orElseThrow()
            user.deletedAt = OffsetDateTime.now()
            appUserRepository.save(user)
            val tokensBefore = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).map { it.id }

            When("그 토큰으로 재발급하면") {
                val exception = shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest(login.refreshToken)) }

                Then("UNAUTHORIZED 예외가 발생하고 토큰은 새로 저장되거나 삭제되지 않는다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).map { it.id } shouldBe tokensBefore
                }
            }
        }

        Given("같은 리프레시 토큰으로 재발급 요청이 동시에 들어올 때") {
            val email = "refresh-concurrent@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val tokensBefore = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).map { it.id }

            When("요청을 동시에 실행하면") {
                val refreshed = CopyOnWriteArrayList<String>()
                val results = runConcurrently(
                    List(4) { { refreshed.add(authService.refresh(TokenRefreshRequest(login.refreshToken)).refreshToken) } }
                )

                Then("모두 같은 새 토큰을 받고 저장된 행은 늘지 않는다") {
                    results.filterNotNull() shouldBe emptyList()
                    refreshed.toSet() shouldBe setOf(refreshed.first())
                    stored(refreshed.first()) shouldNotBe null
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).map { it.id } shouldBe tokensBefore
                }
            }
        }

        Given("기기 3대에서 로그인한 사용자가 있을 때") {
            val email = "device-id@example.com"
            val (deviceA, deviceB, deviceC, deviceD) = List(4) { UUID.randomUUID() }
            val userId = signUp(email, deviceA)
            fun deviceIds() = refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).map { it.deviceId }
            val oldLogin = authService.login(LoginRequest(email, PASSWORD), deviceB)
            authService.login(LoginRequest(email, PASSWORD), deviceC)

            When("이미 로그인한 기기에서 다시 로그인하면") {
                val newLogin = authService.login(LoginRequest(email, PASSWORD), deviceB)

                Then("그 기기의 토큰만 교체되고 다른 기기의 로그인은 유지된다") {
                    deviceIds() shouldBe listOf(deviceA, deviceC, deviceB).map { it.toString() }
                    stored(oldLogin.refreshToken) shouldBe null
                    stored(newLogin.refreshToken) shouldNotBe null
                }
            }

            When("새 기기에서 로그인하면") {
                authService.login(LoginRequest(email, PASSWORD), deviceD)

                Then("재발급한 적이 없으면 로그인한 지 가장 오래된 기기가 로그아웃된다") {
                    deviceIds() shouldBe listOf(deviceC, deviceB, deviceD).map { it.toString() }
                }
            }
        }

        Given("기기 3대 중 가장 먼저 로그인한 기기가 최근에 재발급했을 때") {
            val email = "device-recent@example.com"
            val (deviceA, deviceB, deviceC, deviceD) = List(4) { UUID.randomUUID() }
            val userId = signUp(email)
            val loginA = authService.login(LoginRequest(email, PASSWORD), deviceA)
            authService.login(LoginRequest(email, PASSWORD), deviceB)
            authService.login(LoginRequest(email, PASSWORD), deviceC)
            authService.refresh(TokenRefreshRequest(loginA.refreshToken), deviceA)

            When("새 기기에서 로그인하면") {
                authService.login(LoginRequest(email, PASSWORD), deviceD)

                Then("가장 오래 쓰지 않은 기기가 로그아웃되고 최근에 쓴 기기는 유지된다") {
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                        .map { it.deviceId } shouldBe listOf(deviceA, deviceC, deviceD).map { it.toString() }
                }
            }
        }

        Given("기기 ID 없이 로그인한 사용자가 있을 때") {
            val email = "device-adopt@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val deviceId = UUID.randomUUID()

            When("기기 ID를 보내 재발급하면") {
                val reissued = authService.refresh(TokenRefreshRequest(login.refreshToken), deviceId)

                Then("그 기기의 토큰이 되어 다른 기기에서는 재발급할 수 없다") {
                    listOf(UUID.randomUUID(), null).forEach { other ->
                        shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest(reissued.refreshToken), other) }
                            .errorCode shouldBe ErrorCode.UNAUTHORIZED
                    }
                    stored(reissued.refreshToken)?.deviceId shouldBe deviceId.toString()
                }
            }

            When("같은 기기에서 다시 로그인하면") {
                authService.login(LoginRequest(email, PASSWORD), deviceId)

                Then("이전 토큰이 교체되어 1대로 센다") {
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                        .map { it.deviceId } shouldBe listOf(null, deviceId.toString())
                }
            }
        }

        Given("기기 ID로 로그인한 뒤 같은 기기에서 기기 ID 없이 다시 로그인했을 때") {
            val email = "device-relogin-without-id@example.com"
            val userId = signUp(email)
            val deviceId = UUID.randomUUID()
            authService.login(LoginRequest(email, PASSWORD), deviceId)
            val newLogin = authService.login(LoginRequest(email, PASSWORD))

            When("새 토큰으로 기기 ID를 보내 재발급하면") {
                val reissued = authService.refresh(TokenRefreshRequest(newLogin.refreshToken), deviceId)

                Then("성공하고 먼저 로그인한 토큰은 삭제되어 그 기기의 토큰은 1개다") {
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                        .filter { it.deviceId == deviceId.toString() }
                        .map { it.tokenHash } shouldBe listOf(sha256(reissued.refreshToken))
                }
            }
        }

        Given("기기 ID 없는 이전 토큰이 남은 채 같은 기기에서 기기 ID로 새로 로그인했을 때") {
            val email = "device-adopt-old@example.com"
            val userId = signUp(email)
            val deviceId = UUID.randomUUID()
            val oldLogin = authService.login(LoginRequest(email, PASSWORD))
            val newLogin = authService.login(LoginRequest(email, PASSWORD), deviceId)

            When("이전 토큰으로 그 기기에서 재발급하면") {
                val exception = shouldThrow<ApiException> {
                    authService.refresh(TokenRefreshRequest(oldLogin.refreshToken), deviceId)
                }

                Then("401이고 그 기기의 토큰은 새로 로그인한 1개로 유지된다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                        .filter { it.deviceId == deviceId.toString() }
                        .map { it.tokenHash } shouldBe listOf(sha256(newLogin.refreshToken))
                }
            }
        }

        Given("기기 ID 없는 토큰으로 같은 기기가 동시에 여러 번 재발급할 때") {
            val email = "device-adopt-same@example.com"
            signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val deviceId = UUID.randomUUID()

            When("4건이 동시에 들어오면") {
                val results = runConcurrently(
                    List(4) { { authService.refresh(TokenRefreshRequest(login.refreshToken), deviceId) } }
                )

                Then("모두 성공한다") {
                    results.filterNotNull() shouldBe emptyList()
                }
            }
        }

        Given("기기 ID 없는 토큰으로 서로 다른 두 기기가 동시에 재발급할 때") {
            val email = "device-adopt-race@example.com"
            signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))

            When("2건이 동시에 들어오면") {
                val results = runConcurrently(
                    List(2) { { authService.refresh(TokenRefreshRequest(login.refreshToken), UUID.randomUUID()) } }
                )

                Then("한 기기만 성공하고 다른 기기는 401이다") {
                    results.count { it == null } shouldBe 1
                    (results.filterNotNull().single() as ApiException).errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }
        }

        Given("한 기기에서 두 계정으로 로그인할 때") {
            val deviceId = UUID.randomUUID()
            val userIds = listOf("device-shared-1@example.com", "device-shared-2@example.com").map { signUp(it, deviceId) }

            Then("계정마다 따로 세어 서로의 토큰을 지우지 않는다") {
                userIds.forEach { userId ->
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId).size shouldBe 1
                }
            }
        }

        Given("같은 기기에서 동시에 여러 번 로그인할 때") {
            val email = "device-concurrent@example.com"
            val userId = signUp(email)
            val deviceId = UUID.randomUUID()

            When("4건이 동시에 들어오면") {
                val results = runConcurrently(List(4) { { authService.login(LoginRequest(email, PASSWORD), deviceId) } })

                Then("모두 성공하고 그 기기의 토큰은 1개만 남는다") {
                    results.filterNotNull() shouldBe emptyList()
                    refreshTokenRepository.findAllByUserIdOrderByCreatedAtAscIdAsc(userId)
                        .map { it.deviceId } shouldBe listOf(null, deviceId.toString())
                }
            }
        }

        Given("없거나 만료된 리프레시 토큰이 주어졌을 때") {
            val userId = signUp("refresh-expired@example.com")
            refreshTokenRepository.save(
                RefreshToken(
                    userId = userId,
                    tokenHash = sha256("expired-token"),
                    expiresAt = OffsetDateTime.now().minusSeconds(1)
                )
            )

            When("없는 토큰으로 재발급하면") {
                val exception = shouldThrow<ApiException> { authService.refresh(TokenRefreshRequest("unknown")) }

                Then("UNAUTHORIZED 예외가 발생한다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }

            When("만료된 토큰으로 재발급하면") {
                val exception = shouldThrow<ApiException> {
                    authService.refresh(TokenRefreshRequest("expired-token"))
                }

                Then("UNAUTHORIZED 예외가 발생한다") {
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }
            }
        }

        Given("로그인한 기기가 있을 때") {
            val email = "logout-user@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))

            When("로그아웃하면") {
                authService.logout(userId, LogoutRequest(login.refreshToken))

                Then("기존 리프레시 토큰으로 재발급할 수 없다") {
                    val exception = shouldThrow<ApiException> {
                        authService.refresh(TokenRefreshRequest(login.refreshToken))
                    }
                    exception.errorCode shouldBe ErrorCode.UNAUTHORIZED
                }

                Then("같은 토큰으로 다시 로그아웃해도 오류가 나지 않는다") {
                    authService.logout(userId, LogoutRequest(login.refreshToken))
                }
            }
        }

        Given("재발급으로 막 교체된 이전 토큰을 가진 기기가 있을 때") {
            val email = "logout-rotated@example.com"
            val userId = signUp(email)
            val login = authService.login(LoginRequest(email, PASSWORD))
            val reissued = authService.refresh(TokenRefreshRequest(login.refreshToken))

            When("이전 토큰으로 로그아웃하면") {
                authService.logout(userId, LogoutRequest(login.refreshToken))

                Then("그 기기의 새 토큰도 삭제된다") {
                    stored(reissued.refreshToken) shouldBe null
                }
            }
        }

        Given("다른 사용자의 리프레시 토큰으로 로그아웃을 요청할 때") {
            val ownerEmail = "logout-owner@example.com"
            signUp(ownerEmail)
            val ownerLogin = authService.login(LoginRequest(ownerEmail, PASSWORD))
            val otherUserId = signUp("logout-other@example.com")

            When("로그아웃하면") {
                authService.logout(otherUserId, LogoutRequest(ownerLogin.refreshToken))

                Then("오류 없이 끝나지만 토큰 주인의 리프레시 토큰은 삭제되지 않는다") {
                    stored(ownerLogin.refreshToken) shouldNotBe null
                }
            }
        }
    }

    private fun stored(refreshToken: String): RefreshToken? =
        refreshTokenRepository.findAll().find { it.tokenHash == sha256(refreshToken) }

    // 마지막 재발급이 지정한 시간(초) 전에 있었던 상태로 만듦
    private fun setRefreshedSecondsAgo(userId: Long, seconds: Long) {
        jdbcTemplate.update(
            "update refresh_token set refreshed_at = ? where user_id = ? and refreshed_at is not null",
            OffsetDateTime.now().minusSeconds(seconds), userId
        )
    }

    private fun signUp(email: String, deviceId: UUID? = null): Long =
        userService.signUp(
            UserSignUpRequest(name = "김모아", email = email, password = PASSWORD, agreedToTerms = true),
            deviceId
        ).userId

    // 모든 작업을 같은 시점에 시작하고, 작업별 예외(성공이면 null)를 순서대로 반환
    private fun runConcurrently(tasks: List<() -> Any?>): List<Throwable?> {
        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(tasks.size)

        try {
            val futures = tasks.map { task ->
                executor.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        runCatching { task() }.exceptionOrNull()
                    }
                )
            }
            ready.await()
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val PASSWORD = "moamoa1234"
    }
}
