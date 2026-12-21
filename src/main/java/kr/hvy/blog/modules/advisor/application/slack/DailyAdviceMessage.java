package kr.hvy.blog.modules.advisor.application.slack;

import static com.slack.api.model.block.Blocks.context;
import static com.slack.api.model.block.Blocks.divider;
import static com.slack.api.model.block.Blocks.header;
import static com.slack.api.model.block.Blocks.section;
import static com.slack.api.model.block.composition.BlockCompositions.markdownText;
import static com.slack.api.model.block.composition.BlockCompositions.plainText;

import com.slack.api.model.Attachment;
import com.slack.api.model.block.LayoutBlock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import kr.hvy.blog.modules.advisor.application.service.EvidenceRatio;
import kr.hvy.blog.modules.advisor.domain.code.AdviceKind;
import kr.hvy.blog.modules.advisor.domain.code.DirectionCall;
import kr.hvy.blog.modules.advisor.domain.code.InvalidationType;
import kr.hvy.blog.modules.advisor.domain.code.MarketTrendCode;
import kr.hvy.blog.modules.advisor.domain.code.VolRegimeCode;
import kr.hvy.blog.modules.advisor.domain.model.AdviceHeader;
import kr.hvy.blog.modules.advisor.domain.model.CandidateRow;
import kr.hvy.blog.modules.advisor.domain.model.MarketRegime;
import kr.hvy.blog.modules.advisor.domain.model.MarketTrend;
import kr.hvy.blog.modules.advisor.domain.model.PickRow;
import kr.hvy.blog.modules.advisor.domain.model.SectorCall;
import kr.hvy.blog.modules.advisor.domain.model.TrendOutlook;
import kr.hvy.blog.modules.common.notify.domain.code.SlackChannel;
import kr.hvy.common.infrastructure.notification.slack.message.SlackColor;
import kr.hvy.common.infrastructure.notification.slack.message.SlackMessage;
import lombok.Builder;
import org.apache.commons.lang3.StringUtils;

/**
 * 일일 판단 Block Kit 메시지 (#hvy-advisor, 멘션 없음).
 * <pre>
 * 헤더 → 추세(규칙) → 합성 국면·정책(M6) → 테마 강약(M6) → 국면(5일) → 추세 전망(LLM) → 데이터 기준·적용 구간·근거 비율 → 주도 섹터 → 종목 헤딩 + 종목 표(table 블록:
 * 순위 종목명 코드 테마 확신 점수) → 픽마다 근거·리스크 인용 블록(전문) → 최근 채점 → 총평 → run 메타 → 면책
 * </pre>
 * 종목 표는 Block Kit table 블록({@link SlackTableBlock}, 2026-09-27)이다 — 고정폭 코드 블록은 모바일에서 40칸 남짓에 접혀 열이 깨졌다. 매수 전용(advice-v9)이라
 * 방향 열이 없고, 0픽(관망)이면 표 대신 "{@value #ABSTAIN_TEXT}" 와 summary 첫 줄을 싣는다. 근거·리스크는 **픽마다 section 1개** 에 전문을 싣는다(advice-v5).
 * 픽당 최대 ≈830자(가드 400+300+헤더), 블록 수는 고정 17 + 픽 수(≤ pick-max 10) 로 메시지 상한 50 안이다. 하단 면책 문구는 고정이다.
 */
@Builder
public class DailyAdviceMessage implements SlackMessage {

  static final String ADHOC_NOTE = "💬 채팅 요청으로 만든 수시 판단입니다 — 19:30 일일 판단과 같은 입력·규칙이지만 성과 집계(KPI·채점·학습)에서 제외됩니다.";
  static final String H20_NOTE = "🗓 주간 20거래일 판단입니다 — 뉴스·오답노트 없이 추세·섹터·테마·국면으로 고른 20거래일 보유 관점이며, 일일 판단과 따로 20거래일 창으로 채점됩니다.";
  public static final String DISCLAIMER = "⚠️ 투자 자문이 아닙니다. 개인 실험(정량 스크리닝 + LLM 판단) 결과이며 어떤 손실도 책임지지 않습니다.";
  /** 0픽(관망) 판단의 표 대체 문구 — 아침 재판정·fallback 도 같은 문구를 쓴다 */
  public static final String ABSTAIN_TEXT = "추천 종목 없음 — 관망";
  static final DateTimeFormatter MMDD = DateTimeFormatter.ofPattern("MM-dd");
  /** 미국 데이터가 이 영업일 수 이상 뒤처지면 경고 표시 */
  static final int GLOBAL_STALE_DAYS = 2;

