package com.teamani.moamoa.global.exception

import com.teamani.moamoa.global.response.DisplayType
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class ErrorCodeTests : BehaviorSpec({

    Given("정수로 바꾼 에러 코드가 주어졌을 때") {
        val integerCodes = ErrorCode.entries.filter { it.code is Int }

        When("코드 값과 표시 형식을 확인하면") {
            Then("통신규약에서 정한 값과 같다") {
                integerCodes.map { Triple(it.status.value(), it.code, it.displayType) } shouldContainExactlyInAnyOrder listOf(
                    Triple(401, 40101, DisplayType.NONE),
                    Triple(401, 40171, DisplayType.TOAST),
                    Triple(403, 40311, DisplayType.DIALOG),
                    Triple(403, 40312, DisplayType.DIALOG),
                    Triple(403, 40341, DisplayType.DIALOG),
                )
            }
            Then("HTTP 상태 3자리로 시작하고 중복되지 않으며 표시 형식이 있다") {
                integerCodes.map { it.code }.shouldBeUnique()
                integerCodes.forEach {
                    withClue(it.name) {
                        (it.code as Int) / 100 shouldBe it.status.value()
                        it.displayType.shouldNotBeNull()
                    }
                }
            }
        }
    }

    Given("아직 문자열인 에러 코드가 주어졌을 때") {
        When("표시 형식을 확인하면") {
            Then("지정하지 않는다") {
                ErrorCode.entries.filter { it.code is String }.forEach {
                    withClue(it.name) { it.displayType.shouldBeNull() }
                }
            }
        }
    }
})
