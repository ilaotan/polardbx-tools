package worker.ddl;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLCreateTableStatement;
import com.alibaba.druid.sql.ast.statement.SQLPrimaryKey;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLTableElement;
import com.alibaba.druid.util.JdbcConstants;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PolarDB-X DDL 到 MySQL DDL 的转换器.
 * <p>
 * 采用两阶段 pipeline 策略：
 * <ol>
 *   <li>Phase 1（正则）：清理 Druid 解析器无法识别的 PolarDB-X 特有语法</li>
 *   <li>Phase 2（AST）：使用 Druid SQL Parser 进行结构化的通用转换（如复合主键精简）</li>
 * </ol>
 * Phase 2 解析失败时自动回退到正则方式。
 *
 * @author batch-tool
 */
public final class DdlConverter {

    private static final Logger logger = LoggerFactory.getLogger(DdlConverter.class);

    // ==================== Phase 1 正则模式 ====================

    /** 独立的 PARTITION BY KEY(...) 行 */
    private static final Pattern PARTITION_BY_KEY_LINE =
            Pattern.compile("(?m)^\\s*PARTITION\\s+BY\\s+KEY\\s*\\([^)]*\\)\\s*$");

    /** PARTITION 子句后紧跟逗号（非最后一条索引） */
    private static final Pattern PARTITION_WITH_COMMA =
            Pattern.compile("\\s*PARTITION\\b[^,]*,", Pattern.DOTALL);

    /** PARTITION 子句不带逗号（最后一条索引），匹配到下一个索引或列定义 */
    private static final Pattern PARTITION_WITHOUT_COMMA =
            Pattern.compile("\\s*PARTITION\\b.*\\n\\s*.*?\\n", Pattern.DOTALL);

    /** PARTITIONS N */
    private static final Pattern PARTITIONS_NUM =
            Pattern.compile("\\s+PARTITIONS\\s+\\d+");

    /** 独立的 LOCAL 行 */
    private static final Pattern LOCAL_STANDALONE =
            Pattern.compile("(?m)^\\s*LOCAL\\s*$");

    /** EXPIRE AFTER N */
    private static final Pattern EXPIRE_AFTER =
            Pattern.compile("(?m)^\\s*EXPIRE\\s+AFTER\\s+\\d+\\s*$");

    /** PRE ALLOCATE N */
    private static final Pattern PRE_ALLOCATE =
            Pattern.compile("(?m)^\\s*PRE\\s+ALLOCATE\\s+\\d+\\s*$");

    /** PIVOTDATE ... */
    private static final Pattern PIVOTDATE =
            Pattern.compile("(?m)^\\s*PIVOTDATE\\s+[^;\\n]+\\s*$");

    /** COVERING 子句（仅移除 COVERING(...)，保留同行其余内容） */
    private static final Pattern COVERING_CLAUSE =
            Pattern.compile("\\s*COVERING\\s*\\([^)]*\\)");

    // ==================== Phase 2 fallback 正则 ====================

