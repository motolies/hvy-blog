package kr.hvy.blog.modules.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * 국내주식 종목투자의견[국내주식-188] FHKST663300C0 응답. 증권사 리포트의 투자의견·목표가를 일자별로 준다(같은 일자에 여러 행이 올 수 있다).
 * <p>
 * 응답 배열 키 {@code output} 과 필드 11개는 KIS 공식 예제로 확인했다(2026-12-21, 실측 전):
 * <a href="https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/invest_opinion/invest_opinion.py">invest_opinion.py</a>
 * 의 {@code res.getBody().output}, <a href="https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/invest_opinion/chk_invest_opinion.py">chk_invest_opinion.py</a>
 * 의 COLUMN_MAPPING. 예제에는 증권사(회원사)명 필드가 없어 넣지 않았다 — KisInvestOpinionManualTest 가 매핑되지 않은 응답 키를 로그로 남긴다.
 * 단위는 예제에 없어 KIS 관례(가격 원, 비율 %)로 적었고 실측으로 확인한다.
 */
public record KisInvestOpinionResponse(
    @JsonProperty("rt_cd") String rtCd,
    @JsonProperty("msg_cd") String msgCd,
    @JsonProperty("msg1") String msg1,
    // 투자의견 행 (예제 확인: output)
    @JsonProperty("output") List<Row> output
) implements KisEnvelope {

  /** 투자의견 1건 (값은 KIS 원문 문자열) */
  public record Row(
      // 주식영업일자 YYYYMMDD (의견 발표일)
      @JsonProperty("stck_bsop_date") String tradeDate,
      // 투자의견 (원문, 예: 매수)
      @JsonProperty("invt_opnn") String opinion,
      // 투자의견구분코드 (코드표 미확인)
      @JsonProperty("invt_opnn_cls_code") String opinionCode,
      // 직전투자의견 (원문)
      @JsonProperty("rgbf_invt_opnn") String previousOpinion,
      // 직전투자의견구분코드 (코드표 미확인)
      @JsonProperty("rgbf_invt_opnn_cls_code") String previousOpinionCode,
      // HTS목표가격 (원, 관례 — 미실측)
      @JsonProperty("hts_goal_prc") String targetPrice,
      // 주식전일종가 (원, 관례 — 미실측)
      @JsonProperty("stck_prdy_clpr") String previousClose,
      // 주식N일괴리도 (원으로 추정 — 미실측)
      @JsonProperty("stck_nday_esdg") String nDayGap,
      // N일괴리율 (%로 추정 — 미실측)
      @JsonProperty("nday_dprt") String nDayGapRate,
      // 주식선물괴리도 (의미·단위 미확인)
      @JsonProperty("stft_esdg") String futuresGap,
      // 괴리율 (%로 추정 — 미실측)
      @JsonProperty("dprt") String gapRate
  ) {
  }
}
