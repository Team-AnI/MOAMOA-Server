package com.teamani.moamoa.global.exception

import com.teamani.moamoa.global.response.DisplayType
import org.springframework.http.HttpStatus

// Team-AnI 공통 예외 처리 가이드 v1 기준 에러 코드 중 현재 기능에 필요한 코드만 정의
// code는 프론트엔드와의 계약이므로 값 변경 금지 (정수 코드 전환 중이라 문자열과 정수를 함께 사용)
// 정수 코드는 HTTP 상태 3자리로 시작하고 displayType을 함께 지정
enum class ErrorCode(
    val status: HttpStatus,
    val code: Any,
    val message: String,
    val displayType: DisplayType? = null,
) {
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "요청값 검증에 실패했습니다."),
    INPUT_ERROR(HttpStatus.BAD_REQUEST, "INPUT_ERROR", "요청값 형식이 올바르지 않습니다."),
    JSON_PARSE_ERROR(HttpStatus.BAD_REQUEST, "JSON_PARSE_ERROR", "요청 본문(JSON) 형식이 올바르지 않습니다."),
    MISSING_REQUIRED_VALUE(HttpStatus.BAD_REQUEST, "MISSING_REQUIRED_VALUE", "필수 요청값이 누락되었습니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, 40101, "로그인이 필요합니다.", DisplayType.NONE),
    LOGIN_FAILED(HttpStatus.UNAUTHORIZED, 40171, "이메일 또는 비밀번호가 올바르지 않습니다.", DisplayType.TOAST),
    NOT_MEETING_MEMBER(HttpStatus.FORBIDDEN, 40311, "모임 구성원만 요청할 수 있습니다.", DisplayType.DIALOG),
    NOT_MEETING_ADMIN(HttpStatus.FORBIDDEN, 40312, "모임 관리자만 요청할 수 있습니다.", DisplayType.DIALOG),
    NOT_SETTLEMENT_TARGET(HttpStatus.FORBIDDEN, 40341, "정산 대상 구성원만 납부 완료를 제출할 수 있습니다.", DisplayType.DIALOG),
    FORBIDDEN(HttpStatus.FORBIDDEN, "FORBIDDEN", "요청을 수행할 권한이 없습니다."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "NOT_FOUND", "요청한 리소스를 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "허용되지 않은 HTTP 메서드입니다."),
    CONFLICT(HttpStatus.CONFLICT, "CONFLICT", "리소스 충돌이 발생했습니다."),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 Content-Type 입니다."),
    UNPROCESSABLE_ENTITY(HttpStatus.UNPROCESSABLE_CONTENT, "UNPROCESSABLE_ENTITY", "현재 상태에서는 요청을 처리할 수 없습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "서버 내부 오류가 발생했습니다."),
}
