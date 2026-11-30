package com.learniq.ai.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Gemini 3.x modellerinin OpenAI uyumlu {@code /chat/completions} uç noktasında tool call
 * turları arasında zorunlu kıldığı {@code extra_content.google.thought_signature} alanını
 * korur. Spring AI 1.0.0-M1'deki {@code ToolCall} record'u bu alanı modele almadığı için
 * dönüşte düşer; interceptor 1. tur yanıtından imzayı {@code toolCallId} ile önbelleğe
 * alıp 2. tur isteğindeki eşleşen {@code assistant.tool_calls} elemanına geri enjekte eder.
 */
@Slf4j
public class GeminiThoughtSignatureInterceptor implements ClientHttpRequestInterceptor {

    private static final int MAX_CACHED_SIGNATURES = 512;
    private static final String GEMINI_HOST = "generativelanguage.googleapis.com";
    private static final String CHAT_COMPLETIONS_SUFFIX = "/chat/completions";

    private final ObjectMapper objectMapper;
    private final Map<String, JsonNode> signatureCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, JsonNode> eldest) {
                    return size() > MAX_CACHED_SIGNATURES;
                }
            });

    public GeminiThoughtSignatureInterceptor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        if (!isGeminiChatCompletions(request.getURI())) {
            return execution.execute(request, body);
        }

        byte[] effectiveBody = injectCachedSignatures(request, body);
        ClientHttpResponse response = execution.execute(request, effectiveBody);
        if (!response.getStatusCode().is2xxSuccessful()) {
            return response;
        }

        HttpStatusCode statusCode;
        String statusText;
        HttpHeaders copiedHeaders = new HttpHeaders();
        byte[] responseBytes;
        try {
            statusCode = response.getStatusCode();
            statusText = response.getStatusText();
            copiedHeaders.putAll(response.getHeaders());
            responseBytes = response.getBody().readAllBytes();
        } finally {
            response.close();
        }

        captureSignatures(responseBytes);
        return new BufferedClientHttpResponse(statusCode, statusText, copiedHeaders, responseBytes);
    }

    private boolean isGeminiChatCompletions(URI uri) {
        if (uri == null) {
            return false;
        }
        String host = uri.getHost();
        String path = uri.getPath();
        return host != null
                && host.toLowerCase(Locale.ROOT).contains(GEMINI_HOST)
                && path != null
                && path.endsWith(CHAT_COMPLETIONS_SUFFIX);
    }

    private byte[] injectCachedSignatures(HttpRequest request, byte[] body) {
        if (body == null || body.length == 0 || signatureCache.isEmpty()) {
            return body;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            if (!(root instanceof ObjectNode)) {
                return body;
            }
            JsonNode messages = root.get("messages");
            if (messages == null || !messages.isArray()) {
                return body;
            }

            boolean modified = false;
            for (JsonNode msg : messages) {
                if (!"assistant".equals(msg.path("role").asText(""))) {
                    continue;
                }
                JsonNode toolCalls = msg.get("tool_calls");
                if (toolCalls == null || !toolCalls.isArray()) {
                    continue;
                }
                for (JsonNode toolCall : toolCalls) {
                    if (!(toolCall instanceof ObjectNode toolCallObj)) {
                        continue;
                    }
                    if (toolCallObj.has("extra_content")) {
                        continue;
                    }
                    String id = toolCallObj.path("id").asText("");
                    if (id.isBlank()) {
                        continue;
                    }
                    JsonNode cached = signatureCache.get(id);
                    if (cached != null) {
                        toolCallObj.set("extra_content", cached.deepCopy());
                        modified = true;
                    }
                }
            }

            if (!modified) {
                return body;
            }
            byte[] updated = objectMapper.writeValueAsBytes(root);
            request.getHeaders().setContentLength(updated.length);
            return updated;
        } catch (Exception e) {
            log.debug("Gemini thought_signature enjeksiyonu atlandı: {}", e.getMessage());
            return body;
        }
    }

    private void captureSignatures(byte[] responseBytes) {
        if (responseBytes == null || responseBytes.length == 0) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBytes);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray()) {
                return;
            }
            for (JsonNode choice : choices) {
                JsonNode toolCalls = choice.path("message").get("tool_calls");
                if (toolCalls == null || !toolCalls.isArray()) {
                    continue;
                }
                for (JsonNode toolCall : toolCalls) {
                    String id = toolCall.path("id").asText("");
                    JsonNode extraContent = toolCall.get("extra_content");
                    if (!id.isBlank() && extraContent != null && extraContent.isObject()) {
                        signatureCache.put(id, extraContent.deepCopy());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Gemini thought_signature yakalama atlandı: {}", e.getMessage());
        }
    }

    private static final class BufferedClientHttpResponse implements ClientHttpResponse {

        private final HttpStatusCode statusCode;
        private final String statusText;
        private final HttpHeaders headers;
        private final byte[] body;

        private BufferedClientHttpResponse(HttpStatusCode statusCode, String statusText,
                                           HttpHeaders headers, byte[] body) {
            this.statusCode = statusCode;
            this.statusText = statusText;
            this.headers = headers;
            this.body = body != null ? body : new byte[0];
        }

        @Override
        public HttpStatusCode getStatusCode() {
            return statusCode;
        }

        @Override
        public String getStatusText() {
            return statusText;
        }

        @Override
        public void close() {
            // Byte dizisi bellek içi olduğu için kapatılacak akış yok
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }
}

