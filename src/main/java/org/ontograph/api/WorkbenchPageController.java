package org.ontograph.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 前端使用页内导航，静态资源只从固定工作台路径加载。
 */
@Controller
class WorkbenchPageController {
    @GetMapping("/workbench")
    String index() {
        return "redirect:/workbench/";
    }

    @GetMapping("/workbench/")
    String page() {
        return "forward:/workbench/index.html";
    }
}
