package kr.hvy.blog.modules.stock.application.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import kr.hvy.blog.modules.stock.client.masterfile.IndexCodeRecord;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileDownloader;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileLayout;
import kr.hvy.blog.modules.stock.client.masterfile.MasterFileParser;
import kr.hvy.blog.modules.stock.client.masterfile.MasterRecord;
import kr.hvy.blog.modules.stock.client.masterfile.ThemeCodeRecord;
import kr.hvy.blog.modules.stock.domain.code.CollectJobType;
import kr.hvy.blog.modules.stock.domain.entity.StockMaster;
import kr.hvy.blog.modules.stock.domain.model.MarketClock;
import kr.hvy.blog.modules.stock.domain.model.MasterHistoryRow;
import kr.hvy.blog.modules.stock.domain.model.SectorMapRow;
import kr.hvy.blog.modules.stock.repository.StockMasterRepository;
import kr.hvy.blog.modules.stock.repository.jdbc.MarketIndexMasterWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.StockMasterHistoryWriter;
import kr.hvy.blog.modules.stock.repository.jdbc.StockSectorMapWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 종목 마스터 갱신(MASTER 잡): 마스터 파일 3종(kospi/kosdaq/idxcode) → tb_stock_master 덮어쓰기,
 * SCD2 이력, 섹터 매핑(KRX — 지수업종 중분류, 없으면 비집계 대분류), 테마 매핑(theme_code.mst → THEME, N:M), 신규상장 체크포인트 생성. 상폐 종목은 비활성 처리만 하고 삭제하지 않는다.
 * 테마 파일 실패·매칭 0건은 마스터 갱신을 막지 않고 THEME 동기화만 건너뛴다(빈 목록으로 동기화하면 전 테마가 닫히므로).
 * <p>
 * 다운로드(네트워크)는 트랜잭션 밖에서 하고 DB 반영만 한 트랜잭션으로 묶는다. 반영 전에 시장별 건수·주권(ST) 건수·비활성화 비율을 검사해
 * 한쪽 파일만 비거나 잘린 경우 그 시장 전 종목을 상폐 처리하지 않고 잡을 실패시킨다(2026-12 이전엔 두 시장 합계 1,000건만 봤다).
 */
@Slf4j
@Service
public class StockMasterService implements CollectJob {

  /**
   * 시장(레이아웃)별 최소 레코드 수. 평소 KOSPI 파일 ≈2,400·KOSDAQ ≈1,800 건(ETF·ETN 포함)이라 한 파일이 비거나 크게 잘리면 여기서 걸린다.
   */
  static final int MIN_RECORDS_PER_MARKET = 500;
  /**
   * 주권(security_group=ST) 최소 레코드 수(두 시장 합계). 평소 활성 ST ≈2,700(2026-11 비정지 2,615 + 정지 ≈107) —
   * 레이아웃이 밀려 그룹코드가 깨지면 건수는 맞아도 ST 가 급감한다.
   */
  static final int MIN_STOCK_RECORDS = 1_500;
  static final String INDEX_CODE_FILE = "idxcode";
  public static final String THEME_FILE = "theme_code";
  /**
   * 하위 업종을 묶는 상위 집계 지수 — 대분류가 이 코드면 업종이 아니라 섹터로 쓰지 않는다.
   * 시장 집계(KOSPI 0001 종합·0002~0004 대·중·소형, KOSDAQ 1001~1004)와 제조 집계(KOSPI 0027·KOSDAQ 1009).
   */
  static final Set<String> AGGREGATE_SECTOR_CODES = Set.of("0001", "0002", "0003", "0004", "0027",
      "1001", "1002", "1003", "1004", "1009");

  private final MasterFileDownloader downloader;
  private final MasterFileParser parser;
  private final StockMasterRepository repository;
  private final StockMasterHistoryWriter historyWriter;
  private final StockSectorMapWriter sectorMapWriter;
  private final MarketIndexMasterWriter indexMasterWriter;
  private final CollectCheckpointService checkpointService;
  private final TransactionTemplate transactionTemplate;
  /** 직전 활성 종목 대비 이번 비활성화 예정 비율 상한(kis.master-file.max-deactivation-ratio). 넘으면 파일 손상으로 보고 반영하지 않는다 */
  private final double maxDeactivationRatio;

  public StockMasterService(MasterFileDownloader downloader, MasterFileParser parser, StockMasterRepository repository,
      StockMasterHistoryWriter historyWriter, StockSectorMapWriter sectorMapWriter,
      MarketIndexMasterWriter indexMasterWriter, CollectCheckpointService checkpointService,
      PlatformTransactionManager transactionManager,
      @Value("${kis.master-file.max-deactivation-ratio:0.05}") double maxDeactivationRatio) {
    this.downloader = downloader;
    this.parser = parser;
    this.repository = repository;
    this.historyWriter = historyWriter;
    this.sectorMapWriter = sectorMapWriter;
    this.indexMasterWriter = indexMasterWriter;
    this.checkpointService = checkpointService;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.maxDeactivationRatio = maxDeactivationRatio;
  }

