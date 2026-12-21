package kr.hvy.blog.modules.advisor.repository;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import kr.hvy.blog.infra.config.HvyPhysicalNamingStrategy;
import kr.hvy.blog.modules.advisor.application.service.AdvisorRunService;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorJobType;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorStatus;
import kr.hvy.blog.modules.advisor.domain.code.AdvisorTriggerType;
import kr.hvy.blog.modules.advisor.domain.entity.AdvisorRun;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * run 상태 전이의 조건부 UPDATE(2026-12-21)를 실제 PostgreSQL 로 검증한다 — H2 통합 테스트(AdvisorRunServiceIntegrationTest)가 못 보는 것:
 * jsonb 인 metadata_json 에 JPQL 파라미터(Map)가 jsonb 로 바인딩되는가(문자열로 가면 "jsonb 인데 character varying" 오류 또는 JSON 문자열 값이 된다).
 * <p>
 * PG 구성은 다른 *PgTest 와 같다(postgres:18-alpine, stock·advisor 스키마·시드 스크립트 적재). 그 위에 AdvisorRun 하나만 관리하는 최소 JPA 컨텍스트를
 * 운영과 같은 Hibernate 속성(PostgreSQLDialect·json_format_mapper=jackson3·HvyPhysicalNamingStrategy·UTC)과 ddl-auto=validate 로 띄워
 * 실제 Spring Data 리포지토리와 @Transactional(REQUIRES_NEW) 서비스 프록시를 그대로 쓴다. 전체 앱 컨텍스트는 다른 모듈 테이블·Redis 가 필요해 쓰지 않는다.
 */
