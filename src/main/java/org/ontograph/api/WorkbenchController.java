package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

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
     * 登录页初始化只返回是否需要认证，不返回账号、图名或连接信息。
     */
    @GetMapping("/bootstrap")
    Map<String, Boolean> bootstrap() {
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

    /**
     * 当前选库内按字面表名前缀查找，默认返回 20 项，最多 100 项；与图查询共享额度。
     */
    @GetMapping("/catalog/tables")
    List<DorisCatalog.Table> tables(@RequestParam(defaultValue = "") String search,
                                    @RequestParam(defaultValue = "20") String limit) throws SQLException {
        try {
            return graphs.catalogTables(search, WorkbenchRequests.limit(limit));
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 读取指定表或视图最多 1024 列，按列顺序返回；表不存在返回空数组。
     */
    @GetMapping("/catalog/tables/{table}/columns")
    List<DorisCatalog.Column> columns(@PathVariable String table) throws SQLException {
        try {
            return graphs.catalogColumns(table);
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }
}
