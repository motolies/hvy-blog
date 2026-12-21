package kr.hvy.blog.modules.stock.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileDownloader;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileLayout;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileParser;
import kr.hvy.blog.modules.stock.client.masterfile.MasterRecord;
import kr.hvy.blog.modules.stock.client.masterfile.ThemeCodeRecord;
import kr.hvy.blog.modules.stock.domain.code.MarketType;
import kr.hvy.blog.modules.stock.domain.entity.StockMaster;
import kr.hvy.blog.modules.stock.domain.model.SectorMapRow;
import kr.hvy.blog.modules.stock.repository.StockMasterRepository;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketIndexMasterWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.StockMasterHistoryWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.StockSectorMapWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 테마 매핑 편입: 테마 파일 실패는 마스터 갱신을 막지 않고 THEME 동기화만 건너뛰며, 마스터에 있는 종목만 THEME 행이 된다.
 */
class StockMasterServiceTest {

  private static final LocalDate TODAY = LocalDate.of(2026, 9, 8);

  private final MasterFileDownloader downloader = mock(MasterFileDownloader.class);
  private final MasterFileParser parser = mock(MasterFileParser.class);
  private final StockMasterRepository repository = mock(StockMasterRepository.class);
  private final StockMasterHistoryWriter historyWriter = mock(StockMasterHistoryWriter.class);
  private final StockSectorMapWriter sectorMapWriter = mock(StockSectorMapWriter.class);
  private final MarketIndexMasterWriter indexMasterWriter = mock(MarketIndexMasterWriter.class);
  private final StockMasterService service = new StockMasterService(downloader, parser, repository, historyWriter,
      sectorMapWriter, indexMasterWriter, mock(CollectCheckpointService.class), mock(PlatformTransactionManager.class), 0.05);

  @Test
  @DisplayName("테마 파일 다운로드·파싱이 실패하면 빈 결과(건너뜀)를 돌려주고 예외를 전파하지 않는다")
  void themeDownloadFailureIsIsolated() {
    when(downloader.download(StockMasterService.THEME_FILE)).thenThrow(new IllegalStateException("404"));

    assertThat(service.downloadThemes()).isEmpty();
  }

