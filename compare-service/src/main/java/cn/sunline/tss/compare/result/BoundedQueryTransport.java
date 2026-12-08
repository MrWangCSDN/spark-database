package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.result.ReadOnlyRecordQuery.Family;
import cn.sunline.tss.compare.result.RecordQueryResponse.Column;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Caps values in the business database even when the JDBC driver buffers the entire result. */
final class BoundedQueryTransport {
    static final int MAX_ROWS = 100;
    static final int MAX_COLUMNS = 1000;
    static final int MAX_CELL_BYTES = 16 * 1024;
    static final int MAX_SIDE_BYTES = 1024 * 1024;

    private static final String ALIAS = "rq_transport";
    private static final int VALUE_BUDGET = MAX_SIDE_BYTES - 4096;

    private BoundedQueryTransport() {}

    record Plan(String sql,List<Column> columns,List<Integer> jdbcTypes,int fetchedRows,boolean hasClipFlag) {}

    private enum Shape { FIXED, TEXT, BINARY, CAST_TEXT }

    private record Field(Column column,int jdbcType,Shape shape,int fixedBytes) {
        boolean variable() { return shape!=Shape.FIXED; }
    }

    static Plan plan(String sql,Family family,String quote,ResultSetMetaData metadata) throws SQLException,QueryFailure {
        int width=metadata.getColumnCount();
        if (width<1 || width>MAX_COLUMNS) throw tooManyColumns();
        var fields=new ArrayList<Field>(width);
        var labels=new HashSet<String>();
        int fixedBytes=32+12*(width+1); // Row envelope, field lengths, and the clipping flag.
        int variable=0;
        for (int position=1;position<=width;position++) {
            var field=describe(family,metadata,position);
            String label=field.column().name();
            if (family==Family.MYSQL) label=label.toLowerCase(Locale.ROOT);
            if (!labels.add(label))
                throw new QueryFailure("QUERY_SQL_UNSUPPORTED","本次核对SQL的字段别名存在歧义");
            fields.add(field);
            fixedBytes+=field.fixedBytes();
            if (field.variable()) variable++;
        }

        // Reserve a full result window for drivers that prefetch all rows. Wide rows still get
        // every column, with a smaller preview budget or fewer rows and one extra for hasMore.
        int fetchedRows=Math.min(MAX_ROWS+1,VALUE_BUDGET/(fixedBytes+8*variable));
        if (fetchedRows<2) throw tooManyColumns();
        String inner=sql+family.rowLimit(fetchedRows);
        var columns=fields.stream().map(Field::column).toList();
        if (variable==0)
            return new Plan(inner,columns,fields.stream().map(Field::jdbcType).toList(),fetchedRows,false);

        int bytesPerVariable=Math.min(MAX_CELL_BYTES,(VALUE_BUDGET/fetchedRows-fixedBytes)/variable);
        var projection=new ArrayList<String>(width+1);
        var clipped=new ArrayList<String>(variable);
        var types=new ArrayList<Integer>(width);
        for (var field:fields) {
            String column=ALIAS+"."+identifier(quote,field.column().name());
            if (!field.variable()) {
                projection.add(column);
                types.add(field.jdbcType());
            } else {
                addPreview(family,field,column,bytesPerVariable,projection,clipped,types);
            }
        }
        projection.add("CASE WHEN "+String.join(" OR ",clipped)+" THEN 1 ELSE 0 END AS rq_clip");
        String bounded="SELECT "+String.join(",",projection)+" FROM ("+inner+") "+ALIAS;
        return new Plan(bounded,columns,List.copyOf(types),fetchedRows,true);
    }

