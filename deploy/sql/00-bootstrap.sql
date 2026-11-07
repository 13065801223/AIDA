-- AIDA 数据库初始化（仅服务器 / 手工部署时执行）
--
-- 说明：
--   1. 本地 Docker 开发环境不需要执行本文件，compose 的 MYSQL_* 变量会自动建库建号。
--   2. 本文件只建「库 + 账号」，不建业务表。
--   3. 业务表全部由 Flyway 迁移脚本创建（backend/src/main/resources/db/migration/mysql/），
--      不要手工建表，否则会和迁移版本号打架。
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

-- 校验（应返回 utf8mb4 / utf8mb4_0900_ai_ci）
SELECT SCHEMA_NAME, DEFAULT_CHARACTER_SET_NAME, DEFAULT_COLLATION_NAME
FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'aida';
