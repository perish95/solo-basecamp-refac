package com.basecamp.backend.domain.ai.service;

import com.basecamp.backend.common.exception.BusinessException;
import com.basecamp.backend.common.exception.ErrorCode;
import com.basecamp.backend.domain.ai.client.LlmClient;
import com.basecamp.backend.domain.ai.config.AiProperties;
import com.basecamp.backend.domain.ai.dto.response.AiSearchResponse;
import com.basecamp.backend.domain.ai.service.QuestionTemplate.Parsed;
import com.basecamp.backend.domain.ai.service.QuestionTemplate.Slot;
import com.basecamp.backend.domain.camp.dto.response.CampResponseDto;
import com.basecamp.backend.domain.camp.entity.Camp;
import com.basecamp.backend.domain.camp.repository.CampRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 자연어 캠핑장 검색 (NL2SQL).
 *
 * <p>흐름: 질문 → (캐시에 없으면) Claude 가 SQL 생성 → {@link SqlValidator} 검증 → 읽기 전용 계정으로 실행 → camp_id 로 기존
 * 캠핑장 조회. 해석 문구는 {@link SqlExplainer} 가 검증된 SQL 로 만든다.
 *
 * <p>LLM 은 camp_id 만 고르고, 응답 데이터는 기존 Repository/DTO 로 만든다 — 응답 형식이 일반 검색과 같고, 모델이 임의 컬럼을 노출할 수도 없다.
 * LLM 호출(수 초)은 DB 트랜잭션 밖에서 하고, 캠핑장 조회만 짧은 읽기 트랜잭션으로 묶는다.
 *
 * <p>같은 질문은 {@link #SQL_CACHE_TTL} 동안 생성된 SQL 을 재사용한다. 공백·대소문자와 문장 끝 군말("알려줘", "?" 등)은 무시하고, 지역·가격·
 * 개수·점수만 다른 질문은 SQL 틀에 값만 바꿔 쓴다({@link QuestionTemplate}). SQL 실행은 매번 하므로 결과는 항상 최신이다. 서버 메모리 캐시라
 * 재시작하면 비워진다.
 */
@Slf4j
@Service
public class Nl2SqlService {

  static final Duration SQL_CACHE_TTL = Duration.ofHours(24);
  static final int SQL_CACHE_MAX_SIZE = 1000;
  private static final int MAX_REASON_LENGTH = 200;

  private final AiProperties properties;
  private final ObjectProvider<LlmClient> llmClient;
  private final AiRateLimiter rateLimiter;
  private final SqlValidator sqlValidator;
  private final AiReadOnlyQueryExecutor queryExecutor;
  private final CampRepository campRepository;
  private final TransactionTemplate readOnlyTx;
  private final Clock clock;

  /** 캐시 키 → 검증을 통과한 생성 결과(또는 표현 불가 판정). 틀 키면 slots 에 SQL 을 만들 때의 값이 들어 있다. */
  private final Map<String, CachedGeneration> sqlCache = new ConcurrentHashMap<>();

  private record CachedGeneration(SqlGeneration generation, List<Slot> slots, Instant cachedAt) {}

  /** 이번 요청에 쓸 생성 결과와, 실행이 실패하면 지울 캐시 키. */
  private record Resolved(SqlGeneration generation, String cacheKey) {}

  public Nl2SqlService(
      AiProperties properties,
      ObjectProvider<LlmClient> llmClient,
      AiRateLimiter rateLimiter,
      SqlValidator sqlValidator,
      AiReadOnlyQueryExecutor queryExecutor,
      CampRepository campRepository,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.properties = properties;
    this.llmClient = llmClient;
    this.rateLimiter = rateLimiter;
    this.sqlValidator = sqlValidator;
    this.queryExecutor = queryExecutor;
    this.campRepository = campRepository;
    this.readOnlyTx = new TransactionTemplate(transactionManager);
    this.readOnlyTx.setReadOnly(true);
    this.clock = clock;
  }

  public AiSearchResponse search(Long userId, String query) {
    LlmClient client = llmClient.getIfAvailable();
    if (!properties.isEnabled() || client == null) {
      throw new BusinessException(ErrorCode.AI_DISABLED);
    }
    rateLimiter.acquire(userId);

    // 개인정보를 가리고 태그 문자를 무력화한다(프롬프트 인젝션 완화). 실제 방어는 검증기와 DB 권한이 맡는다.
    // 캐시 키와 로그에도 가린 질문만 쓴다.
    String question = AiTextGuard.sanitizeInput(query);
    Resolved resolved =
        cachedOrGenerate(client, question, QuestionTemplate.parse(normalize(question)));
    SqlGeneration generation = resolved.generation();

    if (generation.unsupported()) {
      log.info("[NL2SQL] 표현 불가 질의: query={}, reason={}", question, generation.reason());
      String reason = generation.reason();
      throw isSafeReason(reason)
          ? new BusinessException(ErrorCode.AI_QUERY_UNSUPPORTED, reason)
          : new BusinessException(ErrorCode.AI_QUERY_UNSUPPORTED);
    }

    String sql = generation.sql();
    List<Long> campIds;
    try {
      campIds = queryExecutor.findCampIds(sql);
    } catch (DataAccessException e) {
      // 존재하지 않는 컬럼, 타임아웃, 권한 부족 등. 모델이 만든 SQL 의 문제라 캐시에서 빼고 사용자에게는 재질문을 안내한다.
      sqlCache.remove(resolved.cacheKey());
      log.warn("[NL2SQL] SQL 실행 실패: sql={}, cause={}", sql, e.getMostSpecificCause().getMessage());
      throw new BusinessException(ErrorCode.AI_SQL_REJECTED);
    }

    return new AiSearchResponse(loadCampsInOrder(campIds), SqlExplainer.explain(sql));
  }

  /**
   * 캐시에 유효한 결과가 있으면 쓰고, 없으면 Claude 로 만든다. 검증을 통과한 SQL 과 표현 불가 판정만 캐시한다.
   *
   * <p>찾는 순서: 틀 키(값을 빈칸으로 바꾼 질문) → 값을 그대로 둔 키 → Claude. 새로 만든 SQL 은 틀로 쓸 수 있으면 틀 키에, 아니면 값을 그대로 둔
   * 키에 저장한다. 표현 불가 판정은 값에 따라 달라질 수 있어 값을 그대로 둔 키에만 저장한다.
   */
  private Resolved cachedOrGenerate(LlmClient client, String question, Parsed parsed) {
    Instant now = clock.instant();
    if (parsed.hasSlots()) {
      CachedGeneration template = fresh(parsed.templateKey(), now);
      String sql = template == null ? null : fillTemplate(template, parsed.slots());
      if (sql != null) {
        log.info("[NL2SQL] 캐시(틀) 사용: query={}, sql={}", question, sql);
        return new Resolved(new SqlGeneration(false, "", sql), parsed.templateKey());
      }
    }
    CachedGeneration cached = fresh(parsed.literalKey(), now);
    if (cached != null) {
      log.info("[NL2SQL] 캐시 사용: query={}", question);
      return new Resolved(cached.generation(), parsed.literalKey());
    }

    SqlGeneration generation =
        client.generateStructured(
            Nl2SqlPrompt.SYSTEM, "<question>\n" + question + "\n</question>", SqlGeneration.class);
    if (generation.unsupported()) {
      put(parsed.literalKey(), new CachedGeneration(generation, List.of(), now), now);
      return new Resolved(generation, parsed.literalKey());
    }
    String sql = sqlValidator.validate(generation.sql());
    log.info("[NL2SQL] query={}, sql={}", question, sql);
    generation = new SqlGeneration(false, "", sql);
    if (parsed.hasSlots() && QuestionTemplate.canTemplate(sql, parsed.slots())) {
      put(parsed.templateKey(), new CachedGeneration(generation, parsed.slots(), now), now);
      return new Resolved(generation, parsed.templateKey());
    }
    put(parsed.literalKey(), new CachedGeneration(generation, List.of(), now), now);
    return new Resolved(generation, parsed.literalKey());
  }

  private CachedGeneration fresh(String key, Instant now) {
    CachedGeneration cached = sqlCache.get(key);
    return cached != null && isFresh(cached, now) ? cached : null;
  }

  /** 틀 SQL 에 이번 값을 넣고 다시 검증한다. 넣을 수 없거나 검증에 실패하면 null (Claude 로 새로 만든다). */
  private String fillTemplate(CachedGeneration template, List<Slot> slots) {
    try {
      return QuestionTemplate.fill(template.generation().sql(), template.slots(), slots)
          .map(sqlValidator::validate)
          .orElse(null);
    } catch (BusinessException e) {
      return null;
    }
  }

  private void put(String key, CachedGeneration value, Instant now) {
    if (sqlCache.size() >= SQL_CACHE_MAX_SIZE) {
      sqlCache.values().removeIf(entry -> !isFresh(entry, now));
      if (sqlCache.size() >= SQL_CACHE_MAX_SIZE) {
        sqlCache.clear();
      }
    }
    sqlCache.put(key, value);
  }

  private static boolean isFresh(CachedGeneration entry, Instant now) {
    return entry.cachedAt().plus(SQL_CACHE_TTL).isAfter(now);
  }

  /** 공백을 하나로 줄이고 앞뒤 공백·대소문자 차이를 없앤다. "강원도 캠핑장" 과 "강원도 캠핑장" 을 같은 질문으로 본다. */
  static String normalize(String question) {
    return question.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
  }

  /** 모델이 쓴 거절 이유는 사용자 화면에 그대로 나간다. 질문에 심은 지시로 엉뚱한 안내문을 띄우지 못하게 길이와 개인정보 패턴을 확인한다. */
  private static boolean isSafeReason(String text) {
    return StringUtils.hasText(text)
        && text.length() <= MAX_REASON_LENGTH
        && !AiTextGuard.containsPii(text);
  }

  /** findAllById 는 순서를 보장하지 않으므로 SQL 결과(정렬) 순서대로 다시 맞춘다. */
  private List<CampResponseDto> loadCampsInOrder(List<Long> campIds) {
    if (campIds.isEmpty()) {
      return List.of();
    }
    return readOnlyTx.execute(
        status -> {
          Map<Long, Camp> byId =
              campRepository.findAllById(campIds).stream()
                  .collect(Collectors.toMap(Camp::getCampId, Function.identity()));
          return campIds.stream()
              .distinct()
              .map(byId::get)
              .filter(Objects::nonNull)
              .map(CampResponseDto::from)
              .toList();
        });
  }
}
