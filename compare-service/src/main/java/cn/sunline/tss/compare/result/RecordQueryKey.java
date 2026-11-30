package cn.sunline.tss.compare.result;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Locale;

record RecordQueryKey(String type, String raw, Kind kind, Object value) {
    private enum Kind {
        TEXT, SMALLINT, INTEGER, BIGINT, DECIMAL, REAL, DOUBLE, BOOLEAN, DATE
    }

    static RecordQueryKey from(RecordQuerySnapshot.Column column, String raw) throws QueryFailure {
        Kind kind = kind(column);
        try {
            Object value = raw==null ? null : switch (kind) {
                case TEXT -> raw;
                case SMALLINT -> Short.valueOf(raw);
                case INTEGER -> Integer.valueOf(raw);
                case BIGINT -> Long.valueOf(raw);
                case DECIMAL -> decimalValue(raw);
                case REAL -> finiteFloat(raw);
                case DOUBLE -> finiteDouble(raw);
                case BOOLEAN -> booleanValue(raw);
                case DATE -> LocalDate.parse(raw);
            };
            return new RecordQueryKey(column.typeName(),raw,kind,value);
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw QueryFailure.unsupportedKeyType();
        }
    }

    void bind(PreparedStatement statement,int index) throws SQLException {
        switch (kind) {
            case TEXT -> statement.setString(index,(String)value);
            case SMALLINT -> statement.setShort(index,(Short)value);
            case INTEGER -> statement.setInt(index,(Integer)value);
            case BIGINT -> statement.setLong(index,(Long)value);
            case DECIMAL -> statement.setBigDecimal(index,(BigDecimal)value);
            case REAL -> statement.setFloat(index,(Float)value);
            case DOUBLE -> statement.setDouble(index,(Double)value);
            case BOOLEAN -> statement.setBoolean(index,(Boolean)value);
            case DATE -> statement.setObject(index,(LocalDate)value,Types.DATE);
        }
    }

    void requireCompatible(RecordQuerySnapshot.Column physicalColumn) throws QueryFailure {
        // An explicit alias may originate from a cast. Avoid relying on implicit database coercion.
        if (kind(physicalColumn)!=kind) throw QueryFailure.unsupportedKeyType();
    }

    RecordQueryResponse.Parameter parameter() { return new RecordQueryResponse.Parameter(type,raw); }

    private static Kind kind(RecordQuerySnapshot.Column column) throws QueryFailure {
        String type = column.typeName().toUpperCase(Locale.ROOT);
        if (type.contains("UNSIGNED") || type.contains("TIME ZONE") || type.contains("TIMESTAMPTZ"))
            throw QueryFailure.unsupportedKeyType();
        return switch (column.jdbcType()) {
            case Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR -> Kind.TEXT;
            case Types.TINYINT, Types.SMALLINT -> Kind.SMALLINT;
            case Types.INTEGER -> Kind.INTEGER;
            case Types.BIGINT -> Kind.BIGINT;
            case Types.NUMERIC, Types.DECIMAL -> Kind.DECIMAL;
            case Types.REAL -> Kind.REAL;
            case Types.FLOAT, Types.DOUBLE -> Kind.DOUBLE;
            case Types.BOOLEAN -> Kind.BOOLEAN;
            case Types.BIT -> {
                if (!"BOOL".equals(type) && !"BOOLEAN".equals(type) && !"BIT".equals(type))
                    throw QueryFailure.unsupportedKeyType();
                yield Kind.BOOLEAN;
            }
            case Types.DATE -> Kind.DATE;
            // Spark stringification is not a transport for LOBs, binary, arrays, or time zones.
            default -> throw QueryFailure.unsupportedKeyType();
        };
    }

    private static BigDecimal decimalValue(String raw) {
        BigDecimal value=new BigDecimal(raw);
        if (value.precision()>1000 || Math.abs((long)value.scale())>1024) throw new IllegalArgumentException();
        return value;
    }

    private static float finiteFloat(String raw) {
        float value = Float.parseFloat(raw);
        if (!Float.isFinite(value) || !Float.toString(value).equals(raw)) throw new IllegalArgumentException();
        return value;
    }

    private static double finiteDouble(String raw) {
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value) || !Double.toString(value).equals(raw)) throw new IllegalArgumentException();
        return value;
    }

    private static boolean booleanValue(String raw) {
        return switch (raw) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException();
        };
    }
}
