package org.ontograph.analysis;

import java.util.regex.Pattern;

/** 路由只解析固定路径中的可信节点名称，不接受URL或客户端任意代理地址。 */
public final class AnalysisRoutes {
    private static final String UUID = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Pattern JOB = Pattern.compile("/workbench/api/graphs/[a-z][a-z0-9-]{0,63}/analysis/([a-z][a-z0-9-]{0,63})/"
            + UUID + "(?:/(?:cancel|results))?");
    private static final Pattern LIST = Pattern.compile("/workbench/api/graphs/[a-z][a-z0-9-]{0,63}/analysis");
    private AnalysisRoutes() {}
    public static boolean matches(String path) { return JOB.matcher(path).matches() || LIST.matcher(path).matches(); }
    public static String owner(String path, String listNode, String localNode) {
        var match = JOB.matcher(path);
        if (match.matches()) return match.group(1);
        if (!LIST.matcher(path).matches()) return null;
        if (listNode == null) return localNode;
        if (!listNode.matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException("作业节点名称不合法");
        return listNode;
    }
}
