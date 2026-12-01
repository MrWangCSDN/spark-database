package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.ControlPlaneLock;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.api.PageResult;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import java.util.*;

@Service
class DifferenceRules {
    record Draft(String name,String conditionSql,String action,List<String> fields,Boolean enabled,
                 @JsonDeserialize(contentUsing=PositiveLong.class) List<Long> configurationIds,
                 @JsonDeserialize(using=PositiveLong.class) Long version) {}

    static final class PositiveLong extends JsonDeserializer<Long> {
        @Override public Long deserialize(JsonParser parser,DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT))
                return context.reportInputMismatch(Long.class,"配置编号和版本必须为正整数");
            long value=parser.getLongValue();
            if (value<=0) return context.reportInputMismatch(Long.class,"配置编号和版本必须为正整数");
            return value;
        }
    }
    record Validation(boolean valid,List<String> referencedFields) {}
    private record Checked(String name,String condition,String action,List<String> targets,boolean enabled,List<Long> bindings,List<String> references) {}
    private final FilterStore store;
    DifferenceRules(FilterStore store) { this.store = store; }

    private static ApiException invalid() { return ApiException.badRequest("INVALID_FILTER_RULE","请检查规则名称、目标字段、版本及绑定配置"); }
    static ApiException missing() { return ApiException.notFound("FILTER_RULE_NOT_FOUND","差异规则不存在"); }
    private static ApiException stale() { return ApiException.conflict("RULE_VERSION_CONFLICT","规则已被其他操作修改"); }

    Validation validate(Draft draft) { return new Validation(true, check(draft,false).references); }

    private Checked check(Draft draft,boolean lock) {
        if (draft == null || draft.name()==null || draft.name().isBlank() || draft.name().strip().length()>200 ||
            draft.configurationIds()==null || draft.configurationIds().isEmpty()) throw invalid();
        String action=draft.action()==null ? "FIELD" : draft.action();
        List<String> targets=draft.fields()==null ? List.of() : draft.fields();
        if (!Set.of("FIELD","ROW").contains(action) || action.equals("FIELD")==targets.isEmpty()) throw invalid();
        var targetNames=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (String target:targets) if (target==null || target.isBlank() || !targetNames.add(target)) throw invalid();
        var bindings=new TreeSet<Long>();
        for (Long id:draft.configurationIds()) if (id==null || id<=0 || !bindings.add(id)) throw invalid();
        var refs=new TreeSet<String>();
        for (long id:bindings) {
            var modes=store.jdbc.query("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'"
                +(lock ? " FOR UPDATE" : ""), (rs,n)->rs.getInt(1),id);
            if (modes.isEmpty() || modes.get(0)!=-1) throw requiresFull();
            var fields=store.jdbc.query("""
                SELECT f.FIELD_NAME,f.FIELD_TYPE FROM TSS_BCOMP_CONF_NEW c
                JOIN TSS_BCOMP_FIELD_NEW f ON f.BCOMP_INDEX=c.BCOMP_INDEX
                WHERE c.BCOMP_TYPE='2' AND c.BCOMP_INDEX=? ORDER BY f.FIELD_OLD_INDEX,f.FIELD_NAME
                """,(rs,n)->new FilterExpression.Field(rs.getString(1),rs.getString(2)),id);
            if (fields.isEmpty()) throw invalid();
            refs.addAll(FilterExpression.compile(draft.conditionSql(),fields).referencedFields());
            resolve(targets,fields,"FILTER_EXPRESSION_INVALID");
        }
        return new Checked(draft.name().strip(),draft.conditionSql(),action,List.copyOf(targetNames),!Boolean.FALSE.equals(draft.enabled()),
            List.copyOf(bindings),List.copyOf(refs));
    }

    static ApiException requiresFull() {
        return ApiException.unprocessable("RULE_REQUIRES_FULL_SAMPLES","忽略规则只能绑定保存全量差异的配置",null);
    }

    static Set<String> resolve(List<String> targets,List<FilterExpression.Field> fields,String code) {
        var names=new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        for (var field:fields) {
            if (names.put(field.name(),field.name())!=null) throw FilterStore.corrupt(code);
        }
        var result=new TreeSet<String>();
        for (String target:targets) {
            String actual=names.get(target);
            if (actual==null) throw ApiException.unprocessable(code,"规则目标字段与配置或归档不匹配",null);
            result.add(actual);
        }
        return result;
    }

    FilterRule save(String ruleId,Draft draft) {
        return ControlPlaneLock.call(()->store.tx.execute(tx->{
            boolean create=ruleId==null;
            if (!create && (draft==null || draft.version()==null || draft.version()<1)) throw invalid();
            Checked checked=check(draft,true);
            String now=store.now(), id=create ? UUID.randomUUID().toString() : ruleId;
            if (create) {
                store.jdbc.update("""
                    INSERT INTO TSS_BCOMP_FILTER_RULE_NEW(RULE_ID,RULE_NAME,CONDITION_SQL,ACTION_TYPE,TARGET_FIELDS_JSON,ENABLED,VERSION,CREATED_AT,UPDATED_AT)
                    VALUES(?,?,?,?,?,?,1,?,?)
                    """,id,checked.name,checked.condition,checked.action,store.encode(checked.targets),checked.enabled?"1":"0",now,now);
            } else {
                int changed=store.jdbc.update("""
                    UPDATE TSS_BCOMP_FILTER_RULE_NEW SET RULE_NAME=?,CONDITION_SQL=?,ACTION_TYPE=?,TARGET_FIELDS_JSON=?,ENABLED=?,VERSION=VERSION+1,UPDATED_AT=?
                    WHERE RULE_ID=? AND VERSION=?
                    """,checked.name,checked.condition,checked.action,store.encode(checked.targets),checked.enabled?"1":"0",now,id,draft.version());
                if (changed==0) { get(id); throw stale(); }
                store.jdbc.update("DELETE FROM TSS_BCOMP_FILTER_BIND_NEW WHERE RULE_ID=?",id);
            }
            var inserts=checked.bindings.stream().map(b->new Object[]{id,b}).toList();
            store.jdbc.batchUpdate("INSERT INTO TSS_BCOMP_FILTER_BIND_NEW(RULE_ID,BCOMP_INDEX) VALUES(?,?)",inserts);
            return get(id);
        }));
    }

    void delete(String id,Long version) {
        if (version==null || version<1) throw invalid();
        store.tx.executeWithoutResult(tx->{
            if (store.jdbc.update("DELETE FROM TSS_BCOMP_FILTER_RULE_NEW WHERE RULE_ID=? AND VERSION=?",id,version)==0) {
                get(id);
                throw stale();
            }
        });
    }

    FilterRule get(String id) {
        return snapshot(List.of(id)).stream().findFirst().orElseThrow(DifferenceRules::missing);
    }

    /** One database statement freezes definitions and all bindings at the same MVCC snapshot. */
    List<FilterRule> snapshot(List<String> ids) {
        if (ids.isEmpty()) return List.of();
        String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
        var sql="""
            SELECT r.RULE_ID,r.RULE_NAME,r.CONDITION_SQL,r.ACTION_TYPE,r.TARGET_FIELDS_JSON,r.ENABLED,r.VERSION,r.CREATED_AT,r.UPDATED_AT,b.BCOMP_INDEX
            FROM TSS_BCOMP_FILTER_RULE_NEW r LEFT JOIN TSS_BCOMP_FILTER_BIND_NEW b ON b.RULE_ID=r.RULE_ID
            WHERE r.RULE_ID IN (
            """+placeholders+") ORDER BY r.RULE_ID,b.BCOMP_INDEX";
        return store.jdbc.query(sql,(ResultSetExtractor<List<FilterRule>>)rs->{
            var rows=new ArrayList<FilterRule>();
            boolean more=rs.next();
            while (more) {
                String id=rs.getString(1), name=rs.getString(2), condition=rs.getString(3), action=rs.getString(4);
                var fields=store.strings(rs.getString(5),false,"FILTER_EXPRESSION_INVALID");
                boolean enabled="1".equals(rs.getString(6));
                long version=rs.getLong(7);
                String created=rs.getString(8), updated=rs.getString(9);
                var bindings=new ArrayList<Long>();
                do {
                    long binding=rs.getLong(10);
                    if (!rs.wasNull()) bindings.add(binding);
                    more=rs.next();
                } while (more && id.equals(rs.getString(1)));
                rows.add(new FilterRule(id,name,condition,action,fields,enabled,bindings,version,created,updated));
            }
            return rows;
        },ids.toArray());
    }

    PageResult<FilterRule> list(int page,int size,Long configurationId) {
        FilterStore.checkPage(page,size);
        String base=" FROM TSS_BCOMP_FILTER_RULE_NEW r";
        var args=new ArrayList<Object>();
        if (configurationId!=null) {
            if (configurationId<=0) throw invalid();
            base+=" WHERE EXISTS(SELECT 1 FROM TSS_BCOMP_FILTER_BIND_NEW b WHERE b.RULE_ID=r.RULE_ID AND b.BCOMP_INDEX=?)";
            args.add(configurationId);
        }
        long total=store.jdbc.queryForObject("SELECT COUNT(*)"+base,Long.class,args.toArray());
        var paged=store.dialect.page("SELECT r.RULE_ID"+base+" ORDER BY r.UPDATED_AT DESC,r.RULE_ID",(long)page*size,size);
        args.addAll(paged.parameters());
        List<String> ids=store.jdbc.queryForList(paged.sql(),String.class,args.toArray());
        var found=new HashMap<String,FilterRule>();
        snapshot(ids).forEach(r->found.put(r.ruleId(),r));
        return new PageResult<>(ids.stream().map(found::get).filter(Objects::nonNull).toList(),page,size,total);
    }
}