    /** 复合主键：PRIMARY KEY (`col1`, `col2`[, ...]) - 跨行匹配 */
    private static final Pattern COMPOSITE_PK =
            Pattern.compile(
                    "PRIMARY\\s+KEY\\s*\\(\\s*(`[^`]+`)\\s*,\\s*`[^`]+`[^)]*\\)",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private DdlConverter() {
        // 工具类，禁止实例化
    }

    /**
     * 将 PolarDB-X 建表语句转换为 MySQL 兼容的建表语句.
     *
     * @param polarDbXDdl SHOW CREATE TABLE 返回的原始 DDL
     * @return MySQL 兼容的 DDL
     */
    public static String convertToMysqlDdl(String polarDbXDdl) {
        // Phase 1: 正则清理 PolarDB-X 特有语法
        String cleaned = cleanupPolarDbXSyntax(polarDbXDdl);

        // Phase 2: Druid AST 处理通用主键精简
        try {
            cleaned = reducePrimaryKeyWithAst(cleaned);
        } catch (Exception e) {
            logger.warn("Druid AST 处理失败，回退到正则方式: {}", e.getMessage());
            cleaned = reducePrimaryKeyWithRegex(cleaned);
        }

        return cleaned;
    }

    // ==================== Phase 1 ====================

    /**
     * 使用正则清理 Druid 解析器无法处理的 PolarDB-X 特有语法.
     */
    static String cleanupPolarDbXSyntax(String ddl) {
        // 0. 优先处理含嵌套括号的 PolarDB-X 特有语法（正则无法可靠处理）
        ddl = removeClusteredColumnarIndex(ddl);
        ddl = removeTtlBlock(ddl);

        // 1. 移除 GLOBAL INDEX 整块定义（PolarDB-X 特有，不转换为 MySQL KEY）
        ddl = removeGlobalIndex(ddl);

        // 2. 关键字替换：LOCAL KEY → KEY
        ddl = ddl.replace("LOCAL KEY", "KEY");

        // 3. 移除索引定义内的 PARTITION BY KEY(...) 独立行
        ddl = PARTITION_BY_KEY_LINE.matcher(ddl).replaceAll("");

        // 4. 移除索引定义内的 PARTITION 子句（带逗号的情况）
        ddl = PARTITION_WITH_COMMA.matcher(ddl).replaceAll(",");

        // 5. 移除索引定义内的 PARTITION 子句（不带逗号，最后一条索引）
        ddl = PARTITION_WITHOUT_COMMA.matcher(ddl).replaceAll("\n");

        // 6. 再次清理可能残留的 PARTITION BY KEY(...)
        ddl = PARTITION_BY_KEY_LINE.matcher(ddl).replaceAll("");

        // 7. 截断方式移除表级别的 PARTITION BY 和 SINGLE（最可靠）
        ddl = StringUtils.substringBeforeLast(ddl, "PARTITION BY");
        ddl = StringUtils.substringBeforeLast(ddl, "SINGLE");

        // 8. 移除 PARTITIONS N
        ddl = PARTITIONS_NUM.matcher(ddl).replaceAll("");

        // 9. 移除独立的 LOCAL / EXPIRE AFTER / PRE ALLOCATE / PIVOTDATE 行
        ddl = LOCAL_STANDALONE.matcher(ddl).replaceAll("");
        ddl = EXPIRE_AFTER.matcher(ddl).replaceAll("");
        ddl = PRE_ALLOCATE.matcher(ddl).replaceAll("");
        ddl = PIVOTDATE.matcher(ddl).replaceAll("");

        // 10. 移除 COVERING 子句
        ddl = COVERING_CLAUSE.matcher(ddl).replaceAll("");

        return ddl;
    }

    // ==================== Phase 1 辅助方法 ====================

    /**
     * 移除 CLUSTERED COLUMNAR INDEX 定义及关联的分区列表.
     * <p>
     * 语法示例：
     * <pre>{@code
     *   CLUSTERED COLUMNAR INDEX `idx_name` (`col`)
     *     PARTITION BY RANGE COLUMNS(`col`)
     *     ( PARTITION `p1` VALUES LESS THAN (...) ENGINE = Columnar,
     *       PARTITION `pmax` VALUES LESS THAN (MAXVALUE) ENGINE = Columnar),
     * }</pre>
     * 使用括号计数来定位分区列表的结束位置，处理 VALUES LESS THAN 中的嵌套括号。
     */
    static String removeClusteredColumnarIndex(String ddl) {
        int startIdx = 0;
        while ((startIdx = ddl.indexOf("CLUSTERED COLUMNAR INDEX", startIdx)) >= 0) {
            // 找到 PARTITION BY RANGE COLUMNS 的位置
            int rangeIdx = ddl.indexOf("PARTITION BY RANGE COLUMNS", startIdx);
            if (rangeIdx < 0) {
                // 没有 RANGE COLUMNS 分区，移除整行及后续逗号
                int lineEnd = ddl.indexOf('\n', startIdx);
                if (lineEnd < 0) lineEnd = ddl.length();
                int commaIdx = ddl.indexOf(',', lineEnd);
                int endIdx = commaIdx >= 0 ? commaIdx + 1 : lineEnd;
                ddl = ddl.substring(0, startIdx) + ddl.substring(endIdx);
                continue;
            }

            // 跳过 RANGE COLUMNS 列名部分的括号：PARTITION BY RANGE COLUMNS(`col`)
            int rangeParen = ddl.indexOf('(', rangeIdx);
            if (rangeParen < 0) break;
            int afterRange = indexAfterBalancedParens(ddl, rangeParen);
            if (afterRange < 0) break;

            // 找到分区列表开始的 '('
            int partitionOpen = ddl.indexOf('(', afterRange);
            if (partitionOpen < 0) break;

            // 跳过整个分区列表（含嵌套 VALUES LESS THAN (...) 的括号）
            int partitionClose = indexAfterBalancedParens(ddl, partitionOpen);
            if (partitionClose < 0) break;

            // 跳过尾随逗号及空白
            int endIdx = partitionClose;
            while (endIdx < ddl.length()) {
                char c = ddl.charAt(endIdx);
                if (c == ',' || c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    endIdx++;
                } else {
                    break;
                }
            }

            ddl = ddl.substring(0, startIdx) + ddl.substring(endIdx);
            // startIdx 不动，继续在相同位置检查（因为内容已被移除）
        }
        return ddl;
    }

    /**
     * 移除 TTL = TTL_DEFINITION(...) 块.
     * <p>
     * TTL 块内含嵌套括号（COND_EXPR(...)、INTERVAL(...) 等），
     * 使用括号计数找到 TTL_DEFINITION 后第一个 '(' 对应的匹配 ')'。
     */
    static String removeTtlBlock(String ddl) {
        int ttlIdx = ddl.indexOf("TTL = TTL_DEFINITION");
        if (ttlIdx < 0) {
            return ddl;
        }

        // 找到 TTL_DEFINITION 后的 '('
        int openParen = ddl.indexOf('(', ttlIdx);
        if (openParen < 0) {
            return ddl;
        }

        // 括号计数找到匹配的 ')'
        int closeIdx = indexAfterBalancedParens(ddl, openParen);
        if (closeIdx < 0) {
            return ddl;
        }

        // 跳过尾随空白
        while (closeIdx < ddl.length() && Character.isWhitespace(ddl.charAt(closeIdx))) {
            closeIdx++;
        }

        return ddl.substring(0, ttlIdx) + ddl.substring(closeIdx);
    }

    /**
     * 移除 GLOBAL INDEX 整块定义.
     * <p>
     * PolarDB-X 的 GLOBAL INDEX 是全局二级索引，MySQL 中无对应概念，
     * 直接移除整个索引定义（从 GLOBAL INDEX 到索引末尾的逗号及后续空白）。
     */
    static String removeGlobalIndex(String ddl) {
        while (true) {
            int startIdx = ddl.indexOf("GLOBAL INDEX");
            if (startIdx < 0) {
                break;
            }

            // 找到索引定义末尾的逗号
            int commaIdx = ddl.indexOf(',', startIdx);
            if (commaIdx < 0) {
                break;
            }

            // 跳过逗号及后续空白/换行
            int endIdx = commaIdx + 1;
            while (endIdx < ddl.length()) {
                char c = ddl.charAt(endIdx);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    endIdx++;
                } else {
                    break;
                }
            }

            ddl = ddl.substring(0, startIdx) + ddl.substring(endIdx);
        }
        return ddl;
    }

