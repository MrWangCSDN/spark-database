package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.ReadOnlySql;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class GroupedInTest {
    private static final String BILLS = """
        select loan_duebill_cd, lglpern_cd, rglr_pnp
        from klna_last_dy_bal klb
        where not exists (
            select 1 from klnl_loan_txn b, klna_loan_acct c, kapp_txn_sys_dt d
            where b.loan_duebill_cd = klb.loan_duebill_cd
              and b.core_txn_cd = '9640' and c.cnclac_dt >= d.last_txn_dt
        ) and not exists (
            select 1 from klna_loan_acct c
            where c.loan_duebill_cd = klb.loan_duebill_cd and c.loan_duebill_cd in (
                select b.loan_duebill_cd from klnl_loan_txn b, kapp_txn_sys_dt d
                where b.loan_txn_ev_id = 'LN_ZCFK' and b.txn_dt = d.last_txn_dt
                group by b.loan_duebill_cd having count(*) = 1
            )
        ) and not exists (
            select 1 from klnl_loan_txn klc, kapp_txn_sys_dt ktsd
            where klc.loan_duebill_cd = klb.loan_duebill_cd
              and klc.core_txn_cd = '9620' and klc.txn_dt = ktsd.last_txn_dt
        )""";
    private static final String INNER = "select b.id from txn b group by b.id having count(1) = 1";
    private static final String EXISTS = "select a.id from acct a where exists (select 1 from detail c where c.id=a.id and ";
    private static final String IN = "c.id in ("+INNER+")";

    @Test void preservesThreeParallelExclusionsAndTheOuterProjection() {
        String wrapper = "(select result_q.\"loan_duebill_cd\", result_q.\"lglpern_cd\", result_q.\"rglr_pnp\" from (\n"
            +BILLS+"\n) result_q) dest";
        var columns=List.of("loan_duebill_cd","lglpern_cd","rglr_pnp");
        for (boolean source : List.of(true,false)) {
            var query=ConfigurationQuery.parse(source ? BILLS : wrapper,source);
            assertThat(query.mainTableName()).isEqualTo("klna_last_dy_bal");
            assertThat(query.stored()).isEqualTo(source ? "("+BILLS+") orig" : wrapper);
            assertThat(query.projections(columns,String::toLowerCase)).containsExactlyElementsOf(columns);
        }
        // The more permissive parser fallback is reserved for comparison configurations.
        assertThatThrownBy(() -> ReadOnlySql.parse("select * from ("+BILLS+") orig")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings={"COUNT ( * ) = 1","count(1) >= 2","0 < count(*)","COUNT(1) <> 0","count(*) != 3","COUNT(*) <= 4","count(1) > -1"})
    void acceptsOnlyCountingRowsInAnInnerFilter(String having) {
        String inner=INNER.replace("from txn b","from txn b join cal d on d.day_id=b.day_id").replace("count(1) = 1",having);
        String sql=EXISTS+"(c.id in ("+inner+") or c.id in (1,2)) and c.val=(select day_id from cal))";
        assertThat(ConfigurationQuery.parse(sql,true).stored()).contains(sql);
    }

    @ParameterizedTest
    @ValueSource(strings={
        "select b.id from txn b where (select id from extra) is not null group by b.id having count(*)=1",
        "select b.id from txn b where (b.id in (select id from extra)) is true group by b.id having count(*)=1",
        "select b.id from txn b where b.dt=current_date group by b.id having count(*)=1",
        "select b.id from txn b where b.dt=current_timestamp group by b.id having count(*)=1",
        "select b.id from txn b where b.id=:id group by b.id having count(*)=1",
        "select b.id from txn b where greatest(b.id,1)>0 group by b.id having count(*)=1",
        "select b.id from txn b where b.dt=to_timestamp('20260101','YYYYMMDD') group by b.id having count(*)=1",
        "select b.id from txn b where b.id=cast(1 as custom_type) group by b.id having count(*)=1",
        "select b.id from \"Txn\" b group by b.id having count(1)=1",
        "select id from txn", "select id from txn group by id", "select b.id,b.kind from txn b group by b.id,b.kind having count(1)=1",
        "select b.id from txn b group by b.kind having count(1)=1","select b.id from txn b group by b.id,b.kind having count(1)=1",
        "select c.id from txn b group by c.id having count(1)=1","select b.id from txn b,txn e group by e.id having count(1)=1",
        "select b.id from txn b(id,val) group by b.id having count(1)=1",
        "select b.id from other.txn b group by b.id having count(1)=1",
        "select b.id from txn b group by b.id having count(b.id)=1", "select id from txn group by id having count(distinct 1)=1",
        "select id from txn group by id having sum(1)=1", "select id from txn group by id having count(1)=1.5",
        "select id from txn group by id having count(1) > id","select id from txn group by id having count(1)=1 or count(1)=2",
        "select id from txn group by id having count(1) over ()=1",
        "select id from txn group by id having count(1)=1 order by id","select id from txn group by id having count(1)=1 limit 1",
        "select distinct id from txn group by id having count(1)=1",
        "select id from (select id from txn) b group by id having count(1)=1",
        "select id from txn where exists (select 1 from extra) group by id having count(1)=1",
        "select id from txn where id=(select id from extra) group by id having count(1)=1",
        "select id from txn where sum(1)=1 group by id having count(*)=1",
        "select id from txn where row_number() over ()=1 group by id having count(*)=1",
        "select id from txn group by id having count(*) filter(where id>0)=1",
        "select id from txn where unapproved(id)>0 group by id having count(*)=1",
        "select id from txn group by id having count(*)=1 for update","select id into dst from txn group by id having count(*)=1",
        "select id from txn group by id having count(*)=1 union select id from extra"
    })
    void rejectsUnsupportedShapesBeforeOpeningTheConnection(String inner) {
        assertThatThrownBy(() -> ConfigurationQuery.parse(EXISTS+"c.id in ("+inner+"))",false))
            .isInstanceOf(ApiException.class).hasMessageContaining("目标 SQL");
    }

    @ParameterizedTest
    @ValueSource(strings={"count((1))","COUNT(01)","count(*)"})
    void groupedFilterAllowsBracketsOnPhysicalJoinsAndLiteralOne(String count) {
        String sql=EXISTS+"c.id in (select b.id from txn b left join (cal d join stats e on e.name=d.name) "
            +"on b.id=d.id where b.note is not null and d.flag is true and b.s='select' group by b.id having "+count+"=1))";
        assertThat(ConfigurationQuery.parse(sql,true).stored()).contains(sql);
    }

    @Test void allowsRedundantParenthesesWithoutAuthorizingAnotherSelect() {
        String sql=EXISTS+"c.id in ((select (b.id) from txn b group by (b.id) having count(*)=1))"
            +" and c.dt=(select biz - interval '90 days' from cal where id=c.id))";
        assertThat(ConfigurationQuery.parse(sql,true).stored()).contains(sql);
    }

    @ParameterizedTest
    @ValueSource(strings={"1","x+1","wrong.id"})
    void scalarSiblingsStillNeedALocalDateColumn(String value) {
        String sql=EXISTS+IN+" and c.dt=(select "+value+" from cal))";
        assertThatThrownBy(() -> ConfigurationQuery.parse(sql,true)).isInstanceOf(ApiException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "exists (select 1 from dates d where d.dt=to_timestamp('20261217','YYYYMMDD'))",
        "exists (select 1 from dates d(id,dt) where d.id=a.id)",
        "exists (select 1 from dates d where d.id = current_user)",
        "exists (select 1 from dates d where d.id = session_user)",
        "exists (select 1 from dates d where d.id = current_schema)"
    })
    void siblingFiltersFollowTheSameRulesAsTheGroupedFilter(String sibling) {
        String sql=EXISTS+IN+") and "+sibling;
        assertThatThrownBy(() -> ConfigurationQuery.parse(sql,true)).isInstanceOf(ApiException.class);
    }

    @Test void onlyGrantsTheInnerWherePredicateAndKeepsConstantLists() {
        for (String sql : List.of(EXISTS+"c.id not in ("+INNER+"))",
                "select c.id from detail c where "+IN,
                EXISTS+"case when "+IN+" then true else false end)",
                "select a.id from acct a where exists (select 1 from detail c join other x on "+IN+")",
                EXISTS+"exists (select 1 from txn d where "+IN+"))",
                EXISTS+IN+") and exists (select count(1) from extra)",
                EXISTS+IN+") and exists (select 1 from extra group by id having count(1)=1)",
                EXISTS+"not ("+IN+"))",EXISTS+"not "+IN+")",
                EXISTS+IN+" and exists (select 1 from extra))",EXISTS+IN+" and count(1)=1)",
                EXISTS+IN+" and c.id=coalesce((select id from extra),1))",
                EXISTS+IN+") and a.v=(select id from x)",EXISTS+"c.id in (1,(select id from x)))",
                EXISTS+IN+") and a.id in ("+INNER+")",EXISTS+IN+"); select * from txn")) {
            assertThatThrownBy(() -> ConfigurationQuery.parse(sql,true)).as(sql).isInstanceOf(ApiException.class);
        }
        String constants=EXISTS+"c.id not in (1,2) and c.name='in (select count(*) from test)')";
        assertThat(ConfigurationQuery.parse(constants,true).stored()).contains(constants);
    }
}
