package kr.hvy.blog.modules.advisor.application.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 프롬프트 리소스(정적 시스템 프롬프트) 로더. 파일을 고치면 버전 상수도 올린다 — run·advice 에 버전과 SHA-256 을 함께 남겨
 * "어떤 프롬프트가 만든 판단인가" 를 사후에 분리한다.
 * <p>
 * 시스템 프롬프트는 템플릿 렌더링을 거치지 않고 원문 그대로 보낸다(Spring AI 템플릿 렌더러가 {} 를 변수로 해석하는 함정 회피).
 */
@Component
public class PromptResources {

  /**
   * advice-v11 (2026-10-16, MCP 2차 점검): theme.strength 를 동일가중 벤치(KOSPI200 전 구성 종목 중앙값) 대비 rsEq20/rsEq60 기준으로 바꾸고 theme 열 끝에
   * rsEq20·rsEq60 을 넣었다 — KOSPI 종합이 반도체 대형주에 끌려 테마 11개 중 9개가 STRONG 이던 편향. 규칙 13 BEAR 의 "지수보다 약한" 을 rsIdx < 0 으로,
   * 규칙 14 인용 이름을 theme.&lt;code&gt;.rsEq20 으로, rsIdx 는 r20 과 순서가 같다(KOSPI 단일 유니버스)는 설명, weights 0 의 뜻(음의 IC — 하한 0), sectors 의
   * 비제조업 대분류 표기를 더했다. 출력 스키마는 v10 그대로.
   * advice-v10 (2026-10-16): market.flow(frgn/inst/indi 1·5)·sectors.frgn5 를 원 대신 **억원 정수**로 넣고 입력 설명을 "(억원, 정수)·인용 시 단위 표기" 로 바꿨다.
   * 10/14·15 투자자 수급이 원 단위로 바뀌면서 원 그대로 넣으면 10/13 판단의 "외국인 5일 순매도 -13048931" 처럼 단위 없는 큰 숫자가 근거에 섞인다.
   * 입력 키·규칙·출력 스키마는 v9 그대로. advice-v9 (2026-09-27, 매수 전용): 출력 스키마에서 픽 direction 을 없앴다 — picks 는 매수 추천만 0~pick-max 개, 확신 있는 근거가 없으면 빈 배열(관망)과 summary 이유.
   * AVOID·회피 규칙(규칙 2·13 의 AVOID 한도, BEAR 의 AVOID 근거)과 policy.avoidMax 입력을 뺐고 정책 표는 regime-policy-v2. v8 은 "picks 5~10개" 를 LONG+AVOID 합계로
   * 요구해 살 게 없는 날 AVOID 로 개수를 채웠다(2026-09-27 샘플: 회피 4 + 매수 1). 나머지 입력·규칙은 v8 그대로.
   * advice-v8 (2026-09-25, M6): 입력 regime(합성 국면 = 규칙 추세 × KOSPI σ20 백분위 변동성 국면, 사전 등록 정책 표 regime-policy-v1 의 오늘 한도 — 가드가 강제)·
   * theme(KOSPI200 섹터 대분류 강약, PIT 구성) 블록, 후보 theme 열, 규칙 13(국면별 행동 지침·정책 한도)·14(테마 해석). 나머지는 v7 그대로.
   * advice-v7 (2026-09-25): 종목 후보를 KOSPI200 구성종목(PIT, advisor.pick-universe)으로 한정 — 입력 pickUniverse 키, candidates 설명(백분위는 KOSPI 전체 기준),
   * 규칙은 v6 그대로. advice-v6 (2026-09-21): sectors 에 업종 지수 기간 모멘텀(rs5/rs20/rs60·mom·consistent·overheated, KOSPI 대비 초과)·후보에 secRs60/secCons, 주도 섹터는
   * consistent 우선(규칙 8)·secCons=0/overheated 픽 확신 0.70 상한(규칙 11, 가드 클램프)·양시장 문장은 cw5 한정. v5 (2026-09-13) 는 종목 후보를 KOSPI 로 한정
   * (advisor.markets)·thesis 300자/risk 150자 + 근거→해석→기대 흐름 구조(Slack 이 전문을 싣는다). v4 는 news 블록 입력 + citedNews 출력. v3 는 market.global
   * r20/r60 + market.link(β·상관) 입력. v2 는 dataAsOf·window·dataQuality·market.trend 입력, trendOutlook 출력. 옛 파일은 비교용으로 남긴다.
   */
  public static final String ADVICE_VERSION = "advice-v11";
  /**
   * advice-v12 (2026-12-22): 선정 순서(반대 근거 우선 → 동일 업종·테마 비교 → 상쇄 근거 부족 시 제외 → 관망), 확신도의 확률 정의, 픽 확신도 허용값을 0.45 부터로 확장.
   * LLM_V12 섀도 전용이다 — 발행본(LIVE)·ADHOC·재현성 측정은 advice-v11 을 쓴다.
   */
  public static final String ADVICE_V12_VERSION = "advice-v12";
  /** lesson-v2 (2026-09-13): condition 에 trend 키 */
  public static final String LESSON_VERSION = "lesson-v2";
  /**
   * chat-v2 (2026-09-25): 도구 선택 절 신설 — 생성 요청은 requestAdvice, 호라이즌은 horizonPicks, 저녁·아침 비교는 compareAdvice, latestAdvice 는 kind 로 종류 선택.
   * 규칙 1 을 "도구가 없으면 없다고 답" 에서 "맞는 도구를 먼저 부르고 no_data 면 없다고 답" 으로 바꿨다 — v1 문구 때문에 생성 요청에 "어드바이스 툴이 없다" 고 답하던 결함.
   * chat-v1 (2026-09-13): Slack #hvy-advisor 채팅 봇 시스템 프롬프트 — 도구 결과만 인용·기준일 명시·조건부 시나리오·면책은 코드가 부착
   */
  public static final String CHAT_VERSION = "chat-v2";
  /** note-v1 (2026-09-21): 12:00 장중 점검의 픽별 회고(오답노트) 시스템 프롬프트 — assist 모델, 티커 없는 일반화 가설 */
  public static final String NOTE_VERSION = "note-v1";
  /**
   * morning-v4: 선정 근거와 조치 사유의 길이 하한, 설정된 변동성 기준과 누락 심볼을 반영한다.
   * morning-v3 (2026-10-16, MCP 2차 점검): 평소 범위 판정을 |gapEst| &lt; sigmaGap(밤사이 갭 σ, 07:30 점검 임계와 같은 기준)으로 바꿨다 — v2 는 sigma1d(종가 σ ≈ 갭 σ 의 2배)
   * 기준이라 8거래일 동안 픽 변경이 0건(KEEP 1.0)이었다. "전부 KEEP 이 정답" 문구를 "픽별로 thesis·risk 를 확인, KEEP 은 기본값" 으로, usClosed 를
   * "저녁 기준일 날짜의 미국 세션 없음(휴장·결측)" 으로 명확히 했다. payload 키·출력 스키마는 v2 그대로.
   * morning-v2 (2026-09-27, 매수 전용): ADD 에서 direction 을 없앴다(추가는 전부 매수), 최종 픽 하한(3)·AVOID 상한을 지워 전부 DROP(관망)을 허용하고,
   * 저녁이 관망(0픽)이어도 재판정해 ADD 할 수 있다.
   * morning-v1 (2026-09-25, M4): 07:40 아침 재판정 — 저녁 입력 스냅샷·저녁 픽·밤사이(미국 r1·β 갭·환율·섹터 연동 심볼·07:30 점검) 를 보고 저녁 픽마다 KEEP/DROP,
   * 저녁 후보 안에서만 ADD. 판단 모델(judge)을 쓰고 advice-v7 과 버전을 따로 센다
   */
  public static final String MORNING_VERSION = "morning-v4";
  /**
   * advice-h20-v4 (2026-10-16, MCP 2차 점검): advice-v11 과 같은 변경 — theme strength 동일가중(rsEq20/rsEq60) 기준·열 추가, rsIdx·weights 0·업종 대분류 설명.
   * advice-h20-v3 (2026-10-16): advice-v10 과 같은 변경 — market.flow·sectors.frgn5 억원 정수, 입력 설명 갱신. 나머지는 h20-v2 그대로.
   * advice-h20-v2 (2026-09-27, 매수 전용): advice-v9 와 같은 변경 — picks 는 20거래일 매수 추천만 0~h20.pick-max 개, 관망 허용, AVOID 규칙 제거, regime-policy-v2.
   * advice-h20-v1 (2026-09-25, M7): 금요일 주간 20거래일 판단 — advice-v8 과 같은 입력 모양·출력 스키마·정책 표에서 news·scoreboard·recentOutcomes·lessons 를 뺐고
   * thesis/risk·regime 을 20거래일 창으로 쓴다. 판단 모델(judge)을 쓰고 advice-v8 과 버전을 따로 센다
   */
  public static final String H20_VERSION = "advice-h20-v4";
  /**
   * longterm-v2 (2026-10-16, MCP 2차 점검): theme 블록이 일일 판단과 같은 열(rsEq20·rsEq60 추가)·동일가중 strength 를 쓴다는 설명, 재무 결산기 = 결산월.
   * longterm-v1 (2026-09-25, M8): H60·H180 규칙 픽(사전 고정 가중치 장기 팩터 점수 상위 N)에 종목별 thesis/risk 서술만 붙인다 — 스키마 ticker enum 이 규칙 픽 N 개이고
   * 선택·순위는 LongTermNarrativeGuard 가 규칙 쪽으로 강제한다. 판단 모델(judge)
   */
  public static final String LONGTERM_VERSION = "longterm-v2";
  /**
   * advice-tools-v1 (2026-12-21): 도구 섀도(LLM_TOOLS) — advice-v11 과 같은 입력 JSON 에서 DB·KIS 일괄 조회 도구(marketStats·corporateEvents·investOpinions·
   * loanTransactions)로 후보 중 "뺄 종목" 만 근거와 함께 고른다(ToolVetoResponse). 근거 없는 제외 금지·빈 배열이 정상 답. 판단 모델(judge)이 도구 루프로 답한다
   */
  public static final String TOOLS_VERSION = "advice-tools-v1";
  static final String BASE = "prompts/advisor/";

