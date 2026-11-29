package com.basecamp.backend.domain.ai.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;

/**
 * NL2SQL 캐시 키를 만들고, 값만 다른 질문이 생성된 SQL 을 틀로 함께 쓰게 한다.
 *
 * <p>질문에서 지역·가격·개수·점수 값을 빈칸으로 뺀다. "강원도 10만원 이하 글램핑" 과 "경기도 5만원 이하 글램핑" 은 같은 키 "{지역} {가격} 이하 글램핑" 이
 * 되고, 앞 질문의 SQL 에서 값만 바꿔 실행한다. 임베딩 유사도 대신 규칙을 쓰는 이유: 유사도는 숫자·반대 뜻("이상"/"이하")을 구별하지 못해 틀린 SQL 을 재사용할
 * 수 있다. "이상/이하" 같은 비교 낱말은 키에 그대로 남는다.
 *
 * <p>틀은 안전할 때만 만든다: 빼낸 값마다 SQL 리터럴 중 정확히 하나와 일치해야 하고, SQL 구조가 AND/OR·비교·LIKE 처럼 리터럴 위치를 모두 알 수 있는
 * 형태여야 한다. 아니면 값을 그대로 둔 키로만 캐시한다. 넣는 값은 숫자이거나 고정 사전의 지역 핵심어라 사용자 문자열이 SQL 에 그대로 들어가지 않고, 채운 SQL 도
 * {@link SqlValidator} 를 다시 거친다.
 */
final class QuestionTemplate {

  enum Kind {
    REGION("{지역}"),
    PRICE("{가격}"),
    COUNT("{개수}"),
    SCORE("{점수}");

    private final String label;

    Kind(String label) {
      this.label = label;
    }
  }

  /** 빼낸 값. REGION 은 LIKE 에 쓰는 핵심어(예: "강원"), 나머지는 숫자 문자열(예: "100000", "4.5"). */
  record Slot(Kind kind, String value) {}

  /**
   * @param literalKey 값을 그대로 둔 키 (틀을 만들 수 없을 때 사용)
   * @param templateKey 값을 빈칸으로 바꾼 키. 빼낸 값이 없으면 literalKey 와 같다
   */
  record Parsed(String literalKey, String templateKey, List<Slot> slots) {
    boolean hasSlots() {
      return !slots.isEmpty();
    }
  }

  /** 질문의 지역 표기 → v_ai_camps.address LIKE 핵심어. {@link Nl2SqlPrompt} 규칙 2번과 맞춘다. */
  private static final Map<String, String> REGIONS = regions();

  private static final String NUMBER_PATTERN =
      "(?<![\\d.,])(?:"
          + "(?<man>\\d+(?:\\.\\d+)?)\\s*만(?:\\s*(?<manCheon>\\d)\\s*천)?\\s*원?"
          + "|(?<cheon>\\d+)\\s*천\\s*원?"
          + "|(?<won>\\d{1,3}(?:,\\d{3})+|\\d+)\\s*원"
          + "|(?<count>\\d+)\\s*(?:개(?!월)|곳)"
          + "|(?<score>\\d(?:\\.\\d)?)\\s*점)";

  private static final Pattern SLOT =
      Pattern.compile(
          "(?<![가-힣a-z])(?<region>"
              + REGIONS.keySet().stream()
                  .sorted(Comparator.comparingInt(String::length).reversed())
                  .collect(Collectors.joining("|"))
              + ")|"
              + NUMBER_PATTERN);

  /** 문장 끝의 군말. 검색 조건이 아닌 말만, 문장 끝에서만 지운다 — 범위를 넓히면 뜻이 다른 질문이 같은 키가 될 수 있다. */
  private static final Pattern TRAILING_FILLER =
      Pattern.compile(
          "\\s*(?:[?!.~]+|좀|추천|추천\\s*해\\s*(?:줘|주세요|줄래|줄래요)|"
              + "(?:알려|찾아|보여)\\s*(?:줘|주세요|줄래|줄래요)|있어|있나요|있을까|있을까요)$");

  private QuestionTemplate() {}

