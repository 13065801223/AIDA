package com.aida.channel;

import com.aida.channel.service.ChannelAccountService;
import com.aida.channel.store.ChannelAccountEntity;
import com.aida.channel.store.ChannelAccountMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 渠道白名单的归属隔离（M5-3 补丁）。
 *
 * <p>白名单行带 {@code user_id}：一个 peer 绑定到哪个账号，消息就进哪个账号的会话。
 * 所以这里钉住三件事——列表按人过滤之外，按 id 的写操作必须再判一次归属，
 * 以及同一个 peer 不能被第二个账号悄悄换绑。</p>
 */
class ChannelAccountOwnershipTest {

    private ChannelAccountMapper mapper;
    private JdbcTemplate jdbc;
    private ChannelAccountService accounts;

    @BeforeEach
    void setUp() {
        mapper = mock(ChannelAccountMapper.class);
        jdbc = mock(JdbcTemplate.class);
        accounts = new ChannelAccountService(mapper, jdbc);
    }

    @Test
    @DisplayName("同一个 peer 已被他人绑定：登记直接 403，不静默换绑")
    void registerRejectsPeerOwnedByAnotherUser() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", "acc-1", "user_id", "user-a")));
        // user-a 是真实账号 → 不许抢
        when(jdbc.queryForList(anyString(), eq(String.class), eq("user-a")))
                .thenReturn(List.of("user-a"));

        assertThatThrownBy(() -> accounts.register("user-b", "WECHAT", "wxid_abc", "B 的微信"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已绑定到其他用户")
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);

        // 关键：不能悄悄把 user_id 改掉，也不能复活别人的记录
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("历史行没有归属（M4 遗留）：登记时补上当前账号，并复活软删状态")
    void registerAdoptsLegacyOwnerlessRow() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", "acc-1")));
        ChannelAccountEntity row = new ChannelAccountEntity();
        row.setId("acc-1");
        row.setUserId("user-b");
        when(mapper.selectById("acc-1")).thenReturn(row);

        assertThatCode(() -> accounts.register("user-b", "WECHAT", "wxid_abc", "B 的微信"))
                .doesNotThrowAnyException();

        verify(jdbc).update(contains("user_id = ?"), eq("user-b"), any(), any(), eq("acc-1"));
    }

    @Test
    @DisplayName("历史行归属是已不存在的用户名（M4 遗留）：允许当前账号接管")
    void registerAdoptsDanglingOwner() {
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", "acc-1", "user_id", "admin")));
        // sys_user 里没有 admin 这个 id（它是 M4 的用户名）
        when(jdbc.queryForList(anyString(), eq(String.class), eq("admin")))
                .thenReturn(List.of());
        ChannelAccountEntity row = new ChannelAccountEntity();
        row.setId("acc-1");
        row.setUserId("user-b");
        when(mapper.selectById("acc-1")).thenReturn(row);

        assertThatCode(() -> accounts.register("user-b", "WECHAT", "wxid_abc", "B 的微信"))
                .doesNotThrowAnyException();
        verify(jdbc).update(contains("user_id = ?"), eq("user-b"), any(), any(), eq("acc-1"));
    }

    @Test
    @DisplayName("按 id 删别人的白名单：403，且不落软删")
    void removeRejectsCrossUser() {
        when(mapper.selectById("acc-1")).thenReturn(rowOwnedBy("user-a"));

        assertThatThrownBy(() -> accounts.remove("acc-1", "user-b"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问他人的渠道白名单")
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);

        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("改别人的通道权限档位：403")
    void setPermissionModeRejectsCrossUser() {
        when(mapper.selectById("acc-1")).thenReturn(rowOwnedBy("user-a"));

        assertThatThrownBy(() -> accounts.setPermissionMode("acc-1", "TRUSTED", "user-b"))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);

        verify(mapper, never()).updateById(any(ChannelAccountEntity.class));
    }

    @Test
    @DisplayName("改别人的审批 PIN：403，摘要不被覆盖")
    void setPinRejectsCrossUser() {
        when(mapper.selectById("acc-1")).thenReturn(rowOwnedBy("user-a"));

        assertThatThrownBy(() -> accounts.setPin("acc-1", "123456", "user-b"))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);

        verify(mapper, never()).updateById(any(ChannelAccountEntity.class));
    }

    @Test
    @DisplayName("内部通道（userId 为空）不受归属判定影响：E2E / 首次配置仍可设 PIN")
    void internalCallerSkipsOwnershipCheck() {
        ChannelAccountEntity row = rowOwnedBy("user-a");
        when(mapper.selectById("acc-1")).thenReturn(row);

        assertThatCode(() -> accounts.setPin("acc-1", "123456", null)).doesNotThrowAnyException();
        verify(mapper).updateById(row);
    }

    private static ChannelAccountEntity rowOwnedBy(String userId) {
        ChannelAccountEntity row = new ChannelAccountEntity();
        row.setId("acc-1");
        row.setUserId(userId);
        row.setChannel("WECHAT");
        row.setExternalId("wxid_abc");
        row.setEnabled(true);
        return row;
    }
}