    /**
     * 从 startPos 处的 '(' 开始，使用括号计数找到匹配的 ')' 之后的位置.
     *
     * @param ddl      DDL 字符串
     * @param startPos '(' 字符所在位置
     * @return 匹配的 ')' 之后的位置（即 substring 可以直接用的 end index）；
     *         如果 startPos 处不是 '(' 或括号不匹配则返回 -1
     */
    private static int indexAfterBalancedParens(String ddl, int startPos) {
        if (startPos < 0 || startPos >= ddl.length() || ddl.charAt(startPos) != '(') {
            return -1;
        }
        int depth = 1;
        int pos = startPos + 1;
        while (pos < ddl.length() && depth > 0) {
            char c = ddl.charAt(pos);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            pos++;
        }
        return depth == 0 ? pos : -1;
    }

    // ==================== Phase 2 ====================

    /**
     * 使用 Druid SQL Parser 将复合主键精简为只保留第一列.
     * <p>
     * 相比硬编码具体列名的方式，此方法通用处理所有复合主键场景。
     */
    static String reducePrimaryKeyWithAst(String ddl) {
        List<SQLStatement> stmts = SQLUtils.parseStatements(ddl, JdbcConstants.MYSQL);
        if (stmts.isEmpty()) {
            return ddl;
        }

        SQLStatement stmt = stmts.get(0);
        if (!(stmt instanceof SQLCreateTableStatement)) {
            return ddl;
        }

        SQLCreateTableStatement createTable = (SQLCreateTableStatement) stmt;
        boolean modified = false;

        for (SQLTableElement element : createTable.getTableElementList()) {
            if (element instanceof SQLPrimaryKey) {
                SQLPrimaryKey pk = (SQLPrimaryKey) element;
                List<SQLSelectOrderByItem> columns = pk.getColumns();
                if (columns.size() > 1) {
                    SQLSelectOrderByItem firstCol = columns.get(0);
                    columns.clear();
                    columns.add(firstCol);
                    modified = true;
                }
            }
        }

        if (modified) {
            return SQLUtils.toMySqlString(createTable);
        }
        return ddl;
    }

    /**
     * Phase 2 fallback：正则方式精简复合主键.
     * <p>
     * 匹配 PRIMARY KEY (`col1`, `col2`[, ...]) 格式，只保留第一列。
     * 支持跨行定义。
     */
    static String reducePrimaryKeyWithRegex(String ddl) {
        Matcher matcher = COMPOSITE_PK.matcher(ddl);
        if (!matcher.find()) {
            return ddl;
        }

        StringBuffer sb = new StringBuffer();
        matcher.reset(); // 重置以便重新匹配

        while (matcher.find()) {
            String firstCol = matcher.group(1);
            matcher.appendReplacement(sb, "PRIMARY KEY (" + firstCol + ")");
        }
        matcher.appendTail(sb);

        return sb.toString();
    }
}