  /** 정규화된 질문(공백·대소문자 정리, {@link Nl2SqlService#normalize})에서 키와 값을 만든다. */
  static Parsed parse(String normalizedQuestion) {
    String text = stripFiller(normalizedQuestion);
    List<Slot> slots = new ArrayList<>();
    StringBuilder template = new StringBuilder();
    Matcher matcher = SLOT.matcher(text);
    int last = 0;
    while (matcher.find()) {
      Slot slot = toSlot(matcher);
      if (slot == null) {
        continue;
      }
      template.append(text, last, matcher.start()).append(slot.kind().label);
      slots.add(slot);
      last = matcher.end();
    }
    template.append(text.substring(last));
    return new Parsed(text, template.toString(), List.copyOf(slots));
  }

  /** 생성된 SQL 을 이 값들의 틀로 쓸 수 있는지. */
  static boolean canTemplate(String sql, List<Slot> slots) {
    return parseSelect(sql).flatMap(select -> slotNodes(select, slots)).isPresent();
  }

  /** 틀 SQL(from 값으로 만들어진)의 값을 to 로 바꾼다. 바꿀 수 없으면 empty — 호출 쪽은 캐시를 안 쓴 것으로 처리한다. */
  static Optional<String> fill(String sql, List<Slot> from, List<Slot> to) {
    if (from.size() != to.size()) {
      return Optional.empty();
    }
    Optional<PlainSelect> parsed = parseSelect(sql);
    if (parsed.isEmpty()) {
      return Optional.empty();
    }
    PlainSelect select = parsed.get();
    Optional<List<Expression>> nodes = slotNodes(select, from);
    if (nodes.isEmpty()) {
      return Optional.empty();
    }
    for (int i = 0; i < to.size(); i++) {
      if (from.get(i).kind() != to.get(i).kind() || !setValue(nodes.get().get(i), to.get(i))) {
        return Optional.empty();
      }
    }
    return Optional.of(select.toString());
  }

  private static String stripFiller(String text) {
    String result = text;
    String previous;
    do {
      previous = result;
      result = TRAILING_FILLER.matcher(result).replaceFirst("");
    } while (!result.equals(previous));
    return result.isBlank() ? text : result;
  }

  private static Slot toSlot(Matcher m) {
    if (m.group("region") != null) {
      return new Slot(Kind.REGION, REGIONS.get(m.group("region")));
    }
    if (m.group("man") != null) {
      BigDecimal value = new BigDecimal(m.group("man")).multiply(BigDecimal.valueOf(10_000));
      if (m.group("manCheon") != null) {
        value = value.add(new BigDecimal(m.group("manCheon")).multiply(BigDecimal.valueOf(1_000)));
      }
      return number(Kind.PRICE, value);
    }
    if (m.group("cheon") != null) {
      return number(
          Kind.PRICE, new BigDecimal(m.group("cheon")).multiply(BigDecimal.valueOf(1_000)));
    }
    if (m.group("won") != null) {
      return number(Kind.PRICE, new BigDecimal(m.group("won").replace(",", "")));
    }
    if (m.group("count") != null) {
      return number(Kind.COUNT, new BigDecimal(m.group("count")));
    }
    if (m.group("score") != null) {
      return number(Kind.SCORE, new BigDecimal(m.group("score")));
    }
    return null;
  }

  private static Slot number(Kind kind, BigDecimal value) {
    return new Slot(kind, value.stripTrailingZeros().toPlainString());
  }

  private static Optional<PlainSelect> parseSelect(String sql) {
    try {
      return CCJSqlParserUtil.parse(sql) instanceof PlainSelect select
          ? Optional.of(select)
          : Optional.empty();
    } catch (Exception e) {
      return Optional.empty();
    }
  }

  /** 값마다 그 값과 일치하는 SQL 리터럴 노드(정확히 하나)를 찾는다. 리터럴 위치를 모두 알 수 없는 구조면 empty. */
  private static Optional<List<Expression>> slotNodes(PlainSelect select, List<Slot> slots) {
    List<Expression> literals = new ArrayList<>();
    if (!collectLiterals(select, literals)) {
      return Optional.empty();
    }
    List<Expression> nodes = new ArrayList<>();
    for (Slot slot : slots) {
      List<Expression> matches = literals.stream().filter(l -> matches(l, slot)).toList();
      if (matches.size() != 1) {
        return Optional.empty();
      }
      nodes.add(matches.get(0));
    }
    return Optional.of(nodes);
  }

