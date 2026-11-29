package com.basecamp.backend.domain.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.basecamp.backend.domain.ai.service.QuestionTemplate.Kind;
import com.basecamp.backend.domain.ai.service.QuestionTemplate.Parsed;
import com.basecamp.backend.domain.ai.service.QuestionTemplate.Slot;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuestionTemplateTest {

  private static Parsed parse(String question) {
    return QuestionTemplate.parse(Nl2SqlService.normalize(question));
  }

  @Test
  void parse_지역과가격을빈칸으로_비교낱말은남김() {
    Parsed parsed = parse("강원도 10만원 이하 글램핑 추천해줘?");

    assertThat(parsed.templateKey()).isEqualTo("{지역} {가격} 이하 글램핑");
    assertThat(parsed.literalKey()).isEqualTo("강원도 10만원 이하 글램핑");
    assertThat(parsed.slots())
        .containsExactly(new Slot(Kind.REGION, "강원"), new Slot(Kind.PRICE, "100000"));
  }

  @Test
  void parse_문장끝군말만달라도_같은키() {
    assertThat(parse("강원도 캠핑장 알려줘").templateKey())
        .isEqualTo(parse("강원도 캠핑장 추천해 주세요!").templateKey())
        .isEqualTo(parse("강원 캠핑장 있어?").templateKey())
        .isEqualTo("{지역} 캠핑장");
  }

  @Test
  void parse_이상과이하는_다른키() {
    assertThat(parse("5만원 이상 글램핑").templateKey()).isNotEqualTo(parse("5만원 이하 글램핑").templateKey());
  }

  @Test
  void parse_지역별칭은_같은핵심어() {
    assertThat(parse("충청북도 캠핑장").slots()).containsExactly(new Slot(Kind.REGION, "충청북"));
    assertThat(parse("충북 캠핑장").slots()).containsExactly(new Slot(Kind.REGION, "충청북"));
    assertThat(parse("경기 캠핑장").slots()).containsExactly(new Slot(Kind.REGION, "경기"));
  }

  @Test
  void parse_가격표기들() {
    assertThat(parse("3만5천원 이하").slots()).containsExactly(new Slot(Kind.PRICE, "35000"));
    assertThat(parse("30,000원 이하").slots()).containsExactly(new Slot(Kind.PRICE, "30000"));
    assertThat(parse("8천원 이하").slots()).containsExactly(new Slot(Kind.PRICE, "8000"));
  }

  @Test
  void parse_개수와점수() {
    assertThat(parse("평점 4.5점 이상 5곳").slots())
        .containsExactly(new Slot(Kind.SCORE, "4.5"), new Slot(Kind.COUNT, "5"));
    assertThat(parse("화장실 3개 이상").templateKey()).isEqualTo("화장실 {개수} 이상");
  }

  @Test
  void parse_단위없는숫자와모르는단위는_키에그대로() {
    Parsed parsed = parse("4인 가족 3개월 전에 생긴 곳");

    assertThat(parsed.slots()).isEmpty();
    assertThat(parsed.templateKey()).isEqualTo(parsed.literalKey());
  }

  @Test
  void parse_군말만있으면_지우지않음() {
    assertThat(parse("추천해줘").literalKey()).isEqualTo("추천해줘");
  }

  @Test
  void canTemplate_값마다SQL리터럴이하나씩있으면_true() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%강원%' AND price <= 100000"
            + " ORDER BY average_rating DESC LIMIT 20";

    assertThat(QuestionTemplate.canTemplate(sql, parse("강원도 10만원 이하").slots())).isTrue();
  }

  @Test
  void canTemplate_값이SQL에두번_false() {
    String sql = "SELECT camp_id FROM v_ai_camps WHERE review_count >= 20 LIMIT 20";

    assertThat(QuestionTemplate.canTemplate(sql, parse("리뷰 20개 이상").slots())).isFalse();
  }

  @Test
  void canTemplate_값이SQL에없음_false() {
    String sql = "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%강원특별자치도%' LIMIT 20";

    assertThat(QuestionTemplate.canTemplate(sql, parse("강원도").slots())).isFalse();
  }

  @Test
  void canTemplate_리터럴위치를모두알수없는구조_false() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%강원%' AND price IN (50000, 60000)"
            + " LIMIT 20";

    assertThat(QuestionTemplate.canTemplate(sql, parse("강원도").slots())).isFalse();
  }

  @Test
  void fill_값만바꾸고_나머지조건은그대로() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%강원%' AND price <= 100000"
            + " AND camp_types LIKE '%글램핑%' ORDER BY price ASC LIMIT 5";

    String filled =
        QuestionTemplate.fill(
                sql, parse("강원도 10만원 이하 글램핑 5곳").slots(), parse("경기도 5만원 이하 글램핑 3곳").slots())
            .orElseThrow();

    assertThat(filled)
        .isEqualTo(
            "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%경기%' AND price <= 50000"
                + " AND camp_types LIKE '%글램핑%' ORDER BY price ASC LIMIT 3");
  }

  @Test
  void fill_괄호와OR안의값도바꿈() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE (address LIKE '%강원%' OR address LIKE '%경기%')"
            + " LIMIT 20";

    String filled =
        QuestionTemplate.fill(sql, parse("강원 경기").slots(), parse("충북 충남").slots()).orElseThrow();

    assertThat(filled).contains("'%충청북%'", "'%충청남%'").doesNotContain("강원", "경기");
  }

  @Test
  void fill_정수자리에소수값_empty() {
    String sql = "SELECT camp_id FROM v_ai_camps WHERE average_rating >= 4 LIMIT 20";

    assertThat(QuestionTemplate.fill(sql, parse("4점 이상").slots(), parse("4.5점 이상").slots()))
        .isEmpty();
  }

  @Test
  void fill_소수자리에는정수도가능() {
    String sql = "SELECT camp_id FROM v_ai_camps WHERE average_rating >= 4.5 LIMIT 20";

    assertThat(QuestionTemplate.fill(sql, parse("4.5점 이상").slots(), parse("4점 이상").slots()))
        .hasValueSatisfying(s -> assertThat(s).contains("average_rating >= 4.0"));
  }

  @Test
  void fill_값개수가다르면_empty() {
    assertThat(
            QuestionTemplate.fill(
                "SELECT camp_id FROM v_ai_camps LIMIT 5",
                List.of(new Slot(Kind.COUNT, "5")),
                List.of()))
        .isEmpty();
  }
}
