package cn.sunline.tss.tssveri.spark;

import org.apache.spark.sql.Row;
import org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Resolves configured fields against the actual JDBC query projection. */
final class QueryFieldResolver {
    private static final Pattern DIAGNOSTIC_IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{Nd}_]{0,63}");

    private QueryFieldResolver() {}

    record Column(String label,int jdbcType,String typeName) {}
    record Resolution(List<Row> fields,List<Column> columns) {}

    static List<Row> resolve(Connection connection,String source,List<Row> fields,String sideIndex,
                             String sideDescription,boolean matchByName) throws SQLException {
        return resolveProjection(connection,source,fields,sideIndex,sideDescription,matchByName).fields();
    }

    static Resolution resolveProjection(Connection connection,String source,List<Row> fields,String sideIndex,
                                        String sideDescription,boolean matchByName) throws SQLException {
        Map<String,Integer> positions=new HashMap<>();
        Set<String> ambiguous=new HashSet<>();
        List<Column> columns=new ArrayList<>();
        try(var statement=connection.createStatement();var result=statement.executeQuery("SELECT * FROM "+source+" WHERE 1=0")) {
            ResultSetMetaData metadata=result.getMetaData();
            int columnCount=metadata.getColumnCount();
            for(int index=1;index<=columnCount;index++) {
                String label=metadata.getColumnLabel(index);
                columns.add(new Column(label,metadata.getColumnType(index),metadata.getColumnTypeName(index)));
                String normalizedLabel=normalized(label);
                if(positions.putIfAbsent(normalizedLabel,index)!=null) ambiguous.add(normalizedLabel);
            }
        }
        int columnCount=columns.size();
        if(columnCount==0) throw failure(sideDescription,"","SQL结果没有输出字段");
        if(matchByName && !ambiguous.isEmpty()) {
            String duplicate=ambiguous.stream().sorted().findFirst().orElseThrow();
            throw failure(sideDescription,duplicate,"SQL结果字段名重复");
        }
        Set<String> configuredNames=new HashSet<>();
        Set<Integer> configuredPositions=new HashSet<>();
        List<Row> resolved=new ArrayList<>(fields.size());
        for(Row field:fields) {
            String name=field.getAs("FIELD_NAME");
            String normalizedName=normalized(name);
            if(normalizedName.isEmpty()) throw failure(sideDescription,"","配置字段名为空");
            if(matchByName && !configuredNames.add(normalizedName)) throw failure(sideDescription,name,"配置字段名重复");
            int position;
            if(matchByName) {
                Integer actual=positions.get(normalizedName);
                if(actual==null) throw failure(sideDescription,name,"SQL结果缺少配置字段");
                position=actual;
            } else {
                Object raw=field.getAs(sideIndex);
                try {
                    position=new BigDecimal(String.valueOf(raw)).intValueExact();
                } catch(NumberFormatException | ArithmeticException error) {
                    throw failure(sideDescription,name,"字段位置必须为正整数");
                }
                if(position<1 || position>columnCount) throw failure(sideDescription,name,"字段位置超出SQL结果列范围（1至"+columnCount+"）");
                if(!configuredPositions.add(position)) throw failure(sideDescription,name,"字段位置重复");
            }
            Object[] values=new Object[field.size()];
            for(int index=0;index<values.length;index++) values[index]=field.get(index);
            int positionIndex=field.fieldIndex(sideIndex);
            var positionType=field.schema().fields()[positionIndex].dataType();
            if(positionType.equals(DataTypes.LongType)) values[positionIndex]=(long)position;
            else if(positionType instanceof DecimalType) values[positionIndex]=BigDecimal.valueOf(position);
            else values[positionIndex]=position;
            resolved.add(new GenericRowWithSchema(values,field.schema()));
        }
        return new Resolution(List.copyOf(resolved),List.copyOf(columns));
    }

    private static String normalized(String name) {
        return name==null?"":name.trim().toLowerCase(Locale.ROOT);
    }

    private static FieldResolutionException failure(String side,String field,String cause) {
        // JDBC can return an entire SQL expression as the label of an unaliased column.
        String label = field.isEmpty() || DIAGNOSTIC_IDENTIFIER.matcher(field).matches() ? field : "已隐藏";
        return new FieldResolutionException(side+"字段["+label+"]："+cause);
    }

    static final class FieldResolutionException extends IllegalArgumentException {
        FieldResolutionException(String message) { super(message); }
    }
}
