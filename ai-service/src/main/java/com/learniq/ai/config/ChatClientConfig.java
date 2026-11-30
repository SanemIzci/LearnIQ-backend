package com.learniq.ai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.autoconfigure.retry.SpringAiRetryProperties;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.RetryCallback;
import org.springframework.retry.RetryContext;
import org.springframework.retry.RetryListener;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.time.Duration;

@Slf4j
@Configuration
public class ChatClientConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }

    /**
     * AI saglayici HTTP cagrilarinda tek bir denemenin 80+ saniye asili kalmasini onler;
     * ayrica Gemini 3.x tool call turlarinda zorunlu olan thought_signature alanini korur.
     */
    @Bean
    public RestClientCustomizer aiRestClientTimeoutCustomizer(
            ObjectMapper objectMapper,
            @Value("${ai.chat.connect-timeout-ms:10000}") long connectTimeoutMs,
            @Value("${ai.chat.read-timeout-ms:25000}") long readTimeoutMs) {
        GeminiThoughtSignatureInterceptor thoughtSignatureInterceptor =
                new GeminiThoughtSignatureInterceptor(objectMapper);
        return builder -> {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
            factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
            builder.requestFactory(factory);
            builder.requestInterceptor(thoughtSignatureInterceptor);
        };
    }

    /**
     * Spring AI 1.0.0-M1'deki bilinen hatayi (SpringAiRetryAutoConfiguration'in
     * yanlislikla NonTransientAiException uzerinde retry yapip TransientAiException'i
     * hic retry etmemesi) duzeltir. Yalnizca gecici saglayici hatalari (502/503/504,
     * ag zaman asimi, RestClientException icine sarili SocketTimeoutException) yeniden
     * denenir; 4xx istemci/kota hatalari aninda doner.
     */
    @Bean
    public RetryTemplate retryTemplate(SpringAiRetryProperties properties) {
        double multiplier = Math.max(2.0, properties.getBackoff().getMultiplier());
        return RetryTemplate.builder()
                .maxAttempts(properties.getMaxAttempts())
                .traversingCauses()
                .retryOn(TransientAiException.class)
                .retryOn(ResourceAccessException.class)
                .retryOn(SocketTimeoutException.class)
                .exponentialBackoff(
                        properties.getBackoff().getInitialInterval(),
                        multiplier,
                        properties.getBackoff().getMaxInterval())
                .withListener(new RetryListener() {
                    @Override
                    public <T, E extends Throwable> void onError(
                            RetryContext context, RetryCallback<T, E> callback, Throwable throwable) {
                        log.warn("AI saglayici cagrisi basarisiz (deneme {}/{}): {}",
                                context.getRetryCount(), properties.getMaxAttempts(), throwable.getMessage());
                    }
                })
                .build();
    }

    /**
     * Hata zincirinde gecici saglayici/zaman asimi hatasi olup olmadigini belirler.
     * {@link NonTransientAiException} gorulurse (4xx istemci/kota hatasi) asla yeniden denenmez.
     */
    public static boolean isRetryableProviderError(Throwable error) {
        Throwable current = error;
        int depth = 0;
        boolean retryable = false;
        while (current != null && depth++ < 15) {
            if (current instanceof NonTransientAiException) {
                return false;
            }
            if (current instanceof TransientAiException
                    || current instanceof ResourceAccessException
                    || current instanceof SocketTimeoutException) {
                retryable = true;
            }
            current = current.getCause();
        }
        return retryable;
    }
}
