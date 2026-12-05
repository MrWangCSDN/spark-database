package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.*;

/** A view of retained physical members, scoped to a locked daily header or a single archive snapshot. */
final class DuplicateKeys {
    record Group(long keyRef,String businessKey,JsonNode keys,long duplicateOriginCount,long duplicateDestinationCount,
                 long originSamples,long destinationSamples) {}
    record Page<T>(List<T> items,long page,int size,long total) {}
    record Groups(List<Group> items,long page,int size,long total,String filterId) {}
    record Detail(Group group,Page<DailyResultRepository.Sample> origin,Page<DailyResultRepository.Sample> destination,String filterId) {}
    record Sides(long origin,long destination) {}
    private record Counts(long ref,long origin,long destination) {}
    private final JdbcTemplate jdbc;
    private final MetadataSqlDialect dialect;
    private final ObjectMapper json;
    private final String from, number, filterId;
    private final List<Object> params;

    private DuplicateKeys(JdbcTemplate jdbc,MetadataSqlDialect dialect,ObjectMapper json,String from,List<Object> params,
                          String number,String filterId) {
        this.jdbc=jdbc;this.dialect=dialect;this.json=json;this.from=from;this.params=params;this.number=number;this.filterId=filterId;
    }

    static DuplicateKeys daily(JdbcTemplate jdbc,MetadataSqlDialect dialect,ObjectMapper json,long index,String date) {
        return new DuplicateKeys(jdbc,dialect,json,
            " FROM TSS_BCOMP_DTL_NEW r WHERE r.BCOMP_INDEX=? AND r.RESULT_DATE=? AND r.LINE_RESULT='5'",
            List.of(index,date),"r.SAMPLE_NO",null);
    }

    static DuplicateKeys archive(JdbcTemplate jdbc,MetadataSqlDialect dialect,ObjectMapper json,String table,String run,String filter,String view) {
        var from=new StringBuilder(" FROM ").append(table).append(" r");
        var params=new ArrayList<Object>();
        if(filter!=null) {
            from.append(" JOIN TSS_BCOMP_FILTER_DETAIL_NEW f ON f.FILTER_ID=? AND f.DIFF_NO=r.DIFF_NO");
            params.add(filter);
        }
        from.append(" WHERE r.RUN_ID=? AND r.LINE_RESULT='5'");
        params.add(run);
        if(filter!=null && !"all".equals(view)) {
            from.append(" AND f.EXCLUDED_FLAG=?");
            params.add("excluded".equals(view)?"1":"0");
        }
        return new DuplicateKeys(jdbc,dialect,json,from.toString(),params,"r.DIFF_NO",filter);
    }

    // MySQL-compatible metadata installations may have a case/accent-insensitive default collation.
    // A binary argument makes MySQL CONCAT return variable-length binary bytes on both sides of a comparison.
    private String exactKey(String expression) {
        return dialect.type()==MetadataDbType.GDB ? "CONCAT("+expression+",X'00')" : expression;
    }
    private static final String SIDE_COUNTS="COUNT(CASE WHEN r.PATTERN_ID='DUP_ORIGIN' THEN 1 END),"
        +"COUNT(CASE WHEN r.PATTERN_ID='DUP_DESTINATION' THEN 1 END)";
    private String countsSql() {return "SELECT MIN("+number+"),"+SIDE_COUNTS+from;}
    private static final RowMapper<Counts> COUNTS=(rs,n)->new Counts(rs.getLong(1),rs.getLong(2),rs.getLong(3));

    long writeMembers(DailyResultSummary header,DuplicateKeyWorkbook workbook) {
        String sql=selectSamples()+" ORDER BY "+exactKey("r.COMP_INDEX_STR")+","+number;
        // A forward-only cursor bounds client memory on both JDBC drivers.
        return jdbc.query(connection->{
            var statement=connection.prepareStatement(sql,java.sql.ResultSet.TYPE_FORWARD_ONLY,java.sql.ResultSet.CONCUR_READ_ONLY);
            statement.setFetchSize(dialect.type()==MetadataDbType.GDB
                && !connection.getMetaData().getDatabaseProductName().equals("H2") ? Integer.MIN_VALUE : 64);
            for(int i=0;i<params.size();i++)statement.setObject(i+1,params.get(i));
            return statement;
        },(org.springframework.jdbc.core.ResultSetExtractor<Long>)rs->{
            long count=0;
            var mapper=mapper();
            while(rs.next()) {workbook.member(header,mapper.mapRow(rs,0));count++;}
            return count;
        });
    }