  /**
   * 갱신 결과 요약. themeSkipReason 은 THEME 동기화를 건너뛴 사유(동기화했으면 null).
   */
  public record MasterRefreshResult(int total, int inserted, int updated, int delisted, int historyChanged,
                                    int sectorChanged, int indexCodes, List<String> newTickers,
                                    List<String> delistedTickers, int themeChanged, int themeCodes, int themeSkipped,
                                    String themeSkipReason) {
  }

  @Override
  public CollectJobType jobType() {
    return CollectJobType.MASTER;
  }

  @Override
  public void execute(CollectExecution execution) {
    MasterRefreshResult result = refresh();
    execution.addRows(result.total());
    execution.targetDone();
    execution.putMetadata("inserted", result.inserted());
    execution.putMetadata("updated", result.updated());
    execution.putMetadata("delisted", result.delisted());
    execution.putMetadata("historyChanged", result.historyChanged());
    execution.putMetadata("sectorChanged", result.sectorChanged());
    execution.putMetadata("indexCodes", result.indexCodes());
    execution.putMetadata("newTickers", result.newTickers());
    execution.putMetadata("delistedTickers", result.delistedTickers());
    execution.putMetadata("themeChanged", result.themeChanged());
    execution.putMetadata("themeCodes", result.themeCodes());
    execution.putMetadata("themeSkipped", result.themeSkipped());
    if (result.themeSkipReason() != null) {
      execution.putMetadata("themeError", result.themeSkipReason());
    }
  }

  /**
   * 마스터 파일을 내려받아 DB 에 반영한다. 레코드 건수 검사({@link #validateRecords})를 통과해야 트랜잭션을 연다.
   */
  public MasterRefreshResult refresh() {
    List<IndexCodeRecord> indexCodes = parser.parseIndexCodes(downloader.download(INDEX_CODE_FILE));
    List<MasterRecord> records = new ArrayList<>();
    for (MasterFileLayout layout : MasterFileLayout.values()) {
      records.addAll(parser.parse(downloader.download(layout.getFileName()), layout));
    }
    validateRecords(records);
    List<ThemeCodeRecord> themes = downloadThemes().orElse(null);
    LocalDate today = MarketClock.today();
    MasterRefreshResult result = transactionTemplate.execute(status -> apply(records, indexCodes, themes, today));
    log.info("종목 마스터 갱신: {}", result);
    return result;
  }

  /**
   * 파싱된 마스터 레코드가 반영해도 될 만큼 온전한지 본다. 시장(레이아웃)마다 {@link #MIN_RECORDS_PER_MARKET} 건,
   * 주권(ST)은 두 시장 합계 {@link #MIN_STOCK_RECORDS} 건 이상이어야 한다. 위반하면 예외로 잡을 실패시킨다(아무것도 반영하지 않음).
   */
  static void validateRecords(List<MasterRecord> records) {
    Map<MasterFileLayout, Integer> perMarket = new EnumMap<>(MasterFileLayout.class);
    int stocks = 0;
    for (MasterRecord record : records) {
      perMarket.merge(record.layout(), 1, Integer::sum);
      if (record.isStock()) {
        stocks++;
      }
    }
    for (MasterFileLayout layout : MasterFileLayout.values()) {
      int count = perMarket.getOrDefault(layout, 0);
      if (count < MIN_RECORDS_PER_MARKET) {
        throw new IllegalStateException(layout.getCode() + " 마스터 레코드가 비정상적으로 적습니다(" + count + "건 < "
            + MIN_RECORDS_PER_MARKET + "). 파일 손상 가능성이 있어 반영하지 않습니다");
      }
    }
    if (stocks < MIN_STOCK_RECORDS) {
      throw new IllegalStateException("마스터의 주권(ST) 레코드가 비정상적으로 적습니다(" + stocks + "건 < " + MIN_STOCK_RECORDS
          + "). 레이아웃 변경·파일 손상 가능성이 있어 반영하지 않습니다");
    }
  }

