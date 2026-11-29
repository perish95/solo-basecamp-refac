package com.basecamp.backend.domain.ai.client;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basecamp.backend.common.exception.BusinessException;
import com.basecamp.backend.common.exception.ErrorCode;
import com.basecamp.backend.domain.ai.config.AiProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AiDailyLimiterTest {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

  private final AiProperties properties = new AiProperties();
  private Instant now = Instant.parse("2026-11-29T05:00:00Z"); // 서울 14:00
  private AiDailyLimiter limiter;

  @BeforeEach
  void setUp() {
    properties.setDailyMaxCalls(2);
    Clock clock =
        new Clock() {
          @Override
          public ZoneId getZone() {
            return SEOUL;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now;
          }
        };
    limiter = new AiDailyLimiter(properties, clock);
  }

  @Test
  void acquire_상한까지허용_초과시AI_DAILY_LIMIT_EXCEEDED() {
    limiter.acquire();
    limiter.acquire();

    assertThatThrownBy(() -> limiter.acquire())
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.AI_DAILY_LIMIT_EXCEEDED);
  }

  @Test
  void acquire_서울기준날짜가바뀌면_다시허용() {
    limiter.acquire();
    limiter.acquire();

    now = now.plus(Duration.ofHours(10)); // 서울 다음 날 00:00

    assertThatCode(() -> limiter.acquire()).doesNotThrowAnyException();
  }
}