  private final AdviceHeader header;
  private final List<PickRow> picks;
  private final Map<String, CandidateRow> candidates;
  /** 후보 유니버스 시장 라벨(예: "KOSPI", advisor.markets). 종목 헤딩에 붙는다. null 이면 생략 */
  private final String marketLabel;
  /** 픽 유니버스 라벨(예: "KOSPI200", advisor.pick-universe, advice-v7). 종목 헤딩에 "유니버스: …" 로 붙는다. null 이면 생략 */
  private final String universeLabel;
  /** 전일 채점 요약 줄들 (없으면 빈 목록) */
  private final List<String> scoreboardLines;
  private final long runId;
  private final int promptTokens;
  private final int completionTokens;
  private final String costText;
  private final boolean degraded;
  /** 근거 비율(2026-12-21, 기록 전용). null 이거나 ratio 가 null 이면 줄을 생략한다 */
  private final EvidenceRatio evidence;

  @Override
  public String getChannel() {
    return SlackChannel.ADVISOR.getChannel();
  }

  @Override
  public boolean isNotify() {
    return false;
  }

  @Override
  public String getFallbackText() {
    String body = picks.isEmpty() ? ABSTAIN_TEXT + abstainReason().map(r -> " (" + r + ")").orElse("") : "매수 " + picks.size() + "개";
    return String.format("%s %s: %s, %s", header.baseDate(), kindLabel(), header.regimeCode(), body);
  }

  /**
   * 관망 사유 한 줄: summary 의 첫 문장(프롬프트 v9 규칙 8 이 관망이면 이유를 첫 문장에 쓰게 한다). 없으면 empty.
   */
  Optional<String> abstainReason() {
    return firstLine(header.summary());
  }

  /** 문단의 첫 줄·첫 문장(마침표·줄바꿈 기준, 공백 정리). 비면 empty */
  static Optional<String> firstLine(String text) {
    if (text == null || text.isBlank()) {
      return Optional.empty();
    }
    String line = text.strip().split("\\R", 2)[0];
    int dot = line.indexOf(". ");
    return Optional.of(dot > 0 ? line.substring(0, dot + 1) : line);
  }

  /**
   * 종목 헤딩 꼬리: " · KOSPI · 유니버스: KOSPI200". 없는 라벨은 뺀다.
   */
  String headingLabel() {
    StringBuilder sb = new StringBuilder();
    if (marketLabel != null && !marketLabel.isBlank()) {
      sb.append(" · ").append(marketLabel.strip());
    }
    if (universeLabel != null && !universeLabel.isBlank()) {
      sb.append(" · 유니버스: ").append(universeLabel.strip());
    }
    return sb.toString();
  }

  /**
   * 헤더 제목. 수시 판단·20일 판단은 "시장 판단" 대신 자기 문구 — 채팅 스레드 히스토리가 "📈 YYYY-MM-DD 시장 판단" 루트를 19:30 판단으로 인식하므로
   * 같은 문구를 쓰면 그 스레드의 질문이 그날 DAILY 로 연결된다.
   */
  String title() {
    return String.format("📈 %s %s (%d거래일)", header.baseDate(), kindLabel(), header.horizonDays());
  }

  /** 종류 문구: ADHOC "수시 판단", H20 "20일 관점 추천"(M7), 그 밖 "시장 판단" */
  String kindLabel() {
    if (header.adviceKind() == AdviceKind.ADHOC) {
      return "수시 판단";
    }
    return header.adviceKind() == AdviceKind.H20 ? "20일 관점 추천" : "시장 판단";
  }

