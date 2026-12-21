package org.ontograph.parser;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

import org.antlr.v4.runtime.*;

/**
 * 只负责语法树、命名参数及解析预算；标签绑定、SQL生成和执行策略由planner负责。
 */
public final class CypherSyntax {
    /**
     * 单条Cypher文本的长度上限，按String.length()计数，即UTF-16代码单元数，不是UTF-8字节数。
     * 在ANTLR分词/解析前拒绝过长输入，限制语法处理开销；不是Doris的数据量或结果行数限制。
     * 当前为代码常量；调整时须同步核对QueryRequest、QueryAssets及WorkbenchDocuments的Cypher字段校验，
     * 并检查HTTP请求体、语法单元数量和嵌套深度等独立限制，避免不同入口的允许范围不一致。
     */
    private static final int MAX_CYPHER_LENGTH = 65536;
    /** 分词后语法单元的数量上限，按CommonTokenStream.size()计数，避免过大的Token流进入语法解析。 */
    private static final int MAX_TOKEN_COUNT = 8192;
    /** 圆括号、方括号和花括号的最大嵌套层数，限制递归解析深度，独立于文本长度和语法单元数量。 */
    private static final int MAX_NESTING_DEPTH = 32;
    private static final Set<String> OPEN_BRACKETS = Set.of("(", "[", "{");
    private static final Set<String> CLOSE_BRACKETS = Set.of(")", "]", "}");
    private static final BaseErrorListener ERRORS = new BaseErrorListener() {
        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object symbol, int line,
                                int column, String message, RecognitionException cause) {
            throw new IllegalArgumentException("Cypher 第 " + line + " 行，第 " + (column + 1) + " 列：" + message);
        }
    };

    private CypherSyntax() {
    }

    public record Parsed(CypherParser.StatementContext statement, Set<String> parameters) {
    }

    /**
     * 在参数校验前保留原有的查询文本校验顺序。
     */
    public static void validateText(String cypher) {
        if (cypher == null || cypher.isBlank()) throw new IllegalArgumentException("cypher 不能为空");
        if (cypher.length() > MAX_CYPHER_LENGTH)
            throw new IllegalArgumentException("cypher 最多允许 " + MAX_CYPHER_LENGTH + " 个字符");
    }

    /** 准入前只识别四个词法单元。完整语法和参数由选中的执行入口校验一次。 */
    public static boolean procedurePrefix(String cypher, String namespace, Set<String> names) {
        validateText(cypher);
        int first = 0;
        while (first < cypher.length() && " \t\r\n".indexOf(cypher.charAt(first)) >= 0) first++;
        if (!cypher.regionMatches(true, first, "CALL", 0, 4)) return false;
        var lexer = new CypherLexer(CharStreams.fromString(cypher));
        lexer.removeErrorListeners();
        lexer.addErrorListener(ERRORS);
        return "CALL".equalsIgnoreCase(lexer.nextToken().getText())
                && namespace.equalsIgnoreCase(lexer.nextToken().getText())
                && ".".equals(lexer.nextToken().getText())
                && names.contains(lexer.nextToken().getText().toLowerCase(java.util.Locale.ROOT));
    }

    /** 只对CALL入口构建过程语法树；普通MATCH继续由原编译器解析，避免重复解析。 */
    public static CypherParser.ProcedureQueryContext procedure(String cypher) {
        validateText(cypher);
        var lexer = new CypherLexer(CharStreams.fromString(cypher));
        lexer.removeErrorListeners();
        lexer.addErrorListener(ERRORS);
        var first = lexer.nextToken();
        if (!"CALL".equalsIgnoreCase(first.getText())) return null;
        return parse(cypher).statement().procedureQuery();
    }

    public static Parsed parse(String cypher) {
        validateText(cypher);
        var lexer = new CypherLexer(CharStreams.fromString(cypher));
        lexer.removeErrorListeners();
        lexer.addErrorListener(ERRORS);
        var tokens = new CommonTokenStream(lexer);
        tokens.fill();
        if (tokens.size() > MAX_TOKEN_COUNT)
            throw new IllegalArgumentException("Cypher 语法单元最多允许 " + MAX_TOKEN_COUNT + " 个");
        int depth = 0;
        for (var token : tokens.getTokens()) {
            String text = token.getText();
            if (OPEN_BRACKETS.contains(text) && ++depth > MAX_NESTING_DEPTH)
                throw new IllegalArgumentException("Cypher 结构嵌套最多允许 " + MAX_NESTING_DEPTH + " 层");
            if (CLOSE_BRACKETS.contains(text)) depth--;
        }
        var parser = new CypherParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(ERRORS);
        var statement = parser.statement();
        var names = new TreeSet<String>();
        tokens.getTokens().stream().filter(token -> token.getType() == CypherLexer.PARAM)
                .forEach(token -> names.add(token.getText().substring(1)));
        return new Parsed(statement, Collections.unmodifiableSet(names));
    }
}
