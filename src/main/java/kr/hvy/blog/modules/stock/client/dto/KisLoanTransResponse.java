package kr.hvy.blog.modules.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * 종목별 일별 대차거래추이[국내주식-135] HHPST074500C0 응답. 일자별 대차 신규 체결·상환 주수와 잔고를 준다(호출당 최대 100건, 기간을 옮겨 다음 조회).
 * <p>
 * 응답 배열 키 {@code output1} 과 필드 11개는 KIS 공식 예제로 확인했다(2026-12-21, 실측 전):
 * <a href="https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/daily_loan_trans/daily_loan_trans.py">daily_loan_trans.py</a>
 * 의 {@code res.getBody().output1}, <a href="https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/daily_loan_trans/chk_daily_loan_trans.py">chk_daily_loan_trans.py</a>
 * 의 COLUMN_MAPPING. 이전조회KEY(CTS)를 돌려주는 응답 위치는 예제에 없어 다루지 않는다.
 * 단위는 예제에 없어 KIS 관례(가격 원, 수량 주, 비율 %)로 적었다. 잔고 금액 단위는 KisLoanTransManualTest 가 주수×종가와 비교해 확인한다.
 */
public record KisLoanTransResponse(
    @JsonProperty("rt_cd") String rtCd,
    @JsonProperty("msg_cd") String msgCd,
    @JsonProperty("msg1") String msg1,
    // 일자별 대차거래 (예제 확인: output1)
    @JsonProperty("output1") List<Row> output1
) implements KisEnvelope {

  /** 일자 1건 (값은 KIS 원문 문자열) */
  public record Row(
      // 일자 YYYYMMDD
      @JsonProperty("bsop_date") String tradeDate,
      // 주식 종가 (원)
      @JsonProperty("stck_prpr") String close,
      // 전일 대비 부호 (KIS 관례: 1 상한, 2 상승, 3 보합, 4 하한, 5 하락)
      @JsonProperty("prdy_vrss_sign") String changeSign,
      // 전일 대비 (원)
      @JsonProperty("prdy_vrss") String change,
      // 전일 대비율 (%)
      @JsonProperty("prdy_ctrt") String changeRate,
      // 누적 거래량 (주)
      @JsonProperty("acml_vol") String volume,
      // 당일 증가 주수 — 대차 신규 체결 (주)
      @JsonProperty("new_stcn") String newShares,
      // 당일 감소 주수 — 대차 상환 (주)
      @JsonProperty("rdmp_stcn") String redeemedShares,
      // 대차거래 증감 — 잔고 주수의 전일 대비 (주)
      @JsonProperty("prdy_rmnd_vrss") String balanceChange,
      // 당일 잔고 주수 (주)
      @JsonProperty("rmnd_stcn") String balanceShares,
      // 당일 잔고 금액 (단위 미확인 — 원 또는 백만원, 수동 테스트로 확인)
      @JsonProperty("rmnd_amt") String balanceAmount
  ) {
  }
}
