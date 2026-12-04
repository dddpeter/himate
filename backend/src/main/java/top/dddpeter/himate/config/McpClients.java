package top.dddpeter.himate.config;

import dev.langchain4j.mcp.client.McpClient;

import java.util.ArrayList;
import java.util.List;

/**
 * 已启用的 MCP 客户端集合（从 .himate/mcp.json 与 application.yml 动态构建）。
 *
 * <p>用持有类而非直接暴露 List Bean：客户端数量由配置文件决定，
 * Spring 对空集合注入点会报错，统一经由本类分发，close 时逐个释放资源。
 */
public class McpClients implements AutoCloseable {

    private final List<McpClient> clients;

    public McpClients(List<McpClient> clients) {
        this.clients = clients;
    }

    public List<McpClient> list() {
        return clients;
    }

    @Override
    public void close() {
        for (McpClient client : new ArrayList<>(clients)) {
            try {
                client.close();
            } catch (Exception e) {
                // 释放失败不阻断其余客户端关闭
            }
        }
    }
}