  private final String adviceSystem;
  private final String adviceSha256;
  private final String adviceV12System;
  private final String adviceV12Sha256;
  private final String lessonSystem;
  private final String lessonSha256;
  private final String chatSystem;
  private final String chatSha256;
  private final String noteSystem;
  private final String noteSha256;
  private final String morningSystem;
  private final String morningSha256;
  private final String h20System;
  private final String h20Sha256;
  private final String longTermSystem;
  private final String longTermSha256;
  private final String toolsSystem;
  private final String toolsSha256;

  public PromptResources() {
    this.adviceSystem = load(BASE + "advice-system-v11.md");
    this.adviceSha256 = sha256(adviceSystem);
    this.adviceV12System = load(BASE + "advice-system-v12.md");
    this.adviceV12Sha256 = sha256(adviceV12System);
    this.lessonSystem = load(BASE + "lesson-system-v2.md");
    this.lessonSha256 = sha256(lessonSystem);
    this.chatSystem = load(BASE + "chat-system-v2.md");
    this.chatSha256 = sha256(chatSystem);
    this.noteSystem = load(BASE + "intraday-note-system-v1.md");
    this.noteSha256 = sha256(noteSystem);
    this.morningSystem = load(BASE + "advice-morning-v4.md");
    this.morningSha256 = sha256(morningSystem);
    this.h20System = load(BASE + "advice-h20-v4.md");
    this.h20Sha256 = sha256(h20System);
    this.longTermSystem = load(BASE + "advice-longterm-v2.md");
    this.longTermSha256 = sha256(longTermSystem);
    this.toolsSystem = load(BASE + "advice-tools-v1.md");
    this.toolsSha256 = sha256(toolsSystem);
  }

