package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
import net.sf.jsqlparser.expression.operators.conditional.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;

/** Compiles the supported condition language to typed, side-effect-free operations on one archived row. */
final class FilterExpression {
    // String.length() matches the editor's JavaScript length, including supplementary characters.
    private static final int MAX_CONDITION_LENGTH = 65_536;
    private static final int MAX_NODES = 1_024;
    private static final int MAX_DEPTH = 64;

    record Field(String name, String comparisonType) {}
    record Row(List<String> origin, List<String> destination, int differenceType) {
        Row {
            origin = immutableValues(origin);
            destination = immutableValues(destination);
        }
        private static List<String> immutableValues(List<String> values) {
            return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
        }
    }
    private enum Type { NUMBER, STRING, BOOLEAN, NULL }
    private interface Evaluation { Object evaluate(Row row); }
    private record Term(Type type, Evaluation fn) {
        Object get(Row row) { return fn.evaluate(row); }
    }

    private final Term predicate;
    private final List<String> referencedFields;

    private FilterExpression(Term predicate, Collection<String> references) {
        this.predicate = predicate;
        this.referencedFields = List.copyOf(references);
    }

    static FilterExpression compile(String sql, List<Field> fields) {
        if (sql != null && sql.length() > MAX_CONDITION_LENGTH)
            throw invalid("SQL 条件最多 " + MAX_CONDITION_LENGTH + " 个字符，当前为 " + sql.length() + " 个字符");
        require(sql != null && !sql.isBlank());
        try {
            // Reject excessive lexical nesting before invoking the recursive parser.
            int depth = 0;
            char quote = 0;
            for (int i = 0; i < sql.length(); i++) {
                char c = sql.charAt(i);
                if (quote != 0) {
                    if (c == quote) {
                        if (i+1 < sql.length() && sql.charAt(i+1) == quote) i++;
                        else quote = 0;
                    }
                } else if (c == '\'' || c == '"') quote = c;
                else if (c == '(') checkDepth(++depth);
                else if (c == ')') require(--depth >= 0);
            }
            require(depth == 0 && quote == 0);
            var parser = CCJSqlParserUtil.newParser(sql).withAllowComplexParsing(false);
            Expression ast = parser.Expression();
            require(parser.getNextToken().kind == 0);
            Compiler compiler = new Compiler(fields);
            Term predicate = compiler.term(ast, 1);
            compiler.checkMissing();
            compiler.compatible(predicate.type, Type.BOOLEAN);
            return new FilterExpression(predicate, compiler.references);
        } catch (ApiException e) {
            throw e;
        } catch (Exception | StackOverflowError e) {
            throw invalid();
        }
    }

    List<String> referencedFields() { return referencedFields; }

    boolean matches(Row row) {
        try {
            return Boolean.TRUE.equals(predicate.get(row));
        } catch (ArithmeticException | NumberFormatException e) {
            throw ApiException.unprocessable("FILTER_EVALUATION_FAILED", "规则求值失败，请检查数值、转换和除法", null);
        }
    }

    private static ApiException invalid() {
        return invalid("条件包含不支持的语法、字段、类型或超出限制");
    }

    private static ApiException invalid(String message) {
        return ApiException.unprocessable("FILTER_EXPRESSION_INVALID", message, null);
    }

    private static void checkDepth(int depth) {
        if (depth > MAX_DEPTH) throw invalid("SQL 条件嵌套超过 " + MAX_DEPTH + " 层，请简化表达式");
    }

    private static void require(boolean condition) { if (!condition) throw invalid(); }

    private static BigDecimal checked(BigDecimal value) {
        if (value.precision() > 4096 || Math.abs((long)value.scale()) > 4096)
            throw new ArithmeticException("Decimal exceeds evaluation limits");
        return value;
    }

    private static String trimSpaces(String value) {
        int start = 0, end = value.length();
        while (start < end && value.charAt(start) == ' ') start++;
        while (end > start && value.charAt(end-1) == ' ') end--;
        return value.substring(start,end);
    }

