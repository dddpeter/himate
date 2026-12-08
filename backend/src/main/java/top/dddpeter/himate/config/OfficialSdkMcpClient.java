package top.dddpeter.himate.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpGetPromptResult;
import dev.langchain4j.mcp.client.McpPrompt;
import dev.langchain4j.mcp.client.McpReadResourceResult;
import dev.langchain4j.mcp.client.McpResource;
import dev.langchain4j.mcp.client.McpResourceTemplate;
import dev.langchain4j.mcp.client.McpRoot;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutionResult;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 官方 MCP Java SDK（io.modelcontextprotocol.sdk:mcp-core）客户端的 langchain4j 适配器。
 *
 * <p>引入背景：langchain4j-mcp 1.18.0-beta28 的 {@code StreamableHttpMcpTransport} 响应
 * 回传依赖 subsidiary SSE 通道，该通道进入坏状态后 ping/initialize 全部超时，且内置重连
 * （triggerReconnection）的 initialize 响应走同一通道——自愈机制自身无法自愈，只有重建
 * 客户端才能救（曾致 EFF MCP 长驻客户端坏死数小时）。官方 SDK 2.x 的
 * {@code HttpClientStreamableHttpTransport} 会话管理（AtomicReference session +
 * authorizationErrorHandler）成熟稳定，作为 HTTP/SSE 传输层的替代。
 *
 * <p>实现 {@link McpClient}（langchain4j 接口）以无缝接入既有
 * {@link McpToolProvider}（MCP 工具 → langchain4j ToolProvider 桥接）与
 * {@link McpManager} 生命周期管理。工具清单/调用走官方同步客户端；
 * resources/prompts/roots 未接入 HiMate 能力面（返回空或抛不支持）。
 */
final class OfficialSdkMcpClient implements dev.langchain4j.mcp.client.McpClient {

    private final String key;
    private final McpSyncClient delegate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 兼容既有 5 参数调用（无协议版本覆盖，用 SDK 默认值）。 */
    OfficialSdkMcpClient(String key, String baseUrl, String endpoint, Duration timeout,
                         Map<String, String> headers) {
        this(key, baseUrl, endpoint, timeout, headers, null);
    }

