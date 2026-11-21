package com.aida.knowledge;

import com.aida.common.BizException;
import com.aida.knowledge.domain.DocumentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 文档状态机的合法迁移。
 *
 * <p>这条规则挡的是"重试把 READY 拉回 PARSING"这类只在并发/重投时才出现的问题：
 * 前端进度条倒退、用户以为文档又要重跑一遍。</p>
 */
class DocumentStatusTest {

    @Test
    @DisplayName("正常流水线：PENDING → PARSING → EMBEDDING → READY")
    void happyPath() {
        assertThat(DocumentStatus.canMove(DocumentStatus.PENDING, DocumentStatus.PARSING)).isTrue();
        assertThat(DocumentStatus.canMove(DocumentStatus.PARSING, DocumentStatus.EMBEDDING)).isTrue();
        assertThat(DocumentStatus.canMove(DocumentStatus.EMBEDDING, DocumentStatus.READY)).isTrue();
        assertThat(DocumentStatus.isTerminal(DocumentStatus.READY)).isTrue();
    }

    @Test
    @DisplayName("失败可从任一阶段进入，且允许重试回到 PARSING")
    void failureAndRetry() {
        for (String from : new String[]{DocumentStatus.PENDING, DocumentStatus.PARSING,
                DocumentStatus.EMBEDDING}) {
            assertThat(DocumentStatus.canMove(from, DocumentStatus.FAILED)).isTrue();
        }
        assertThat(DocumentStatus.canMove(DocumentStatus.FAILED, DocumentStatus.PARSING)).isTrue();
    }

    @Test
    @DisplayName("READY 之后不允许再迁移（否则进度会倒退）")
    void readyIsFinal() {
        assertThat(DocumentStatus.canMove(DocumentStatus.READY, DocumentStatus.PARSING)).isFalse();
        assertThatThrownBy(() -> DocumentStatus.requireMove(DocumentStatus.READY, DocumentStatus.PARSING))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不允许");
    }

    @Test
    @DisplayName("不能跳过解析直接向量化")
    void cannotSkipParsing() {
        assertThat(DocumentStatus.canMove(DocumentStatus.PENDING, DocumentStatus.EMBEDDING)).isFalse();
        assertThat(DocumentStatus.canMove(DocumentStatus.PENDING, DocumentStatus.READY)).isFalse();
    }
}
