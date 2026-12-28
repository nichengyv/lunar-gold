package com.capsule.agentkey.config;

import org.hibernate.community.dialect.SQLiteDialect;

import java.sql.Types;

/**
 * 项目使用的 SQLite 方言：在 Hibernate 7 社区 SQLiteDialect 上补齐整数类型的等价判断。
 *
 * <p>SQLite 只有 64 位 INTEGER 存储，实体的 Long 主键由 {@code INTEGER PRIMARY KEY} 自增承担；
 * 但 Hibernate 7.4 的 {@code Dialect.equivalentTypes(BIGINT, INTEGER)} 因方向性判断返回 false，
 * 会让 {@code ddl-auto=validate} 在实际列类型为 INTEGER、映射类型为 Long 时误报类型不匹配。
 * 这里把整数家族视为等价，保留社区方言其余全部行为。</p>
 */
public class SqliteDialect extends SQLiteDialect {

    @Override
    public boolean equivalentTypes(int typeCode1, int typeCode2) {
        if (isIntegral(typeCode1) && isIntegral(typeCode2)) {
            return true;
        }
        return super.equivalentTypes(typeCode1, typeCode2);
    }

    private static boolean isIntegral(int typeCode) {
        return switch (typeCode) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> true;
            default -> false;
        };
    }
}