    Sides sides() {
        return jdbc.queryForObject("SELECT "+SIDE_COUNTS+from,(rs,n)->new Sides(rs.getLong(1),rs.getLong(2)),params.toArray());
    }

    Groups groups(long page,int size) {
        String key=exactKey("r.COMP_INDEX_STR");
        long total=jdbc.queryForObject("SELECT COUNT(DISTINCT "+key+")"+from,Long.class,params.toArray());
        var sql=dialect.page(countsSql()+" GROUP BY "+key+" ORDER BY MIN("+number+")",Math.multiplyExact(page,size),size);
        var args=new ArrayList<>(params);args.addAll(sql.parameters());
        List<Counts> counts=jdbc.query(sql.sql(),COUNTS,args.toArray());
        if(counts.isEmpty())return new Groups(List.of(),page,size,total,filterId);
        args=new ArrayList<>(params);
        for(var c:counts)args.add(c.ref());
        var references=new HashMap<Long,DailyResultRepository.Sample>();
        for(var sample:jdbc.query(selectSamples()+" AND "+number+" IN ("+String.join(",",Collections.nCopies(counts.size(),"?"))+")",
                mapper(),args.toArray())) references.put(sample.sampleNo(),sample);
        var items=counts.stream().map(c->group(references.get(c.ref()),c)).toList();
        return new Groups(items,page,size,total,filterId);
    }

    Detail detail(long ref,long originPage,long destinationPage,int size) {
        var args=new ArrayList<>(params);args.add(ref);
        var representatives=jdbc.query(selectSamples()+" AND "+number+"=?",mapper(),args.toArray());
        if(representatives.isEmpty())throw missing();
        var sample=representatives.get(0);
        String match=" AND "+exactKey("r.COMP_INDEX_STR")+"="+exactKey("?");
        args=new ArrayList<>(params);args.add(sample.businessKey());
        Counts counts=jdbc.queryForObject(countsSql()+match,COUNTS,args.toArray());
        if(counts.ref()!=ref)throw missing();
        Group group=group(sample,counts);
        return new Detail(group,members(match,args,"DUP_ORIGIN",originPage,size,counts.origin()),
            members(match,args,"DUP_DESTINATION",destinationPage,size,counts.destination()),filterId);
    }

    private Page<DailyResultRepository.Sample> members(String match,List<Object> args,String side,long page,int size,long total) {
        if(Math.multiplyExact(page,size)>=total)return new Page<>(List.of(),page,size,total);
        var sql=dialect.page(selectSamples()+match+" AND r.PATTERN_ID=? ORDER BY "+number,page*size,size);
        var values=new ArrayList<>(args);values.add(side);values.addAll(sql.parameters());
        return new Page<>(jdbc.query(sql.sql(),mapper(),values.toArray()),page,size,total);
    }

    private String selectSamples() {return "SELECT r.COMP_INDEX_STR,r.DETAIL_JSON,"+number+from;}
    private RowMapper<DailyResultRepository.Sample> mapper() {
        return (rs,n)->{
            try {return new DailyResultRepository.Sample(rs.getString(1),RecordQuerySnapshot.read(json,rs.getString(2)),rs.getLong(3));}
            catch(java.io.IOException e){throw new java.sql.SQLException("重复键样本格式错误",e);}
        };
    }

    private Group group(DailyResultRepository.Sample sample,Counts counts) {
        if(sample==null)throw missing();
        JsonNode detail=sample.detail(),left=detail.path("duplicateOriginCount"),right=detail.path("duplicateDestinationCount");
        if(!left.isIntegralNumber() || !left.canConvertToLong() || !right.isIntegralNumber() || !right.canConvertToLong()
            || !detail.path("keys").isArray() || left.longValue()<counts.origin() || right.longValue()<counts.destination())
            throw ApiException.unprocessable("DUPLICATE_GROUP_INVALID","重复键样本缺少完整键或左右原始行数",null);
        return new Group(counts.ref(),sample.businessKey(),detail.get("keys"),left.longValue(),right.longValue(),counts.origin(),counts.destination());
    }

    static ApiException missing(){return ApiException.notFound("DUPLICATE_KEY_NOT_FOUND","当前结果版本中没有该重复键样本");}
}
