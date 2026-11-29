package com.aida.auth;

import com.aida.auth.store.SysUserEntity;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 启动期身份引导（M5-P3）。
 *
 * <p>做两件事，顺序不能反：</p>
 * <ol>
 *   <li><b>保证有一个能登录的管理员</b>：config 模式下就是配置里那个账号；db 模式下
 *       只在"库里一个账号都没有"时按配置建，避免每次重启把配置账号又插一遍、
 *       覆盖掉管理员改过的密码。</li>
 *   <li><b>把历史行上的用户名改写成 userId</b>：M0–M5-2 的 {@code user_id} 存的是
 *       用户名（JWT subject 当时就是用户名），升级后不迁移会导致"登录进去会话全空"。</li>
 * </ol>
 *
 * <p>失败不阻断启动：身份引导出问题时，登录接口会给出更明确的错误，而整个服务
 * 起不来会让排障变难（连健康检查都没有）。</p>
 */
@Component
@Order(20)
public class UserBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(UserBootstrap.class);

    private final AidaProperties props;
    private final UserDirectory users;

    public UserBootstrap(AidaProperties props, UserDirectory users) {
        this.props = props;
        this.users = users;
    }

    @Override
    public void run(ApplicationArguments args) {
        AidaProperties.Auth.SingleUser single = props.getAuth().getSingleUser();
        if (!StringUtils.hasText(single.getUsername()) || !StringUtils.hasText(single.getPasswordHash())) {
            log.warn("未配置 single-user 账号，跳过身份引导");
            return;
        }
        boolean multiUser = "db".equalsIgnoreCase(props.getAuth().getMode());
        try {
            if (multiUser) {
                // 多用户模式也按配置**确保**这一个账号存在（按 username 幂等）：
                // 首次部署要有入口，而"库里已有别的账号"不代表配置账号存在。
                // 已存在时一个字段都不改——管理员在界面上改过的密码/角色/状态不能被重启覆盖。
                boolean existed = users.findByUsername(single.getUsername()).isPresent();
                SysUserEntity admin = users.bootstrapAdmin(single.getUsername(),
                        single.getPasswordHash(), single.getDisplayName(), single.getRole());
                log.info("身份引导完成：mode=db username={} userId={} role={} existed={}",
                        admin.getUsername(), admin.getId(), admin.getRole(), existed);
                return;
            }
            SysUserEntity admin = users.bootstrapAdmin(single.getUsername(), single.getPasswordHash(),
                    single.getDisplayName(), single.getRole());
            log.info("身份引导完成：mode=config username={} userId={} role={}",
                    admin.getUsername(), admin.getId(), admin.getRole());
        } catch (RuntimeException ex) {
            log.error("身份引导失败（服务继续启动）：{}", ex.toString());
        }
    }
}
