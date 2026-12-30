package com.xa.mass.server.api;

import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public final class ApiExceptionHandler {

    private volatile ApiErrorObserver errorObserver = ApiErrorObserver.NOOP;

    public void setErrorObserver(ApiErrorObserver errorObserver) {
        this.errorObserver = Objects.requireNonNull(errorObserver, "errorObserver");
    }

    @ExceptionHandler(ServerException.class)
    public ResponseEntity<ApiErrorResponse> serverFailure(
            ServerException error,
            HttpServletRequest request
    ) {
        HttpStatus status = statusFor(error.errorCode());
        recordError(error.errorCode(), status.value());
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (error.errorCode() == ServerErrorCode.UNAUTHENTICATED) response.header("WWW-Authenticate", "Bearer");
        return response.body(
                new ApiErrorResponse(
                        error.errorCode().code(),
                        error.errorCode().defaultMessage(),
                        requestId(request),
                        error instanceof com.xa.mass.server.task.TaskCreationUnconfirmedException unknown ? unknown.taskId() : null
                )
        );
    }

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class,
            ConstraintViolationException.class
    })
    public ResponseEntity<ApiErrorResponse> malformedRequest(
            Exception error,
            HttpServletRequest request
    ) {
        recordError(ServerErrorCode.MALFORMED_REQUEST, HttpStatus.BAD_REQUEST.value());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(
                new ApiErrorResponse(
                        ServerErrorCode.MALFORMED_REQUEST.code(),
                        ServerErrorCode.MALFORMED_REQUEST.defaultMessage(),
                        requestId(request), null
                )
        );
    }

    private void recordError(ServerErrorCode errorCode, int httpStatus) {
        try {
            errorObserver.onError(errorCode, httpStatus);
        } catch (RuntimeException ignored) {
            // Best-effort telemetry must never alter error responses.
        }
    }

    private static HttpStatus statusFor(ServerErrorCode errorCode) {
        return switch (errorCode) {
            case ENROLLMENT_NOT_FOUND, CREDIT_ACCOUNT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case ALREADY_IN_PROJECT, EXISTING_CUSTOMER, EXISTING_USAGE, EXISTING_GRANT, MEMBER_GRANTS_CONFLICT,
                    ENROLLMENT_CONFLICT, CREDIT_BALANCE_INSUFFICIENT, CREDIT_ADJUSTMENT_CONFLICT, CREDIT_BALANCE_LIMIT,
                    USER_DIRECTORY_CONFLICT, USER_ID_UNAVAILABLE, PROJECT_DIRECTORY_CONFLICT,
                    PROJECT_HAS_GRANTS, PROJECT_HAS_TASKS, WORKER_GROUP_DECLARED,
                    POOL_DIRECTORY_CONFLICT, POOL_IN_USE,
                    STREAM_CALL_CONFLICT, WORKER_CONNECTION_CONTROL_CONFLICT -> HttpStatus.CONFLICT;
            case INVALID_CREDIT_REQUEST, WORKER_GROUP_GRANTS_REQUIRED -> HttpStatus.BAD_REQUEST;
            case UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED;
            case TASK_ACCESS_DENIED, HTTP_ORIGIN_DENIED -> HttpStatus.FORBIDDEN;
            case WORKER_CONNECTION_CONTROL_UNAVAILABLE, CREDIT_UNAVAILABLE, USER_DIRECTORY_UNAVAILABLE,
                    PROJECT_DIRECTORY_UNAVAILABLE, POOL_DIRECTORY_UNAVAILABLE, TASK_DATA_UNAVAILABLE,
                    TASK_CALL_REGISTRATION_UNAVAILABLE,
                    WORKER_DELIVERY_UNAVAILABLE,
                    WORKER_IDENTITY_UNAVAILABLE,
                    WORKER_BINDING_UNAVAILABLE,
                    WORKER_ENDPOINT_UNAVAILABLE,
                    RUNTIME_VIEW_UNAVAILABLE,
                    WORKER_SCHEDULING_UNAVAILABLE,
                    WORKER_GROUP_REGISTRATION_UNAVAILABLE,
                    WORKER_RESOURCE_UNAVAILABLE,
                    DIRECT_CALL_UNAVAILABLE ->
                    HttpStatus.SERVICE_UNAVAILABLE;
            case ENROLLMENT_LIMIT, STREAM_CAPACITY_EXCEEDED, DIRECT_CALL_CAPACITY_EXCEEDED ->
                    HttpStatus.TOO_MANY_REQUESTS;
            case INVALID_WORKER_CONNECTION_CONTROL, INVALID_USER_REQUEST, INVALID_PROJECT_REQUEST, INVALID_POOL_REQUEST, KERNEL_REJECTED_CONFLICT,
                    TASK_NOT_FOUND,
                    TASK_OPERATION_NOT_SUPPORTED,
                    TASK_RESULTS_ARCHIVED,
                    TASK_CLEANUP_IN_PROGRESS,
                    TASK_STATE_CONFLICT,
                    TASK_RESULTS_NOT_READY,
                    TASK_WORKER_GROUP_NOT_FOUND,
                    INVALID_TASK_DATA_REQUEST,
                    TASK_CALL_NOT_REGISTERED,
                    TASK_CALL_REGISTRATION_CONFLICT,
                    INVALID_WORKER_DELIVERY_REQUEST,
                    INVALID_WORKER_IDENTITY_REQUEST,
                    WORKER_IDENTITY_NOT_FOUND,
                    WORKER_IDENTITY_CONFLICT,
                    INVALID_WORKER_BINDING_REQUEST,
                    WORKER_BINDING_NOT_FOUND,
                    WORKER_BINDING_CONFLICT,
                    WORKER_GROUP_NOT_FOUND,
                    RUNTIME_VIEW_FILTER_NOT_AVAILABLE,
                    INVALID_WORKER_GROUP_REQUEST,
                    WORKER_GROUP_REGISTRATION_CONFLICT,
                    WORKER_RESOURCE_NOT_FOUND,
                    WORKER_RESOURCE_STATE_CONFLICT,
                    INVALID_WORKER_RESOURCE_REQUEST,
                    INVALID_DIRECT_CALL_REQUEST,
                    DIRECT_CALL_TARGET_NOT_FOUND,
                    MALFORMED_REQUEST -> HttpStatus.BAD_REQUEST;
        };
    }

    private static String requestId(HttpServletRequest request) {
        Object value = request.getAttribute(RequestIdFilter.ATTRIBUTE_NAME);
        return value instanceof String requestId ? requestId : null;
    }
}