  @Test
  @DisplayName("THEME 행은 마스터에 있는 종목만, 테마 N:M 으로 만들고 형식 밖 코드는 skipped 로 센다")
  @SuppressWarnings("unchecked")
  void applySyncsThemeRowsForKnownTickersOnly() {
    when(repository.findAll()).thenReturn(List.of(master("005930"), master("000660")));
    when(historyWriter.currentHashes()).thenReturn(Map.of());
    List<ThemeCodeRecord> themes = List.of(
        new ThemeCodeRecord("001", "반도체", "005930"),
        new ThemeCodeRecord("002", "AI", "A005930"),
        new ThemeCodeRecord("001", "반도체", "000660"),
        new ThemeCodeRecord("001", "반도체", "999999"),        // 마스터에 없음
        new ThemeCodeRecord("003", "이상", "KR7005930003"));   // 형식 밖
    when(sectorMapWriter.sync(anyList(), eq(TODAY), eq(SectorMapRow.SOURCE_THEME))).thenReturn(3);

    StockMasterService.MasterRefreshResult result = service.apply(List.of(record("005930"), record("000660")), List.of(), themes, TODAY);

    ArgumentCaptor<List<SectorMapRow>> rows = ArgumentCaptor.forClass(List.class);
    verify(sectorMapWriter).sync(rows.capture(), eq(TODAY), eq(SectorMapRow.SOURCE_THEME));
    assertThat(rows.getValue()).extracting(SectorMapRow::ticker, SectorMapRow::sectorCode, SectorMapRow::sectorName)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple("005930", "001", "반도체"),
            org.assertj.core.groups.Tuple.tuple("005930", "002", "AI"),
            org.assertj.core.groups.Tuple.tuple("000660", "001", "반도체"));
    assertThat(result.themeChanged()).isEqualTo(3);
    assertThat(result.themeCodes()).isEqualTo(2);
    assertThat(result.themeSkipped()).isEqualTo(2);
  }

  @Test
  @DisplayName("테마 목록이 없으면(실패) THEME 동기화를 호출하지 않는다 — 빈 목록으로 동기화하면 전 테마가 닫히기 때문")
  void applySkipsThemeSyncWhenAbsent() {
    when(repository.findAll()).thenReturn(List.of(master("005930")));
    when(historyWriter.currentHashes()).thenReturn(Map.of());

    StockMasterService.MasterRefreshResult result = service.apply(List.of(record("005930")), List.of(), null, TODAY);

    verify(sectorMapWriter, never()).sync(anyList(), any(), eq(SectorMapRow.SOURCE_THEME));
    verify(sectorMapWriter).sync(anyList(), eq(TODAY), eq(SectorMapRow.SOURCE_KRX));
    assertThat(result.themeChanged()).isZero();
    assertThat(result.themeSkipped()).isZero();
  }

  @Test
  @DisplayName("KRX 섹터 매핑: 중분류 \"0000\"(미분류, 2026-10-16 이전 저장 행)·null·비활성은 매핑 행을 만들지 않고 실제 코드만 만든다(이름 없으면 코드)")
  void zeroSectorCodeMakesNoKrxRow() {
    List<SectorMapRow> rows = StockMasterService.desiredSectorRows(List.of(
        StockMaster.builder().ticker("011200").stockName("HMM").marketType(MarketType.KOSPI).securityGroup("ST").sectorMidCode("0000").active(true).build(),
        StockMaster.builder().ticker("005930").stockName("삼성전자").marketType(MarketType.KOSPI).securityGroup("ST").sectorMidCode("0013").active(true).build(),
        StockMaster.builder().ticker("000660").stockName("SK하이닉스").marketType(MarketType.KOSPI).securityGroup("ST").sectorMidCode("0013").active(false).build(),
        StockMaster.builder().ticker("000020").stockName("동화약품").marketType(MarketType.KOSPI).securityGroup("ST").active(true).build()),
        TODAY, Map.of("0013", "전기·전자"));
    assertThat(rows).extracting(SectorMapRow::ticker).containsExactly("005930");
    assertThat(rows.getFirst().sectorName()).isEqualTo("전기·전자");
  }

  @Test
  @DisplayName("KRX 섹터 매핑: 비제조업은 중분류가 없어 대분류(0019 운송·창고·0021 금융·KOSDAQ 1013)를 쓰고, 제조·시장 집계(0027·1009)와 \"0000\" 대분류는 매핑하지 않는다")
  void nonManufacturingFallsBackToLargeCode() {
    List<SectorMapRow> rows = StockMasterService.desiredSectorRows(List.of(
        withSector("011200", "0019", null),
        withSector("105560", "0021", null),
        withSector("900001", "0027", null),
        withSector("900002", "1009", null),
        withSector("900003", "1013", null),
        withSector("900004", "0000", null),
        withSector("900005", null, null),
        withSector("900006", "0026", null)),
        TODAY, Map.of("0019", "운송·창고", "0021", "금융", "1013", "운송·창고"));
    assertThat(rows).extracting(SectorMapRow::ticker, SectorMapRow::sectorCode, SectorMapRow::sectorName)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("011200", "0019", "운송·창고"),
            org.assertj.core.groups.Tuple.tuple("105560", "0021", "금융"),
            org.assertj.core.groups.Tuple.tuple("900003", "1013", "운송·창고"),
            org.assertj.core.groups.Tuple.tuple("900006", "0026", "0026"));
  }

  @Test
  @DisplayName("유효 업종 코드는 중분류가 있으면 대분류보다 우선한다(제조업 0027 + 0013 → 0013)")
  void effectiveSectorPrefersMid() {
    assertThat(StockMasterService.effectiveSectorCode(withSector("005930", "0027", "0013"))).isEqualTo("0013");
    assertThat(StockMasterService.effectiveSectorCode(withSector("011200", "0019", "0000"))).isEqualTo("0019");
    assertThat(StockMasterService.effectiveSectorCode(withSector("900001", "0027", null))).isNull();
  }

  @Test
  @DisplayName("한쪽 시장 파일이 비면(KOSDAQ 0건) 합계가 충분해도 반영하지 않고 실패한다 — 2026-12 이전엔 합계 1,000건만 봐 KOSDAQ 전 종목이 상폐 처리될 수 있었다")
  void emptyMarketFileIsRejected() {
    List<MasterRecord> kospiOnly = records(MasterFileLayout.KOSPI, 0, 2_500, "ST");

    assertThatThrownBy(() -> StockMasterService.validateRecords(kospiOnly))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("KOSDAQ").hasMessageContaining("0건");
  }

  @Test
  @DisplayName("시장별 건수는 충분해도 주권(ST)이 하한보다 적으면(레이아웃 밀림 등) 실패하고, 정상 규모는 통과한다")
  void stockGroupMinimum() {
    List<MasterRecord> shifted = new ArrayList<>(records(MasterFileLayout.KOSPI, 0, 2_400, "EF"));
    shifted.addAll(records(MasterFileLayout.KOSDAQ, 100_000, 1_800, "??"));
    assertThatThrownBy(() -> StockMasterService.validateRecords(shifted))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("주권(ST)");

    List<MasterRecord> normal = new ArrayList<>(records(MasterFileLayout.KOSPI, 0, 950, "ST"));
    normal.addAll(records(MasterFileLayout.KOSPI, 1_000, 1_400, "EF"));
    normal.addAll(records(MasterFileLayout.KOSDAQ, 100_000, 1_770, "ST"));
    StockMasterService.validateRecords(normal);
  }

  @Test
  @DisplayName("직전 활성 대비 비활성화 예정이 5% 를 넘으면 아무것도 쓰지 않고 실패한다(비활성 종목은 분모에서 뺀다)")
  void deactivationRatioAboveLimitIsRejectedBeforeAnyWrite() {
    List<StockMaster> existing = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      existing.add(master(String.format("%06d", i)));
    }
    for (int i = 0; i < 50; i++) {
      existing.add(StockMaster.builder().ticker(String.format("9%05d", i)).stockName("폐지").marketType(MarketType.KOSPI)
          .securityGroup("ST").active(false).build());
    }
    when(repository.findAll()).thenReturn(existing);
    List<MasterRecord> incoming = records(MasterFileLayout.KOSPI, 0, 94, "ST");   // 6 / 100 = 6% 사라짐

    assertThatThrownBy(() -> service.apply(incoming, List.of(), null, TODAY))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("6 / 100").hasMessageContaining("max-deactivation-ratio");
    verify(indexMasterWriter, never()).replaceAll(anyList());
    verify(repository, never()).saveAll(anyList());
    verify(sectorMapWriter, never()).sync(anyList(), any(), any());
    assertThat(existing).allMatch(m -> m.getTicker().startsWith("9") || m.isActive());
  }

  @Test
  @DisplayName("비활성화가 상한 이내(5/100)면 정상 반영하고 사라진 종목만 비활성화한다")
  void deactivationRatioWithinLimitApplies() {
    List<StockMaster> existing = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      existing.add(master(String.format("%06d", i)));
    }
    when(repository.findAll()).thenReturn(existing);
    when(historyWriter.currentHashes()).thenReturn(Map.of());

    StockMasterService.MasterRefreshResult result = service.apply(records(MasterFileLayout.KOSPI, 0, 95, "ST"), List.of(), null, TODAY);

    assertThat(result.delisted()).isEqualTo(5);
    assertThat(result.delistedTickers()).containsExactlyInAnyOrder("000095", "000096", "000097", "000098", "000099");
  }

  @Test
  @DisplayName("테마 레코드가 마스터 종목과 하나도 매칭되지 않으면 THEME 동기화를 건너뛰고 사유를 남긴다(빈 목록 동기화는 전 테마를 닫는다)")
  void themeWithNoMatchSkipsSync() {
    when(repository.findAll()).thenReturn(List.of(master("005930")));
    when(historyWriter.currentHashes()).thenReturn(Map.of());
    List<ThemeCodeRecord> themes = List.of(new ThemeCodeRecord("001", "반도체", "KR7005930003"),
        new ThemeCodeRecord("002", "AI", "999999"));

    StockMasterService.MasterRefreshResult result = service.apply(List.of(record("005930")), List.of(), themes, TODAY);

    verify(sectorMapWriter, never()).sync(anyList(), any(), eq(SectorMapRow.SOURCE_THEME));
    verify(sectorMapWriter).sync(anyList(), eq(TODAY), eq(SectorMapRow.SOURCE_KRX));
    assertThat(result.themeSkipReason()).contains("매칭된 행이 없어");
    assertThat(result.themeSkipped()).isEqualTo(2);
  }

  /** 그룹코드만 채운 레코드(꼬리 앞 2자리가 그룹코드라 나머지 필드는 null) */
  private static MasterRecord record(MasterFileLayout layout, String ticker, String group) {
    return new MasterRecord(layout, ticker, "KR7" + ticker + "000", ticker, group);
  }

  private static MasterRecord record(String ticker) {
    return record(MasterFileLayout.KOSPI, ticker, "ST");
  }

  /** start 부터 count 개의 연속 6자리 종목코드 레코드 */
  private static List<MasterRecord> records(MasterFileLayout layout, int start, int count, String group) {
    List<MasterRecord> list = new ArrayList<>();
    for (int i = start; i < start + count; i++) {
      list.add(record(layout, String.format("%06d", i), group));
    }
    return list;
  }

  private static StockMaster withSector(String ticker, String large, String mid) {
    return StockMaster.builder().ticker(ticker).stockName(ticker).marketType(MarketType.KOSPI).securityGroup("ST")
        .sectorLargeCode(large).sectorMidCode(mid).active(true).build();
  }

  private static StockMaster master(String ticker) {
    return StockMaster.builder().ticker(ticker).stockName(ticker).marketType(MarketType.KOSPI).securityGroup("ST").build();
  }
}
