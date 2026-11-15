package com.aida.run;

import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * run_event 保留期清理。
 *
 * <p><b>这是全仓库唯一允许物理删除业务数据的地方</b>（ADR-0002 白名单第 1 项）。
 * 理由：run_event 是纯事件流，量随 token 增长，长期保留会让库膨胀；而它本身没有
 * "用户想恢复"的语义（恢复靠 session/message，不靠事件帧）。</p>
 *
 * <p>清理是幂等的、按时间切片：{@code WHERE created_at < 截止时间}，
 * 单条 SQL 完成，两个方言都支持（不用 LIMIT，SQLite 的 DELETE LIMIT 需编译开关）。</p>
 */
@Component
public class RunEventCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(RunEventCleanupJob.class);

    private final JdbcTemplate jdbcTemplate;
    private final AidaProperties props;

    public RunEventCleanupJob(JdbcTemplate jdbcTemplate, AidaProperties props) {
        this.jdbcTemplate = jdbcTemplate;
        this.props = props;
    }

    @Scheduled(cron = "${aida.retention.run-event-cleanup-cron:0 30 3 * * *}")
    public void purgeExpired() {
        int retentionDays = props.getRetention().getRunEventDays();
        if (retentionDays <= 0) {
            log.warn("run_event 保留天数配置为 {}，跳过清理", retentionDays);
            return;
        }
        LocalDateTime cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(retentionDays);
        try {
            int deleted = jdbcTemplate.update("DELETE FROM run_event WHERE created_at < ?", cutoff);
            if (deleted > 0) {
                log.info("run_event 过期清理完成：{} 行，截止 {}", deleted, cutoff);
            } else {
                log.debug("run_event 无过期数据，截止 {}", cutoff);
            }
        } catch (Exception ex) {
            // 清理失败不能影响主流程（比如应用账号没有 DELETE 权限时会走到这里）
            log.warn("run_event 过期清理失败：{}", ex.toString());
        }
    }
}
