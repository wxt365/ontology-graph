package org.ontograph.api;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;

import org.ontograph.workbench.QueryAssets;

/** 工作台写操作共享的严格JSON解码、请求预算和字段校验。 */
@org.springframework.stereotype.Component
final class WorkbenchRequests {
    private final ObjectMapper json;
    private final Validator validator;
    private final HttpRequestLimits requestLimits;

    WorkbenchRequests(ObjectMapper json, Validator validator, HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.json = QueryAssets.mapper(json)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        this.validator = validator;
    }

    static int limit(String value) {
        if (!value.matches("[0-9]{1,3}"))
            throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        int limit = Integer.parseInt(value);
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        return limit;
    }

    <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] bytes = requestLimits.read(request);
        T body = json.readValue(bytes, type);
        if (body == null || !validator.validate(body).isEmpty())
            throw new GraphController.Failure(400, "INVALID_WORKBENCH_DOCUMENT", "请求字段缺失或取值不合法");
        return body;
    }

    static GraphController.Failure invalid(IllegalArgumentException error) {
        return new GraphController.Failure(400, "INVALID_WORKBENCH_DOCUMENT", error.getMessage());
    }
}
