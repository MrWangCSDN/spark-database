package cn.sunline.tss.compare.database;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.Locale;
import java.util.Set;

/** Shared boundary for the business SQL used by record lookups and configuration metadata probes. */
public final class ReadOnlySql {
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

    private ReadOnlySql() {}

    public static PlainSelect parse(String sql) {
        return parse(sql, false).select();
    }

    public record ParsedSelect(PlainSelect select, int selectCount, boolean inSubquery) {}
    private record Tokens(boolean complex, int selectCount, boolean inSubquery) {}

    public static ParsedSelect parseConfiguration(String sql) {
        return parse(sql, true);
    }

    private static ParsedSelect parse(String sql, boolean configuration) {
        try {
            // JSQLParser 4.9 needs its bounded fallback for COUNT(*) in nested SELECTs.
            // ConfigurationQuery checks the actual membership predicate after parsing.
            var tokens = verifyTokens(sql, configuration);
            var statement = CCJSqlParserUtil.parse(sql, parser -> parser.withTimeOut(2_000)
                .withAllowComplexParsing(tokens.complex()));
            if (!(statement instanceof PlainSelect select) || select.getFromItem() == null) throw unsafe();
            new ReadOnlySelect().getTables(statement);
            return new ParsedSelect(select,tokens.selectCount(),tokens.inSubquery());
        } catch (JSQLParserException | IllegalArgumentException error) {
            throw unsafe();
        }
    }

    private static Tokens verifyTokens(String sql, boolean configuration) {
        boolean joinedQuery = false;
        boolean countStar = false;
        boolean exists = false;
        int selectCount = 0;
        int inDepth = -1;
        boolean inSubquery = false;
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
            if (c==')') {
                if (parentheses==inDepth) inDepth=-1;
                if (--parentheses<0) throw unsafe();
            }
            if (Character.isLetter(c) || c=='_') {
                int end = i+1;
                while (end<sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end)=='_' || sql.charAt(end)=='$'))
                    end++;
                String token = sql.substring(i,end).toUpperCase(Locale.ROOT);
                if (FORBIDDEN.contains(token)) throw unsafe();
                if ("SELECT".equals(token)) {
                    selectCount++;
                    if (inDepth>=0) inSubquery=true;
                }
                int next = skipSpace(sql,end);
                if (at(sql,next,'(')) {
                    if (!SAFE_BEFORE_PARENTHESIS.contains(token) || followsDot(sql,i)) throw unsafe();
                    if ("JOIN".equals(token)) joinedQuery = true;
                    if ("EXISTS".equals(token)) exists = true;
                    if ("IN".equals(token) && inDepth<0) inDepth=parentheses+1;
                    if ("COUNT".equals(token) && at(sql,skipSpace(sql,next+1),'*')) countStar = true;
                }
                i=end;
            } else {
                i++;
            }
        }
        if (parentheses!=0) throw unsafe();
        return new Tokens(countStar && (joinedQuery || configuration && exists && inSubquery),selectCount,inSubquery);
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

    private static IllegalArgumentException unsafe() { return new IllegalArgumentException("Unsupported read-only SQL"); }

    private static final class ReadOnlySelect extends TablesNamesFinder {
        @Override public void visit(PlainSelect select) {
            if ((select.getIntoTables()!=null && !select.getIntoTables().isEmpty()) || select.getIntoTempTable()!=null || select.getForMode()!=null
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
}
