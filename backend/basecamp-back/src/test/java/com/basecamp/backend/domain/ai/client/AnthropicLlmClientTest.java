package com.basecamp.backend.domain.ai.client;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AnthropicLlmClientTest {

  @ParameterizedTest
  @ValueSource(strings = {"claude-opus-5-5", "claude-sonnet-5-5", "claude-fable-5-2"})
  void supportsServerFallback_지원모델_true(String model) {
    assertThat(AnthropicLlmClient.supportsServerFallback(model)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"claude-haiku-5-5", "claude-haiku-4-5", "claude-sonnet-5"})
  void supportsServerFallback_미지원모델_false(String model) {
    assertThat(AnthropicLlmClient.supportsServerFallback(model)).isFalse();
  }
}
