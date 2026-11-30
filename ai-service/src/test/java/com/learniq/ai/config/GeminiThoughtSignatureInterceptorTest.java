package com.learniq.ai.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeminiThoughtSignatureInterceptorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private GeminiThoughtSignatureInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = new GeminiThoughtSignatureInterceptor(objectMapper);
    }

    @Test
    void intercept_capturesAndReinjectsThoughtSignatureOnGeminiChatCompletions() throws IOException {
        URI geminiUri = URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");

        String turn1ResponseJson = """
                {
                  "id": "resp-1",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "tool_calls": [
                          {
                            "id": "call_123",
                            "type": "function",
                            "extra_content": {
                              "google": {
                                "thought_signature": "sig-abc-xyz"
                              }
                            },
                            "function": {
                              "name": "getStudentExamPerformance",
                              "arguments": "{\\"studentName\\":\\"Emre Yıldırım\\"}"
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
                """;

        MockClientHttpRequest turn1Req = new MockClientHttpRequest(HttpMethod.POST, geminiUri);
        turn1Req.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] turn1Body = "{\"model\":\"gemini-3.5-flash-lite\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);

        MockClientHttpResponse turn1Resp = new MockClientHttpResponse(
                turn1ResponseJson.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
        turn1Resp.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        ClientHttpResponse interceptedResp1 = interceptor.intercept(turn1Req, turn1Body, (req, body) -> turn1Resp);
        String readBack1 = new String(interceptedResp1.getBody().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(readBack1.contains("sig-abc-xyz"));
        assertEquals(HttpStatus.OK, interceptedResp1.getStatusCode());

        // Turn 2: Spring AI omits extra_content when sending assistant message back
        String turn2RequestJson = """
                {
                  "model": "gemini-3.5-flash-lite",
                  "messages": [
                    {"role": "user", "content": "Emre neti?"},
                    {
                      "role": "assistant",
                      "tool_calls": [
                        {
                          "id": "call_123",
                          "type": "function",
                          "function": {
                            "name": "getStudentExamPerformance",
                            "arguments": "{\\"studentName\\":\\"Emre Yıldırım\\"}"
                          }
                        }
                      ]
                    },
                    {"role": "tool", "tool_call_id": "call_123", "content": "{}"}
                  ]
                }
                """;

        MockClientHttpRequest turn2Req = new MockClientHttpRequest(HttpMethod.POST, geminiUri);
        turn2Req.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] turn2Body = turn2RequestJson.getBytes(StandardCharsets.UTF_8);

        AtomicReference<byte[]> forwardedBody = new AtomicReference<>();
        AtomicReference<HttpHeaders> forwardedHeaders = new AtomicReference<>();
        ClientHttpRequestExecution turn2Exec = (req, body) -> {
            forwardedBody.set(body);
            forwardedHeaders.set(req.getHeaders());
            return new MockClientHttpResponse("{\"choices\":[]}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
        };

        interceptor.intercept(turn2Req, turn2Body, turn2Exec);

        JsonNode sentRoot = objectMapper.readTree(forwardedBody.get());
        JsonNode sentToolCall = sentRoot.path("messages").get(1).path("tool_calls").get(0);
        assertEquals("sig-abc-xyz",
                sentToolCall.path("extra_content").path("google").path("thought_signature").asText());
        assertEquals(forwardedBody.get().length, forwardedHeaders.get().getContentLength());
    }

    @Test
    void intercept_skipsNonGeminiOrNonChatUrls() throws IOException {
        URI openRouterUri = URI.create("https://openrouter.ai/api/v1/chat/completions");
        MockClientHttpRequest req = new MockClientHttpRequest(HttpMethod.POST, openRouterUri);
        byte[] originalBody = "{\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
        MockClientHttpResponse rawResp = new MockClientHttpResponse("{}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);

        AtomicReference<byte[]> seenBody = new AtomicReference<>();
        ClientHttpResponse result = interceptor.intercept(req, originalBody, (r, b) -> {
            seenBody.set(b);
            return rawResp;
        });

        assertSame(originalBody, seenBody.get());
        assertSame(rawResp, result);

        URI geminiEmbeddingsUri = URI.create("https://generativelanguage.googleapis.com/v1beta/openai/embeddings");
        MockClientHttpRequest embReq = new MockClientHttpRequest(HttpMethod.POST, geminiEmbeddingsUri);
        ClientHttpResponse embResult = interceptor.intercept(embReq, originalBody, (r, b) -> rawResp);
        assertSame(rawResp, embResult);
    }

    @Test
    void intercept_handlesUnknownToolCallIdsAndPreservesExistingExtraContent() throws IOException {
        URI geminiUri = URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");

        // Cache one signature first
        String respWithSig = """
                {
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_known",
                        "type": "function",
                        "extra_content": {"google": {"thought_signature": "cached-sig"}},
                        "function": {"name": "f", "arguments": "{}"}
                      }]
                    }
                  }]
                }
                """;
        interceptor.intercept(
                new MockClientHttpRequest(HttpMethod.POST, geminiUri),
                "{}".getBytes(StandardCharsets.UTF_8),
                (r, b) -> new MockClientHttpResponse(respWithSig.getBytes(StandardCharsets.UTF_8), HttpStatus.OK));

        String reqJson = """
                {
                  "messages": [
                    {
                      "role": "assistant",
                      "tool_calls": [
                        {
                          "id": "call_known",
                          "type": "function",
                          "extra_content": {"google": {"thought_signature": "existing-sig"}},
                          "function": {"name": "f", "arguments": "{}"}
                        },
                        {
                          "id": "call_unknown",
                          "type": "function",
                          "function": {"name": "f", "arguments": "{}"}
                        }
                      ]
                    }
                  ]
                }
                """;
        byte[] origBytes = reqJson.getBytes(StandardCharsets.UTF_8);
        AtomicReference<byte[]> forwarded = new AtomicReference<>();
        interceptor.intercept(
                new MockClientHttpRequest(HttpMethod.POST, geminiUri),
                origBytes,
                (r, b) -> {
                    forwarded.set(b);
                    return new MockClientHttpResponse("{}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                });

        assertSame(origBytes, forwarded.get());
        JsonNode root = objectMapper.readTree(forwarded.get());
        JsonNode toolCalls = root.path("messages").get(0).path("tool_calls");
        assertEquals("existing-sig",
                toolCalls.get(0).path("extra_content").path("google").path("thought_signature").asText());
        assertFalse(toolCalls.get(1).has("extra_content"));
    }
}

