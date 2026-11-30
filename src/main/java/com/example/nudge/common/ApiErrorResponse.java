package com.example.nudge.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import com.example.nudge.common.RequestIdFilter;

/** Shared error wire format for servlet filters and MVC exception handling. */
public record ApiErrorResponse(Error error) {
    public static ApiErrorResponse of(String code, String message, HttpServletRequest request) {
        return new ApiErrorResponse(new Error(code, message, requestId(request), null));
    }

    public static ApiErrorResponse validation(HttpServletRequest request, List<Violation> details) {
        return new ApiErrorResponse(new Error("VALIDATION_FAILED", "The request is invalid.", requestId(request), details));
    }

    public static String requestId(HttpServletRequest request) {
        Object id = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
        return id == null ? "unknown" : id.toString();
    }

    public record Error(String code, String message, @JsonProperty("request_id") String requestId,
                        @JsonInclude(JsonInclude.Include.NON_NULL) List<Violation> details) {
    }

    public record Violation(String field, String issue) {
    }
}