  public String adviceSystem() {
    return adviceSystem;
  }

  public String adviceSha256() {
    return adviceSha256;
  }

  /** v12 섀도(LLM_V12) 시스템 프롬프트 (advice-v12) */
  public String adviceV12System() {
    return adviceV12System;
  }

  public String adviceV12Sha256() {
    return adviceV12Sha256;
  }

  /** advice-v11 섀도(LLM_NOMEM·LLM_NONEWS·LLM_AA)의 호출 묶음 — 발행본과 같은 프롬프트·기존 확신도 격자 */
  public ShadowSpec v11Spec() {
    return new ShadowSpec(adviceSystem, ADVICE_VERSION, adviceSha256, AdviceSchemaFactory.CONVICTIONS);
  }

  /** advice-v12 섀도(LLM_V12)의 호출 묶음 — 픽 확신도만 0.45 부터의 확장 격자 */
  public ShadowSpec v12Spec() {
    return new ShadowSpec(adviceV12System, ADVICE_V12_VERSION, adviceV12Sha256, AdviceSchemaFactory.CONVICTIONS_V12);
  }

  public String lessonSystem() {
    return lessonSystem;
  }

  public String lessonSha256() {
    return lessonSha256;
  }

  public String chatSystem() {
    return chatSystem;
  }

  public String chatSha256() {
    return chatSha256;
  }

  public String noteSystem() {
    return noteSystem;
  }

  public String noteSha256() {
    return noteSha256;
  }

  public String morningSystem() {
    return morningSystem;
  }

  public String morningSha256() {
    return morningSha256;
  }

  public String h20System() {
    return h20System;
  }

  public String h20Sha256() {
    return h20Sha256;
  }

  public String longTermSystem() {
    return longTermSystem;
  }

  public String longTermSha256() {
    return longTermSha256;
  }

  /** 도구 섀도(LLM_TOOLS) 시스템 프롬프트 (advice-tools-v1) */
  public String toolsSystem() {
    return toolsSystem;
  }

  public String toolsSha256() {
    return toolsSha256;
  }

  static String load(String path) {
    try (InputStream in = new ClassPathResource(path).getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("프롬프트 리소스를 읽을 수 없습니다: " + path, e);
    }
  }

  static String sha256(String text) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