    private static Term literal(Type type, Object value) { return new Term(type, row -> value); }

    private static Boolean not(Boolean value) { return value == null ? null : !value; }

    private static Boolean logic(Boolean a, Boolean b, boolean and) {
        boolean decisive = !and;
        if (Boolean.valueOf(decisive).equals(a) || Boolean.valueOf(decisive).equals(b)) return decisive;
        if (a == null || b == null) return null;
        return and;
    }

    private static Boolean compare(Object a, Object b, IntPredicate accepts) {
        if (a == null || b == null) return null;
        int order;
        if (a instanceof BigDecimal number) order = number.compareTo((BigDecimal)b);
        else if (a instanceof String string) order = string.compareTo((String)b);
        else order = Boolean.compare((Boolean)a, (Boolean)b);
        return accepts.test(order);
    }

    private static Term unary(Term operand, Type resultType, UnaryOperator<Object> fn) {
        return new Term(resultType, row -> {
            Object value = operand.get(row);
            return value == null ? null : fn.apply(value);
        });
    }

    private static final class Compiler {
        final Map<String,Integer> positions = new HashMap<>();
        final List<Field> fields;
        final Set<String> references = new TreeSet<>();
        private final Set<String> missing = new LinkedHashSet<>();
        private int nodes;

        Compiler(List<Field> fields) {
            this.fields = List.copyOf(fields);
            for (int i = 0; i < fields.size(); i++)
                require(positions.put(fields.get(i).name().toLowerCase(Locale.ROOT), i) == null);
        }

        private void checkMissing() {
            if (!missing.isEmpty()) throw ApiException.unprocessable("FILTER_EXPRESSION_INVALID",
                "条件字段 " + String.join("、", missing) + " 不存在", null);
        }

        private Type compatible(Type first, Type second) {
            if (first != Type.NULL && second != Type.NULL && first != second) {
                checkMissing();
                String columns = references.isEmpty() ? "" : "，请检查字段 " + String.join("、", references);
                throw ApiException.unprocessable("FILTER_EXPRESSION_INVALID", "条件中的数据类型不匹配" + columns, null);
            }
            return first == Type.NULL ? second : first;
        }

        private void countNode() {
            if (++nodes > MAX_NODES) throw invalid("SQL 条件超过 " + MAX_NODES + " 个表达式节点，请减少运算或列表项");
        }

        Term term(Expression expr, int depth) {
            require(expr != null);
            countNode();
            checkDepth(depth);
            int next = depth + 1;
            if (expr instanceof SupportsOldOracleJoinSyntax join)
                require(join.getOldOracleJoinSyntax() == 0 && join.getOraclePriorPosition() == 0);
            if (expr instanceof Column col) return column(col);
            if (expr instanceof LongValue || expr instanceof DoubleValue)
                return literal(Type.NUMBER, checked(new BigDecimal(expr.toString())));
            if (expr instanceof StringValue str) {
                require(str.getPrefix() == null);
                return literal(Type.STRING, str.getNotExcapedValue());
            }
            if (expr instanceof NullValue) return literal(Type.NULL, null);
            if (expr instanceof Parenthesis p) return term(p.getExpression(), next);
            if (expr instanceof SignedExpression signed) {
                require(signed.getSign() == '+' || signed.getSign() == '-');
                Term value = term(signed.getExpression(), next);
                compatible(value.type, Type.NUMBER);
                return unary(value, Type.NUMBER, x -> signed.getSign() == '-' ? ((BigDecimal)x).negate() : x);
            }
            if (expr instanceof NotExpression n) {
                require(!n.isExclamationMark());
                Term operand = term(n.getExpression(), next);
                compatible(operand.type, Type.BOOLEAN);
                return unary(operand, Type.BOOLEAN, x -> !(Boolean)x);
            }
            if (expr instanceof BinaryExpression binary) return binary(binary, next);
            if (expr instanceof IsNullExpression n) {
                require(!n.isUseIsNull() && !n.isUseNotNull());
                Term operand = term(n.getLeftExpression(), next);
                return new Term(Type.BOOLEAN, row -> (operand.get(row) == null) != n.isNot());
            }
            if (expr instanceof Between b) {
                Term value = term(b.getLeftExpression(), next);
                Term lo = term(b.getBetweenExpressionStart(), next);
                Term hi = term(b.getBetweenExpressionEnd(), next);
                compatible(compatible(value.type, lo.type), hi.type);
                return new Term(Type.BOOLEAN, row -> {
                    Object v = value.get(row);
                    Boolean inside = logic(compare(v, lo.get(row), c -> c >= 0), compare(v, hi.get(row), c -> c <= 0), true);
                    return b.isNot() ? not(inside) : inside;
                });
            }
            if (expr instanceof InExpression in) return in(in, next);
            if (expr instanceof CaseExpression c) return cases(c, next);
            if (expr instanceof CastExpression cast) return cast(cast, next);
            if (expr instanceof TrimFunction trim) {
                require(trim.getFromExpression() == null && trim.getTrimSpecification() == null && !trim.isUsingFromKeyword());
                return function("TRIM", List.of(term(trim.getExpression(), next)));
            }
            if (expr instanceof Function f) {
                require(f.getMultipartName().size()==1 && f.getParameters()!=null && f.getNamedParameters()==null &&
                    !f.isAllColumns() && !f.isDistinct() && !f.isUnique() && !f.isEscaped() && !f.isIgnoreNulls() &&
                    f.getKeep()==null && f.getAttribute()==null && f.getOrderByElements()==null);
                return function(f.getName().toUpperCase(Locale.ROOT), f.getParameters().stream().map(e -> term(e, next)).toList());
            }
            throw invalid();
        }

