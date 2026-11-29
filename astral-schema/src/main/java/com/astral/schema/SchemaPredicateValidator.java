package com.astral.schema;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Validates and renders the deliberately small, typed partial-index predicate language. */
public final class SchemaPredicateValidator {
    public static final int MAX_DEPTH = 4;
    public static final int MAX_ITEMS = 32;

    private SchemaPredicateValidator() {}

    /** Validates all index columns, sort metadata, and predicates in a schema. */
    public static void validateSchema(TableSchema schema) {
        Objects.requireNonNull(schema, "schema");
        Map<String, FieldSchema> fields = fieldsByColumn(schema);
        if (schema.getClockPolicy() == null) {
            throw new IllegalArgumentException("clockPolicy must be LEGACY or UTC_DATABASE");
        }
        for (FieldSchema field : fields.values()) {
            if (field.getPrecision() != null || field.getScale() != null) {
                String type =
                        field.getJdbcType() == null ? "" : field.getJdbcType().trim();
                int precision = field.getPrecision() == null ? 10 : field.getPrecision();
                int scale = field.getScale() == null ? 2 : field.getScale();
                if ((!type.equalsIgnoreCase("DECIMAL") && !type.equalsIgnoreCase("NUMERIC"))
                        || precision < 1
                        || precision > 65
                        || scale < 0
                        || scale > precision) {
                    throw new IllegalArgumentException("Invalid decimal precision/scale: " + field.getColumnName());
                }
            }
        }
        validateManagedConstraints(schema, fields);
        if (schema.getIndexes() == null) {
            return;
        }
        for (IndexSchema index : schema.getIndexes()) {
            if (index == null) {
                throw new IllegalArgumentException("索引定义不能为空");
            }
            if (index.getColumns() == null || index.getColumns().isEmpty()) {
                throw new IllegalArgumentException("索引缺少索引列");
            }
            Set<String> columns = new HashSet<>();
            for (String column : index.getColumns()) {
                SqlIdentifiers.requireValid(column, "索引列");
                if (!fields.containsKey(column)) {
                    throw new IllegalArgumentException("索引列不存在: " + column);
                }
                if (!columns.add(column)) {
                    throw new IllegalArgumentException("索引列重复: " + column);
                }
            }
            if (index.getColumnOrders() != null) {
                for (Map.Entry<String, IndexSchema.SortOrder> order :
                        index.getColumnOrders().entrySet()) {
                    if (!columns.contains(order.getKey())) {
                        throw new IllegalArgumentException("排序列必须属于索引列: " + order.getKey());
                    }
                    if (order.getValue() == null) {
                        throw new IllegalArgumentException("索引排序方向不能为空: " + order.getKey());
                    }
                }
            }
            if (index.getPredicate() != null) {
                validatePredicate(schema, index.getPredicate());
            }
        }
    }

    /** Validates a predicate against declared columns and their unambiguous JDBC types. */
    public static void validatePredicate(TableSchema schema, IndexPredicate predicate) {
        Objects.requireNonNull(predicate, "predicate");
        Counter counter = new Counter();
        validateNode(fieldsByColumn(schema), predicate, 1, counter);
    }

    /** Renders a validated predicate as SQL using only quoted identifiers and typed literals. */
    public static String renderPostgres(TableSchema schema, IndexPredicate predicate) {
        validatePredicate(schema, predicate);
        return render(fieldsByColumn(schema), predicate);
    }

    /** Returns the declared literal type for a column, refusing unknown or ambiguous JDBC types. */
    public static IndexPredicate.LiteralType literalTypeForColumn(TableSchema schema, String column) {
        FieldSchema field = fieldsByColumn(schema).get(column);
        if (field == null) {
            throw new IllegalArgumentException("谓词列不存在: " + column);
        }
        return literalType(field);
    }

    /** Canonical, order-insensitive predicate signature for DDL diffing and catalog comparison. */
    public static String canonicalPredicate(TableSchema schema, IndexPredicate predicate) {
        validatePredicate(schema, predicate);
        return canonical(fieldsByColumn(schema), predicate);
    }

    /** Canonicalizes a catalog expression in the supported PostgreSQL expression subset. */
    public static String normalizePostgresPredicate(TableSchema schema, String expression) {
        if (expression == null || expression.isBlank()) {
            return "";
        }
        IndexPredicate predicate = new PgPredicateParser(schema, expression).parse();
        return canonicalPredicate(schema, predicate);
    }

