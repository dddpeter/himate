package top.dddpeter.himate.slash;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 斜杠命令元数据接口（前端菜单只渲染，动作按 clientAction 本地分发）。 */
@RestController
@RequestMapping("/api/v1/himate")
public class SlashCommandController {

    private final SlashCommandCatalog catalog;

    public SlashCommandController(SlashCommandCatalog catalog) {
        this.catalog = catalog;
    }

    /** 命令目录；origin 预留 im/cli 过滤（一期全量返回）。 */
    @GetMapping("/slash/commands")
    public Map<String, Object> commands(@RequestParam(required = false) String origin,
                                        @RequestParam(required = false) String q) {
        List<SlashCommandCatalog.SlashCommand> items = q == null ? catalog.list(origin) : catalog.filter(q);
        List<Map<String, Object>> out = items.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", c.name());
            m.put("command", c.command());
            m.put("label", c.label());
            m.put("description", c.description());
            m.put("category", c.category());
            m.put("icon", c.icon());
            m.put("clientAction", c.clientAction().name());
            m.put("arg", c.arg());
            return m;
        }).toList();
        return Map.of("commands", out);
    }
}
