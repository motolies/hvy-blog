package kr.hvy.blog.modules.advisor.application.service;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 잡 단위 테스트용 트랜잭션 관리자. DB 없이 시작·커밋·롤백 횟수와 "지금 트랜잭션 안인가" 만 기록한다 —
 * SAVE 단계가 writer 호출을 한 트랜잭션으로 감싸는지(실패 시 커밋 없이 롤백) 확인하는 데 쓴다.
 */
final class RecordingTransactionManager implements PlatformTransactionManager {

  int begun;
  int committed;
  int rolledBack;
  boolean active;

  /**
   * 트랜잭션 시작을 기록한다.
   */
  @Override
  public TransactionStatus getTransaction(TransactionDefinition definition) {
    begun++;
    active = true;
    return new SimpleTransactionStatus();
  }

  /**
   * 커밋을 기록한다.
   */
  @Override
  public void commit(TransactionStatus status) {
    committed++;
    active = false;
  }

  /**
   * 롤백을 기록한다.
   */
  @Override
  public void rollback(TransactionStatus status) {
    rolledBack++;
    active = false;
  }
}
