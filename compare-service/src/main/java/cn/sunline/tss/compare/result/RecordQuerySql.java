package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.result.RecordQuerySnapshot.Field;
import cn.sunline.tss.compare.result.RecordQuerySnapshot.Side;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.ArrayList;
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

    record Lookup(List<Identifier> table, List<Identifier> keys) {}

    static Lookup lookup(PlainSelect root, Side side, boolean origin, List<Field> keys) throws QueryFailure {
        if (side.explicitLookup()) {
            var names = new HashSet<String>();
            keys.forEach(key -> names.add(key.name()));
            if (side.lookup()==null || !side.lookup().validFor(names)) throw QueryFailure.mappingRequired();
            var table=new ArrayList<Identifier>();
            for (String part : side.lookup().table().split("\\."))
                table.add(Identifier.parse(part));
            var columns=new ArrayList<Identifier>();
            for (Field key : keys)
                columns.add(Identifier.parse(side.lookup().keys().get(key.name())));
            return new Lookup(List.copyOf(table),List.copyOf(columns));
        }
        if (ambiguous(root)) throw QueryFailure.mappingRequired();
        if (root.getFromItem() instanceof Table table)
            return new Lookup(tableName(table),keys.stream().map(key -> Identifier.label(side.column(key,origin).label())).toList());
        if (!(root.getFromItem() instanceof ParenthesedSelect sub) || !(sub.getSelect() instanceof PlainSelect select)
            || ambiguous(select) || !empty(sub.getWithItemsList()) || sub.getPivot()!=null || sub.getUnPivot()!=null
            || !(select.getFromItem() instanceof Table table))
            throw QueryFailure.mappingRequired();
        var items=select.getSelectItems();
        if (items==null || items.isEmpty()) throw QueryFailure.mappingRequired();
        var columns=new ArrayList<Identifier>();
        if (items.size()==1 && items.get(0).getExpression() instanceof AllColumns all) {
            if (!empty(all.getExceptColumns()) || !empty(all.getReplaceExpressions())
                || (all instanceof AllTableColumns qualified && !refersTo(qualified.getTable(),table)))
                throw QueryFailure.mappingRequired();
            for (var key : keys) columns.add(Identifier.label(side.column(key,origin).label()));
        } else {
            if (items.size()!=side.columns().size()) throw QueryFailure.mappingRequired();
            for (var item : items) {
                if (item.getExpression() instanceof AllColumns) throw QueryFailure.mappingRequired();
            }
            for (var key : keys) {
                var expression=items.get((origin?key.originPosition():key.destinationPosition())-1).getExpression();
                if (!(expression instanceof Column column) || !refersTo(column.getTable(),table))
                    throw QueryFailure.mappingRequired();
                columns.add(Identifier.parse(column.getColumnName()));
            }
        }
        return new Lookup(tableName(table),List.copyOf(columns));
    }

    private static boolean ambiguous(PlainSelect select) {
        return !empty(select.getJoins()) || !empty(select.getWithItemsList())
            || !empty(select.getLateralViews()) || select.getOracleHierarchical()!=null;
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

    private static boolean refersTo(Table qualifier, Table table) {
        if (qualifier==null || qualifier.getName()==null) return true;
        String name=qualifier.getFullyQualifiedName();
        if (table.getAlias()!=null) return sameIdentifier(name,table.getAlias().getName());
        return sameIdentifier(name,table.getName()) || sameIdentifier(name,table.getFullyQualifiedName());
    }

    private static boolean sameIdentifier(String left,String right) {
        if (left.startsWith("\"") || left.startsWith("`") || right.startsWith("\"") || right.startsWith("`"))
            return left.equals(right);
        return left.equalsIgnoreCase(right);
    }

    private static boolean empty(List<?> values) { return values==null || values.isEmpty(); }
}