    /** Canonical typed literal used when converting supported catalog syntax to the AST. */
    static IndexPredicate.Literal literalForCatalog(TableSchema schema, String column, String value) {
        IndexPredicate.Literal literal = new IndexPredicate.Literal();
        literal.setType(literalTypeForColumn(schema, column));
        literal.setValue(value);
        return literal;
    }

    private static Map<String, FieldSchema> fieldsByColumn(TableSchema schema) {
        Objects.requireNonNull(schema, "schema");
        if (schema.getFields() == null) {
            throw new IllegalArgumentException("表字段定义不能为空");
        }
        Map<String, FieldSchema> fields = new HashMap<>();
        for (FieldSchema field : schema.getFields()) {
            if (field == null || field.getColumnName() == null) {
                continue;
            }
            if (fields.putIfAbsent(field.getColumnName(), field) != null) {
                throw new IllegalArgumentException("表字段列名不唯一: " + field.getColumnName());
            }
        }
        return fields;
    }

    private static boolean isValidatorId(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        for (String segment : value.split("[.]", -1)) {
            if (!segment.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")) {
                return false;
            }
        }
        return true;
    }

    private static void validateManagedConstraints(TableSchema schema, Map<String, FieldSchema> fields) {
        if (schema.getManagedConstraints() == null) {
            return;
        }
        Set<String> names = new HashSet<>();
        for (TableSchema.ManagedConstraint constraint : schema.getManagedConstraints()) {
            if (constraint == null) {
                throw new IllegalArgumentException("managed constraint cannot be null");
            }
            SqlIdentifiers.requireValid(constraint.getName(), "managed constraint name");
            if (!names.add(constraint.getName())) {
                throw new IllegalArgumentException("duplicate managed constraint: " + constraint.getName());
            }
            if (constraint.getKind() == null) {
                throw new IllegalArgumentException("managed constraint kind is required: " + constraint.getName());
            }
            if (!isValidatorId(constraint.getValidatorId())) {
                throw new IllegalArgumentException(
                        "managed constraint validatorId is invalid: " + constraint.getName());
            }
            if (constraint.getColumns() == null || constraint.getColumns().isEmpty()) {
                throw new IllegalArgumentException("managed constraint columns are required: " + constraint.getName());
            }
            Set<String> columns = new HashSet<>();
            for (String column : constraint.getColumns()) {
                SqlIdentifiers.requireValid(column, "managed constraint column");
                if (!fields.containsKey(column)) {
                    throw new IllegalArgumentException("managed constraint column does not exist: " + column);
                }
                if (!columns.add(column)) {
                    throw new IllegalArgumentException("duplicate managed constraint column: " + column);
                }
            }
        }
    }

