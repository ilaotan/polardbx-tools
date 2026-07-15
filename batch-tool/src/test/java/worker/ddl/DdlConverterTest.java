package worker.ddl;

import org.junit.Test;

/**
 * DdlConverter 单元测试 - 验证 PolarDB-X DDL 到 MySQL DDL 的转换.
 */
public class DdlConverterTest {

    @Test
    public void testComplexDdl() {
        String polarDbXDdl = "CREATE TABLE `xxxxxxxxxxx` ( \n" +
                " \t `Id` varchar(32) NOT NULL DEFAULT '' COMMENT '主键', \n" +
                " \t `VehicleId` varchar(32) NOT NULL DEFAULT '' COMMENT '车辆ID', \n" +
                " \t `UserId` varchar(32) NOT NULL DEFAULT '' COMMENT '用户ID', \n" +
                " \t `archive_date` datetime NOT NULL DEFAULT '2099-01-01 00:00:00', \n" +
                " \t PRIMARY KEY (`Id`), \n" +
                " \t CLUSTERED COLUMNAR INDEX `arctmp_parkingorderinto_oss` (`archive_date`) \n" +
                " \t \t PARTITION BY RANGE COLUMNS(`archive_date`) \n" +
                " \t \t ( \n" +
                " \t \t  PARTITION `p20260601` VALUES LESS THAN ('2026-06-01 00:00:00') ENGINE = Columnar, \n" +
                " \t \t  PARTITION `p20260701` VALUES LESS THAN ('2026-07-01 00:00:00') ENGINE = Columnar, \n" +
                " \t \t  PARTITION `pmax` VALUES LESS THAN (MAXVALUE) ENGINE = Columnar), \n" +
                " \t GLOBAL INDEX `g_i_closedparkingorderid` (`closedparkingorderid`) COVERING (`archive_date`) \n" +
                " \t \t PARTITION BY KEY(`ClosedParkingOrderId`) \n" +
                " \t \t PARTITIONS 32, \n" +
                " \t KEY `ParkingLotInfoId_IDX` USING BTREE (`ParkingLotInfoId`), \n" +
                " \t KEY `VehicleId_IDX` USING BTREE (`VehicleId`), \n" +
                " \t KEY `idx_archive_date` (`archive_date`) \n" +
                ") ENGINE = InnoDB DEFAULT CHARSET = utf8 TTL = TTL_DEFINITION ( TTL_ENABLE = 'ON', TTL_EXPR = `archive_date` EXPIRE AFTER 25 MONTH TIMEZONE '+08:00', TTL_JOB = CRON '0 0 2 */1 * ? *', TTL_FILTER = COND_EXPR ( `archive_date` < '2099-01-01 00:00:00' ) , ARCHIVE_TABLE_PRE_ALLOCATE = 3 ) \n" +
                " PARTITION BY KEY(`Id`) \n" +
                " PARTITIONS 32;";

        String result = DdlConverter.convertToMysqlDdl(polarDbXDdl);

        System.out.println("=== 转换结果 ===");
        System.out.println(result);
        System.out.println("=== 结束 ===");

        // 验证：不应包含 PolarDB-X 特有语法
        org.junit.Assert.assertFalse("不应包含 CLUSTERED COLUMNAR INDEX", result.contains("CLUSTERED COLUMNAR INDEX"));
        org.junit.Assert.assertFalse("不应包含 GLOBAL INDEX", result.contains("GLOBAL INDEX"));
        org.junit.Assert.assertFalse("不应包含 g_i_closedparkingorderid（GLOBAL INDEX 应整块移除）", result.contains("g_i_closedparkingorderid"));
        org.junit.Assert.assertFalse("不应包含 COVERING", result.contains("COVERING"));
        org.junit.Assert.assertFalse("不应包含 PARTITION BY", result.contains("PARTITION BY"));
        org.junit.Assert.assertFalse("不应包含 TTL_DEFINITION", result.contains("TTL_DEFINITION"));
        org.junit.Assert.assertFalse("不应包含 EXPIRE AFTER", result.contains("EXPIRE AFTER"));
        org.junit.Assert.assertFalse("不应包含 PARTITIONS", result.contains("PARTITIONS"));
        org.junit.Assert.assertFalse("不应包含 Columnar", result.contains("Columnar"));

        // 验证：应包含 MySQL 标准语法
        org.junit.Assert.assertTrue("应包含 CREATE TABLE", result.contains("CREATE TABLE"));
        org.junit.Assert.assertTrue("应包含 PRIMARY KEY", result.contains("PRIMARY KEY"));
        org.junit.Assert.assertTrue("应包含 KEY", result.contains("KEY"));
    }

    @Test
    public void testSimpleDdl() {
        String polarDbXDdl = "CREATE TABLE `test` (\n" +
                "  `id` bigint(20) NOT NULL,\n" +
                "  `name` varchar(100) DEFAULT NULL,\n" +
                "  PRIMARY KEY (`id`)\n" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;";

        String result = DdlConverter.convertToMysqlDdl(polarDbXDdl);

        System.out.println("=== 简单DDL转换结果 ===");
        System.out.println(result);

        org.junit.Assert.assertTrue("应包含 CREATE TABLE", result.contains("CREATE TABLE"));
        org.junit.Assert.assertTrue("应包含 PRIMARY KEY", result.contains("PRIMARY KEY"));
    }
}