    OfficialSdkMcpClient(String key, String baseUrl, String endpoint, Duration timeout,
                         Map<String, String> headers, String protocolVersion) {
        this.key = key;
        // 装载期一次性校验（评审 P2-3）：非法头值（含 CR/LF/空白键）若留到每次调用时注入，
        // 会在 callTool 里抛面目全非的 IllegalArgumentException 且连 server 名都看不到；
        // 这里 fail-fast，异常经 load() 的 catch 落到 ServerStatus.error，一眼定位
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey() == null || h.getKey().isBlank()
                        || h.getKey().indexOf('\r') >= 0 || h.getKey().indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("server [" + key + "] 的自定义请求头含非法键: " + h.getKey());
                }
                if (h.getValue() == null || h.getValue().indexOf('\r') >= 0 || h.getValue().indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("server [" + key + "] 的自定义请求头 " + h.getKey() + " 含非法值（空或含换行）");
                }
            }
        }
        var transportBuilder = HttpClientStreamableHttpTransport.builder(baseUrl)
                .endpoint(endpoint)
                .connectTimeout(timeout);
        // 部分服务端（如智谱 MCP 网关）只接受 2024-11-05，不按协商流程回退，需显式限定协议版本
        if (protocolVersion != null && !protocolVersion.isBlank()) {
            transportBuilder.supportedProtocolVersions(List.of(protocolVersion));
        }
        if (headers != null && !headers.isEmpty()) {
            // 每个请求（含 initialize/ping/tools 全链路）都注入自定义头（如 Authorization）
            transportBuilder.addHttpRequestCustomizer((builder, method, uri, mediaType, context) ->
                    headers.forEach(builder::header));
        }
        this.delegate = io.modelcontextprotocol.client.McpClient.sync(transportBuilder.build())
                .requestTimeout(timeout)
                .clientInfo(new McpSchema.Implementation("himate", "1.0"))
                .build();
        try {
            this.delegate.initialize();
        } catch (Exception e) {
            // 评审 P1-1：初始化失败先释放已构建的客户端（内含 HttpClient 连接池与 selector 线程）
            // 再抛——自愈巡检每 60s 对死 server 重建一次，不释放则长驻进程内无限泄漏
            try {
                this.delegate.closeGracefully();
            } catch (Exception ignored) {}
            throw e;
        }
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public List<ToolSpecification> listTools() {
        var result = delegate.listTools();
        List<ToolSpecification> specs = new ArrayList<>();
        for (McpSchema.Tool tool : result.tools()) {
            specs.add(toSpecification(tool));
        }
        return specs;
    }

    /** 官方 Tool（inputSchema 为 JSON Schema Map）→ langchain4j ToolSpecification。 */
    private ToolSpecification toSpecification(McpSchema.Tool tool) {
        // JsonObjectSchema.fromJson 在 langchain4j-core 1.18 不存在，走整体 spec JSON：
        // 官方 {name, description, inputSchema} 重整为 {name, description, parameters}
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("name", tool.name());
        spec.put("description", tool.description() == null ? "" : tool.description());
        Map<String, Object> schema = tool.inputSchema();
        spec.put("parameters", schema == null || schema.isEmpty()
                ? Map.of("type", "object", "properties", Map.of())
                : schema);
        try {
            return ToolSpecification.fromJson(objectMapper.writeValueAsString(spec));
        } catch (Exception e) {
            // schema 转换失败不阻断工具清单：退化为无参工具声明
            return ToolSpecification.builder()
                    .name(tool.name())
                    .description(tool.description() == null ? "" : tool.description())
                    .build();
        }
    }

    @Override
    public List<ToolSpecification> listTools(InvocationContext invocationContext) {
        return listTools();
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest request, InvocationContext invocationContext) {
        return executeTool(request);
    }

    @Override
    public List<McpResource> listResources(InvocationContext invocationContext) {
        return List.of();
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates(InvocationContext invocationContext) {
        return List.of();
    }

    @Override
    public McpReadResourceResult readResource(String uri, InvocationContext invocationContext) {
        throw new UnsupportedOperationException("resources 能力未接入");
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest request) {
        try {
            Map<String, Object> arguments = parseArguments(request.arguments());
            var result = delegate.callTool(
                    new McpSchema.CallToolRequest(request.name(), arguments));
            String text = joinContent(result);
            boolean isError = Boolean.TRUE.equals(result.isError());
            return ToolExecutionResult.builder()
                    .isError(isError)
                    .resultText(text)
                    .build();
        } catch (Exception e) {
            // 与 langchain4j 内置 MCP 客户端同口径：执行异常以错误文本回喂模型（不抛出打断循环）；
            // 复用 McpToolGuard 的重试指引（评审 P1-2）：此前裸文本绕过守卫改写，两条传输
            // 通道错误口径不一致，模型见裸错就弃——正是 6d215cd 要治的问题
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            return ToolExecutionResult.builder()
                    .isError(true)
                    .resultText(McpToolGuard.failureGuidance(request.name(), reason))
                    .build();
        }
    }

    private Map<String, Object> parseArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(argumentsJson, new TypeReference<>() {
            });
        } catch (Exception e) {
            throw new IllegalArgumentException("工具参数不是合法 JSON：" + e.getMessage());
        }
    }

    /** CallToolResult.content 拼接为纯文本（text 内容直取；非 text 类型标注占位）。 */
    private String joinContent(McpSchema.CallToolResult result) {
        StringBuilder sb = new StringBuilder();
        // 畸形 server 可能缺 content 字段（评审 P2-2）：判空防 NPE，走「无返回内容」兜底
        for (McpSchema.Content content : result.content() == null ? List.<McpSchema.Content>of() : result.content()) {
            if (content instanceof McpSchema.TextContent text) {
                sb.append(text.text());
            } else {
                sb.append("\n[非文本内容: ").append(content.type()).append("]");
            }
        }
        String text = sb.toString();
        return text.isBlank() ? "(工具无返回内容)" : text;
    }

    @Override
    public void checkHealth() {
        // ping 失败抛异常——McpManager 自愈巡检以此为信号判定重建
        delegate.ping();
    }

    @Override
    public void close() {
        delegate.closeGracefully();
    }

    // ==================== HiMate 未接入的能力面 ====================

    @Override
    public List<McpResource> listResources() {
        return List.of();
    }

    @Override
    public McpReadResourceResult readResource(String uri) {
        throw new UnsupportedOperationException("resources 能力未接入");
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates() {
        return List.of();
    }

    @Override
    public void subscribeToResource(String uri) {
        throw new UnsupportedOperationException("resources 能力未接入");
    }

    @Override
    public void unsubscribeFromResource(String uri) {
        throw new UnsupportedOperationException("resources 能力未接入");
    }

    @Override
    public List<McpPrompt> listPrompts() {
        throw new UnsupportedOperationException("prompts 能力未接入");
    }

    @Override
    public McpGetPromptResult getPrompt(String name, Map<String, Object> arguments) {
        throw new UnsupportedOperationException("prompts 能力未接入");
    }

    @Override
    public void setRoots(List<McpRoot> roots) {
        throw new UnsupportedOperationException("roots 能力未接入");
    }

}