        private Term column(Column col) {
            require(col.getArrayConstructor() == null);
            String name = col.getColumnName();
            if (col.getTable() == null) {
                return switch (name.toLowerCase(Locale.ROOT)) {
                    case "true", "false" -> literal(Type.BOOLEAN, Boolean.valueOf(name));
                    case "origin_exists" -> new Term(Type.BOOLEAN, row -> row.origin() != null);
                    case "destination_exists" -> new Term(Type.BOOLEAN, row -> row.destination() != null);
                    case "difference_type" -> new Term(Type.NUMBER, row -> BigDecimal.valueOf(row.differenceType()));
                    default -> throw invalid();
                };
            }
            String side = col.getTable().getFullyQualifiedName().toLowerCase(Locale.ROOT);
            require(side.equals("a") || side.equals("b"));
            if (name.startsWith("\"") && name.endsWith("\""))
                name = name.substring(1,name.length()-1).replace("\"\"","\"");
            Integer index = positions.get(name.toLowerCase(Locale.ROOT));
            if (index == null) {
                // Keep walking the parsed expression to report both sides. checkMissing rejects it before execution.
                missing.add(side + "." + name);
                return literal(Type.NULL, null);
            }
            Field field = fields.get(index);
            references.add(field.name());
            Type type = "2".equals(field.comparisonType()) ? Type.NUMBER : Type.STRING;
            return new Term(type, row -> {
                List<String> values = side.equals("a") ? row.origin() : row.destination();
                String value = values == null ? null : values.get(index);
                return type == Type.NUMBER && value != null ? checked(new BigDecimal(value.trim())) : value;
            });
        }

