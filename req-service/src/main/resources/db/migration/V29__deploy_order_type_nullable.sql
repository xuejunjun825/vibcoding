-- r52：order_type 允许 NULL，语义是「旧形态发布单」。
--
-- 为什么不在 V28 里就写成 NULL：V28 建列时把缺省值设成 PROD_RELEASE，是为了让**已存在**的行
-- 有确定的类型（库存数据要么是生产单、要么按生产单处理）。但「新单未传 orderType」不能同样
-- 默认成 PROD_RELEASE——那样所有老脚本/老夹具创建的单据都会被 r52 的 R1/R2/R3/R4 拦死
-- （实测：platform-verify 与 negative 的发布单夹具在 R1 就被 400 INVALID_TARGET_ENV 拦下）。
-- 因此拆成两步：V28 给库存行落默认值，V29 把列放宽为 NULL，新单是否带类型由调用方决定
-- （前端一律显式传 orderType；不传 = legacy，跳过 R1–R4，审批继续走 REQ_DEPLOY）。
SET @ddl := (SELECT IF(COUNT(*) > 0,
    'ALTER TABLE `deploy_order` MODIFY COLUMN `order_type` VARCHAR(20) NULL DEFAULT NULL',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order'
    AND COLUMN_NAME = 'order_type' AND IS_NULLABLE = 'NO');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;
