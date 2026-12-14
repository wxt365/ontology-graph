package org.ontograph.api;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/** 业务JSON入口和集群转发共用的传输预算；执行控制请求继续使用独立的小报文合同。 */
@ConfigurationProperties(value = "graph.http.request", ignoreUnknownFields = false)
public record HttpRequestLimits(@DefaultValue("1MB") DataSize maxBodyBytes) {
    public static final HttpRequestLimits DEFAULT = new HttpRequestLimits(DataSize.ofMegabytes(1));

    public HttpRequestLimits {
        // readNBytes会额外读取一字节探测超限，必须为int保留位置。
        if (maxBodyBytes == null || maxBodyBytes.toBytes() < 1
                || maxBodyBytes.toBytes() >= Integer.MAX_VALUE) {
            throw new IllegalArgumentException("graph.http.request.max-body-bytes必须在1..2147483646字节");
        }
    }

    public int bytes() {
        return (int) maxBodyBytes.toBytes();
    }

    byte[] read(HttpServletRequest request) throws IOException {
        // 同时覆盖Content-Length已知和分块传输，不能只信任客户端长度头。
        if (request.getContentLengthLong() > bytes()) throw tooLarge();
        byte[] value = request.getInputStream().readNBytes(bytes() + 1);
        if (value.length > bytes()) throw tooLarge();
        return value;
    }

    private GraphController.Failure tooLarge() {
        return new GraphController.Failure(413, "BODY_TOO_LARGE",
                "JSON请求体超过上限：限制=" + bytes() + "字节");
    }
}