        private Term binary(BinaryExpression expr, int next) {
            Term left = term(expr.getLeftExpression(), next);
            Term right = term(expr.getRightExpression(), next);
            Type type = compatible(left.type, right.type);
            if (expr instanceof AndExpression || expr instanceof OrExpression) {
                boolean and = expr instanceof AndExpression;
                require(!and || !((AndExpression)expr).isUseOperator());
                compatible(type, Type.BOOLEAN);
                return new Term(Type.BOOLEAN, row -> logic((Boolean)left.get(row), (Boolean)right.get(row), and));
            }
            if (expr instanceof Addition || expr instanceof Subtraction || expr instanceof Multiplication || expr instanceof Division) {
                compatible(type, Type.NUMBER);
                return new Term(Type.NUMBER, row -> {
                    BigDecimal a = (BigDecimal)left.get(row), b = (BigDecimal)right.get(row);
                    if (a == null || b == null) return null;
                    if (expr instanceof Addition) return checked(a.add(b));
                    if (expr instanceof Subtraction) return checked(a.subtract(b));
                    if (expr instanceof Multiplication) return checked(a.multiply(b));
                    return checked(a.divide(b));
                });
            }
            IntPredicate test;
            if (expr instanceof EqualsTo) test = c -> c == 0;
            else if (expr instanceof NotEqualsTo) test = c -> c != 0;
            else if (expr instanceof GreaterThan) test = c -> c > 0;
            else if (expr instanceof GreaterThanEquals) test = c -> c >= 0;
            else if (expr instanceof MinorThan) test = c -> c < 0;
            else if (expr instanceof MinorThanEquals) test = c -> c <= 0;
            else throw invalid();
            return new Term(Type.BOOLEAN, row -> compare(left.get(row), right.get(row), test));
        }

        private Term in(InExpression in, int next) {
            require(!in.isGlobal() && in.getRightExpression() instanceof ParenthesedExpressionList<?>);
            Term value = term(in.getLeftExpression(), next);
            var list = (ParenthesedExpressionList<?>)in.getRightExpression();
            require(!list.isEmpty());
            countNode();
            var items = list.stream().map(e -> term(e, next+1)).toList();
            Type type = value.type;
            for (Term item : items) type = compatible(type, item.type);
            return new Term(Type.BOOLEAN, row -> {
                Object v = value.get(row);
                Boolean found = false;
                for (Term item : items) {
                    found = logic(found, compare(v, item.get(row), c -> c==0), false);
                    if (Boolean.TRUE.equals(found)) break;
                }
                return in.isNot() ? not(found) : found;
            });
        }

        private Term cases(CaseExpression expr, int next) {
            Term base = expr.getSwitchExpression() == null ? null : term(expr.getSwitchExpression(), next);
            Term fallback = expr.getElseExpression() == null ? literal(Type.NULL, null) : term(expr.getElseExpression(), next);
            Type type = fallback.type;
            List<Term> tests = new ArrayList<>(), results = new ArrayList<>();
            for (WhenClause when : expr.getWhenClauses()) {
                countNode();
                Term test = term(when.getWhenExpression(), next+1);
                compatible(base == null ? Type.BOOLEAN : base.type, test.type);
                Term result = term(when.getThenExpression(), next+1);
                type = compatible(type, result.type);
                tests.add(test);
                results.add(result);
            }
            return new Term(type, row -> {
                Object v = base == null ? null : base.get(row);
                for (int i=0; i<tests.size(); i++) {
                    Object test = tests.get(i).get(row);
                    if (Boolean.TRUE.equals(base == null ? test : compare(v, test, c -> c == 0))) return results.get(i).get(row);
                }
                return fallback.get(row);
            });
        }

        private Term cast(CastExpression cast, int next) {
            require(cast.isUseCastKeyword() && "CAST".equalsIgnoreCase(cast.keyword));
            Term value = term(cast.getLeftExpression(), next);
            var target = cast.getColDataType();
            require(target != null && target.getCharacterSet() == null && (target.getArrayData()==null || target.getArrayData().isEmpty()));
            var args = target.getArgumentsStringList();
            var type = target.getDataType().toUpperCase(Locale.ROOT);
            if (Set.of("CHAR","VARCHAR","TEXT","STRING").contains(type)) {
                require(args == null || args.isEmpty());
                return unary(value, Type.STRING, x -> x instanceof BigDecimal n ? n.toPlainString() : x.toString());
            }
            require(Set.of("DECIMAL","NUMERIC").contains(type) && value.type != Type.BOOLEAN);
            int precision = 0, scale = 0;
            if (args != null && !args.isEmpty()) {
                require(args.size() <= 2);
                precision = Integer.parseInt(args.get(0));
                scale = args.size()==2 ? Integer.parseInt(args.get(1)) : 0;
                require(precision > 0 && precision <= 4096 && scale >= 0 && scale <= precision);
            }
            final int p = precision, s = scale;
            return unary(value, Type.NUMBER, x -> {
                BigDecimal n = x instanceof BigDecimal number ? number : checked(new BigDecimal(x.toString().trim()));
                if (p == 0) return n;
                n = checked(n.setScale(s, RoundingMode.HALF_UP));
                if (n.precision() > p) throw new ArithmeticException("Decimal precision");
                return n;
            });
        }

