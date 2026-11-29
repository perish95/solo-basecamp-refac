package com.basecamp.backend.domain.ai.service;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;

/**
 * 검증된 NL2SQL 쿼리로 사용자에게 보여줄 해석 문구를 만든다.
 *
 * <p>모델에게 설명을 따로 받으면 출력 토큰이 들고, 설명이 실제 SQL 과 어긋날 수도 있다. 서버가 SQL 의 WHERE/ORDER BY 를 읽어 문장을 만들면 둘 다
 * 해결된다. AND/OR 로 묶인 LIKE·비교 조건만 문장으로 바꾸고, 그 밖의 구조(서브쿼리, 함수 등)가 있으면 기본 문구를 쓴다.
 */
final class SqlExplainer {

  static final String FALLBACK = "질문을 검색 조건으로 바꿔 찾았어요.";
  private static final int MAX_VALUE_LENGTH = 20;
  private static final int MAX_LENGTH = 200;

  private static final Map<String, String> LABELS =
      Map.ofEntries(
          Map.entry("name", "이름"),
          Map.entry("address", "주소"),
          Map.entry("camp_types", "유형"),
          Map.entry("intro", "소개"),
          Map.entry("price", "1박 가격"),
          Map.entry("average_rating", "평점"),
          Map.entry("review_count", "리뷰 수"),
          Map.entry("general_sites", "일반 사이트 수"),
          Map.entry("auto_sites", "오토 사이트 수"),
          Map.entry("glamping_sites", "글램핑 사이트 수"),
          Map.entry("toilets", "화장실 수"),
          Map.entry("showers", "샤워실 수"),
          Map.entry("water_play_areas", "물놀이장 수"),
          Map.entry("amenities", "부대시설"),
          Map.entry("glamping_inner_facilities", "글램핑 내부시설"),
          Map.entry("caravan_inner_facilities", "카라반 내부시설"),
          Map.entry("operating_days", "운영일"),
          Map.entry("created_at", "등록일"));

  private static final Set<String> COUNT_COLUMNS =
      Set.of(
          "review_count",
          "general_sites",
          "auto_sites",
          "glamping_sites",
          "toilets",
          "showers",
          "water_play_areas");

  private SqlExplainer() {}

  static String explain(String sql) {
    try {
      PlainSelect select = (PlainSelect) CCJSqlParserUtil.parse(sql);
      String conditions = select.getWhere() == null ? "" : describe(select.getWhere());
      if (conditions == null) {
        return FALLBACK;
      }
      String order = describeOrder(select.getOrderByElements());

      StringBuilder sentence = new StringBuilder();
      if (!conditions.isEmpty()) {
        sentence.append(conditions).append(" 조건으로 ");
      }
      if (order != null) {
        sentence.append(order).append("으로 ");
      }
      String result = sentence.isEmpty() ? "전체 캠핑장에서 찾았어요." : sentence + "찾았어요.";
      return result.length() <= MAX_LENGTH && !AiTextGuard.containsPii(result) ? result : FALLBACK;
    } catch (Exception e) {
      return FALLBACK;
    }
  }

  /** 조건식을 문장으로. 표현할 수 없는 부분이 있으면 null. */
  private static String describe(Expression expression) {
    if (expression instanceof AndExpression and) {
      return join(describe(and.getLeftExpression()), describe(and.getRightExpression()), ", ");
    }
    if (expression instanceof OrExpression or) {
      return join(describe(or.getLeftExpression()), describe(or.getRightExpression()), " 또는 ");
    }
    if (expression instanceof LikeExpression like && !like.isNot()) {
      String label = label(like.getLeftExpression());
      if (label != null && like.getRightExpression() instanceof StringValue value) {
        return "%s에 '%s' 포함".formatted(label, shorten(value.getValue().replace("%", "")));
      }
      return null;
    }
    if (expression instanceof ComparisonOperator comparison) {
      String column = columnName(comparison.getLeftExpression());
      String label = column == null ? null : LABELS.get(column);
      String value = formatValue(comparison.getRightExpression(), column);
      if (label == null || value == null) {
        return null;
      }
      return switch (comparison.getStringExpression()) {
        case ">=" -> "%s %s 이상".formatted(label, value);
        case "<=" -> "%s %s 이하".formatted(label, value);
        case ">" -> "%s %s 초과".formatted(label, value);
        case "<" -> "%s %s 미만".formatted(label, value);
        case "=" -> "%s %s".formatted(label, value);
        default -> null;
      };
    }
    return null;
  }

  private static String describeOrder(List<OrderByElement> elements) {
    if (elements == null || elements.isEmpty()) {
      return null;
    }
    List<String> parts = new ArrayList<>();
    for (OrderByElement element : elements) {
      String column = columnName(element.getExpression());
      if (column == null || !LABELS.containsKey(column)) {
        return null;
      }
      boolean desc = !element.isAsc();
      if ("created_at".equals(column)) {
        parts.add(desc ? "최근 등록 순" : "오래된 등록 순");
      } else {
        parts.add(
            LABELS.get(column).replace(" 수", "").replace("1박 ", "") + (desc ? " 높은 순" : " 낮은 순"));
      }
    }
    return String.join(", ", parts);
  }

  private static String join(String left, String right, String delimiter) {
    return left == null || right == null ? null : left + delimiter + right;
  }

  private static String label(Expression expression) {
    String column = columnName(expression);
    return column == null ? null : LABELS.get(column);
  }

  private static String columnName(Expression expression) {
    if (expression instanceof Column column) {
      return column.getColumnName().replace("`", "").toLowerCase(Locale.ROOT);
    }
    return null;
  }

  private static String formatValue(Expression expression, String column) {
    String unit = "price".equals(column) ? "원" : COUNT_COLUMNS.contains(column) ? "개" : "";
    if (expression instanceof LongValue value) {
      return NumberFormat.getIntegerInstance(Locale.KOREA).format(value.getValue()) + unit;
    }
    if (expression instanceof DoubleValue value) {
      return value.getValue() + unit;
    }
    if (expression instanceof StringValue value) {
      return "'" + shorten(value.getValue()) + "'";
    }
    return null;
  }

  private static String shorten(String value) {
    return value.length() <= MAX_VALUE_LENGTH ? value : value.substring(0, MAX_VALUE_LENGTH) + "…";
  }
}
