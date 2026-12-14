package org.ontograph.planner;

import java.util.List;

import org.ontograph.parser.CypherParser;

/**
 * 扁平位置供固定与Frontier计划共用；clause保留MATCH之间不同的用边作用域。
 */
record MatchPattern(CypherParser.PatternContext syntax, int nodeStart, int segmentStart, int clause) {
    static int segmentNode(List<MatchPattern> patterns, int segment) {
        for (var pattern : patterns)
            if (segment >= pattern.segmentStart() && segment < pattern.segmentStart() + pattern.syntax().edge().size())
                return pattern.nodeStart() + segment - pattern.segmentStart();
        throw new IllegalStateException("关系段不属于任何模式");
    }

    static int segmentClause(List<MatchPattern> patterns, int segment) {
        for (var pattern : patterns)
            if (segment >= pattern.segmentStart() && segment < pattern.segmentStart() + pattern.syntax().edge().size())
                return pattern.clause();
        throw new IllegalStateException("关系段不属于任何 MATCH");
    }
}
