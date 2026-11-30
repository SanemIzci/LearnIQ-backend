package com.learniq.ai.exception;

import com.learniq.ai.config.ChatClientConfig;
import com.learniq.common.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.net.SocketTimeoutException;

@Slf4j
@RestControllerAdvice
public class AiExceptionHandler {

    private String path(HttpServletRequest request) {
        return request != null ? request.getRequestURI() : null;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleResponseStatus(ResponseStatusException ex, HttpServletRequest request) {
        int status = ex.getStatusCode().value();
        String code = switch (status) {
            case 400 -> "BAD_REQUEST";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            default -> ex.getStatusCode().toString();
        };
        String message = ex.getReason() != null ? ex.getReason() : "Error occurred";
        return ResponseEntity.status(status)
                .body(ErrorResponse.of(status, code, message, path(request)));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "BAD_REQUEST",
                        "Required header '" + ex.getHeaderName() + "' is missing.", path(request)));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(IllegalArgumentException ex, HttpServletRequest request) {
        log.warn("Invalid argument in AI Service: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "BAD_REQUEST",
                        ex.getMessage(), path(request)));
    }

    @ExceptionHandler({NonTransientAiException.class, TransientAiException.class, RestClientException.class})
    public ResponseEntity<ErrorResponse> handleAiProviderException(RuntimeException ex, HttpServletRequest request) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "";
        if (msg.contains("429") || msg.toLowerCase().contains("rate limit")) {
            log.warn("AI provider rate limit exceeded: {}", msg);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ErrorResponse.of(HttpStatus.TOO_MANY_REQUESTS.value(), "AI_RATE_LIMIT",
                            "AI sağlayıcı istek kotası doldu (HTTP 429). Lütfen daha sonra tekrar deneyin veya alternatif modele geçin.",
                            path(request)));
        }
        if (ChatClientConfig.isRetryableProviderError(ex) && hasCause(ex, SocketTimeoutException.class)) {
            log.warn("AI provider timed out: {}", msg);
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                    .body(ErrorResponse.of(HttpStatus.GATEWAY_TIMEOUT.value(), "AI_TIMEOUT",
                            "AI sağlayıcı yanıt süresi aşıldı. Lütfen tekrar deneyin.",
                            path(request)));
        }
        log.error("AI provider call failed", ex);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(ErrorResponse.of(HttpStatus.BAD_GATEWAY.value(), "AI_PROVIDER_ERROR",
                        "AI sağlayıcıya ulaşılamadı. Lütfen tekrar deneyin.", path(request)));
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> targetType) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 15) {
            if (targetType.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(Exception ex, HttpServletRequest request) {
        log.error("Unexpected error in AI Service", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of(HttpStatus.INTERNAL_SERVER_ERROR.value(), "INTERNAL_SERVER_ERROR",
                        "An unexpected error occurred in AI service.", path(request)));
    }
}

