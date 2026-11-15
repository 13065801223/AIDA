package com.aida.common.softdelete;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * 业务表软删除的唯一入口（SPEC §6.1 + ADR-0002）。
 *
 * <p>为什么不直接用 MyBatis-Plus 的 {@code removeById}：它只把 del_status 置 1，
 * 无法同时写 del_by（谁删的），而"谁删的"正是软删相对归档的唯一价值所在。
 * 所以这里用显式 UPDATE 一次写两列，并把条件收敛成 {@code del_status = 0}，
 * 保证重复删除是幂等的（第二次 affected = 0）。</p>
 *
 * <p>表名只能来自 {@link SoftDeleteTable} 枚举，杜绝拼接注入。</p>
 */
@Service
public class SoftDeleteService {

    private static final Logger log = LoggerFactory.getLogger(SoftDeleteService.class);

    /** 系统触发（定时任务、级联清理）时的操作人标识。 */
    public static final String SYSTEM_OPERATOR = "SYSTEM";

    /** del_by 列宽 VARCHAR(26)，与 user_id（ULID）一致。 */
    private static final int MAX_OPERATOR_LENGTH = 26;

    private static final String ID_COLUMN = "id";

    private final NamedParameterJdbcTemplate jdbc;

    public SoftDeleteService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 软删除一行。
     *
     * @return 影响行数；0 表示目标行不存在或已被删除（调用方据此返回 404 / 幂等成功）
     */
    public int markDeleted(SoftDeleteTable table, String id, String operatorId) {
        if (!StringUtils.hasText(id)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "删除目标 id 不能为空");
        }
        String sql = "UPDATE " + table.tableName()
                + " SET del_status = 1, del_by = :operator"
                + " WHERE " + ID_COLUMN + " = :id AND del_status = 0";
        Map<String, Object> params = new HashMap<>(4);
        params.put("operator", normalizeOperator(operatorId));
        params.put("id", id);
        int affected = jdbc.update(sql, params);
        log.info("软删除 {}: id={}, operator={}, affected={}",
                table.tableName(), id, params.get("operator"), affected);
        return affected;
    }

    /**
     * 删除会话：软删 session + 级联软删其下所有 message，同一事务。
     *
     * <p>两条 UPDATE 都带 {@code del_status = 0} 条件，重复调用不会覆盖第一次的 del_by。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public SessionDeleteResult deleteSession(String sessionId, String operatorId) {
        if (!StringUtils.hasText(sessionId)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "sessionId 不能为空");
        }
        String operator = normalizeOperator(operatorId);

        int messages = markByParent("chat_message", "session_id", sessionId, operator);
        int session = markDeleted(SoftDeleteTable.CHAT_SESSION, sessionId, operator);
        if (session == 0) {
            // 会话不存在或已删：整体回滚，message 那条 UPDATE 也会被撤销
            throw new BizException(ErrorCode.BAD_REQUEST, "会话不存在或已删除：" + sessionId);
        }
        log.info("删除会话完成: sessionId={}, operator={}, messages={}", sessionId, operator, messages);
        return new SessionDeleteResult(sessionId, session, messages);
    }

    /**
     * 按外键列批量软删。列名只由本类内部常量传入，不接受外部输入。
     */
    private int markByParent(String tableName, String foreignKeyColumn, String parentId, String operator) {
        String sql = "UPDATE " + tableName
                + " SET del_status = 1, del_by = :operator"
                + " WHERE " + foreignKeyColumn + " = :parentId AND del_status = 0";
        Map<String, Object> params = new HashMap<>(4);
        params.put("operator", operator);
        params.put("parentId", parentId);
        return jdbc.update(sql, params);
    }

    private String normalizeOperator(String operatorId) {
        if (!StringUtils.hasText(operatorId)) {
            return SYSTEM_OPERATOR;
        }
        String trimmed = operatorId.trim();
        if (trimmed.length() > MAX_OPERATOR_LENGTH) {
            // 超长的不写入（会截断报错），退化成 SYSTEM 并留痕
            log.warn("operatorId 超过 {} 字符，按 SYSTEM 记录：{}", MAX_OPERATOR_LENGTH, trimmed);
            return SYSTEM_OPERATOR;
        }
        return trimmed;
    }

    /**
     * 会话删除结果：便于调用方回显"删了多少条消息"。
     */
    public record SessionDeleteResult(String sessionId, int sessionRows, int messageRows) {
    }
}
