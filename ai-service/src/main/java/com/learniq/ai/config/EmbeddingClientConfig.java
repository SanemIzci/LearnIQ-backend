package com.learniq.ai.config;

import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;

/**
 * Embedding provider'ı chat provider'ından bağımsız yapılandırır (F-04).
 *
 * Spring AI sürümünün (1.0.0-M1) ortak {@code spring.ai.openai.*} property'lerine
 * güvenmek yerine bağımsız bir {@link OpenAiApi} + {@link OpenAiEmbeddingModel}
 * bean'i üretilir. Chat istemcisi (ChatClient) değişmez.
 *
 * Not: Google Gemini'nin OpenAI uyumlu {@code /embeddings} uç noktası yanıtta
 * {@code usage} alanını döndürmez ({@code null}). Spring AI 1.0.0-M1'deki
 * {@code OpenAiEmbeddingModel.generateResponseMetadata} ise {@code usage.promptTokens()}
 * çağrısını null kontrolü yapmadan yaptığından NPE fırlatır. {@link #nullSafeOpenAiApi}
 * eksik {@code usage} alanını sıfır değerli {@link OpenAiApi.Usage} ile tamamlar.
 */
@Configuration
public class EmbeddingClientConfig {

    @Bean
    @Primary
    public EmbeddingModel ragEmbeddingModel(
            @Value("${rag.embedding.base-url:https://generativelanguage.googleapis.com/v1beta/openai}") String baseUrl,
            @Value("${rag.embedding.api-key:}") String apiKey,
            @Value("${rag.embedding.model:gemini-embedding-001}") String model,
            @Value("${rag.embedding.dimensions:768}") Integer dimensions) {

        OpenAiApi openAiApi = nullSafeOpenAiApi(baseUrl, apiKey);
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .withModel(model)
                .withDimensions(dimensions)
                .build();
        return new OpenAiEmbeddingModel(openAiApi, MetadataMode.EMBED, options);
    }

    static OpenAiApi nullSafeOpenAiApi(String baseUrl, String apiKey) {
        return new OpenAiApi(baseUrl, apiKey) {
            @Override
            public <T> ResponseEntity<EmbeddingList<Embedding>> embeddings(EmbeddingRequest<T> embeddingRequest) {
                ResponseEntity<EmbeddingList<Embedding>> response = super.embeddings(embeddingRequest);
                if (response == null) {
                    return null;
                }
                EmbeddingList<Embedding> body = response.getBody();
                if (body != null && body.usage() == null) {
                    EmbeddingList<Embedding> patched = new EmbeddingList<>(
                            body.object(), body.data(), body.model(), new Usage(0, 0, 0));
                    return ResponseEntity.status(response.getStatusCode())
                            .headers(response.getHeaders())
                            .body(patched);
                }
                return response;
            }
        };
    }
}
