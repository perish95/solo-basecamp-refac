package com.basecamp.backend.domain.ai.client;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.StructuredMessage;
import com.anthropic.models.messages.StructuredMessageCreateParams;
import com.anthropic.models.messages.StructuredOutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Usage;
import com.basecamp.backend.common.exception.BusinessException;
import com.basecamp.backend.common.exception.ErrorCode;
import com.basecamp.backend.domain.ai.config.AiProperties;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Claude API 기반 {@link LlmClient}.
 *
 * <ul>
 *   <li>effort=low: 자연어→SQL 변환처럼 짧은 작업은 추론량을 줄여 지연을 낮춘다.
 *   <li>서버 측 fallback: 안전 분류기가 요청을 거절(refusal)하면 API 가 다른 모델로 자동 재시도한다. 지원하는 모델에만 붙인다 (Haiku 등은 이
 *       기능이 없다).
 *   <li>stop_reason 을 content 보다 먼저 확인한다 — 거절/잘린 응답을 정상 결과로 파싱하지 않기 위해.
 *   <li>프롬프트 캐싱: 매번 같은 시스템 프롬프트에 캐시 지점을 둔다. 5분 안에 다시 부르면 그 부분 입력이 할인된다. 최소 길이(Haiku 5.5 는 512 토큰)보다
 *       짧으면 조용히 캐시되지 않는다.
 *   <li>모든 호출 전에 {@link AiDailyLimiter} 로 서비스 전체 하루 상한을 확인한다.
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "ai", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class AnthropicLlmClient implements LlmClient {

  private static final long MAX_TOKENS = 4000L;
  private static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";

  /** 서버 측 fallback(`fallbacks` 파라미터)을 지원하는 모델. 목록에 없는 모델에는 보내지 않는다. */
  private static final Set<String> FALLBACK_MODELS =
      Set.of(
          "claude-fable-5-2",
          "claude-fable-5-1",
          "claude-opus-5-5",
          "claude-opus-5",
          "claude-sonnet-5-5");

  private final AnthropicClient client;
  private final AiProperties properties;
  private final AiDailyLimiter dailyLimiter;

  @Override
  public <T> T generateStructured(String systemPrompt, String userMessage, Class<T> outputType) {
    return generateStructured(properties.getModel(), systemPrompt, userMessage, outputType);
  }

  @Override
  public <T> T generateStructured(
      String model, String systemPrompt, String userMessage, Class<T> outputType) {
    StructuredMessageCreateParams.Builder<T> builder =
        MessageCreateParams.builder()
            .model(model)
            .maxTokens(MAX_TOKENS)
            .systemOfTextBlockParams(
                List.of(
                    TextBlockParam.builder()
                        .text(systemPrompt)
                        .cacheControl(CacheControlEphemeral.builder().build())
                        .build()))
            .addUserMessage(userMessage)
            .outputConfig(
                StructuredOutputConfig.<T>builder()
                    .format(outputType)
                    .effort(OutputConfig.Effort.LOW)
                    .build());
    if (supportsServerFallback(model)) {
      builder
          .putAdditionalHeader("anthropic-beta", FALLBACK_BETA)
          .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
    }
    StructuredMessageCreateParams<T> params = builder.build();

    dailyLimiter.acquire();
    StructuredMessage<T> response;
    try {
      response = client.messages().create(params);
    } catch (AnthropicException e) {
      log.error("[AI] Claude API 호출 실패: {}", e.getMessage());
      throw new BusinessException(ErrorCode.AI_UPSTREAM_ERROR);
    }

    // 토큰 절감 효과를 비교할 수 있게 기능(출력 타입)·모델·캐시 토큰까지 남긴다.
    Usage usage = response.usage();
    log.info(
        "[AI] usage feature={} model={} input={} output={} cacheRead={} cacheWrite={}",
        outputType.getSimpleName(),
        model,
        usage.inputTokens(),
        usage.outputTokens(),
        usage.cacheReadInputTokens().orElse(0L),
        usage.cacheCreationInputTokens().orElse(0L));

    StopReason stopReason = response.stopReason().orElse(null);
    if (StopReason.REFUSAL.equals(stopReason)) {
      log.warn("[AI] 모델이 요청을 거절했습니다.");
      throw new BusinessException(ErrorCode.AI_QUERY_UNSUPPORTED);
    }
    if (StopReason.MAX_TOKENS.equals(stopReason)) {
      log.error("[AI] 응답이 max_tokens 에서 잘렸습니다.");
      throw new BusinessException(ErrorCode.AI_UPSTREAM_ERROR);
    }

    try {
      // textBlock.text() 가 JSON 을 outputType 으로 역직렬화한다. 실패하면 AnthropicException 계열이 난다.
      return response.content().stream()
          .flatMap(block -> block.text().stream())
          .map(textBlock -> textBlock.text())
          .findFirst()
          .orElseThrow(
              () -> {
                log.error("[AI] 응답에 텍스트 블록이 없습니다. stopReason={}", stopReason);
                return new BusinessException(ErrorCode.AI_UPSTREAM_ERROR);
              });
    } catch (AnthropicException e) {
      log.error("[AI] 구조화 응답 파싱 실패: {}", e.getMessage());
      throw new BusinessException(ErrorCode.AI_UPSTREAM_ERROR);
    }
  }

  /** 지원하지 않는 모델(예: claude-haiku-5-5)에 fallbacks 를 보내면 요청이 거부될 수 있어 목록으로 확인한다. */
  static boolean supportsServerFallback(String model) {
    return FALLBACK_MODELS.contains(model);
  }
}