        private Term substring(List<Term> args) {
            require(args.size() == 2 || args.size() == 3);
            Term source = args.get(0);
            Term position = args.get(1);
            Term length = args.size() == 3 ? args.get(2) : literal(Type.NUMBER, BigDecimal.valueOf(Integer.MAX_VALUE));
            compatible(source.type, Type.STRING);
            compatible(position.type, Type.NUMBER);
            compatible(length.type, Type.NUMBER);
            return new Term(Type.STRING, row -> {
                String value = (String) source.get(row);
                BigDecimal start = (BigDecimal) position.get(row);
                BigDecimal size = (BigDecimal) length.get(row);
                if (value == null || start == null || size == null) return null;
                int index = start.intValueExact();
                int limit = size.intValueExact();
                int count = value.codePointCount(0, value.length());
                int offset = index > 0 ? index - 1 : count + index;
                if (offset < 0 || offset >= count || limit <= 0) return "";
                int begin = value.offsetByCodePoints(0, offset);
                int end = value.offsetByCodePoints(begin, Math.min(limit, count - offset));
                return value.substring(begin, end);
            });
        }

        private Term function(String name, List<Term> args) {
            require(!args.isEmpty());
            if (name.equals("SUBSTRING") || name.equals("SUBSTR")) return substring(args);
            Term first = args.get(0);
            if (name.equals("COALESCE")) {
                require(args.size() >= 2);
                Type type = Type.NULL;
                for (Term arg : args) type = compatible(type, arg.type);
                return new Term(type, row -> {
                    for (Term arg : args) { Object value = arg.get(row); if (value != null) return value; }
                    return null;
                });
            }
            if (name.equals("NULLIF")) {
                require(args.size()==2);
                compatible(first.type, args.get(1).type);
                return new Term(first.type, row -> {
                    Object a = first.get(row);
                    return Boolean.TRUE.equals(compare(a,args.get(1).get(row), c -> c==0)) ? null : a;
                });
            }
            if (name.equals("ROUND")) {
                require(args.size() <= 2);
                for (Term arg : args) compatible(arg.type, Type.NUMBER);
                return new Term(Type.NUMBER, row -> {
                    BigDecimal n = (BigDecimal)first.get(row);
                    BigDecimal scale = args.size()==2 ? (BigDecimal)args.get(1).get(row) : BigDecimal.ZERO;
                    if (n == null || scale == null) return null;
                    int s = scale.intValueExact();
                    if (Math.abs((long)s)>4096) throw new ArithmeticException("Round scale");
                    return checked(n.setScale(s, RoundingMode.HALF_UP));
                });
            }
            require(args.size() == 1);
            if (name.equals("ABS")) {
                compatible(first.type, Type.NUMBER);
                return unary(first, Type.NUMBER, x -> ((BigDecimal)x).abs());
            }
            compatible(first.type, Type.STRING);
            return switch (name) {
                case "TRIM" -> unary(first, Type.STRING, x -> trimSpaces((String)x));
                case "UPPER" -> unary(first, Type.STRING, x -> ((String)x).toUpperCase(Locale.ROOT));
                case "LOWER" -> unary(first, Type.STRING, x -> ((String)x).toLowerCase(Locale.ROOT));
                case "LENGTH","CHAR_LENGTH" -> unary(first, Type.NUMBER, x -> BigDecimal.valueOf(((String)x).codePointCount(0, ((String)x).length())));
                default -> throw invalid();
            };
        }
    }
}