    private static void validateNode(
            Map<String, FieldSchema> fields, IndexPredicate predicate, int depth, Counter counter) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("predicate depth exceeds " + MAX_DEPTH);
        }
        if (++counter.items > MAX_ITEMS) {
            throw new IllegalArgumentException("predicate items exceed " + MAX_ITEMS);
        }
        if (predicate.getOp() == null) {
            throw new IllegalArgumentException("predicate op is required");
        }
        switch (predicate.getOp()) {
            case AND -> {
                requireUnused(predicate, false, false, true);
                List<IndexPredicate> items = predicate.getItems();
                if (items == null || items.size() < 2 || items.size() > MAX_ITEMS) {
                    throw new IllegalArgumentException("AND requires 2.." + MAX_ITEMS + " items");
                }
                for (IndexPredicate item : items) {
                    if (item == null) {
                        throw new IllegalArgumentException("AND item cannot be null");
                    }
                    validateNode(fields, item, depth + 1, counter);
                }
            }
            case EQ -> {
                FieldSchema field = requireColumn(fields, predicate.getColumn());
                requireUnused(predicate, true, true, false);
                if (++counter.literals > MAX_ITEMS) {
                    throw new IllegalArgumentException("predicate literals exceed " + MAX_ITEMS);
                }
                validateLiteral(field, predicate.getLiteral());
            }
            case IN -> {
                FieldSchema field = requireColumn(fields, predicate.getColumn());
                requireUnused(predicate, true, false, false);
                List<IndexPredicate.Literal> literals = predicate.getLiterals();
                if (literals == null || literals.isEmpty() || literals.size() > MAX_ITEMS) {
                    throw new IllegalArgumentException("IN requires 1.." + MAX_ITEMS + " typed literals");
                }
                counter.literals += literals.size();
                if (counter.literals > MAX_ITEMS) {
                    throw new IllegalArgumentException("predicate items exceed " + MAX_ITEMS);
                }
                for (IndexPredicate.Literal literal : literals) {
                    validateLiteral(field, literal);
                }
            }
            case IS_NULL, IS_NOT_NULL -> {
                requireColumn(fields, predicate.getColumn());
                requireUnused(predicate, true, false, false);
            }
        }
    }

    private static void requireUnused(
            IndexPredicate predicate, boolean hasColumn, boolean hasLiteral, boolean hasItems) {
        if (hasColumn != (predicate.getColumn() != null)
                || hasLiteral != (predicate.getLiteral() != null)
                || hasItems != (predicate.getItems() != null)
                || (predicate.getOp() != IndexPredicate.Operator.IN && predicate.getLiterals() != null)) {
            throw new IllegalArgumentException("predicate contains fields not allowed for " + predicate.getOp());
        }
    }

    private static FieldSchema requireColumn(Map<String, FieldSchema> fields, String column) {
        SqlIdentifiers.requireValid(column, "谓词列");
        FieldSchema field = fields.get(column);
        if (field == null) {
            throw new IllegalArgumentException("谓词列不存在: " + column);
        }
        return field;
    }

    private static void validateLiteral(FieldSchema field, IndexPredicate.Literal literal) {
        if (literal == null || literal.getType() == null || literal.getValue() == null) {
            throw new IllegalArgumentException("predicate literal type and value are required");
        }
        IndexPredicate.LiteralType expected = literalType(field);
        if (literal.getType() != expected) {
            throw new IllegalArgumentException(
                    "literal type " + literal.getType() + " does not match column JDBC type " + field.getJdbcType());
        }
        String value = literal.getValue();
        try {
            switch (expected) {
                case STRING -> {}
                case INTEGER -> new BigInteger(value);
                case DECIMAL -> new BigDecimal(value);
                case BOOLEAN -> {
                    if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                        throw new IllegalArgumentException("invalid BOOLEAN predicate literal: " + value);
                    }
                }
                case DATE -> LocalDate.parse(value);
                case TIME -> LocalTime.parse(value);
                case TIMESTAMP -> {
                    try {
                        LocalDateTime.parse(value);
                    } catch (DateTimeParseException ignored) {
                        OffsetDateTime.parse(value);
                    }
                }
            }
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new IllegalArgumentException("invalid " + expected + " predicate literal: " + value, e);
        }
    }

    private static IndexPredicate.LiteralType literalType(FieldSchema field) {
        String jdbcType = field.getJdbcType();
        if (jdbcType == null || jdbcType.isBlank()) {
            throw new IllegalArgumentException("谓词列缺少明确 JDBC 类型: " + field.getColumnName());
        }
        return switch (jdbcType.trim().toUpperCase(Locale.ROOT)) {
            case "VARCHAR", "LONGVARCHAR", "CHAR", "TEXT", "CLOB" -> IndexPredicate.LiteralType.STRING;
            case "BIGINT", "INT", "INTEGER", "SMALLINT", "TINYINT" -> IndexPredicate.LiteralType.INTEGER;
            case "DECIMAL", "NUMERIC", "FLOAT", "DOUBLE", "REAL" -> IndexPredicate.LiteralType.DECIMAL;
            case "BOOLEAN" -> IndexPredicate.LiteralType.BOOLEAN;
            case "DATE" -> IndexPredicate.LiteralType.DATE;
            case "TIME" -> IndexPredicate.LiteralType.TIME;
            case "TIMESTAMP", "DATETIME" -> IndexPredicate.LiteralType.TIMESTAMP;
            default ->
                throw new IllegalArgumentException("predicate is unsupported for ambiguous JDBC type " + jdbcType
                        + " on " + field.getColumnName());
        };
    }

    private static String render(Map<String, FieldSchema> fields, IndexPredicate predicate) {
        return switch (predicate.getOp()) {
            case AND ->
                "("
                        + predicate.getItems().stream()
                                .map(item -> render(fields, item))
                                .collect(java.util.stream.Collectors.joining(" AND "))
                        + ")";
            case EQ -> quoteColumn(predicate.getColumn()) + " = " + renderLiteral(predicate.getLiteral());
            case IN ->
                quoteColumn(predicate.getColumn()) + " IN ("
                        + predicate.getLiterals().stream()
                                .map(SchemaPredicateValidator::renderLiteral)
                                .collect(java.util.stream.Collectors.joining(", "))
                        + ")";
            case IS_NULL -> quoteColumn(predicate.getColumn()) + " IS NULL";
            case IS_NOT_NULL -> quoteColumn(predicate.getColumn()) + " IS NOT NULL";
        };
    }

    private static String renderLiteral(IndexPredicate.Literal literal) {
        String value = normalizeLiteral(literal);
        return switch (literal.getType()) {
            case STRING -> "'" + value.replace("'", "''") + "'";
            case INTEGER, DECIMAL -> value;
            case BOOLEAN -> value.toUpperCase(Locale.ROOT);
            case DATE -> "DATE '" + value + "'";
            case TIME -> "TIME '" + value + "'";
            case TIMESTAMP -> "TIMESTAMP '" + value.replace("'", "''") + "'";
        };
    }

    private static String normalizeLiteral(IndexPredicate.Literal literal) {
        return switch (literal.getType()) {
            case STRING, DATE, TIME, TIMESTAMP -> literal.getValue();
            case INTEGER -> new BigInteger(literal.getValue()).toString();
            case DECIMAL ->
                new BigDecimal(literal.getValue()).stripTrailingZeros().toPlainString();
            case BOOLEAN -> Boolean.parseBoolean(literal.getValue()) ? "true" : "false";
        };
    }

    private static String canonical(Map<String, FieldSchema> fields, IndexPredicate predicate) {
        return switch (predicate.getOp()) {
            case AND -> {
                List<String> children = new ArrayList<>();
                collectAnd(fields, predicate, children);
                children.sort(Comparator.naturalOrder());
                yield "AND(" + String.join(",", children) + ")";
            }
            case EQ -> "EQ(" + predicate.getColumn() + "," + canonicalLiteral(predicate.getLiteral()) + ")";
            case IN -> {
                TreeSet<String> values = new TreeSet<>();
                for (IndexPredicate.Literal literal : predicate.getLiterals()) {
                    values.add(canonicalLiteral(literal));
                }
                yield "IN(" + predicate.getColumn() + "," + String.join(",", values) + ")";
            }
            case IS_NULL -> "IS_NULL(" + predicate.getColumn() + ")";
            case IS_NOT_NULL -> "IS_NOT_NULL(" + predicate.getColumn() + ")";
        };
    }

    private static void collectAnd(Map<String, FieldSchema> fields, IndexPredicate node, List<String> result) {
        if (node.getOp() == IndexPredicate.Operator.AND) {
            for (IndexPredicate child : node.getItems()) {
                collectAnd(fields, child, result);
            }
        } else {
            result.add(canonical(fields, node));
        }
    }

    private static String canonicalLiteral(IndexPredicate.Literal literal) {
        String value = normalizeLiteral(literal);
        return literal.getType().name() + ":" + value.length() + ":" + value;
    }

    private static String quoteColumn(String column) {
        return SqlIdentifiers.quote(SqlIdentifiers.requireValid(column, "谓词列"));
    }

    private static final class Counter {
        private int items;
        private int literals;
    }

    private static final class PgPredicateParser {
        private final TableSchema schema;
        private final List<String> tokens;
        private int position;

        private PgPredicateParser(TableSchema schema, String input) {
            this.schema = schema;
            this.tokens = tokenize(input);
        }

        private IndexPredicate parse() {
            IndexPredicate result = parseExpression();
            if (position != tokens.size()) {
                throw unsupported("unexpected token " + peek());
            }
            validatePredicate(schema, result);
            return result;
        }

        private IndexPredicate parseExpression() {
            List<IndexPredicate> terms = new ArrayList<>();
            terms.add(parseTerm());
            while (take("AND")) {
                terms.add(parseTerm());
            }
            if (terms.size() == 1) {
                return terms.getFirst();
            }
            IndexPredicate and = new IndexPredicate();
            and.setOp(IndexPredicate.Operator.AND);
            and.setItems(terms);
            return and;
        }

        private IndexPredicate parseTerm() {
            int start = position;
            String column;
            try {
                column = catalogColumn(0);
            } catch (IllegalArgumentException failure) {
                position = start;
                if (!take("(")) throw failure;
                IndexPredicate grouped = parseExpression();
                expect(")");
                return grouped;
            }
            IndexPredicate node;
            if (take("IS")) {
                boolean not = take("NOT");
                expect("NULL");
                node = node(not ? IndexPredicate.Operator.IS_NOT_NULL : IndexPredicate.Operator.IS_NULL, column);
            } else if (take("IN")) {
                expect("(");
                List<IndexPredicate.Literal> values = new ArrayList<>();
                do {
                    values.add(catalogLiteral(column));
                } while (take(","));
                expect(")");
                node = node(IndexPredicate.Operator.IN, column);
                node.setLiterals(values);
            } else {
                expect("=");
                if (take("ANY")) {
                    expect("(");
                    List<IndexPredicate.Literal> values = catalogArray(column, 0);
                    expect(")");
                    node = node(IndexPredicate.Operator.IN, column);
                    node.setLiterals(values);
                } else {
                    node = node(IndexPredicate.Operator.EQ, column);
                    node.setLiteral(catalogLiteral(column));
                }
            }
            return node;
        }

        private String catalogColumn(int depth) {
            if (depth > 16) throw unsupported("too many column parentheses");
            String column;
            if (take("(")) {
                column = catalogColumn(depth + 1);
                expect(")");
            } else {
                column = identifier(next());
                if (!fieldsByColumn(schema).containsKey(column))
                    throw unsupported("unknown column or expression " + column);
            }
            skipCast(column, false, true);
            return column;
        }

        private List<IndexPredicate.Literal> catalogArray(String column, int depth) {
            if (depth > 16) throw unsupported("too many array parentheses");
            List<IndexPredicate.Literal> values;
            if (take("(")) {
                values = catalogArray(column, depth + 1);
                expect(")");
            } else {
                expect("ARRAY");
                expect("[");
                values = new ArrayList<>();
                if (!take("]")) {
                    do {
                        values.add(catalogLiteral(column));
                    } while (take(","));
                    expect("]");
                }
            }
            skipCast(column, true, false);
            return values;
        }

        private IndexPredicate.Literal catalogLiteral(String column) {
            String token = next();
            String value;
            if (token.startsWith("'")) {
                value = token.substring(1, token.length() - 1).replace("''", "'");
            } else {
                value = token;
            }
            skipCast(column, false, false);
            return literalForCatalog(schema, column, value);
        }

        private void skipCast(String column, boolean array, boolean columnOperand) {
            if (!take("::")) {
                return;
            }
            List<String> castParts = new ArrayList<>();
            while (position < tokens.size()) {
                String token = peek();
                if (Set.of(",", "]", ")", "=", "AND", "OR", "IS", "IN").contains(token.toUpperCase(Locale.ROOT))) {
                    break;
                }
                if (token.equals("[")) {
                    next();
                    expect("]");
                    castParts.add("[]");
                    continue;
                }
                if (!token.matches("[A-Za-z_][A-Za-z0-9_$.\\\"]*")) {
                    throw unsupported("invalid cast token " + token);
                }
                castParts.add(next().toLowerCase(Locale.ROOT));
            }
            String cast = String.join(" ", castParts).replace(" []", "[]").replace("pg_catalog.", "");
            if (cast.isBlank()
                    || !compatibleCast(literalTypeForColumn(schema, column), cast, array)
                    || (columnOperand && !preservesColumnValue(column, cast))) {
                throw unsupported("unsupported cast " + cast + " for column " + column);
            }
        }

        private boolean preservesColumnValue(String column, String cast) {
            String source = fieldsByColumn(schema).get(column).getJdbcType().toUpperCase(Locale.ROOT);
            return switch (source) {
                case "VARCHAR", "TEXT", "LONGVARCHAR" ->
                    Set.of("text", "varchar", "character varying").contains(cast);
                case "SMALLINT", "TINYINT" ->
                    Set.of("int2", "smallint", "int4", "integer", "int", "int8", "bigint")
                            .contains(cast);
                case "INT", "INTEGER" ->
                    Set.of("int4", "integer", "int", "int8", "bigint").contains(cast);
                case "BIGINT" -> Set.of("int8", "bigint").contains(cast);
                case "DECIMAL", "NUMERIC" -> Set.of("decimal", "numeric").contains(cast);
                case "BOOLEAN", "BIT" -> Set.of("boolean", "bool").contains(cast);
                case "DATE" -> cast.equals("date");
                case "TIME" -> Set.of("time", "time without time zone").contains(cast);
                case "TIMESTAMP", "DATETIME" ->
                    Set.of("timestamp", "timestamp without time zone").contains(cast);
                default -> false;
            };
        }

        private static boolean compatibleCast(IndexPredicate.LiteralType type, String cast, boolean array) {
            String base = array && cast.endsWith("[]") ? cast.substring(0, cast.length() - 2) : cast;
            if (array != cast.endsWith("[]")) {
                return false;
            }
            return switch (type) {
                case STRING -> Set.of("text", "varchar", "character varying").contains(base);
                case INTEGER ->
                    Set.of("int2", "smallint", "int4", "integer", "int", "int8", "bigint")
                            .contains(base);
                case DECIMAL ->
                    Set.of("numeric", "decimal", "float4", "real", "float8", "double precision")
                            .contains(base);
                case BOOLEAN -> Set.of("bool", "boolean").contains(base);
                case DATE -> "date".equals(base);
                case TIME -> Set.of("time", "time without time zone").contains(base);
                case TIMESTAMP ->
                    Set.of("timestamp", "timestamp without time zone").contains(base);
            };
        }

        private boolean take(String expected) {
            if (position < tokens.size() && tokens.get(position).equalsIgnoreCase(expected)) {
                position++;
                return true;
            }
            return false;
        }

        private void expect(String expected) {
            if (!take(expected)) {
                throw unsupported("expected " + expected + " but found " + peek());
            }
        }

        private String next() {
            if (position >= tokens.size()) {
                throw unsupported("unexpected end of predicate");
            }
            return tokens.get(position++);
        }

        private String peek() {
            return position < tokens.size() ? tokens.get(position) : "<end>";
        }

        private static String identifier(String token) {
            if (token.startsWith("\"")) {
                return token.substring(1, token.length() - 1).replace("\"\"", "\"");
            }
            if (token.matches("[A-Za-z_][A-Za-z0-9_$]*")) {
                return token.toLowerCase(Locale.ROOT);
            }
            throw unsupported("invalid column token " + token);
        }

        private static IndexPredicate node(IndexPredicate.Operator op, String column) {
            IndexPredicate node = new IndexPredicate();
            node.setOp(op);
            node.setColumn(column);
            return node;
        }

        private static IllegalArgumentException unsupported(String detail) {
            return new IllegalArgumentException("UNSUPPORTED PostgreSQL predicate: " + detail);
        }

        private static List<String> tokenize(String input) {
            List<String> result = new ArrayList<>();
            int index = 0;
            while (index < input.length()) {
                char ch = input.charAt(index);
                if (Character.isWhitespace(ch)) {
                    index++;
                    continue;
                }
                if (ch == '\'') {
                    StringBuilder literal = new StringBuilder("'");
                    index++;
                    boolean closed = false;
                    while (index < input.length()) {
                        char current = input.charAt(index++);
                        literal.append(current);
                        if (current == '\'') {
                            if (index < input.length() && input.charAt(index) == '\'') {
                                literal.append(input.charAt(index++));
                            } else {
                                closed = true;
                                break;
                            }
                        }
                    }
                    if (!closed) {
                        throw unsupported("unterminated string literal");
                    }
                    result.add(literal.toString());
                    continue;
                }
                if (ch == '"') {
                    StringBuilder identifier = new StringBuilder("\"");
                    index++;
                    boolean closed = false;
                    while (index < input.length()) {
                        char current = input.charAt(index++);
                        identifier.append(current);
                        if (current == '"') {
                            if (index < input.length() && input.charAt(index) == '"') {
                                identifier.append(input.charAt(index++));
                            } else {
                                closed = true;
                                break;
                            }
                        }
                    }
                    if (!closed) {
                        throw unsupported("unterminated quoted identifier");
                    }
                    result.add(identifier.toString());
                    continue;
                }
                if (ch == ':' && index + 1 < input.length() && input.charAt(index + 1) == ':') {
                    result.add("::");
                    index += 2;
                    continue;
                }
                if ("()[],=".indexOf(ch) >= 0) {
                    result.add(String.valueOf(ch));
                    index++;
                    continue;
                }
                int start = index;
                while (index < input.length()
                        && !Character.isWhitespace(input.charAt(index))
                        && "()[],='\"".indexOf(input.charAt(index)) < 0
                        && !(input.charAt(index) == ':'
                                && index + 1 < input.length()
                                && input.charAt(index + 1) == ':')) {
                    index++;
                }
                if (start == index) {
                    throw unsupported("invalid character " + ch);
                }
                result.add(input.substring(start, index));
            }
            return result;
        }
    }
}
