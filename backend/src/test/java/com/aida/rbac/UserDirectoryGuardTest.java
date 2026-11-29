package com.aida.rbac;

import com.aida.auth.UserDirectory;
import com.aida.auth.store.SysUserEntity;
import com.aida.auth.store.SysUserMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.rbac.PermissionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 账号目录的三道自锁保护（M5-P3）。
 *
 * <p>这三条如果失效，后果是"系统里再也没有管理员"——只能进数据库手改。
 * 所以它们是本阶段最该被单测钉住的地方，比"能创建账号"重要得多。</p>
 */
class UserDirectoryGuardTest {

    private SysUserMapper mapper;
    private SoftDeleteService softDelete;
    private JdbcTemplate jdbc;
    private UserDirectory users;

    @BeforeEach
    void setUp() {
        mapper = mock(SysUserMapper.class);
        softDelete = mock(SoftDeleteService.class);
        jdbc = mock(JdbcTemplate.class);
        users = new UserDirectory(mapper, new BCryptPasswordEncoder(), softDelete, jdbc,
                mock(PermissionService.class));
    }

    private SysUserEntity admin(String id, String role, String status) {
        SysUserEntity entity = new SysUserEntity();
        entity.setId(id);
        entity.setUsername("u-" + id);
        entity.setRole(role);
        entity.setStatus(status);
        entity.setDisplayName("name");
        return entity;
    }

    @Test
    @DisplayName("最后一个管理员不能被降级")
    void cannotDemoteLastAdmin() {
        when(mapper.selectById("a1")).thenReturn(admin("a1", "ADMIN", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> users.update("a1", "operator-2", null, "USER", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最后一个管理员");
    }

    @Test
    @DisplayName("最后一个管理员不能被停用")
    void cannotDisableLastAdmin() {
        when(mapper.selectById("a1")).thenReturn(admin("a1", "ADMIN", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> users.update("a1", "operator-2", null, null, "DISABLED"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最后一个管理员")
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.BAD_REQUEST);
    }

    @Test
    @DisplayName("不能停用当前登录的账号")
    void cannotDisableSelf() {
        when(mapper.selectById("a1")).thenReturn(admin("a1", "USER", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(2L);

        assertThatThrownBy(() -> users.update("a1", "a1", null, null, "DISABLED"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("当前登录");
    }

    @Test
    @DisplayName("不能改自己的角色（避免自己把自己提权/降权）")
    void cannotChangeOwnRole() {
        when(mapper.selectById("u1")).thenReturn(admin("u1", "USER", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(2L);

        assertThatThrownBy(() -> users.update("u1", "u1", null, "ADMIN", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("自己的角色");
    }

    @Test
    @DisplayName("有其它管理员时可以降级")
    void demoteAllowedWhenAnotherAdminExists() {
        when(mapper.selectById("a1")).thenReturn(admin("a1", "ADMIN", "ACTIVE"));
        when(mapper.selectById("a1")).thenReturn(admin("a1", "ADMIN", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(2L);

        assertThatCode(() -> users.update("a1", "other", null, "USER", null))
                .doesNotThrowAnyException();
        verify(mapper).updateById(any(SysUserEntity.class));
    }

    @Test
    @DisplayName("不能删除最后一个管理员")
    void cannotDeleteLastAdmin() {
        when(mapper.selectById("a1")).thenReturn(admin("a1", "ADMIN", "ACTIVE"));
        when(mapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> users.remove("a1", "other"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最后一个管理员");
        verify(softDelete, never()).markDeleted(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("用户名格式与密码长度有明确边界")
    void validatesUsernameAndPassword() {
        assertThatThrownBy(() -> users.create("a", "12345678", null, "USER"))
                .hasMessageContaining("用户名");
        assertThatThrownBy(() -> users.create("ok-name", "short", null, "USER"))
                .hasMessageContaining("密码长度");
        assertThatThrownBy(() -> users.create("ok-name", "12345678", null, "ROOT"))
                .hasMessageContaining("角色");
    }

    @Test
    @DisplayName("软删过的同名账号被复活而不是插入（唯一键冲突的真实来源）")
    void reviveSoftDeletedUsername() {
        when(mapper.selectList(any())).thenReturn(List.of());          // 活着的一条都没有
        when(jdbc.queryForList(anyString(), eq(String.class), eq("old-user")))
                .thenReturn(List.of("01OLDUSER0000000000000000"));
        SysUserEntity revived = admin("01OLDUSER0000000000000000", "USER", "ACTIVE");
        when(mapper.selectById("01OLDUSER0000000000000000")).thenReturn(revived);

        SysUserEntity result = users.create("old-user", "12345678", null, "USER");

        assertThat(result.getId()).isEqualTo("01OLDUSER0000000000000000");
        verify(mapper, never()).insert(any(SysUserEntity.class));
    }
}
