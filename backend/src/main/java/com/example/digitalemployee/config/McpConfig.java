package com.example.digitalemployee.config;

import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * MCP 客户端与工具提供方配置（原生 langchain4j-mcp）。
 *
 * <p>使用 {@link StreamableHttpMcpTransport}（协议 2025-11-25，推荐）。
 * 多个 MCP Server 由 {@link McpToolProvider} 统一聚合，单个 server 不可用时其余仍可用。
 */
@Configuration
public class McpConfig {

    private static final Logger log = LoggerFactory.getLogger(McpConfig.class);

    /**
     * 搜索 MCP 客户端。仅在 mcp.servers.search.enabled=true 时生效。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "mcp.servers.search.enabled", havingValue = "true")
    public McpClient searchMcpClient(
            @Value("${mcp.servers.search.url}") String url,
            @Value("${mcp.servers.search.timeout:60s}") Duration timeout) {
        log.info("Init search MCP client → {}", url);
        McpTransport transport = StreamableHttpMcpTransport.builder()
                .url(url)
                .timeout(timeout)
                .build();
        return DefaultMcpClient.builder()
                .key("search")
                .protocolVersion("2025-11-25")
                .transport(transport)
                .toolExecutionTimeout(timeout)
                .build();
    }

    /**
     * 数据库 MCP 客户端（可选）。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "mcp.servers.database.enabled", havingValue = "true")
    public McpClient databaseMcpClient(
            @Value("${mcp.servers.database.url}") String url,
            @Value("${mcp.servers.database.timeout:60s}") Duration timeout) {
        log.info("Init database MCP client → {}", url);
        McpTransport transport = StreamableHttpMcpTransport.builder()
                .url(url)
                .timeout(timeout)
                .build();
        return DefaultMcpClient.builder()
                .key("database")
                .protocolVersion("2025-11-25")
                .transport(transport)
                .toolExecutionTimeout(timeout)
                .build();
    }

    /**
     * 聚合所有已启用的 McpClient 为一个工具提供方。
     * <p>failIfOneServerFails=false：单个 server 故障不影响其余工具暴露。
     * <p>当没有任何 client 启用时，仍返回一个空的 provider（工具列表为空），保证应用可启动。
     */
    @Bean
    public McpToolProvider mcpToolProvider(List<McpClient> clients) {
        List<McpClient> active = clients.stream().filter(Objects::nonNull).toList();
        log.info("McpToolProvider active clients: {}", active.size());
        return McpToolProvider.builder()
                .mcpClients(active)
                .failIfOneServerFails(false)
                .build();
    }
}
