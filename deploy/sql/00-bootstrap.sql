-- AIDA 数据库初始化（仅服务器 / 手工部署时执行）
--
-- 说明：
--   1. 本地 Docker 开发环境不需要执行本文件，compose 的 MYSQL_* 变量会自动建库建号。
--   2. 本文件只建「库 + 账号 + 授权」，不建业务表。
--   3. 业务表全部由 Flyway 迁移脚本创建（backend/src/main/resources/db/migration/mysql/），
--      不要手工建表，否则会和迁移版本号打架。
--   4. 两个账号的分工见文末「账号权限分离」段（ADR-0002）。
--
-- 用法：
--   mysql -h 127.0.0.1 -P 3306 -uroot -p < deploy/sql/00-bootstrap.sql
--   执行前把 CHANGE_ME_STRONG_PASSWORD 换成你的强密码。

CREATE DATABASE IF NOT EXISTS `aida`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

-- 只授该库权限，不给全局权限
CREATE USER IF NOT EXISTS 'aida'@'%' IDENTIFIED BY 'CHANGE_ME_STRONG_PASSWORD';
GRANT ALL PRIVILEGES ON `aida`.* TO 'aida'@'%';
FLUSH PRIVILEGES;

-- ---------------------------------------------------------------------------
-- 账号权限分离（ADR-0002）
--
-- 目标：应用账号不能做 DDL、不能物理删除业务数据；DDL 只留给迁移账号。
-- 日常请用 scripts/db-grants.ps1（或 .sh）执行同一套授权——那里会从 deploy/.env
-- 读真实密码，本文件只是手工部署时的一次性参考。
-- ---------------------------------------------------------------------------

-- 迁移账号：只给 Flyway 用，需要 DDL 权限
CREATE USER IF NOT EXISTS 'aida_migrator'@'%' IDENTIFIED BY 'CHANGE_ME_MIGRATOR_PASSWORD';
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'aida_migrator'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, DROP, REFERENCES
    ON `aida`.* TO 'aida_migrator'@'%';

-- 应用账号：撤销整库 DELETE，只保留增改查
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'aida'@'%';
GRANT SELECT, INSERT, UPDATE ON `aida`.* TO 'aida'@'%';

-- 白名单例外：仅 run_event 允许物理删除，供 30 天保留期清理
GRANT DELETE ON `aida`.`run_event` TO 'aida'@'%';

FLUSH PRIVILEGES;

-- 校验（应返回 utf8mb4 / utf8mb4_0900_ai_ci）
SELECT SCHEMA_NAME, DEFAULT_CHARACTER_SET_NAME, DEFAULT_COLLATION_NAME
FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'aida';