  @Override
  public List<LayoutBlock> toBlocks() {
    List<LayoutBlock> blocks = new ArrayList<>();
    blocks.add(header(h -> h.text(plainText(title()))));
    if (header.adviceKind() == AdviceKind.ADHOC) {
      blocks.add(context(List.of(markdownText(ADHOC_NOTE))));
    } else if (header.adviceKind() == AdviceKind.H20) {
      blocks.add(context(List.of(markdownText(H20_NOTE))));
    }
    String trend = trendText();
    if (trend != null) {
      blocks.add(section(s -> s.text(markdownText(trend))));
    }
    String policy = policyText();
    if (policy != null) {
      blocks.add(section(s -> s.text(markdownText(policy))));
    }
    String themes = themeText();
    if (themes != null) {
      blocks.add(section(s -> s.text(markdownText(themes))));
    }
    blocks.add(section(s -> s.text(markdownText(regimeText()))));
    String outlook = outlookText();
    if (outlook != null) {
      blocks.add(section(s -> s.text(markdownText(outlook))));
    }
    blocks.add(section(s -> s.text(markdownText(dataText()))));
    blocks.add(divider());
    blocks.add(section(s -> s.text(markdownText("*주도 섹터*  " + sectorText()))));
    blocks.add(divider());
    String label = headingLabel();
    if (picks.isEmpty()) {
      String reason = abstainReason().map(r -> "\n" + r).orElse("");
      blocks.add(section(s -> s.text(markdownText(String.format("*종목 (0)%s*%n*%s*%s", label, ABSTAIN_TEXT, reason)))));
    } else {
      blocks.add(section(s -> s.text(markdownText(String.format("*매수 종목 (%d)%s*", picks.size(), label)))));
      blocks.add(pickTable());
    }
    for (PickRow p : picks) {
      String note = pickNote(p);
      blocks.add(section(s -> s.text(markdownText(note))));
    }
    if (scoreboardLines != null && !scoreboardLines.isEmpty()) {
      blocks.add(divider());
      blocks.add(section(s -> s.text(markdownText("*최근 채점*  " + String.join("\n", scoreboardLines)))));
    }
    if (header.summary() != null && !header.summary().isBlank()) {
      blocks.add(section(s -> s.text(markdownText("_" + header.summary() + "_"))));
    }
    blocks.add(context(List.of(markdownText(String.format("run=%d · model=%s · prompt=%s · in %,d / out %,d tok%s%s",
        runId, header.model(), header.promptVersion(), promptTokens, completionTokens,
        costText == null ? "" : " · " + costText, degraded ? " · ⚠️ 수집 결손일(학습 제외)" : "")))));
    blocks.add(context(List.of(markdownText(DISCLAIMER))));
    return blocks;
  }

  @Override
  public List<Attachment> toAttachments() {
    return Collections.singletonList(Attachment.builder().color(SlackColor.NOTICE).fallback(getFallbackText()).build());
  }

  /**
   * 규칙 추세 한 줄: "*추세*  KOSPI 강세 32일째 (+4) · KOSDAQ 보합 7일째 (+1)". 상세가 없으면 라벨만, 둘 다 없으면 null(줄 생략).
   */
  String trendText() {
    List<String> parts = new ArrayList<>();
    for (String code : List.of("0001", "1001")) {
      MarketTrend t = header.trends() == null ? null : header.trends().stream().filter(x -> code.equals(x.indexCode())).findFirst().orElse(null);
      MarketTrendCode label = t != null ? t.code() : header.trendOf(code);
      if (label == null) {
        continue;
      }
      if (t != null) {
        parts.add(String.format("%s %s %d일째 (%+d)", indexName(code), label.getDesc(), t.days(), t.score()));
      } else {
        parts.add(indexName(code) + " " + label.getDesc());
      }
    }
    return parts.isEmpty() ? null : "*추세*  " + String.join(" · ", parts);
  }

  /**
   * 합성 국면·정책 한 줄(M6): "*국면(규칙)*  BEAR · 변동성 HIGH(87%) · 정책: 매수≤8, 확신≤0.65". 국면이 없으면(M6 이전·계산 실패) null.
   * 확신 상한이 없으면 확신 항목을 뺀다.
   */
  String policyText() {
    MarketRegime r = header.regime();
    if (r == null) {
      return null;
    }
    StringBuilder sb = new StringBuilder("*국면(규칙)*  ");
    sb.append(r.trend() == null ? "-" : r.trend().getCode());
    sb.append(" · 변동성 ").append(r.vol() == null ? VolRegimeCode.UNKNOWN.getCode() : r.vol().getCode());
    if (r.volPct() != null) {
      sb.append(String.format("(%.0f%%)", r.volPct() * 100));
    }
    MarketRegime.Policy p = r.policy();
    if (p != null) {
      sb.append(" · 정책: 매수≤").append(p.longMax());
      if (p.convictionCap() != null) {
        sb.append(String.format(", 확신≤%.2f", p.convictionCap()));
      }
    }
    return sb.toString();
  }

