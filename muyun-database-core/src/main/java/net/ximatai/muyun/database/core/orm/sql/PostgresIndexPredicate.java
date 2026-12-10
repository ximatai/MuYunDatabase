package net.ximatai.muyun.database.core.orm.sql;

import net.ximatai.muyun.database.core.metadata.DBTable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class PostgresIndexPredicate {

    private PostgresIndexPredicate() {}

    static boolean equivalent(String actual, String expected, DBTable table) {
        return normalizePredicate(actual, table).equals(normalizePredicate(expected, table));
    }

    private static final String SQL_IDENTIFIER = "(?:\"(?:\"\"|[^\"])+\"|[A-Za-z_][A-Za-z0-9_]*)";
    private static final Pattern SIMPLE_BOOLEAN_PREDICATE = Pattern.compile(
            "^\\(?(" + SQL_IDENTIFIER + ")\\)?\\s*=\\s*(true|false)$");
    private static final Pattern SIMPLE_NULL_PREDICATE = Pattern.compile(
            "^\\(?(" + SQL_IDENTIFIER + ")\\)? (is (?:not )?null)$");
    private static final Pattern TEXT_CAST = Pattern.compile("^(.*)::\\s*(text|character varying|varchar)$", Pattern.DOTALL);
    private static final Pattern TEXT_ARRAY_CAST = Pattern.compile("^(.*)::\\s*(text|character varying|varchar)\\[\\]$", Pattern.DOTALL);
    private static final Pattern LITERAL_TEXT_CAST = Pattern.compile("^::\\s*(?:character varying|varchar|text)(?![a-z0-9_\\[(])");
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:''|[^'])*'", Pattern.DOTALL);
    private static final Pattern SIMPLE_IN_PREDICATE = Pattern.compile(
            "^(" + SQL_IDENTIFIER + ")\\s+in\\s*\\((.*)\\)$", Pattern.DOTALL);
    private static final Pattern EQUALITY = Pattern.compile("^(.+?)\\s*=\\s*(.+)$", Pattern.DOTALL);
    private static final Pattern ARRAY_EXPRESSION = Pattern.compile("^array\\s*\\[(.*)]$", Pattern.DOTALL);

    private static String normalizePredicate(String predicate, DBTable table) {
        if (predicate == null || predicate.isBlank()) return "";
        String normalized = stripOuterParentheses(normalizeSqlOutsideLiterals(predicate));
        // Preserve boolean grouping; only normalize recognized, semantics-preserving forms.
        for (String operator : List.of("or", "and")) {
            List<String> terms = splitBooleanTerms(normalized, operator);
            if (terms.size() > 1) {
                return terms.stream().map(term -> normalizePredicate(term, table))
                        .map(term -> "(" + term + ")").collect(Collectors.joining(" " + operator + " "));
            }
        }
        Matcher booleanComparison = SIMPLE_BOOLEAN_PREDICATE.matcher(normalized);
        if (booleanComparison.matches() && !List.of("true", "false", "null").contains(booleanComparison.group(1))) {
            String identifier = canonicalIdentifier(booleanComparison.group(1));
            return booleanComparison.group(2).equals("true") ? identifier : "not (" + identifier + ")";
        }
        if (normalized.startsWith("not ")) return "not (" + normalizePredicate(normalized.substring(4), table) + ")";
        Matcher nullCheck = SIMPLE_NULL_PREDICATE.matcher(normalized);
        if (nullCheck.matches() && !List.of("true", "false", "null").contains(nullCheck.group(1))) return canonicalIdentifier(nullCheck.group(1)) + " " + nullCheck.group(2);
        if (List.of("true", "false", "null").contains(normalized)) return normalized;
        if (normalized.matches(SQL_IDENTIFIER)) return canonicalIdentifier(normalized);
        Matcher in = SIMPLE_IN_PREDICATE.matcher(normalized);
        if (in.matches() && !List.of("true", "false", "null").contains(in.group(1))) {
            List<String> values = parseStringLiteralList(in.group(2));
            if (values != null) return canonicalIdentifier(in.group(1)) + " in (" + String.join(",", values) + ")";
        }
        Matcher equality = EQUALITY.matcher(normalized);
        if (equality.matches()) {
            String left = textOperand(equality.group(1), table);
            String right = stripOuterParentheses(equality.group(2));
            if (left != null && right.startsWith("any (") && right.endsWith(")")) {
                String array = stripOuterParentheses(right.substring(4));
                Matcher cast = TEXT_ARRAY_CAST.matcher(array);
                while (cast.matches()) {
                    array = stripOuterParentheses(cast.group(1));
                    cast = TEXT_ARRAY_CAST.matcher(array);
                }
                Matcher values = ARRAY_EXPRESSION.matcher(array);
                List<String> literals = values.matches() ? parseStringLiteralList(values.group(1)) : null;
                if (literals != null) return left + " in (" + String.join(",", literals) + ")";
            }
            String literal = textOperand(right, table);
            if (left != null && literal != null && STRING_LITERAL.matcher(literal).matches())
                return left + " in (" + literal + ")";
        }
        return normalized;
    }

    /** Casts on non-text columns, typmods, functions and non-text literals retain their meaning. */
    private static String textOperand(String expression, DBTable table) {
        String value = stripOuterParentheses(expression);
        boolean casted = false;
        Matcher cast = TEXT_CAST.matcher(value);
        while (cast.matches()) {
            casted = true;
            value = stripOuterParentheses(cast.group(1));
            cast = TEXT_CAST.matcher(value);
        }
        if (STRING_LITERAL.matcher(value).matches()) return value;
        if (!value.matches(SQL_IDENTIFIER) || List.of("true", "false", "null").contains(value)) return null;
        String name = value.startsWith("\"") ? value.substring(1, value.length() - 1).replace("\"\"", "\"") : value;
        if (casted && (!table.contains(name) || !List.of("varchar", "character varying", "text")
                .contains(table.getColumn(name).getType().toLowerCase(Locale.ROOT)))) return null;
        return canonicalIdentifier(value);
    }

    private static List<String> splitBooleanTerms(String expression, String operator) {
        List<String> terms = new ArrayList<>();
        int depth = 0, start = 0;
        char quote = 0;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    if (i + 1 < expression.length() && expression.charAt(i + 1) == quote) i++;
                    else quote = 0;
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '(' || ch == '[') {
                depth++;
            } else if (ch == ')' || ch == ']') {
                depth--;
            } else if (depth == 0 && expression.startsWith(" " + operator + " ", i)) {
                terms.add(expression.substring(start, i));
                start = i + operator.length() + 2;
                i = start - 1;
            }
        }
        terms.add(expression.substring(start));
        return terms;
    }

    private static String normalizeSqlOutsideLiterals(String sql) {
        StringBuilder result = new StringBuilder(sql.length());
        boolean singleQuoted = false;
        boolean doubleQuoted = false;
        boolean pendingWhitespace = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (singleQuoted) {
                result.append(ch);
                if (ch == '\'' && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    result.append(sql.charAt(++i));
                } else if (ch == '\'') {
                    singleQuoted = false;
                }
                continue;
            }
            if (doubleQuoted) {
                result.append(ch);
                if (ch == '"' && i + 1 < sql.length() && sql.charAt(i + 1) == '"') {
                    result.append(sql.charAt(++i));
                } else if (ch == '"') {
                    doubleQuoted = false;
                }
                continue;
            }
            if (Character.isWhitespace(ch)) {
                pendingWhitespace = result.length() > 0;
                continue;
            }
            if (pendingWhitespace) {
                result.append(' ');
                pendingWhitespace = false;
            }
            if (ch == '\'') {
                singleQuoted = true;
                result.append(ch);
            } else if (ch == '"') {
                doubleQuoted = true;
                result.append(ch);
            } else {
                result.append(Character.toLowerCase(ch));
            }
        }
        return result.toString().trim();
    }

    private static String stripOuterParentheses(String expression) {
        String result = expression.trim();
        while (result.startsWith("(") && result.endsWith(")") && enclosesWholeExpression(result)) {
            result = result.substring(1, result.length() - 1).trim();
        }
        return result;
    }

    private static boolean enclosesWholeExpression(String expression) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    if (i + 1 < expression.length() && expression.charAt(i + 1) == quote) i++;
                    else quote = 0;
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')' && --depth == 0 && i < expression.length() - 1) {
                return false;
            }
        }
        return depth == 0 && quote == 0;
    }

    private static List<String> parseStringLiteralList(String expression) {
        List<String> literals = new ArrayList<>();
        int position = 0;
        while (position < expression.length()) {
            while (position < expression.length() && Character.isWhitespace(expression.charAt(position))) position++;
            if (position >= expression.length() || expression.charAt(position) != '\'') return null;
            int start = position++;
            boolean closed = false;
            while (position < expression.length()) {
                if (expression.charAt(position) == '\'') {
                    if (position + 1 < expression.length() && expression.charAt(position + 1) == '\'') {
                        position += 2;
                    } else {
                        position++;
                        closed = true;
                        break;
                    }
                } else {
                    position++;
                }
            }
            if (!closed) return null;
            literals.add(expression.substring(start, position));
            while (position < expression.length() && Character.isWhitespace(expression.charAt(position))) position++;
            if (position + 1 < expression.length() && expression.startsWith("::", position)) {
                Matcher cast = LITERAL_TEXT_CAST.matcher(expression.substring(position));
                if (!cast.find()) return null;
                position += cast.end();
            }
            while (position < expression.length() && Character.isWhitespace(expression.charAt(position))) position++;
            if (position == expression.length()) break;
            if (expression.charAt(position++) != ',') return null;
        }
        return literals.isEmpty() ? null : literals;
    }

    private static String canonicalIdentifier(String identifier) {
        return identifier.startsWith("\"") ? identifier : "\"" + identifier.toLowerCase(Locale.ROOT) + "\"";
    }
}
