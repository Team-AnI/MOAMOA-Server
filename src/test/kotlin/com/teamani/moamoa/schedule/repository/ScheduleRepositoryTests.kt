package com.teamani.moamoa.schedule.repository

import com.teamani.moamoa.schedule.entity.Schedule
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime

// 실제 DB(H2)에서 기간과 겹치는 일정 조회, 일정 수정 시 투표 마감 유지 검증
@SpringBootTest
@ActiveProfiles("test")
class ScheduleRepositoryTests : BehaviorSpec() {

    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var scheduleRepository: ScheduleRepository

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    init {
        Given("조회 기간(10/11~10/12) 앞뒤와 걸쳐 있는 일정들이 저장되어 있을 때") {
            // 다른 테스트 데이터와 섞이지 않도록 전용 모임 ID 사용
            val meetingId = 9101L

            val multiDay = scheduleRepository.save(schedule(meetingId, "10/9~10/12 MT", "2026-10-09T10:00:00+09:00", "2026-10-12T18:00:00+09:00"))
            val inRange = scheduleRepository.save(schedule(meetingId, "10/11 러닝", "2026-10-11T07:00:00+09:00", "2026-10-11T09:00:00+09:00"))
            val noEndInRange = scheduleRepository.save(schedule(meetingId, "10/12 종료 시간 없음", "2026-10-12T20:00:00+09:00", null))
            scheduleRepository.save(schedule(meetingId, "기간 전에 끝난 일정", "2026-10-01T10:00:00+09:00", "2026-10-02T10:00:00+09:00"))
            scheduleRepository.save(schedule(meetingId, "기간 전 종료 시간 없음", "2026-10-10T23:00:00+09:00", null))
            scheduleRepository.save(schedule(meetingId, "기간 후 일정", "2026-10-13T00:00:00+09:00", null))
            scheduleRepository.save(schedule(9102L, "다른 모임 일정", "2026-10-11T10:00:00+09:00", null))

            When("[10/11 00:00, 10/13 00:00) 범위로 조회하면") {
                val result = scheduleRepository.findAllOverlapping(
                    meetingId,
                    OffsetDateTime.parse("2026-10-11T00:00:00+09:00"),
                    OffsetDateTime.parse("2026-10-13T00:00:00+09:00")
                )

                Then("기간 이전에 시작했지만 겹치는 여러 날 일정까지 포함해 시작 일시 순으로 반환한다") {
                    result.map { it.id } shouldContainExactly listOf(multiDay.id, inRange.id, noEndInRange.id)
                }
            }
        }

        // 배포 직후 투표 이전 SQL과 일정 수정이 겹치는 경우
        Given("투표 마감이 비어 있는 일정을 읽은 뒤, 다른 트랜잭션이 마감을 채웠을 때") {
            val scheduleId = checkNotNull(
                scheduleRepository.save(schedule(9103L, "11월 정기 모임", "2026-11-11T19:00:00+09:00", null)).id
            )
            val deadline = OffsetDateTime.parse("2026-11-10T21:00:00+09:00")
            val otherTransaction = TransactionTemplate(transactionManager).apply {
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            }

            When("먼저 읽은 일정의 제목을 수정하면") {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    val schedule = scheduleRepository.findById(scheduleId).orElseThrow()
                    otherTransaction.executeWithoutResult {
                        jdbcTemplate.update("update schedule set vote_deadline_at = ? where id = ?", deadline, scheduleId)
                    }
                    schedule.title = "11월 정기 모임 (장소 변경)"
                }

                Then("제목만 바뀌고 투표 마감은 유지된다") {
                    val updated = scheduleRepository.findById(scheduleId).orElseThrow()
                    updated.title shouldBe "11월 정기 모임 (장소 변경)"
                    updated.voteDeadlineAt?.toInstant() shouldBe deadline.toInstant()
                }
            }
        }
    }

    private fun schedule(meetingId: Long, title: String, startsAt: String, endedAt: String?) =
        Schedule(
            meetingId = meetingId,
            title = title,
            startsAt = OffsetDateTime.parse(startsAt),
            endedAt = endedAt?.let { OffsetDateTime.parse(it) }
        )
}
