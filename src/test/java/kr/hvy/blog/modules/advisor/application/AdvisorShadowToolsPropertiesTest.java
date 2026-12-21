package kr.hvy.blog.modules.advisor.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

/**
 * advisor.shadow.tools(도구 섀도 LLM_TOOLS, 2026-12-21) 기본값·기동 검증·yml 바인딩. 도구 이름 오타는 그 도구가 조용히 빠진 섀도가 되므로 기동을 거부한다.
 */
class AdvisorShadowToolsPropertiesTest {

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());

  @Test
  @DisplayName("기본값: 꺼짐, 호출 12회·도구당 6회·마감 240초, 도구 4개 전부 — 검증 통과")
  void defaults() {
    AdvisorProperties.Tools tools = properties.getShadow().getTools();
    assertThat(tools.isEnabled()).isFalse();
    assertThat(tools.getMaxCalls()).isEqualTo(12);
    assertThat(tools.getMaxCallsPerTool()).isEqualTo(6);
    assertThat(tools.getDeadlineSeconds()).isEqualTo(240);
    assertThat(tools.getNames()).containsExactly("marketStats", "corporateEvents", "investOpinions", "loanTransactions");
    assertThat(tools.allows("investOpinions")).isTrue();
    assertThatCode(properties::validateShadowTools).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("KIS 도구를 빼고 DB 도구 2개만 줄 수 있다(실측 전 운영) — 빈 목록도 허용")
  void subsetAllowed() {
    AdvisorProperties.Tools tools = properties.getShadow().getTools();
    tools.setNames(List.of("marketStats", "corporateEvents"));
    assertThatCode(properties::validateShadowTools).doesNotThrowAnyException();
    assertThat(tools.allows("investOpinions")).isFalse();
    tools.setNames(List.of());
    assertThatCode(properties::validateShadowTools).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("상한·마감 0 이하, 모르는 도구 이름, names 없음은 거부")
  void rejectsInvalid() {
    AdvisorProperties.Tools tools = properties.getShadow().getTools();
    tools.setMaxCalls(0);
    assertThatThrownBy(properties::validateShadowTools).hasMessageContaining("max-calls");
    tools.setMaxCalls(12);

    tools.setMaxCallsPerTool(0);
    assertThatThrownBy(properties::validateShadowTools).hasMessageContaining("max-calls-per-tool");
    tools.setMaxCallsPerTool(6);

    tools.setDeadlineSeconds(0);
    assertThatThrownBy(properties::validateShadowTools).hasMessageContaining("deadline-seconds");
    tools.setDeadlineSeconds(240);

    tools.setNames(List.of("marketStats", "investOpinion"));
    assertThatThrownBy(properties::validateShadowTools).hasMessageContaining("'investOpinion'");

    tools.setNames(null);
    assertThatThrownBy(properties::validateShadowTools).hasMessageContaining("names");
  }

  @Test
  @DisplayName("application.yml: env 가 없으면 enabled=false, 상한·이름 4개가 그대로 바인딩된다")
  void bindsFromApplicationYml() throws Exception {
    List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
    Binder binder = new Binder(ConfigurationPropertySources.from(sources.getFirst()), new PropertySourcesPlaceholdersResolver(sources));
    AdvisorProperties.Tools tools = binder.bind("advisor.shadow.tools", Bindable.of(AdvisorProperties.Tools.class)).get();
    assertThat(tools.isEnabled()).isFalse();
    assertThat(tools.getMaxCalls()).isEqualTo(12);
    assertThat(tools.getMaxCallsPerTool()).isEqualTo(6);
    assertThat(tools.getDeadlineSeconds()).isEqualTo(240);
    assertThat(tools.getNames()).containsExactly("marketStats", "corporateEvents", "investOpinions", "loanTransactions");
    properties.getShadow().setTools(tools);
    assertThatCode(properties::validateShadowTools).doesNotThrowAnyException();
  }
}
