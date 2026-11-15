package com.aida.permission.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批落库状态 → 图内决策值的映射。
 *
 * <p>这条映射出过一次真实故障：把 {@code approval.getStatus()}（"APPROVED"）原样传给
 * agent，而 agent 判断的是 {@code decision != "APPROVE"}，于是**用户点了批准照样被判成
 * 拒绝**，日志里同时出现 {@code status=APPROVED} 和 {@code PERMISSION_DENIED}。</p>
 */
class ApprovalDecisionMappingTest {

    @Test
    @DisplayName("APPROVED 必须映射成 APPROVE，其它一律 DENY")
    void mapsStatusToResumeDecision() {
        assertThat(ApprovalController.resumeDecision("APPROVED")).isEqualTo("APPROVE");
        assertThat(ApprovalController.resumeDecision("approved")).isEqualTo("APPROVE");

        assertThat(ApprovalController.resumeDecision("DENIED")).isEqualTo("DENY");
        assertThat(ApprovalController.resumeDecision("EXPIRED")).isEqualTo("DENY");
        assertThat(ApprovalController.resumeDecision("PENDING")).isEqualTo("DENY");
        assertThat(ApprovalController.resumeDecision(null)).isEqualTo("DENY");
        assertThat(ApprovalController.resumeDecision("")).isEqualTo("DENY");
    }
}
