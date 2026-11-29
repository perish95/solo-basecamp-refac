package com.basecamp.backend.domain.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SqlExplainerTest {

  @Test
  void explain_LIKE조건과정렬() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE address LIKE '%강원%' AND camp_types LIKE '%오토캠핑%'"
            + " ORDER BY average_rating DESC LIMIT 20";

    assertThat(SqlExplainer.explain(sql))
        .isEqualTo("주소에 '강원' 포함, 유형에 '오토캠핑' 포함 조건으로 평점 높은 순으로 찾았어요.");
  }

  @Test
  void explain_숫자비교_단위붙임() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE price <= 100000 AND toilets >= 3"
            + " ORDER BY price ASC LIMIT 10";

    assertThat(SqlExplainer.explain(sql))
        .isEqualTo("1박 가격 100,000원 이하, 화장실 수 3개 이상 조건으로 가격 낮은 순으로 찾았어요.");
  }

  @Test
  void explain_OR조건() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE intro LIKE '%바다%' OR intro LIKE '%계곡%' LIMIT 20";

    assertThat(SqlExplainer.explain(sql)).isEqualTo("소개에 '바다' 포함 또는 소개에 '계곡' 포함 조건으로 찾았어요.");
  }

  @Test
  void explain_최근등록순() {
    String sql = "SELECT camp_id FROM v_ai_camps ORDER BY created_at DESC LIMIT 20";

    assertThat(SqlExplainer.explain(sql)).isEqualTo("최근 등록 순으로 찾았어요.");
  }

  @Test
  void explain_조건정렬없음() {
    assertThat(SqlExplainer.explain("SELECT camp_id FROM v_ai_camps LIMIT 20"))
        .isEqualTo("전체 캠핑장에서 찾았어요.");
  }

  @Test
  void explain_서브쿼리등표현못하는구조_기본문구() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE average_rating >= (SELECT AVG(average_rating) FROM"
            + " v_ai_camps) LIMIT 10";

    assertThat(SqlExplainer.explain(sql)).isEqualTo(SqlExplainer.FALLBACK);
  }

  @Test
  void explain_긴값은잘라서표시() {
    String sql =
        "SELECT camp_id FROM v_ai_camps WHERE intro LIKE '%" + "가".repeat(30) + "%' LIMIT 5";

    assertThat(SqlExplainer.explain(sql)).contains("'" + "가".repeat(20) + "…'");
  }

  @Test
  void explain_파싱불가_기본문구() {
    assertThat(SqlExplainer.explain("not sql")).isEqualTo(SqlExplainer.FALLBACK);
  }
}