  private static boolean collectLiterals(PlainSelect select, List<Expression> out) {
    if (select.getWhere() != null && !collect(select.getWhere(), out)) {
      return false;
    }
    if (select.getOrderByElements() != null) {
      for (OrderByElement element : select.getOrderByElements()) {
        if (!collect(element.getExpression(), out)) {
          return false;
        }
      }
    }
    Limit limit = select.getLimit();
    if (limit != null) {
      for (Expression e : new Expression[] {limit.getRowCount(), limit.getOffset()}) {
        if (e != null && !collect(e, out)) {
          return false;
        }
      }
    }
    return true;
  }

  /** 아는 구조만 따라가며 리터럴을 모은다. 모르는 노드(서브쿼리, 함수, IN 등)가 있으면 false. */
  private static boolean collect(Expression expression, List<Expression> out) {
    if (expression instanceof LongValue
        || expression instanceof DoubleValue
        || expression instanceof StringValue) {
      out.add(expression);
      return true;
    }
    if (expression instanceof Column) {
      return true;
    }
    if (expression instanceof LikeExpression like && like.getEscape() != null) {
      return false;
    }
    if (expression instanceof BinaryExpression binary) {
      return collect(binary.getLeftExpression(), out) && collect(binary.getRightExpression(), out);
    }
    if (expression instanceof NotExpression not) {
      return collect(not.getExpression(), out);
    }
    if (expression instanceof ParenthesedExpressionList<?> list) {
      for (Expression e : list) {
        if (!collect(e, out)) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  private static boolean matches(Expression literal, Slot slot) {
    if (slot.kind() == Kind.REGION) {
      return literal instanceof StringValue s && s.getValue().equals("%" + slot.value() + "%");
    }
    BigDecimal expected = new BigDecimal(slot.value());
    if (literal instanceof LongValue l) {
      return BigDecimal.valueOf(l.getValue()).compareTo(expected) == 0;
    }
    if (literal instanceof DoubleValue d) {
      return BigDecimal.valueOf(d.getValue()).compareTo(expected) == 0;
    }
    return false;
  }

  private static boolean setValue(Expression node, Slot slot) {
    if (slot.kind() == Kind.REGION && node instanceof StringValue s) {
      s.setValue("%" + slot.value() + "%");
      return true;
    }
    if (slot.kind() == Kind.REGION) {
      return false;
    }
    BigDecimal value = new BigDecimal(slot.value());
    if (node instanceof LongValue l) {
      try {
        l.setValue(value.longValueExact());
        return true;
      } catch (ArithmeticException e) {
        return false; // 정수 자리에 소수(예: 4.5)를 넣을 수 없음
      }
    }
    if (node instanceof DoubleValue d) {
      d.setValue(value.doubleValue());
      return true;
    }
    return false;
  }

  private static Map<String, String> regions() {
    Map<String, String> map = new LinkedHashMap<>();
    alias(map, "서울", "서울", "서울시", "서울특별시");
    alias(map, "부산", "부산", "부산시", "부산광역시");
    alias(map, "대구", "대구", "대구시", "대구광역시");
    alias(map, "인천", "인천", "인천시", "인천광역시");
    alias(map, "광주", "광주광역시");
    alias(map, "대전", "대전", "대전시", "대전광역시");
    alias(map, "울산", "울산", "울산시", "울산광역시");
    alias(map, "세종", "세종", "세종시", "세종특별자치시");
    alias(map, "경기", "경기", "경기도");
    alias(map, "강원", "강원", "강원도", "강원특별자치도");
    alias(map, "충청북", "충북", "충청북도");
    alias(map, "충청남", "충남", "충청남도");
    alias(map, "전북", "전북", "전라북도", "전북특별자치도");
    alias(map, "전라남", "전남", "전라남도");
    alias(map, "경상북", "경북", "경상북도");
    alias(map, "경상남", "경남", "경상남도");
    alias(map, "제주", "제주", "제주도", "제주특별자치도");
    return Map.copyOf(map);
  }

  private static void alias(Map<String, String> map, String core, String... names) {
    for (String name : names) {
      map.put(name, core);
    }
  }
}