    private static Field describe(Family family,ResultSetMetaData metadata,int position) throws SQLException,QueryFailure {
        int type=metadata.getColumnType(position);
        String typeName=metadata.getColumnTypeName(position);
        var column=new Column(metadata.getColumnLabel(position),typeName,false);
        int precision=metadata.getPrecision(position);
        if (column.name()==null || typeName==null) throw unsupportedType();
        String nativeType=typeName.toUpperCase(Locale.ROOT);
        return switch (type) {
            case Types.CHAR,Types.VARCHAR,Types.NCHAR,Types.NVARCHAR -> precision>0 && precision<=64
                ? new Field(column,type,Shape.FIXED,4*precision) : variable(column,type,Shape.TEXT);
            case Types.CLOB,Types.NCLOB -> variable(column,type,Shape.TEXT);
            case Types.LONGVARCHAR,Types.LONGNVARCHAR -> {
                if (family==Family.ORACLE && "LONG".equals(nativeType)) throw unsupportedType();
                yield variable(column,type,Shape.TEXT);
            }
            case Types.BINARY,Types.VARBINARY -> precision>0 && precision<=64
                ? new Field(column,type,Shape.FIXED,precision) : variable(column,type,Shape.BINARY);
            case Types.BLOB -> variable(column,type,Shape.BINARY);
            case Types.LONGVARBINARY -> {
                if (family==Family.ORACLE && "LONG RAW".equals(nativeType)) throw unsupportedType();
                yield variable(column,type,Shape.BINARY);
            }
            case Types.TINYINT,Types.SMALLINT,Types.INTEGER,Types.BIGINT,Types.BOOLEAN ->
                new Field(column,type,Shape.FIXED,32);
            case Types.REAL,Types.FLOAT,Types.DOUBLE,Types.DATE,Types.TIME,Types.TIMESTAMP,
                 Types.TIME_WITH_TIMEZONE,Types.TIMESTAMP_WITH_TIMEZONE ->
                new Field(column,type,Shape.FIXED,64);
            case Types.BIT -> {
                if (family==Family.MYSQL || "BOOL".equals(nativeType) || "BOOLEAN".equals(nativeType))
                    yield new Field(column,type,Shape.FIXED,64);
                yield variable(column,type,Shape.CAST_TEXT);
            }
            case Types.DECIMAL,Types.NUMERIC -> {
                int length=metadata.getColumnDisplaySize(position);
                if (precision>0 && precision<=64 && length>0 && length<=64)
                    yield new Field(column,type,Shape.FIXED,4*length);
                yield variable(column,type,Shape.CAST_TEXT);
            }
            case Types.SQLXML,Types.ARRAY,Types.OTHER -> {
                if (family==Family.ORACLE || (family!=Family.POSTGRES && type==Types.ARRAY))
                    throw unsupportedType();
                yield variable(column,type,Shape.CAST_TEXT);
            }
            default -> throw unsupportedType();
        };
    }

    private static Field variable(Column column,int jdbcType,Shape shape) {
        return new Field(column,jdbcType,shape,0);
    }

    private static void addPreview(Family family,Field field,String column,int bytes,
            List<String> projection,List<String> clipped,List<Integer> types) {
        if (field.shape()==Shape.BINARY) {
            int limit=Math.min(bytes,(MAX_CELL_BYTES-2)/2+1);
            if (family==Family.ORACLE) {
                limit=Math.min(limit,2_000);
                boolean lob=field.jdbcType()==Types.BLOB;
                String length=(lob?"DBMS_LOB.GETLENGTH(":"UTL_RAW.LENGTH(")+column+")";
                String preview=lob?"DBMS_LOB.SUBSTR("+column+","+limit+",1)"
                    :"UTL_RAW.SUBSTR("+column+",1,"+limit+")";
                projection.add(lob?preview:"CASE WHEN "+length+" > "+limit+" THEN "+preview+" ELSE "+column+" END");
                clipped.add(length+" > "+limit);
            } else {
                projection.add("SUBSTRING("+column+",1,"+limit+")");
                clipped.add("OCTET_LENGTH("+column+") > "+limit);
            }
            types.add(Types.VARBINARY);
            return;
        }

        if (field.shape()==Shape.CAST_TEXT) {
            String target=switch (family) {
                case POSTGRES -> "TEXT";
                case MYSQL -> "CHAR";
                case H2 -> "VARCHAR";
                case ORACLE -> "VARCHAR2(4000)";
            };
            column="CAST("+column+" AS "+target+")";
        }
        // Each returned character can occupy four UTF-8 bytes. Flag values only when the
        // original length exceeds the number of characters returned by the SQL slice.
        int limit=bytes/4;
        if (family==Family.ORACLE) {
            projection.add("SUBSTR("+column+",1,"+limit+")");
            clipped.add("LENGTH("+column+") > "+limit);
        } else {
            projection.add("SUBSTRING("+column+",1,"+limit+")");
            clipped.add("CHAR_LENGTH("+column+") > "+limit);
        }
        types.add(Types.VARCHAR);
    }

    static String identifier(String quote,String value) { return quote+value.replace(quote,quote+quote)+quote; }

    static QueryFailure tooManyColumns() {
        return new QueryFailure("QUERY_COLUMN_LIMIT","字段数量超过回查上限");
    }

    private static QueryFailure unsupportedType() {
        return new QueryFailure("QUERY_TYPE_UNSUPPORTED","此侧存在无法安全限制传输大小的字段类型");
    }
}
