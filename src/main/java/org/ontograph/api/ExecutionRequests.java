package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import jakarta.servlet.http.HttpServletRequest;

import org.ontograph.api.execution.HttpExecutions;

/**
 * 对已认证请求提取可选执行标识；重复头不能被容器拼接后静默接受。
 */
final class ExecutionRequests {
    private ExecutionRequests() {
    }

    static String owner(HttpServletRequest request) {
        return request.getUserPrincipal() == null ? "anonymous-loopback" : request.getUserPrincipal().getName();
    }

    static <T> T run(HttpExecutions executions, String graph, HttpServletRequest request, HttpExecutions.Work<T> work)
            throws IOException, SQLException {
        var headers = request.getHeaders(HttpExecutions.HEADER);
        String id = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements())
            throw new GraphController.Failure(400, "INVALID_EXECUTION_ID", "执行标识头只能出现一次");
        instance(executions, request);
        return executions.run(graph, id, owner(request), request.getRequestURI(), work);
    }

    static void instance(HttpExecutions executions, HttpServletRequest request) {
        var headers = request.getHeaders(HttpExecutions.INSTANCE_HEADER);
        String expected = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements())
            throw new GraphController.Failure(400, "INVALID_EXECUTION_ID", "执行实例头只能出现一次");
        executions.requireInstance(expected);
    }
}
