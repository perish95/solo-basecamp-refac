package com.basecamp.backend.domain.ai.client;

import com.basecamp.backend.common.exception.BusinessException;
import com.basecamp.backend.common.exception.ErrorCode;
import com.basecamp.backend.domain.ai.config.AiProperties;
import java.time.Clock;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 서비스 전체의 하루 Claude 호출 상한.
 *
 * <p>사용자별 제한({@code AiRateLimiter})은 계정을 여러 개 만들면 우회된다. 이 상한은 기능·사용자와 상관없이 실제 API 호출 수를 세서 하루 비용의
 * 최댓값을 고정한다. 날짜는 {@link Clock}(Asia/Seoul) 기준으로 바뀐다. 서버 메모리에 세므로 인스턴스마다 따로 센다.
 */
@Component
@RequiredArgsConstructor
public class AiDailyLimiter {

  private final AiProperties properties;
  private final Clock clock;

  private LocalDate day;
  private int count;

  /** 호출 한 번을 센다. 오늘 상한에 도달했으면 AI_DAILY_LIMIT_EXCEEDED(503). */
  public synchronized void acquire() {
    LocalDate today = LocalDate.now(clock);
    if (!today.equals(day)) {
      day = today;
      count = 0;
    }
    if (count >= properties.getDailyMaxCalls()) {
      throw new BusinessException(ErrorCode.AI_DAILY_LIMIT_EXCEEDED);
    }
    count++;
  }
}
