package kr.hvy.blog.modules.advisor.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

/**
 * advisor.ic 기동 검증과 주간 배수 변동 상한(max-multiplier-step), 판단 게이트(advisor.gate) 기본값(2026-12-21).
 * 잘못된 IC 설정은 가중치 세트를 조용히 0·무한대로 만들므로 기동을 거부한다.
 */
class AdvisorIcPropertiesTest {

  private final AdvisorProperties properties = new AdvisorProperties(new MockEnvironment());

  @Test
  @DisplayName("기본값은 통과하고 변동 상한 0.25, 근거 게이트 하한은 null(기록만)")
  void defaultsPass() {
    assertThatCode(properties::validateIc).doesNotThrowAnyException();
    assertThat(properties.getIc().getMaxMultiplierStep()).isEqualTo(0.25);
    assertThat(properties.getGate().getEvidenceMin()).isNull();

    properties.getIc().setMaxMultiplierStep(0);
    assertThatCode(properties::validateIc).as("0 = 비활성").doesNotThrowAnyException();
    properties.getIc().setMultiplierMin(2.0);
    assertThatCode(properties::validateIc).as("하한 = 상한 허용").doesNotThrowAnyException();
  }

  @Test
  @DisplayName("배수 하한 > 상한, 음수 prior·min-n-eff, 기준 IC ≤ 0, 창 ≤ 0, 음수 변동 상한은 거부")
  void rejectsInvalidIc() {
    properties.getIc().setMultiplierMin(2.5);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("multiplier-min");
    properties.getIc().setMultiplierMin(0.0);

    properties.getIc().setPriorNEff(-1);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("prior-n-eff");
    properties.getIc().setPriorNEff(24);

    properties.getIc().setMinNEff(-1);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("min-n-eff");
    properties.getIc().setMinNEff(24);

    properties.getIc().setReferenceIc(0);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("reference-ic");
    properties.getIc().setReferenceIc(Double.NaN);
    assertThatThrownBy(properties::validateIc).as("NaN 도 양수가 아니다").hasMessageContaining("reference-ic");
    properties.getIc().setReferenceIc(0.03);

    properties.getIc().setWindowDays(0);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("window-days");
    properties.getIc().setWindowDays(120);

    properties.getIc().setMaxMultiplierStep(-0.1);
    assertThatThrownBy(properties::validateIc).hasMessageContaining("max-multiplier-step");
  }

  @Test
  @DisplayName("application.yml: ic.max-multiplier-step 0.25 가 바인딩되고 기동 검증을 통과한다. gate 키는 주석이라 바인딩되지 않는다(= null)")
  void bindsFromApplicationYml() throws Exception {
    List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
    Binder binder = new Binder(ConfigurationPropertySources.from(sources.getFirst()));
    AdvisorProperties.Ic ic = binder.bind("advisor.ic", Bindable.of(AdvisorProperties.Ic.class)).get();
    assertThat(ic.getMaxMultiplierStep()).isEqualTo(0.25);
    properties.setIc(ic);
    assertThatCode(properties::validateIc).doesNotThrowAnyException();
    assertThat(binder.bind("advisor.gate", Bindable.of(AdvisorProperties.Gate.class)).isBound()).isFalse();
  }
}