@Testcontainers
class AdvisorRunRepositoryPgTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

  private static AnnotationConfigApplicationContext context;
  private static AdvisorRunService runService;
  private static AdvisorRunRepository repository;
  private static JdbcTemplate jdbc;

  /**
   * AdvisorRun 만 관리하는 JPA 컨텍스트. 속성은 application.yml 의 spring.jpa.* 와 같다.
   * <p>
   * {@code @Configuration} 을 붙이지 않는다 — 붙이면 @SpringBootTest 들의 컴포넌트 스캔(kr.hvy.blog, 테스트 클래스패스 포함)이 이 클래스를 집어
   * advisorRunRepository 빈이 두 번 정의돼 advisor 통합 테스트 컨텍스트가 전부 깨진다. AnnotationConfigApplicationContext 에 직접 등록하면
   * @Bean(lite 모드)·@EnableJpaRepositories·@EnableTransactionManagement 는 그대로 처리된다.
   */
  @EnableTransactionManagement
  @EnableJpaRepositories(basePackageClasses = AdvisorRunRepository.class,
      includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = AdvisorRunRepository.class))
  static class JpaConfig {

    /** 컨테이너 PG 데이터소스 */
    @Bean
    DataSource dataSource() {
      return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** AdvisorRun 단일 엔티티 EMF — 스키마는 스크립트로 만들고 Hibernate 는 validate 만 한다(운영과 같다) */
    @Bean
    LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
      LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
      factory.setDataSource(dataSource);
      factory.setManagedTypes(PersistenceManagedTypes.of(AdvisorRun.class.getName()));
      factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
      factory.setJpaPropertyMap(Map.of(
          "hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect",
          "hibernate.jdbc.time_zone", "UTC",
          "hibernate.type.json_format_mapper", "jackson3",
          "hypersistence.utils.enable_types_contributor", "false",
          "hibernate.physical_naming_strategy", HvyPhysicalNamingStrategy.class.getName(),
          "hibernate.hbm2ddl.auto", "validate"));
      return factory;
    }

    /** JPA 트랜잭션 관리자 — 서비스의 REQUIRES_NEW 가 실제로 새 트랜잭션을 연다 */
    @Bean
    PlatformTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
      return new JpaTransactionManager(entityManagerFactory);
    }

    /** 검증 대상 서비스(@Transactional 프록시) */
    @Bean
    AdvisorRunService advisorRunService(AdvisorRunRepository advisorRunRepository) {
      return new AdvisorRunService(advisorRunRepository);
    }
  }

  @BeforeAll
  static void boot() throws Exception {
    try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      // 다른 *PgTest 와 같은 적재 — ; 분리는 직접 하지 않는다(주석·달러 인용을 잘못 자른다)
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/stock-derived.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-schema.sql"));
      ScriptUtils.executeSqlScript(c, new ClassPathResource("db/advisor-seed.sql"));
    }
    context = new AnnotationConfigApplicationContext(JpaConfig.class);
    runService = context.getBean(AdvisorRunService.class);
    repository = context.getBean(AdvisorRunRepository.class);
    jdbc = new JdbcTemplate(context.getBean(DataSource.class));
  }

  @AfterAll
  static void stop() {
    if (context != null) {
      context.close();
    }
  }

  @BeforeEach
  void clean() {
    jdbc.update("TRUNCATE tb_advisor_run CASCADE");
  }

  @Test
  @DisplayName("updateMetadataIfOpen: Map 파라미터가 jsonb 객체로 저장되고(문자열 아님) 엔티티로 다시 Map 으로 읽힌다")
  void metadataBindsAsJsonb() {
    Long runId = startRun(AdvisorJobType.ADVISE);
    Map<String, Object> metadata = Map.of("baseDate", "2026-12-18", "picks", 3,
        "steps", List.of(Map.of("step", "SCORE", "status", "OK", "ms", 12)));

    runService.updateMetadata(runId, metadata);

    assertThat(jdbc.queryForObject("SELECT jsonb_typeof(metadata_json) FROM tb_advisor_run WHERE run_id = ?", String.class, runId))
        .as("JSON 문자열 값이 아니라 jsonb 객체").isEqualTo("object");
    assertThat(jdbc.queryForObject("SELECT metadata_json -> 'steps' -> 0 ->> 'step' FROM tb_advisor_run WHERE run_id = ?", String.class, runId))
        .isEqualTo("SCORE");
    Map<String, Object> read = repository.findById(runId).orElseThrow().getMetadataJson();
    assertThat(read).containsEntry("baseDate", "2026-12-18").containsEntry("picks", 3);
    assertThat(read.get("steps")).isEqualTo(List.of(Map.of("step", "SCORE", "status", "OK", "ms", 12)));
  }

  @Test
  @DisplayName("회귀: 취소 뒤 진행 메타·사용량 저장은 상태를 건드리지 않아 CANCELED 가 그대로다 — 메타·사용량 값은 들어간다")
  void canceledRunStaysCanceledAfterProgressWrites() {
    Long runId = startRun(AdvisorJobType.WEEKLY_REVIEW);
    runService.updateMetadata(runId, Map.of("steps", List.of(Map.of("step", "IC:2026-08", "status", "OK"))));
    assertThat(runService.requestCancel(runId)).isTrue();

    runService.updateMetadata(runId, Map.of("steps", List.of(Map.of("step", "IC:2026-09", "status", "CANCELED")), "canceled", true));
    runService.recordUsage(runId, "claude-x", "advice-v11", 2, 1000, 200, 50, 10, new BigDecimal("0.123456"));

    assertThat(jdbc.queryForObject("SELECT status FROM tb_advisor_run WHERE run_id = ?", String.class, runId)).isEqualTo("CANCELED");
    AdvisorRun after = repository.findById(runId).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(AdvisorStatus.CANCELED);
    assertThat(after.getErrorMessage()).isEqualTo("관리자 취소 요청");
    assertThat(after.getMetadataJson()).containsEntry("canceled", true);
    assertThat(after.getModel()).isEqualTo("claude-x");
    assertThat(after.getLlmCalls()).isEqualTo(2);
    assertThat(after.getReasoningTokens()).isEqualTo(50);
    assertThat(after.getCostUsd()).isEqualByComparingTo("0.123456");
    assertThat(runService.findRunningId(AdvisorJobType.WEEKLY_REVIEW)).as("RUNNING 이 없어 같은 잡을 다시 시작할 수 있다").isEmpty();
  }

  @Test
  @DisplayName("finishIfRunning: RUNNING 만 닫고(소요 시간·오류 메시지 상한) 이미 종료·취소된 run 은 0행 — 종료된 run 의 메타·사용량도 덮지 않는다")
  void closedRunsAreNotOverwritten() {
    Long runId = startRun(AdvisorJobType.INTRADAY);
    runService.updateMetadata(runId, Map.of("checkId", 5));
    assertThat(runService.finish(runId, AdvisorStatus.PARTIAL, "x".repeat(5000))).isTrue();

    Map<String, Object> row = jdbc.queryForMap("SELECT status, finished_at, duration_ms, length(error_message) AS len FROM tb_advisor_run WHERE run_id = ?",
        runId);
    assertThat(row.get("status")).isEqualTo("PARTIAL");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(((Number) row.get("duration_ms")).longValue()).isGreaterThanOrEqualTo(0L);
    assertThat(((Number) row.get("len")).intValue()).isEqualTo(4000);

    Integer overwritten = new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
        .execute(status -> repository.finishIfRunning(runId, AdvisorStatus.RUNNING, AdvisorStatus.FAILED, Instant.now(), 1L, "덮기"));
    assertThat(overwritten).as("이미 종료 → 0행").isZero();
    assertThat(runService.requestCancel(runId)).as("막 끝난 run 을 CANCELED 로 덮지 않는다").isFalse();
    runService.updateMetadata(runId, Map.of("late", true));
    runService.recordUsage(runId, "late-model", "v", 9, 9, 9, 9, 9, BigDecimal.ONE);

    AdvisorRun after = repository.findById(runId).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(AdvisorStatus.PARTIAL);
    assertThat(after.getMetadataJson()).isEqualTo(Map.of("checkId", 5));
    assertThat(after.getModel()).isNull();
    assertThat(after.getLlmCalls()).isZero();

    Long canceled = startRun(AdvisorJobType.ADVISE);
    assertThat(runService.requestCancel(canceled)).isTrue();
    assertThat(runService.finish(canceled, AdvisorStatus.SUCCESS, null)).as("취소가 먼저 닫았다").isFalse();
    assertThat(jdbc.queryForObject("SELECT status FROM tb_advisor_run WHERE run_id = ?", String.class, canceled)).isEqualTo("CANCELED");
  }

  /** RUNNING run 1건을 서비스로 만든다(부분 유니크 인덱스 대상) */
  private static Long startRun(AdvisorJobType jobType) {
    return runService.start(jobType, AdvisorTriggerType.API, LocalDate.of(2026, 12, 18), Map.of("baseDate", "2026-12-18")).getRunId();
  }
}
