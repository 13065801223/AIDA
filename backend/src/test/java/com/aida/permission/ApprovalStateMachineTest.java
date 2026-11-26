package com.aida.permission;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.event.RunEventPublisher;
import com.aida.config.AidaProperties;
import com.aida.permission.service.ApprovalService;
import com.aida.permission.store.ApprovalRequestEntity;
import com.aida.permission.store.ApprovalRequestMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批状态机单测（SPEC §8.2 的四条安全属性）。
 *
 * <p>重点验证"一次性"是**条件更新的硬保证**，不是先查后改：只要
 * {@code consume} 返回 0，就必须抛"已被处理/已过期"，不能二次放行。</p>
 */
class ApprovalStateMachineTest {

    private ApprovalRequestMapper mapper;
    private RunEventPublisher publisher;
    private org.springframework.context.ApplicationEventPublisher events;
    private ApprovalService service;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(ApprovalRequestMapper.class);
        publisher = Mockito.mock(RunEventPublisher.class);
        events = Mockito.mock(org.springframework.context.ApplicationEventPublisher.class);
        AidaProperties props = new AidaProperties();
        props.getApproval().setTtlSec(120);
        service = new ApprovalService(mapper, props, publisher, events);
    }

    private ApprovalRequestEntity pending(String id, LocalDateTime expiresAt) {
        ApprovalRequestEntity entity = new ApprovalRequestEntity();
        entity.setId(id);
        entity.setRunId("rn_1");
        entity.setToolCallId("call_1");
        entity.setLevel("CONFIRM");
        entity.setReason("文件移动/重命名/删除操作");
        entity.setInputDigest("sha256:abc");
        entity.setStatus("PENDING");
        entity.setEntry("WEB");
        entity.setExpiresAt(expiresAt);
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return entity;
    }

    @Test
    @DisplayName("创建待审批：落库 + 立刻把 tool.approval_required 推给 run 流")
    void createPendingPublishesEvent() {
        ApprovalRequestEntity created = service.createPending("rn_1", "call_1", "bash",
                "CONFIRM", "文件移动", "sha256:abc", "WEB", Map.of("command", "move a b"));

        verify(mapper).insert(any(ApprovalRequestEntity.class));
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(publisher).publish(eq("rn_1"), eq("tool.approval_required"), captor.capture());
        Map<String, Object> data = captor.getValue();
        assertThat(data.get("approvalId")).isEqualTo(created.getId());
        assertThat(data.get("toolCallId")).isEqualTo("call_1");
        assertThat(data.get("inputDigest")).isEqualTo("sha256:abc");
        assertThat((Long) data.get("expiresAt")).isGreaterThan(System.currentTimeMillis());
        assertThat(data.get("input")).isEqualTo(Map.of("command", "move a b"));
    }

    @Test
    @DisplayName("批准：条件更新抢到 → 状态 APPROVED 且写决策人")
    void approveConsumesOnce() {
        LocalDateTime future = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(60);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", future));
        when(mapper.consume(eq("ap_1"), eq("APPROVED"), eq("admin"), any(), any(), any())).thenReturn(1);

        ApprovalRequestEntity decided = service.decide("ap_1", "APPROVE", "同意", "admin");
        assertThat(decided.getStatus()).isEqualTo("APPROVED");
        assertThat(decided.getDecidedBy()).isEqualTo("admin");
    }

    @Test
    @DisplayName("一次性：第二次决策必须被拒（条件更新返回 0）")
    void secondDecisionIsRejected() {
        LocalDateTime future = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(60);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", future));
        when(mapper.consume(anyString(), anyString(), anyString(), any(), any(), any())).thenReturn(0);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", future));

        assertThatThrownBy(() -> service.decide("ap_1", "APPROVE", null, "admin"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.APPROVAL_ALREADY_DECIDED);
    }

    @Test
    @DisplayName("时效：已过期的单子决策时报 APPROVAL_EXPIRED")
    void expiredDecisionIsRejected() {
        LocalDateTime past = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", past));
        when(mapper.consume(anyString(), anyString(), anyString(), any(), any(), any())).thenReturn(0);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", past));

        assertThatThrownBy(() -> service.decide("ap_1", "APPROVE", null, "admin"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.APPROVAL_EXPIRED);
    }

    @Test
    @DisplayName("不存在的审批单：APPROVAL_NOT_FOUND")
    void unknownApproval() {
        when(mapper.selectById("nope")).thenReturn(null);
        assertThatThrownBy(() -> service.decide("nope", "APPROVE", null, "admin"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.APPROVAL_NOT_FOUND);
        verify(mapper, never()).consume(anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("拒绝也要留痕：status=DENIED + 备注")
    void denyRecordsComment() {
        LocalDateTime future = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(60);
        when(mapper.selectById("ap_1")).thenReturn(pending("ap_1", future));
        when(mapper.consume(eq("ap_1"), eq("DENIED"), eq("admin"), any(), eq("别动我的文件"), any()))
                .thenReturn(1);

        ApprovalRequestEntity decided = service.decide("ap_1", "DENY", "别动我的文件", "admin");
        assertThat(decided.getStatus()).isEqualTo("DENIED");
        assertThat(decided.getComment()).isEqualTo("别动我的文件");
    }

    @Test
    @DisplayName("超时清理返回被作废的单子，供上层去唤醒 agent")
    void expireReturnsAffectedRows() {
        ApprovalRequestEntity overdue = pending("ap_2",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        when(mapper.selectList(any())).thenReturn(java.util.List.of(overdue));
        when(mapper.expireOverdue(any())).thenReturn(1);

        var expired = service.expireOverdue();
        assertThat(expired).hasSize(1);
        assertThat(expired.get(0).getId()).isEqualTo("ap_2");
    }

    @Test
    @DisplayName("没有过期单子时不做无谓的 UPDATE")
    void expireNoopWhenNothingOverdue() {
        when(mapper.selectList(any())).thenReturn(java.util.List.of());
        assertThat(service.expireOverdue()).isEmpty();
        verify(mapper, never()).expireOverdue(any());
        verify(publisher, never()).publish(anyString(), anyString(), isNull());
    }
}