  /**
   * 이번 파일에 없어 비활성화될 활성 종목이 직전 활성 수의 {@link #maxDeactivationRatio} 를 넘으면 예외로 반영을 막는다.
   * 활성 종목이 하나도 없으면(첫 적재) 검사하지 않는다. 정상적인 대량 상폐라면 설정값을 올려 다시 실행한다.
   */
  void checkDeactivationRatio(Collection<StockMaster> existing, Set<String> incomingTickers) {
    long active = existing.stream().filter(StockMaster::isActive).count();
    if (active == 0) {
      return;
    }
    long deactivating = existing.stream()
        .filter(m -> m.isActive() && !incomingTickers.contains(m.getTicker()))
        .count();
    double ratio = (double) deactivating / active;
    if (ratio > maxDeactivationRatio) {
      throw new IllegalStateException(String.format(
          "마스터 파일에서 사라진 활성 종목이 %d / %d (%.1f%%)로 상한 %.1f%% 를 넘습니다. 파일 손상 가능성이 있어 반영하지 않습니다"
              + " (정상적인 대량 상폐면 kis.master-file.max-deactivation-ratio 를 올려 재실행)",
          deactivating, active, ratio * 100, maxDeactivationRatio * 100));
    }
  }

  /**
   * 테마코드 마스터를 내려받아 파싱한다. 실패하면 로그만 남기고 빈 Optional — MASTER 잡 전체를 실패시키지 않는다.
   */
  Optional<List<ThemeCodeRecord>> downloadThemes() {
    try {
      return Optional.of(parser.parseThemeCodes(downloader.download(THEME_FILE)));
    } catch (RuntimeException e) {
      log.warn("테마코드 마스터 실패 — THEME 동기화 건너뜀: {}", e.toString());
      return Optional.empty();
    }
  }

  /**
   * 파싱된 레코드를 한 트랜잭션으로 반영한다. 쓰기 전에 비활성화 비율을 검사하고({@link #checkDeactivationRatio}),
   * themes 가 null 이거나 마스터 종목과 하나도 매칭되지 않으면 THEME 동기화를 건너뛴다.
   */
  MasterRefreshResult apply(List<MasterRecord> records, List<IndexCodeRecord> indexCodes, List<ThemeCodeRecord> themes,
      LocalDate today) {
    Map<String, StockMaster> existing = new HashMap<>();
    repository.findAll().forEach(m -> existing.put(m.getTicker(), m));
    Set<String> incomingTickers = new HashSet<>();
    records.forEach(record -> incomingTickers.add(record.ticker()));
    checkDeactivationRatio(existing.values(), incomingTickers);

    Map<String, IndexCodeRecord> uniqueIndex = new LinkedHashMap<>();
    for (IndexCodeRecord code : indexCodes) {
      uniqueIndex.putIfAbsent(code.indexCode(), code);
    }
    indexMasterWriter.replaceAll(new ArrayList<>(uniqueIndex.values()));
    Map<String, String> indexNames = new HashMap<>();
    uniqueIndex.values().forEach(c -> indexNames.put(c.indexCode(), c.indexName()));

    List<StockMaster> inserted = new ArrayList<>();
    List<String> newTickers = new ArrayList<>();
    List<String> delistedTickers = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int updated = 0;
    for (MasterRecord record : records) {
      if (!seen.add(record.ticker())) {
        continue;
      }
      StockMaster master = existing.get(record.ticker());
      if (master == null) {
        master = StockMaster.fromRecord(record);
        inserted.add(master);
        if (record.isStock()) {
          newTickers.add(record.ticker());
        }
      } else if (master.applyFrom(record)) {
        updated++;
      }
    }
    for (StockMaster master : existing.values()) {
      if (!seen.contains(master.getTicker()) && master.deactivate(today)) {
        delistedTickers.add(master.getTicker());
      }
    }
    repository.saveAll(inserted);

    List<StockMaster> all = new ArrayList<>(existing.values());
    all.addAll(inserted);
    int historyChanged = historyWriter.apply(changedHistoryRows(all, today));
    int sectorChanged = sectorMapWriter.sync(desiredSectorRows(all, today, indexNames), today, SectorMapRow.SOURCE_KRX);

    int themeChanged = 0;
    int themeCodes = 0;
    int themeSkipped = 0;
    String themeSkipReason = null;
    if (themes == null) {
      themeSkipReason = "theme_code.mst 다운로드·파싱 실패로 THEME 동기화 건너뜀";
    } else {
      ThemeRows themeRows = desiredThemeRows(all, themes, today);
      themeSkipped = themeRows.skipped();
      if (themeRows.rows().isEmpty()) {
        // 빈 목록으로 동기화하면 전 테마가 닫힌다 — 파일 형식이 바뀌어 종목코드가 하나도 안 맞는 경우를 THEME 전체 삭제로 만들지 않는다
        themeSkipReason = "theme_code.mst " + themes.size() + "건 중 마스터 종목과 매칭된 행이 없어 THEME 동기화 건너뜀";
        log.warn("테마 매칭 0건 — THEME 동기화 건너뜀: records={}, skipped={}", themes.size(), themeSkipped);
      } else {
        themeChanged = sectorMapWriter.sync(themeRows.rows(), today, SectorMapRow.SOURCE_THEME);
        themeCodes = themeRows.codes();
      }
    }

    if (!newTickers.isEmpty()) {
      // 신규상장은 다음 일봉 백필이 이어받도록 PENDING 체크포인트만 만든다
      checkpointService.initialize(CollectJobType.PRICE_BACKFILL, newTickers, today, false);
    }
    return new MasterRefreshResult(seen.size(), inserted.size(), updated, delistedTickers.size(), historyChanged,
        sectorChanged, uniqueIndex.size(), newTickers, delistedTickers, themeChanged, themeCodes, themeSkipped, themeSkipReason);
  }

