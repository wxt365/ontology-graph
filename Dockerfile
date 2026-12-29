# 先执行 mvn package，将工作台和后端打入同一个 Spring Boot 包。
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app
RUN addgroup -S -g 10001 ontograph \
    && adduser -S -D -H -u 10001 -G ontograph ontograph \
    && mkdir /data && chown ontograph:ontograph /data
COPY LICENSE /app/LICENSE
COPY target/doris-graph-*.jar /app/ontograph.jar

# 业务端口供容器网络访问，运行时需提供 HTTP 和 Bolt 凭据。运维端口保持回环监听。
ENV SERVER_ADDRESS=0.0.0.0 \
    GRAPH_BOLT_ADDRESS=0.0.0.0 \
    GRAPH_STATE_DIR=/data/schemas
USER 10001:10001
EXPOSE 8080 7687
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD wget -q -T 4 -O /dev/null "http://127.0.0.1:${GRAPH_MANAGEMENT_PORT:-8081}/actuator/health/readiness" || exit 1
ENTRYPOINT ["java", "-jar", "/app/ontograph.jar"]
