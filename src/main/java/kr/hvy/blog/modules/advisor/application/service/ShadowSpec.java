package kr.hvy.blog.modules.advisor.application.service;

import java.util.List;

/**
 * LLM 섀도 1종이 쓰는 시스템 프롬프트·버전·해시·픽 확신도 허용값 묶음. 넷이 어긋나면(예: v12 프롬프트에 v11 격자) 비교가 깨지므로 한 덩어리로 넘긴다.
 * 만드는 곳은 PromptResources 의 v11Spec()·v12Spec() 이다.
 *
 * @param system          시스템 프롬프트 원문
 * @param version         프롬프트 버전 (advice-v11 | advice-v12)
 * @param sha256          시스템 프롬프트 SHA-256
 * @param pickConvictions 픽 확신도 허용값 — 응답 스키마 enum 과 가드 스냅 격자에 같은 값을 쓴다
 */
public record ShadowSpec(String system, String version, String sha256, List<String> pickConvictions) {
}
