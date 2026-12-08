package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.result.RecordQuerySnapshot.Field;
import cn.sunline.tss.compare.result.RecordQuerySnapshot.Side;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.function.UnaryOperator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class RecordQuerySql {
    private static final Set<String> FORBIDDEN = Set.of(
        "INTO","OUTFILE","DUMPFILE","UPDATE","DELETE","INSERT","MERGE","CALL","LOCK","UNLOCK",
        "NEXTVAL","CURRVAL","SETVAL","EXECUTE","COPY","ALTER","DROP","TRUNCATE","GRANT","REVOKE"
    );
    // The lexer also catches calls in AST locations skipped by JSQLParser's visitors.
    private static final Set<String> SAFE_BEFORE_PARENTHESIS = Set.of(
        "FROM","JOIN","ON","WHERE","HAVING","SELECT","DISTINCT","EXISTS","IN","AND","OR","NOT","USING",
        "AS","THEN","ELSE","WHEN","BY","UNION","INTERSECT","EXCEPT","FILTER","OVER","VALUES",
        "COALESCE","NULLIF","NVL","NVL2","IFNULL","IF","DECODE","GREATEST","LEAST",
        "TRIM","LTRIM","RTRIM","BTRIM","LOWER","UPPER","LENGTH","CHAR_LENGTH","CHARACTER_LENGTH","OCTET_LENGTH",
        "LEFT","RIGHT","SUBSTR","SUBSTRING","REPLACE","CONCAT","CONCAT_WS","LPAD","RPAD","POSITION","INSTR",
        "ABS","SIGN","MOD","CEIL","CEILING","FLOOR","ROUND","TRUNC","POWER","SQRT","EXP","LOG","LN",
        "SUM","COUNT","AVG","MIN","MAX","ROW_NUMBER","RANK","DENSE_RANK","LAG","LEAD",
        "CAST","CONVERT","EXTRACT","TO_CHAR","TO_DATE","DATE_TRUNC",
        "DECIMAL","NUMERIC","NUMBER","CHAR","NCHAR","VARCHAR","VARCHAR2","NVARCHAR","NVARCHAR2","TIMESTAMP","TIME"
    );

    private RecordQuerySql() {}

    static PlainSelect validate(Side side) throws QueryFailure {
        try {
            verifyTokens(side.sql());
            var statement = CCJSqlParserUtil.parse(side.sql(), parser -> parser.withTimeOut(2_000)
                .withAllowComplexParsing(false));
            if (!(statement instanceof PlainSelect select) || select.getFromItem() == null) throw unsafe();
            new ReadOnlySelect().getTables(statement);
            return select;
        } catch (JSQLParserException | IllegalArgumentException error) {
            throw new QueryFailure("QUERY_SQL_UNSUPPORTED","本次核对SQL无法安全回查");
        }
    }

    private static void verifyTokens(String sql) {
        if (sql.length() > 65_536) throw unsafe();
        int parentheses = 0;
        for (int i=0;i<sql.length();) {
            char c = sql.charAt(i);
            if (c=='\'' || c=='"' || c=='`') {
                i = quotedEnd(sql,i,c);
                int next = skipSpace(sql,i);
                if (c!='\'' && next<sql.length() && sql.charAt(next)=='(') throw unsafe();
                continue;
            }
            if (c==';' || c=='#' || c=='@' || c=='?' || c=='$' || c=='\\'
                || (Character.isISOControl(c) && !Character.isWhitespace(c))) throw unsafe();
            if ((c=='-' && at(sql,i+1,'-')) || (c=='/' && at(sql,i+1,'*'))
                || (c==':' && at(sql,i+1,'='))) throw unsafe();
            if (c=='(' && ++parentheses>48) throw unsafe();
            if (c==')' && --parentheses<0) throw unsafe();
            if (Character.isLetter(c) || c=='_') {
                int end = i+1;
                while (end<sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end)=='_' || sql.charAt(end)=='$'))
                    end++;
                String token = sql.substring(i,end).toUpperCase(Locale.ROOT);
                if (FORBIDDEN.contains(token)) throw unsafe();
                int next = skipSpace(sql,end);
                if (at(sql,next,'(')
                    && (!SAFE_BEFORE_PARENTHESIS.contains(token) || followsDot(sql,i))) throw unsafe();
                i=end;
            } else {
                i++;
            }
        }
        if (parentheses!=0) throw unsafe();
    }

    private static int quotedEnd(String sql, int start, char quote) {
        for (int i=start+1;i<sql.length();i++) {
            if (sql.charAt(i)=='\\' || sql.charAt(i)==0) throw unsafe();
            if (sql.charAt(i)==quote) {
                if (!at(sql,i+1,quote)) return i+1;
                i++;
            }
        }
        throw unsafe();
    }

    private static boolean followsDot(String sql,int index) {
        int previous=index-1;
        while (previous>=0 && Character.isWhitespace(sql.charAt(previous))) previous--;
        return previous>=0 && sql.charAt(previous)=='.';
    }

    private static int skipSpace(String sql,int pos) {
        while (pos<sql.length() && Character.isWhitespace(sql.charAt(pos))) pos++;
        return pos;
    }

    private static boolean at(String sql,int index,char token) {
        return index<sql.length() && sql.charAt(index)==token;
    }

    private static IllegalArgumentException unsafe() { return new IllegalArgumentException("Unsupported record query SQL"); }

    private static final class ReadOnlySelect extends TablesNamesFinder {
        @Override public void visit(PlainSelect select) {
            if (!empty(select.getIntoTables()) || select.getIntoTempTable()!=null || select.getForMode()!=null
                || select.getForClause()!=null || select.getForUpdateTable()!=null || select.getIsolation()!=null
                || select.getOracleHint()!=null || select.isSkipLocked() || select.isNoWait()) throw unsafe();
            super.visit(select);
        }

        @Override public void visit(Table table) {
            if (table.getDBLinkName()!=null && !table.getDBLinkName().equals(table.getName())
                || table.getSqlServerHints()!=null || table.getPivot()!=null || table.getUnPivot()!=null) throw unsafe();
            super.visit(table);
        }

        @Override public void visit(TableFunction function) { throw unsafe(); }
    }

    record Identifier(String text, boolean quoted) {
        static Identifier parse(String text) throws QueryFailure {
            if (text == null || text.isEmpty()) throw QueryFailure.mappingRequired();
            char first = text.charAt(0);
            if ((first=='"' || first=='`') && text.length()>2 && text.charAt(text.length()-1)==first) {
                String escaped = ""+first+first;
                return new Identifier(text.substring(1,text.length()-1).replace(escaped,String.valueOf(first)),true);
            }
            if (!text.matches("[\\p{L}_][\\p{L}\\p{N}_$]{0,127}")) throw QueryFailure.mappingRequired();
            return new Identifier(text,false);
        }

        static Identifier label(String label) { return new Identifier(label,true); }
    }

    record Lookup(List<Identifier> table, List<Identifier> keys, Set<String> differentColumns) {}

    // Compare identifiers using the business driver's casing, including quoted Axon result_q labels.
    @FunctionalInterface
    interface VisibleSchema {
        String forTable(String storedName) throws SQLException, QueryFailure;
    }

    record Names(UnaryOperator<String> foldUnquoted, boolean mysql, String catalog, String schema,
                 VisibleSchema searchPath) {
        String stored(Identifier id) { return id.quoted()?id.text():foldUnquoted.apply(id.text()); }
        String column(Identifier id) {
            String name=stored(id);
            return mysql?name.toLowerCase(Locale.ROOT):name;
        }
        String schemaFor(String storedName) throws SQLException, QueryFailure {
            return searchPath==null?schema:searchPath.forTable(storedName);
        }

        private List<String> qualifiedTable(List<Identifier> table) throws SQLException, QueryFailure {
            var parts=new ArrayList<>(table.stream().map(this::stored).toList());
            if (parts.size()==1) parts.add(0,mysql?catalog:schemaFor(parts.get(0)));
            if (!mysql && parts.size()==2) parts.add(0,catalog);
            return parts;
        }
    }

    static Lookup lookup(PlainSelect root, Side side, boolean origin, List<Field> keys,
                         List<Field> differences, Names names) throws QueryFailure, SQLException {
        var source=SingleTableSource.from(root,side.columns().size(),names);
        var table=new ArrayList<Identifier>();
        var columns=new ArrayList<Identifier>();
        if (side.explicitLookup()) {
            var keyNames=new HashSet<String>();
            keys.forEach(key -> keyNames.add(key.name()));
            if (side.lookup()==null || !side.lookup().validFor(keyNames)) throw new QueryFailure("LOOKUP_MAPPING_REQUIRED",
                "本次核对保存的物理表回查映射不完整，请在核对配置中填写主表和全部核对键后重新核对");
            for (String part : side.lookup().table().split("\\."))
                table.add(Identifier.parse(part));
            for (Field key : keys)
                columns.add(Identifier.parse(side.lookup().keys().get(key.name())));
        } else {
            if (source==null) throw new QueryFailure("LOOKUP_MAPPING_REQUIRED",
                "无法从本次核对 SQL 确定唯一物理主表，请配置物理表回查映射后重新核对");
            table.addAll(source.table());
            for (Field key : keys) {
                var column=source.trace(side,origin,key,names,false);
                if (column==null) throw new QueryFailure("LOOKUP_MAPPING_REQUIRED",
                    "核对键 "+key.name()+" 无法对应到主表的直接列，请配置物理表回查映射后重新核对");
                columns.add(column);
            }
        }
        var highlights=new HashSet<String>();
        for (int i=0;i<keys.size();i++) {
            if (differences.contains(keys.get(i))) highlights.add(names.column(columns.get(i)));
        }
        if (source!=null && (!side.explicitLookup()
            || names.qualifiedTable(source.table()).equals(names.qualifiedTable(table)))) {
            for (Field diff : differences) {
                if (diff.key()) continue;
                try {
                    var column=source.trace(side,origin,diff,names,true);
                    if (column!=null) highlights.add(names.column(column));
                } catch (QueryFailure unsupportedProjection) {
                    // An untraceable display field never invalidates an established physical key.
                }
            }
        }
        return new Lookup(List.copyOf(table),List.copyOf(columns),Set.copyOf(highlights));
    }

    /** Follow the FROM side of a projection only while its column ownership is unambiguous. */
    private record SingleTableSource(List<Identifier> table,List<PlainSelect> layers,int width) {
        static SingleTableSource from(PlainSelect root,int width,Names names) {
            var layers=new ArrayList<PlainSelect>();
            PlainSelect select=root;
            try {
                while (empty(select.getWithItemsList()) && empty(select.getLateralViews()) && select.getOracleHierarchical()==null) {
                    var from=select.getFromItem();
                    if (from==null || aliasColumns(from.getAlias()) || from.getPivot()!=null || from.getUnPivot()!=null)
                        return null;
                    boolean joined=!empty(select.getJoins());
                    if (joined && !traceableMainTable(select,names)) return null;
                    var items=select.getSelectItems();
                    if (items==null || items.isEmpty()) return null;
                    for (var item : items) {
                        if (item.getExpression() instanceof AllColumns all && (items.size()!=1
                            || !empty(all.getExceptColumns()) || !empty(all.getReplaceExpressions())
                            || (all instanceof AllTableColumns q ? !refersTo(q.getTable(),from,names) : joined))) return null;
                    }
                    layers.add(select);
                    if (from instanceof Table physical) return new SingleTableSource(tableName(physical),layers,width);
                    if (!(from instanceof ParenthesedSelect sub) || !empty(sub.getWithItemsList())
                        || !(sub.getSelect() instanceof PlainSelect nested)) return null;
                    select=nested;
                }
            } catch (QueryFailure unsupportedTable) {
                // Explicit frozen mappings may still identify a safe physical table.
            }
            return null;
        }

        Identifier trace(Side side,boolean origin,Field field,Names names,boolean allowTransform) throws QueryFailure {
            int position=(origin?field.originPosition():field.destinationPosition())-1;
            Identifier label=Identifier.label(side.column(field,origin).label());
            for (var layer : layers) {
                var items=layer.getSelectItems();
                if (items.size()==1 && items.get(0).getExpression() instanceof AllColumns) continue;
                if (position>=0 && items.size()!=width) return null;
                var item=position>=0?items.get(position):namedItem(items,label,names);
                if (item==null) return null;
                var expression=item.getExpression();
                if (allowTransform) expression=highlightInput(expression);
                if (!(expression instanceof Column column)) return null;
                if (!empty(layer.getJoins()) && (column.getTable()==null || column.getTable().getName()==null)) return null;
                if (!refersTo(column.getTable(),layer.getFromItem(),names)) return null;
                label=Identifier.parse(column.getColumnName());
                position=-1; // Inner projections may be reordered or omit columns.
            }
            return label;
        }

        private static SelectItem<?> namedItem(List<SelectItem<?>> items,Identifier label,Names names) throws QueryFailure {
            String expected=names.column(label);
            SelectItem<?> match=null;
            for (var item : items) {
                String output=item.getAlias()!=null?item.getAlias().getName():
                    item.getExpression() instanceof Column column?column.getColumnName():null;
                if (output!=null && names.column(Identifier.parse(output)).equals(expected)) {
                    if (match!=null) return null;
                    match=item;
                }
            }
            return match;
        }

        // Normalised amounts still describe one physical field. Never unwrap a transform for a key predicate.
        private static Expression highlightInput(Expression expression) {
            if (expression instanceof CastExpression cast) return highlightInput(cast.getLeftExpression());
            if (expression instanceof Function f && f.getParameters()!=null
                && ("ROUND".equalsIgnoreCase(f.getName()) || "TRUNC".equalsIgnoreCase(f.getName()))) {
                var args=f.getParameters();
                if (args.size()==1 || args.size()==2 && args.get(1) instanceof LongValue)
                    return highlightInput(args.get(0));
            }
            return expression;
        }
    }

    private static boolean traceableMainTable(PlainSelect select,Names names) throws QueryFailure {
        if (!(select.getFromItem() instanceof Table main)) return false;
        for (var join : select.getJoins()) {
            // A RIGHT/FULL join can manufacture a NULL main key. A self join has two possible main roles.
            if ((!join.isInnerJoin() && !join.isLeft()) || !(join.getRightItem() instanceof Table other)
                || sameIdentifier(main.getName(),other.getName(),names)) return false;
        }
        return true;
    }

    private static List<Identifier> tableName(Table table) throws QueryFailure {
        if (table.getSampleClause()!=null || aliasColumns(table.getAlias())) throw QueryFailure.mappingRequired();
        var names=new ArrayList<Identifier>();
        var parts=table.getNameParts(); // JSQLParser stores the innermost name first.
        if (parts.isEmpty() || parts.size()>3) throw QueryFailure.mappingRequired();
        for (int i=parts.size()-1;i>=0;i--) names.add(Identifier.parse(parts.get(i)));
        return List.copyOf(names);
    }

    private static boolean aliasColumns(Alias alias) {
        return alias!=null && !empty(alias.getAliasColumns());
    }

    private static boolean refersTo(Table qualifier,FromItem from,Names names) throws QueryFailure {
        if (qualifier==null || qualifier.getName()==null) return true;
        var actual=qualifier.getNameParts();
        var alias=from.getAlias();
        if (alias!=null) return actual.size()==1 && sameIdentifier(actual.get(0),alias.getName(),names);
        if (!(from instanceof Table table)) return false;
        var expected=table.getNameParts();
        if (actual.size()!=1 && expected.size()!=actual.size()) return false;
        for (int i=0;i<actual.size();i++) {
            if (!sameIdentifier(actual.get(i),expected.get(i),names)) return false;
        }
        return true;
    }

    private static boolean sameIdentifier(String left,String right,Names names) throws QueryFailure {
        return names.stored(Identifier.parse(left)).equals(names.stored(Identifier.parse(right)));
    }

    private static boolean empty(List<?> values) { return values==null || values.isEmpty(); }
}
