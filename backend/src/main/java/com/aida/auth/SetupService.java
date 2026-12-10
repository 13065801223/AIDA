package com.aida.auth;

import com.aida.auth.store.SysUserEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 首次启动初始化（M5-7）。
 *
 * <p>桌面版库里一个账号都没有时，登录页让用户**自己设**管理员账号与密码，
 * 而不是发一个谁也不知道的随机摘要。守卫有两条：</p>
 * <ol>
 *   <li>只在"一个账号都没有"时可用——多用户 server 已有账号时这条路自动关闭；</li>
 *   <li>方法加锁再查一次，避免并发双击初始化出两个 ADMIN。</li>
 * </ol>
 */
@Service
public class SetupService {

    private static final Logger log = LoggerFactory.getLogger(SetupService.class);
    private static final int MIN_PASSWORD = 8;

    private final UserDirectory users;

    public SetupService(UserDirectory users) {
        this.users = users;
    }

    public boolean required() {
        return users.list(1).isEmpty();
    }

    public SysUserEntity createAdmin(String username, String password, String displayName) {
        if (password == null || password.length() < MIN_PASSWORD) {
            throw new BizException(ErrorCode.VALIDATION_FAILED, "密码至少 8 位");
        }
        synchronized (SetupService.class) {
            if (!required()) {
                throw new BizException(ErrorCode.SETUP_ALREADY_DONE);
            }
            SysUserEntity admin = users.create(username, password,
                    displayName == null || displayName.isBlank() ? username : displayName, "ADMIN");
            log.info("首次初始化完成：创建管理员 username={} id={}", admin.getUsername(), admin.getId());
            return admin;
        }
    }
}