  /** 테마 요약에 싣는 상위·하위 개수 */
  static final int THEME_BRIEF = 2;

  /**
   * 테마 강약 한 줄(M6): "*테마*  강: 4 에너지·화학[SK이노베이션] +4.1%p · 7 생활소비재[에이피알] +3.6%p / 약: 2 중공업[두산에너빌리티] −8.8%p".
   * 1개월 초과(basis EQ 면 rsEq20, 그 전 저장분은 rs20 — 순서는 같다) 기준 상위·하위 각 2개,
   * 테마가 4개 미만이면 겹치지 않게 나눈다. 테마가 없으면 null.
   */
  String themeText() {
    MarketRegime r = header.regime();
    if (r == null || r.themes() == null || r.themes().isEmpty()) {
      return null;
    }
    List<MarketRegime.Theme> themes = r.themes();
    int top = Math.min(THEME_BRIEF, (themes.size() + 1) / 2);
    int bottom = Math.min(THEME_BRIEF, themes.size() - top);
    String strong = themes.subList(0, top).stream().map(DailyAdviceMessage::themeBrief).collect(Collectors.joining(" · "));
    List<MarketRegime.Theme> weakest = new ArrayList<>(themes.subList(themes.size() - bottom, themes.size()));
    Collections.reverse(weakest);
    String weak = weakest.stream().map(DailyAdviceMessage::themeBrief).collect(Collectors.joining(" · "));
    return "*테마*  강: " + strong + (weak.isEmpty() ? "" : " / 약: " + weak);
  }

  /**
   * 테마 1개: 코드 이름[대표 종목] 1개월 초과(%p). strength 가 동일가중 기준(basis EQ)이면 rsEq20, 아니면(과거 저장분) KOSPI 대비 rs20 을 보인다 —
   * 라벨과 숫자가 같은 기준이어야 "rs 가 양수인데 약세" 같은 모순이 안 보인다.
   */
  static String themeBrief(MarketRegime.Theme t) {
    String name = StringUtils.isBlank(t.name()) ? "" : " " + t.name();
    String leader = t.leaders() == null || t.leaders().isEmpty() ? "" : "[" + t.leaders().getFirst() + "]";
    Double value = t.basis() != null && t.rsEq20() != null ? t.rsEq20() : t.rs20();
    String rs20 = value == null ? "-" : String.format("%+.1f%%p", value * 100);
    return t.code() + name + leader + " " + rs20;
  }

  String regimeText() {
    return String.format("*국면* %s · KOSPI %s / KOSDAQ %s · 확신 %.2f%n%s",
        header.regimeCode() == null ? "-" : header.regimeCode().getDesc(), arrow(header.kospiDir()), arrow(header.kosdaqDir()),
        header.pUp() == null ? 0.0 : header.pUp(), header.regimeRationale() == null ? "" : header.regimeRationale());
  }

  /**
   * LLM 추세 전망: "*추세 전망*  KOSPI 20거래일 넘게 유지 · 확신 0.70 · 무효화 20일선(2,612) 하향 이탈". 전망이 없으면 null.
   */
  String outlookText() {
    if (header.outlooks() == null || header.outlooks().isEmpty()) {
      return null;
    }
    List<String> lines = new ArrayList<>();
    for (TrendOutlook o : header.outlooks()) {
      MarketTrend t = header.trends() == null ? null : header.trends().stream().filter(x -> o.indexCode().equals(x.indexCode())).findFirst().orElse(null);
      lines.add(String.format("%s %s · 확신 %.2f · %s", indexName(o.indexCode()), o.persist() == null ? "-" : o.persist().getDesc(), o.confidence(),
          invalidationText(o.invalidation(), t)));
    }
    return "*추세 전망*  " + String.join("\n", lines);
  }

