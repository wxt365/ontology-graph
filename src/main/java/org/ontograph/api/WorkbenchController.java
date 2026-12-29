package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.ontograph.metadata.SourceDirectory;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.metadata.DorisCatalog;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchService;

/** 登录初始化、图目录及所选 Doris 数据库的表列目录。 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class WorkbenchController {
    private final WorkbenchService workbench;
    private final GraphService graphs;
    private final HttpAuthProperties authentication;

    WorkbenchController(WorkbenchService workbench, GraphService graphs, HttpAuthProperties authentication) {
        this.workbench = workbench;
        this.graphs = graphs;
        this.authentication = authentication;
    }

    /**
     * 登录页仅说明认证和选库开关，不返回账号、图名或连接信息。
     */
    @GetMapping("/bootstrap")
    Map<String, Boolean> bootstrap() {
        if (graphs.multiDatabaseEnabled())
            return Map.of("requiresAuthentication", authentication.authenticationEnabled(), "multiDatabaseEnabled", true);
        return Map.of("requiresAuthentication", authentication.authenticationEnabled());
    }

    /**
     * 合并已发布图、草稿及看板；after 为排他文件名游标，默认 20 项，最多 100 项。
     */
    @GetMapping("/graphs")
    WorkbenchService.Page graphs(@RequestParam(required = false) String after,
                                 @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.graphs(after, WorkbenchRequests.limit(limit));
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /** 只展示部署已启用且当前账号能读取的目录。 */
    @GetMapping("/catalog/catalogs")
    SourceDirectory.Page<SourceDirectory.Name> catalogs(HttpServletRequest request) throws SQLException {
        try {
            var page = Page.read(request);
            return graphs.catalogs(page.search(), page.limit(), page.cursor());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /** 数据库按字面前缀检索，续页时重新核权。 */
    @GetMapping("/catalog/databases")
    SourceDirectory.Page<SourceDirectory.Name> databases(HttpServletRequest request) throws SQLException {
        try {
            var page = Page.read(request, "catalog");
            String catalog = single(request, "catalog");
            if (catalog == null || catalog.isBlank()) throw new IllegalArgumentException("请选择来源 Catalog");
            return graphs.databases(catalog, page.search(), page.limit(), page.cursor());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /** 保留原表数组响应，通过响应头提供下一页游标。 */
    @GetMapping("/catalog/tables")
    List<DorisCatalog.Table> tables(HttpServletRequest request, HttpServletResponse response) throws SQLException {
        try {
            var page = Page.read(request, "catalog", "database");
            var result = graphs.catalogTables(required(request, "catalog"), required(request, "database"),
                    page.search(), page.limit(), page.cursor());
            if (result.nextCursor() != null) response.setHeader("X-Ontograph-Next-Cursor", result.nextCursor());
            return result.items();
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /** 读取列目录必须同时指定 catalog 和 database。 */
    @GetMapping("/catalog/tables/{table}/columns")
    List<DorisCatalog.Column> columns(@PathVariable String table, HttpServletRequest request) throws SQLException {
        try {
            parameters(request, java.util.Set.of("catalog", "database"));
            return graphs.catalogColumns(required(request, "catalog"), required(request, "database"), table);
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    private static void parameters(HttpServletRequest request, java.util.Set<String> allowed) {
        if (!allowed.containsAll(request.getParameterMap().keySet()))
            throw new IllegalArgumentException("不支持的目录参数");
    }

    private static String required(HttpServletRequest request, String key) {
        String value = single(request, key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("目录查询必须指定 " + key);
        return value;
    }

    private static String single(HttpServletRequest request, String key) {
        var values = request.getParameterValues(key);
        if (values == null) return null;
        if (values.length != 1) throw new IllegalArgumentException(key + " 不允许重复");
        return values[0];
    }

    private record Page(String search, int limit, String cursor) {
        static Page read(HttpServletRequest request, String... location) {
            var allowed = new java.util.HashSet<>(List.of("search", "limit", "cursor"));
            allowed.addAll(List.of(location));
            parameters(request, allowed);
            String search = single(request, "search");
            String limit = single(request, "limit");
            return new Page(search == null ? "" : search, WorkbenchRequests.limit(limit == null ? "20" : limit),
                    single(request, "cursor"));
        }
    }
}