  /** 테마 매핑 목표 상태와 집계 */
  record ThemeRows(List<SectorMapRow> rows, int codes, int skipped) {
  }

  /**
   * 테마 레코드 → THEME 섹터맵 목표 상태. 마스터에 있는 종목만 남기고(비상장·형식 밖은 skipped), 같은 (종목, 테마) 는 하나로 접는다.
   */
  private static ThemeRows desiredThemeRows(List<StockMaster> masters, List<ThemeCodeRecord> themes, LocalDate today) {
    Set<String> known = new HashSet<>();
    for (StockMaster m : masters) {
      known.add(m.getTicker());
    }
    Map<String, SectorMapRow> rows = new LinkedHashMap<>();
    Set<String> codes = new HashSet<>();
    int skipped = 0;
    for (ThemeCodeRecord theme : themes) {
      String ticker = theme.ticker();
      if (ticker == null || !known.contains(ticker)) {
        skipped++;
        continue;
      }
      codes.add(theme.themeCode());
      rows.putIfAbsent(ticker + "|" + theme.themeCode(),
          new SectorMapRow(ticker, theme.themeCode(), today, theme.themeName(), SectorMapRow.SOURCE_THEME));
    }
    return new ThemeRows(new ArrayList<>(rows.values()), codes.size(), skipped);
  }

  /**
   * 현재 이력 해시와 다른 종목만 골라 SCD2 행을 만든다.
   */
  private List<MasterHistoryRow> changedHistoryRows(List<StockMaster> masters, LocalDate today) {
    Map<String, String> currentHashes = historyWriter.currentHashes();
    List<MasterHistoryRow> changed = new ArrayList<>();
    for (StockMaster m : masters) {
      MasterHistoryRow row = MasterHistoryRow.of(m.getTicker(), today, m.getStockName(), m.getMarketType(),
          m.getSecurityGroup(), m.getSectorMidCode(), m.isKospi200(), m.isKrx300(), m.isSuspended(),
          m.isAdministrative(), m.isActive(), m.getListedShares());
      if (!row.snapshotHash().equals(currentHashes.get(m.getTicker()))) {
        changed.add(row);
      }
    }
    return changed;
  }

  /**
   * 활성 종목의 유효 지수업종({@link #effectiveSectorCode}) → KRX 섹터 매핑 목표 상태.
   */
  static List<SectorMapRow> desiredSectorRows(List<StockMaster> masters, LocalDate today, Map<String, String> indexNames) {
    List<SectorMapRow> rows = new ArrayList<>();
    for (StockMaster m : masters) {
      String code = m.isActive() ? effectiveSectorCode(m) : null;
      if (code != null) {
        rows.add(new SectorMapRow(m.getTicker(), code, today, indexNames.getOrDefault(code, code), SectorMapRow.SOURCE_KRX));
      }
    }
    return rows;
  }

  /**
   * 종목의 유효 지수업종 코드: 중분류가 있으면 중분류, 없으면 집계가 아닌 대분류, 둘 다 아니면 null(미분류).
   * KRX 마스터는 제조업만 대분류 0027(제조 집계) 아래 중분류(0013 전기·전자 등)를 두고, 비제조업은 대분류 자체가 업종이다
   * (HMM 0019 운송·창고, KB금융 0021 금융 — 중분류 null). 중분류만 보던 2026-10-16 이전에는 비제조업 전체가 미분류였다.
   */
  static String effectiveSectorCode(StockMaster m) {
    String mid = validSectorCode(m.getSectorMidCode());
    if (mid != null) {
      return mid;
    }
    String large = validSectorCode(m.getSectorLargeCode());
    return large == null || AGGREGATE_SECTOR_CODES.contains(large) ? null : large;
  }

  /**
   * 업종 코드 정규화: null·전부 0("0000" — MasterRecord 가 null 로 정규화하지만 2026-10-16 이전 저장 행이 남을 수 있다)은 null.
   */
  private static String validSectorCode(String code) {
    return code == null || code.isBlank() || code.chars().allMatch(c -> c == '0') ? null : code;
  }
}