  /**
   * 데이터 기준일과 적용 구간 두 줄. 미국 데이터가 2영업일 이상 뒤처지면 ⚠️.
   */
  String dataText() {
    Map<String, Object> asOf = header.dataAsOf() == null ? Map.of() : header.dataAsOf();
    StringBuilder sb = new StringBuilder("*데이터 기준*  ");
    sb.append("국내 ").append(mmdd(asOf.get("domestic"), header.baseDate())).append(" 종가");
    if (asOf.get("flow") != null) {
      sb.append(" · 수급 ").append(mmdd(asOf.get("flow"), null)).append(Boolean.TRUE.equals(asOf.get("flowProvisional")) ? "(잠정)" : "");
    }
    if (asOf.get("global") != null) {
      sb.append(" · 미국 ").append(mmdd(asOf.get("global"), null)).append(" 종가");
      Object age = asOf.get("globalAgeTradingDays");
      if (age instanceof Number n && n.intValue() >= GLOBAL_STALE_DAYS) {
        sb.append(String.format(" ⚠️ %d영업일 지연", n.intValue()));
      }
    }
    if (header.entryDate() != null && header.exitDate() != null) {
      sb.append(String.format("%n*적용 구간*  %s 시가 진입 → %s 종가 청산 · %d거래일 (예정)", dateWithDow(header.entryDate()), dateWithDow(header.exitDate()),
          header.horizonDays()));
    }
    String evidenceLine = evidenceText();
    if (evidenceLine != null) {
      sb.append(System.lineSeparator()).append(evidenceLine);
    }
    return sb.toString();
  }

  /**
   * 근거 비율 한 줄(2026-12-21, 기록 전용): "*근거 비율*  0.20 · 검증 시그널 11개 중 5개 배수 0". 정량 점수 중 IC 로 검증된 근거가 얼마나 남았는지 보이며
   * 픽은 바꾸지 않는다. 값이 없으면(검증 시그널 0·미전달) null — 블록을 늘리지 않게 데이터 기준 section 에 붙는다.
   */
  String evidenceText() {
    if (evidence == null || evidence.ratio() == null) {
      return null;
    }
    return String.format("*근거 비율*  %.2f · 검증 시그널 %d개 중 %d개 배수 0", evidence.ratio(), evidence.validated(), evidence.zeroed());
  }

  String sectorText() {
    if (header.leadingSectors() == null || header.leadingSectors().isEmpty()) {
      return "-";
    }
    return header.leadingSectors().stream().map(s -> s.name() == null ? s.code() : s.name() + "(" + s.code() + ")")
        .collect(Collectors.joining(" · "));
  }

  /** 종목 표 열: 순위 · 종목명 · 코드 · 테마 · 확신 · 점수(숫자 열은 오른쪽 정렬, 종목명은 줄바꿈 허용) */
  static final List<SlackTableBlock.Column> PICK_COLUMNS = List.of(
      SlackTableBlock.Column.right("순위"), SlackTableBlock.Column.wrapped("종목명"), SlackTableBlock.Column.left("코드"),
      SlackTableBlock.Column.left("테마"), SlackTableBlock.Column.right("확신"), SlackTableBlock.Column.right("점수"));

  /**
   * 종목 표(table 블록): 순위·종목명·코드·테마·확신·점수. 근거는 표 밖 {@link #pickNote(PickRow)}. 방향 열은 없다(매수 전용).
   */
  SlackTableBlock pickTable() {
    List<List<String>> rows = new ArrayList<>();
    for (PickRow p : picks) {
      CandidateRow c = candidates.get(p.ticker());
      String name = c == null || c.stockName() == null ? p.ticker() : c.stockName();
      String score = c == null ? "-" : String.format("%.2f", c.quantScore());
      rows.add(List.of(String.valueOf(p.pickRank()), name, p.ticker(), themeLabel(c), String.format("%.2f", p.conviction()), score));
    }
    return SlackTableBlock.of(PICK_COLUMNS, rows);
  }

