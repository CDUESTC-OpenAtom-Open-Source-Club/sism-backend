package com.sism.exception;

import com.sism.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @AfterEach
    void clearRequestContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void shouldConvertMethodArgumentValidationErrorsWithoutFieldCastFailure() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/items");
        request.addHeader("X-Request-ID", "req-123");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        Method method = GlobalExceptionHandlerTest.class.getDeclaredMethod("sampleEndpoint", String.class);
        MethodParameter parameter = new MethodParameter(method, 0);
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new SamplePayload(), "samplePayload");
        bindingResult.addError(new ObjectError("samplePayload", "payload is invalid"));
        MethodArgumentNotValidException exception = new MethodArgumentNotValidException(parameter, bindingResult);

        var response = handler.handleValidationException(exception);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Object> body = response.getBody();
        assertNotNull(body);
        assertFalse(body.isSuccess());
        assertEquals(1001, body.getCode());
        assertEquals("参数验证失败", body.getMessage());
    }

    @Test
    void shouldMapSharedBusinessExceptionsToBadRequestResponse() {
        var response = handler.handleSharedBusinessException(
                new com.sism.shared.domain.exception.BusinessException("BUSINESS_ERROR", "shared failure"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(400, body.getCode());
        assertEquals("请求参数不合法", body.getMessage());
    }

    @Test
    void shouldMapLegacyBusinessExceptionThroughSharedHandler() {
        var response = handler.handleSharedBusinessException(
                new com.sism.exception.BusinessException(404, "legacy not found"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(1003, body.getCode());
        assertEquals("资源不存在", body.getMessage());
    }

    @Test
    void shouldMapLegacyResourceNotFoundExceptionThroughSharedHandler() {
        var response = handler.handleSharedResourceNotFoundException(
                new ResourceNotFoundException("Plan", 1L));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(1003, body.getCode());
        assertEquals("资源不存在", body.getMessage());
    }

    @Test
    void shouldPassThroughBusinessConflictMessageWithoutResourceConflictPrefix() {
        // 2026-10-30 用户定案：自带完整指引的审批拦截文案原样透传，
        // 不叠加「资源冲突」前缀（HTTP 409、错误码 1002 与 ConflictException 一致）。
        String guidance = "未完成审核：还有 1 项指标的审核进度未鉴定（『科研产出增长率』）。"
                + "请到 计算机学院 的指标填报页完成全部指标的审核进度鉴定，再回到审批中心通过。";
        var response = handler.handleBusinessConflictException(new BusinessConflictException(guidance));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertFalse(body.isSuccess());
        assertEquals(1002, body.getCode());
        assertEquals(guidance, body.getMessage());
        assertFalse(body.getMessage().contains("资源冲突"));
    }

    @Test
    void shouldKeepResourceConflictPrefixForGenericConflictException() {
        // 其余 ConflictException 的全局映射行为不变：仍统一加「资源冲突」前缀
        var response = handler.handleConflictException(
                new ConflictException("当前月份已有报告正在审批中，请等待审批完成或先撤回"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(1002, body.getCode());
        assertEquals("资源冲突：当前月份已有报告正在审批中，请等待审批完成或先撤回", body.getMessage());
    }

    @Test
    void shouldMapIdentityNotAllowedToForbiddenWithOriginalMessage() {
        // 钉钉多身份切换被拒绝：前端把 401 当登录态失效去刷新令牌，所以必须走 403，文案原样透传
        var response = handler.handleAuthenticationException(
                new com.sism.shared.domain.exception.AuthenticationException(
                        "IDENTITY_NOT_ALLOWED", "身份不属于当前钉钉账号"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertFalse(body.isSuccess());
        assertEquals(2006, body.getCode());
        assertEquals("身份不属于当前钉钉账号", body.getMessage());
    }

    @Test
    void shouldKeepOtherUnmappedAuthCodesOnBadRequest() {
        // 只给 IDENTITY_NOT_ALLOWED 加了映射：其余钉钉登录失败码维持原来的 400 / 400
        var response = handler.handleAuthenticationException(
                new com.sism.shared.domain.exception.AuthenticationException(
                        "DINGTALK_UNBOUND", "尚未开通本系统账号，请联系系统管理员开通"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(com.sism.common.ErrorCodes.BAD_REQUEST, body.getCode());
        assertEquals("尚未开通本系统账号，请联系系统管理员开通", body.getMessage());
    }

    @Test
    void shouldMapCasdoorAuthFailedToBadRequestWithOriginalMessage() {
        // 2026-12-16 Casdoor 清单 D03：CASDOOR_* 登录失败码显式映射，与 DINGTALK_* 口径一致落 400
        var response = handler.handleAuthenticationException(
                new com.sism.shared.domain.exception.AuthenticationException(
                        "CASDOOR_AUTH_FAILED", "统一身份认证失败，请重试"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertFalse(body.isSuccess());
        assertEquals(com.sism.common.ErrorCodes.BAD_REQUEST, body.getCode());
        assertEquals("统一身份认证失败，请重试", body.getMessage());
    }

    @Test
    void shouldMapCasdoorNotTeacherToBadRequestWithOriginalMessage() {
        var response = handler.handleAuthenticationException(
                new com.sism.shared.domain.exception.AuthenticationException(
                        "CASDOOR_NOT_TEACHER", "统一身份认证登录仅限教职工账号"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(com.sism.common.ErrorCodes.BAD_REQUEST, body.getCode());
        assertEquals("统一身份认证登录仅限教职工账号", body.getMessage());
    }

    @Test
    void shouldMapCasdoorUnboundToBadRequestWithUnifiedMessage() {
        var response = handler.handleAuthenticationException(
                new com.sism.shared.domain.exception.AuthenticationException(
                        "CASDOOR_UNBOUND", "统一身份认证账号未开通或已停用，请联系管理员"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(com.sism.common.ErrorCodes.BAD_REQUEST, body.getCode());
        assertEquals("统一身份认证账号未开通或已停用，请联系管理员", body.getMessage());
    }

    @Test
    void shouldConvertMalformedJsonToBadRequestResponse() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/indicators/reminders/statuses");
        request.addHeader("X-Request-ID", "req-malformed-json");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        HttpMessageNotReadableException exception =
                new HttpMessageNotReadableException("JSON parse error");

        var response = handler.handleHttpMessageNotReadableException(exception);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        ApiResponse<Void> body = response.getBody();
        assertNotNull(body);
        assertFalse(body.isSuccess());
        assertEquals(1001, body.getCode());
        assertEquals("请求体格式错误", body.getMessage());
    }

    private static final class SamplePayload {
    }

    private void sampleEndpoint(String value) {
        // test fixture only
    }
}
