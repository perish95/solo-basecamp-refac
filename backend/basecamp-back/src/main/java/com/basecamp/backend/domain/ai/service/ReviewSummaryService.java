package com.basecamp.backend.domain.ai.service;

import com.basecamp.backend.common.exception.BusinessException;
import com.basecamp.backend.common.exception.ErrorCode;
import com.basecamp.backend.domain.ai.client.LlmClient;
import com.basecamp.backend.domain.ai.config.AiProperties;
import com.basecamp.backend.domain.ai.dto.response.ReviewSummaryResponse;
import com.basecamp.backend.domain.ai.entity.CampReviewSummary;
import com.basecamp.backend.domain.ai.repository.CampReviewSummaryRepository;
import com.basecamp.backend.domain.ai.service.ReviewSummaryGroundingValidator.GroundedSummary;
import com.basecamp.backend.domain.ai.service.ReviewSummaryGroundingValidator.ReviewInput;
import com.basecamp.backend.domain.ai.service.ReviewSummaryGroundingValidator.UngroundedSummaryException;
import com.basecamp.backend.domain.camp.repository.CampRepository;
import com.basecamp.backend.domain.review.repository.ReviewRepository;
import com.basecamp.backend.domain.review.repository.ReviewStats;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 캠핑장 리뷰 AI 요약.
 *
 * <p>요약은 저장해 두고, 리뷰 지문(리뷰 수 + 마지막 작성/수정 시각 + 프롬프트 버전)이 바뀌었을 때만 다시 만든다. 리뷰 쓰기 로직(ReviewService)은
 * 건드리지 않는다.
 *
 * <p>모델 출력은 {@link ReviewSummaryGroundingValidator} 로 근거를 확인하고, 무효면 한 번 다시 만든다. 그래도 무효면 이전 요약을
 * 돌려주거나 (없으면) AI_UPSTREAM_ERROR 로 응답한다. LLM 호출은 트랜잭션 밖에서 한다.
 *
 * <p>공개 엔드포인트라 LLM 호출 수를 다음으로 묶는다.
 *
 * <ul>
 *   <li>최소 재생성 간격: 마지막 생성 후 {@link #MIN_REGENERATE_INTERVAL} 안이면 리뷰가 바뀌어도 기존 요약을 쓴다
 *   <li>실패 쿨다운: 같은 지문으로 생성에 실패하면 {@link #FAILURE_COOLDOWN} 동안 다시 시도하지 않는다 (서버 메모리 기준)
 *   <li>입력 축소: 최근 리뷰 50개, 리뷰당 {@link #MAX_REVIEW_CHARS}자까지만 넣는다
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewSummaryService {

  static final int MIN_REVIEWS = 3;
  static final int MAX_REVIEW_CHARS = 300;
  static final Duration MIN_REGENERATE_INTERVAL = Duration.ofHours(6);
  static final Duration FAILURE_COOLDOWN = Duration.ofHours(1);
  private static final int MAX_ATTEMPTS = 2;

  private final AiProperties properties;
  private final ObjectProvider<LlmClient> llmClient;
  private final ReviewSummaryGroundingValidator groundingValidator;
  private final CampReviewSummaryRepository summaryRepository;
  private final ReviewRepository reviewRepository;
  private final CampRepository campRepository;
  private final Clock clock;

  /** campId → 마지막으로 생성에 실패한 지문과 시각. */
  private final Map<Long, FailedAttempt> failures = new ConcurrentHashMap<>();

  private record FailedAttempt(String fingerprint, LocalDateTime failedAt) {}

  public ReviewSummaryResponse getSummary(Long campId) {
    LlmClient client = llmClient.getIfAvailable();
    if (!properties.isEnabled() || client == null) {
      throw new BusinessException(ErrorCode.AI_DISABLED);
    }
    if (!campRepository.existsById(campId)) {
      throw new BusinessException(ErrorCode.CAMP_NOT_FOUND);
    }

    ReviewStats stats = reviewRepository.findStatsByCampId(campId);
    long reviewCount = stats == null || stats.count() == null ? 0 : stats.count();
    if (reviewCount < MIN_REVIEWS) {
      return ReviewSummaryResponse.insufficient((int) reviewCount);
    }

    LocalDateTime now = LocalDateTime.now(clock);
    String fingerprint =
        reviewCount + "|" + stats.lastModifiedAt() + "|" + ReviewSummaryPrompt.VERSION;
    Optional<CampReviewSummary> cached = summaryRepository.findById(campId);
    if (cached.isPresent()
        && (fingerprint.equals(cached.get().getSourceFingerprint())
            || isRecent(cached.get().getGeneratedAt(), MIN_REGENERATE_INTERVAL, now))) {
      return ReviewSummaryResponse.from(cached.get());
    }

    FailedAttempt failed = failures.get(campId);
    if (failed != null
        && failed.fingerprint().equals(fingerprint)
        && isRecent(failed.failedAt(), FAILURE_COOLDOWN, now)) {
      return previousOrError(cached);
    }

    List<ReviewInput> reviews =
        reviewRepository.findTop50ByCamp_CampIdOrderByCreatedAtDescReviewIdDesc(campId).stream()
            // 개인정보를 먼저 가린 뒤 자른다. 자르고 가리면 잘린 번호 조각이 마스킹을 피해 갈 수 있다.
            .map(
                r ->
                    new ReviewInput(
                        r.getReviewId(),
                        r.getRating(),
                        truncate(AiTextGuard.sanitizeInput(r.getContent()))))
            .toList();

    Optional<GroundedSummary> grounded = generate(client, campId, reviews);
    if (grounded.isEmpty()) {
      failures.put(campId, new FailedAttempt(fingerprint, now));
      return previousOrError(cached);
    }
    failures.remove(campId);

    CampReviewSummary summary =
        CampReviewSummary.builder()
            .campId(campId)
            .summary(grounded.get().summary())
            .pros(grounded.get().pros())
            .cons(grounded.get().cons())
            .basedOnReviewCount(reviews.size())
            .sourceFingerprint(fingerprint)
            .model(properties.resolveSummaryModel())
            .promptVersion(ReviewSummaryPrompt.VERSION)
            .generatedAt(now)
            .build();
    try {
      summaryRepository.save(summary);
    } catch (DataIntegrityViolationException e) {
      // 같은 캠핑장 요약을 동시에 만들어 먼저 저장된 경우. 이번 결과는 응답만 하고 저장은 건너뛴다.
      log.info("[리뷰요약] 동시 생성으로 저장 건너뜀 campId={}", campId);
    }
    return ReviewSummaryResponse.from(summary);
  }

  /** 새 요약을 만들지 못했으면, 조금 오래됐더라도 검증을 통과했던 이전 요약이 없는 것보다 낫다. */
  private static ReviewSummaryResponse previousOrError(Optional<CampReviewSummary> cached) {
    return cached
        .map(ReviewSummaryResponse::from)
        .orElseThrow(() -> new BusinessException(ErrorCode.AI_UPSTREAM_ERROR));
  }

  private static boolean isRecent(LocalDateTime at, Duration window, LocalDateTime now) {
    return at != null && at.plus(window).isAfter(now);
  }

  private static String truncate(String content) {
    if (content == null || content.length() <= MAX_REVIEW_CHARS) {
      return content;
    }
    return content.substring(0, MAX_REVIEW_CHARS) + "…";
  }

  private Optional<GroundedSummary> generate(
      LlmClient client, Long campId, List<ReviewInput> reviews) {
    String userMessage = toReviewsBlock(reviews);
    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      ReviewSummaryGeneration generation =
          client.generateStructured(
              properties.resolveSummaryModel(),
              ReviewSummaryPrompt.SYSTEM,
              userMessage,
              ReviewSummaryGeneration.class);
      try {
        return Optional.of(groundingValidator.validate(generation, reviews));
      } catch (UngroundedSummaryException e) {
        log.warn(
            "[리뷰요약] 근거 검증 실패 campId={}, attempt={}, reason={}", campId, attempt, e.getMessage());
      }
    }
    return Optional.empty();
  }

  /** 본문은 이미 개인정보를 가리고 태그 문자를 무력화한 상태라 다른 후기나 지시문을 흉내 내지 못한다. */
  private static String toReviewsBlock(List<ReviewInput> reviews) {
    return reviews.stream()
        .map(
            r ->
                "<review id=\"%d\" rating=\"%s\">\n%s\n</review>"
                    .formatted(r.reviewId(), r.rating(), r.content()))
        .collect(Collectors.joining("\n", "<reviews>\n", "\n</reviews>"));
  }
}