  /**
   * 테마 열: 후보 특징의 theme 코드(KOSPI200 섹터 대분류, M6). 대분류 코드는 이름표가 없어(1자리 KIS 마스터 코드) 그날 테마 표의 대표 종목을 붙인다
   * — 헤더 테마 줄과 같은 "5[삼성전자]" 표기. 대표 종목이 없으면 코드만, 테마가 없으면(편입 이력 없음) "-".
   */
  String themeLabel(CandidateRow c) {
    Object code = c == null || c.features() == null ? null : c.features().get("theme");
    if (!(code instanceof String theme) || theme.isBlank()) {
      return "-";
    }
    MarketRegime r = header.regime();
    if (r != null && r.themes() != null) {
      for (MarketRegime.Theme t : r.themes()) {
        if (theme.equals(t.code()) && t.leaders() != null && !t.leaders().isEmpty()) {
          return theme + "[" + t.leaders().getFirst() + "]";
        }
      }
    }
    return theme;
  }

  /**
   * 픽 1개의 근거·리스크 인용 블록(전문, advice-v5). 첫 줄 "> *1 삼성전자(005930)* 근거", 리스크가 있으면 둘째 줄 "> ⚠ 리스크".
   * 리스크를 근거 뒤에 이어 붙이지 않는 이유: 근거가 300자면 리스크가 문단 끝에 묻힌다. 본문 안 줄바꿈은 인용이 끊기지 않게 "> " 를 이어 붙인다.
   */
  String pickNote(PickRow p) {
    CandidateRow c = candidates.get(p.ticker());
    String name = c == null || c.stockName() == null ? p.ticker() : c.stockName();
    StringBuilder sb = new StringBuilder();
    sb.append("> *").append(p.pickRank()).append(' ').append(name).append('(').append(p.ticker()).append(")* ").append(quoted(p.thesis()));
    if (p.riskNote() != null && !p.riskNote().isBlank()) {
      sb.append("\n> ⚠ ").append(quoted(p.riskNote()));
    }
    return sb.toString();
  }

  /** 인용 블록 본문: 앞뒤 공백 제거, 내부 줄바꿈은 "> " 로 이어 인용이 끊기지 않게 */
  static String quoted(String text) {
    return text == null ? "" : text.strip().replaceAll("\\R", "\n> ");
  }

  static String invalidationText(InvalidationType type, MarketTrend trend) {
    if (type == null || type == InvalidationType.NONE) {
      return "무효화 없음";
    }
    Double level = switch (type) {
      case BELOW_MA20, ABOVE_MA20 -> trend == null ? null : trend.ma20();
      case BELOW_MA60, ABOVE_MA60 -> trend == null ? null : trend.ma60();
      default -> null;
    };
    String line = type.getDesc(); // 예: 20일선 하향 이탈
    if (level == null) {
      return "무효화 " + line;
    }
    int idx = line.indexOf(' ');
    return "무효화 " + (idx > 0 ? line.substring(0, idx) + String.format("(%,.0f)", level) + line.substring(idx) : line);
  }

  static String indexName(String code) {
    return switch (code) {
      case "0001" -> "KOSPI";
      case "1001" -> "KOSDAQ";
      case "2001" -> "KOSPI200";
      default -> code;
    };
  }

  static String arrow(DirectionCall call) {
    if (call == null) {
      return "-";
    }
    return switch (call) {
      case UP -> "▲";
      case DOWN -> "▼";
      case NEUTRAL -> "■";
    };
  }

  /** ISO 날짜 문자열(또는 폴백 날짜)을 MM-dd 로 */
  static String mmdd(Object iso, LocalDate fallback) {
    LocalDate d = iso == null ? fallback : LocalDate.parse(String.valueOf(iso));
    return d == null ? "-" : d.format(MMDD);
  }

  static String dateWithDow(LocalDate date) {
    return date.format(MMDD) + "(" + dow(date.getDayOfWeek()) + ")";
  }

  static String dow(DayOfWeek day) {
    return switch (day) {
      case MONDAY -> "월";
      case TUESDAY -> "화";
      case WEDNESDAY -> "수";
      case THURSDAY -> "목";
      case FRIDAY -> "금";
      case SATURDAY -> "토";
      case SUNDAY -> "일";
    };
  }

  /** 섹터 콜 목록을 헤더 형태로 (테스트·미리보기용) */
  static String sectorNames(List<SectorCall> sectors) {
    return sectors.stream().map(SectorCall::name).collect(Collectors.joining(", "));
  }
}
