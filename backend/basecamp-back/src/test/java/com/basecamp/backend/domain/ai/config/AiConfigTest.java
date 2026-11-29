package com.basecamp.backend.domain.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.anthropic.client.AnthropicClient;
import org.junit.jupiter.api.Test;

class AiConfigTest {

  @Test
  void anthropicClient_설정파일키로_클라이언트생성() {
    // given: 환경변수 ANTHROPIC_API_KEY 없이 ai.api-key 만 있는 상황
    AiProperties properties = new AiProperties();
    properties.setApiKey("sk-ant-test-dummy");

    // when
    AnthropicClient client = new AiConfig().anthropicClient(properties);

    // then (네트워크 호출 없음 — 클라이언트 생성만 확인)
    assertThat(client).isNotNull();
    client.close();
  }
}
