package com.learniq.ai.config;

import org.junit.jupiter.api.Test;
import org.springframework.ai.autoconfigure.retry.SpringAiRetryProperties;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatClientConfigTest {

    private RetryTemplate buildTemplate(int maxAttempts) {
        SpringAiRetryProperties props = new SpringAiRetryProperties();
        props.setMaxAttempts(maxAttempts);
        props.getBackoff().setInitialInterval(Duration.ofMillis(1));
        props.getBackoff().setMaxInterval(Duration.ofMillis(4));
        props.getBackoff().setMultiplier(2);
        return new ChatClientConfig().retryTemplate(props);
    }

    @Test
    void retryTemplate_retriesTransientAiExceptionUntilSuccess() {
        RetryTemplate template = buildTemplate(3);
        AtomicInteger attempts = new AtomicInteger();

        String result = template.execute(ctx -> {
            if (attempts.incrementAndGet() < 3) {
                throw new TransientAiException("503 - high demand");
            }
            return "ok";
        });

        assertEquals("ok", result);
        assertEquals(3, attempts.get());
    }

    @Test
    void retryTemplate_doesNotRetryNonTransientAiException() {
        RetryTemplate template = buildTemplate(3);
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(NonTransientAiException.class, () -> template.execute(ctx -> {
            attempts.incrementAndGet();
            throw new NonTransientAiException("429 - quota exceeded");
        }));

        assertEquals(1, attempts.get());
    }

    @Test
    void retryTemplate_retriesRestClientExceptionWrappingSocketTimeoutException() {
        RetryTemplate template = buildTemplate(3);
        AtomicInteger attempts = new AtomicInteger();

        String result = template.execute(ctx -> {
            if (attempts.incrementAndGet() < 2) {
                throw new RestClientException("Error while extracting response", new SocketTimeoutException("Read timed out"));
            }
            return "recovered";
        });

        assertEquals("recovered", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void isRetryableProviderError_detectsTransientAndTimeoutAndRejectsNonTransient() {
        assertTrue(ChatClientConfig.isRetryableProviderError(new TransientAiException("503")));
        assertTrue(ChatClientConfig.isRetryableProviderError(new ResourceAccessException("I/O error")));
        assertTrue(ChatClientConfig.isRetryableProviderError(
                new RestClientException("wrapper", new SocketTimeoutException("Read timed out"))));
        assertFalse(ChatClientConfig.isRetryableProviderError(new NonTransientAiException("400 INVALID_ARGUMENT")));
        assertFalse(ChatClientConfig.isRetryableProviderError(new IllegalStateException("other")));
    }
}
