package kr.hvy.blog.modules.advisor.domain.model;

import java.time.LocalDate;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStage;
import kr.hvy.blog.modules.advisor.domain.code.ScoreStatus;
import lombok.Builder;

/**
 * 후보 종목 채점 1행 (tb_advisor_candidate_score).
 * <p>
 * benchEqRet·excessEqRet(2026-12-21)는 동일가중 벤치마크(기준일 시점 KOSPI200 구성 종목의 같은 구간 수익률 중앙값)와 그 대비 초과 — 보고·비교 전용이고
 * 학습·IC·기존 KPI 는 excessRet 을 쓴다. 그 전에 채점된 행과 구성 종목 가격이 부족한 구간은 null. 컴포넌트는 맨 뒤에 추가했다.
 */
@Builder(toBuilder = true)
public record CandidateScoreRow(
    long adviceId,
    String ticker,
    int horizonDays,
    ScoreStage stage,
    ScoreStatus status,
    LocalDate entryDate,
    Double entryPrice,
    LocalDate exitDate,
    Double exitPrice,
    Double ret,
    double dividendRet,
    Double benchRet,
    Double excessRet,
    Double costAdjExcess,
    Double benchEqRet,
    Double excessEqRet) {
}
