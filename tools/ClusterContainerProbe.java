import java.net.URI;
import java.net.http.*;
import java.time.Duration;

/** 仅从容器内部访问本实例回环运维口，不把管理端口绑定到容器外。 */
public final class ClusterContainerProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[1].matches("/actuator/(graphcluster|graphqueries|prometheus|health.*)"))
            throw new IllegalArgumentException("只允许本实例运维检查");
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8081" + args[1]))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .method(args[0], args[0].equals("GET") ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(args[2]));
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            System.out.println(response.statusCode());
            System.out.print(response.body());
        }
    }
}
