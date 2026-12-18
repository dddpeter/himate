package top.dddpeter.himate.a2a;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.service.HiMateService;
import top.dddpeter.himate.service.StreamCardObserver;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * A2A 任务编排（PLAN-A2A）：task 生命周期 × chatStreamObserved。
 *
 * <p>同步模式（message/send）：阻塞等终态，超时返回 working 态 Task（客户端凭 taskId 轮询）。
 * 流式模式（message/stream）：由 {@link A2aController} 直接订阅 observer 推 SSE，本类只建 task 行。
 *
 * <p>确认卡（input-required）：observer 收到 onConfirmRequired 时把 task 置 input-required；
 * 放行回传走 {@link #settleConfirm}（内部调 ShellConfirmService.settle，不新造审批语义）。
 */
@Service
public class A2aTaskRunner {

    private final HiMateService hiMateService;
    private final A2aTaskStore taskStore;
    private final top.dddpeter.himate.tools.ShellConfirmService confirmService;
    private final long sendTimeoutSeconds;

    public A2aTaskRunner(HiMateService hiMateService, A2aTaskStore taskStore,
                         top.dddpeter.himate.tools.ShellConfirmService confirmService,
                         @Value("${himate.a2a.send-timeout-seconds:120}") long sendTimeoutSeconds) {
        this.hiMateService = hiMateService;
        this.taskStore = taskStore;
        this.confirmService = confirmService;
        this.sendTimeoutSeconds = sendTimeoutSeconds;
    }

    /** message/send：建 task → 调 chatStreamObserved → 阻塞等终态（超时 working）。 */
    public Map<String, Object> send(ChatRequestHolder holder, String owner) {
        String taskId = UUID.randomUUID().toString();
        taskStore.create(taskId, holder.sessionId(), owner);
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        StreamCardObserver observer = observer(taskId, holder.sessionId(), null, future);
        hiMateService.chatStreamObserved(holder.request(), observer, "a2a:" + taskId);
        try {
            return future.get(sendTimeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            taskStore.update(taskId, JsonRpc.States.FAILED, null, "interrupted");
            return A2aProtocolMapper.task(taskId, holder.sessionId(), JsonRpc.States.FAILED, null, "interrupted");
        } catch (TimeoutException e) {
            taskStore.update(taskId, JsonRpc.States.WORKING, null, null);
            return A2aProtocolMapper.task(taskId, holder.sessionId(), JsonRpc.States.WORKING, null, null);
        } catch (ExecutionException e) {
            String msg = e.getCause() == null ? "internal" : String.valueOf(e.getCause());
            taskStore.update(taskId, JsonRpc.States.FAILED, null, msg);
            return A2aProtocolMapper.task(taskId, holder.sessionId(), JsonRpc.States.FAILED, null, msg);
        }
    }

    /** message/stream：建 task 行并启动流（SSE 推送由调用方 observer 负责）。 */
    public String startStream(ChatRequestHolder holder, StreamCardObserver sseObserver, String owner) {
        String taskId = UUID.randomUUID().toString();
        taskStore.create(taskId, holder.sessionId(), owner);
        hiMateService.chatStreamObserved(holder.request(), sseObserver, "a2a:" + taskId);
        return taskId;
    }

    /**
     * tasks/cancel：归属内取消（#10）。返回 null=不存在/归属不符；返回 row=已取消或已终态（调用方按 state 判 -32002）。
     */
    public Map<String, Object> cancel(String taskId, String owner) {
        Map<String, Object> row = taskStore.findOwned(taskId, owner);
        if (row == null) {
            return null;
        }
        if (JsonRpc.States.TERMINAL.contains(String.valueOf(row.get("state")))) {
            return row;
        }
        hiMateService.cancelStream(String.valueOf(row.get("session_id")));
        taskStore.update(taskId, JsonRpc.States.CANCELED, null, null);
        return taskStore.find(taskId);
    }

    /** 放行/拒绝确认（input-required → working → 终态）。 */
    public boolean settleConfirm(String confirmId, boolean approve) {
        return confirmService.settle(confirmId, approve);
    }

    // ==================== 内部 ====================

    /** 请求+会话 id 持有者（sessionId 由 HiMateService.ensureSession 保证非空）。 */
    public record ChatRequestHolder(ChatRequest request, String sessionId) {
    }

    /** observer 实现：累积正文、终态落库、确认卡转 input-required；sink 非空时推流式事件。 */
    private StreamCardObserver observer(String taskId, String sessionId, Consumer<Map<String, Object>> sink,
                                         CompletableFuture<Map<String, Object>> future) {
        StringBuilder buf = new StringBuilder();
        return new StreamCardObserver() {
            @Override
            public void onToken(String token) {
                if (token != null) {
                    boolean first = buf.isEmpty();
                    buf.append(token);
                    if (sink != null) {
                        sink.accept(A2aProtocolMapper.artifactUpdate(taskId, sessionId, token, !first));
                    }
                }
            }

            @Override
            public void onThinking(String text) {
            }

            @Override
            public void onBeforeTool() {
            }

            @Override
            public void onToolCall(String id, String name, String args, int round) {
                if (sink != null) {
                    sink.accept(A2aProtocolMapper.statusUpdate(taskId, sessionId, JsonRpc.States.WORKING, false));
                }
            }

            @Override
            public void onToolResult(String id, String name, String output, Long durationMs) {
            }

            @Override
            public void onRound(int round) {
            }

            @Override
            public void onUsage(Map<String, Object> usage) {
            }

            @Override
            public void onConfirmRequired(String confirmId, String description, String kind) {
                taskStore.update(taskId, JsonRpc.States.INPUT_REQUIRED, buf.toString(), null);
                if (sink != null) {
                    sink.accept(A2aProtocolMapper.inputRequired(taskId, sessionId, confirmId, description));
                }
            }

            @Override
            public void onFinal(String fullText, String errorCode, String errorMessage) {
                String text = fullText != null ? fullText : buf.toString();
                String state = errorCode == null ? JsonRpc.States.COMPLETED : JsonRpc.States.FAILED;
                taskStore.update(taskId, state, text, errorMessage);
                if (sink != null) {
                    sink.accept(A2aProtocolMapper.statusUpdate(taskId, sessionId, state, true));
                }
                future.complete(A2aProtocolMapper.task(taskId, sessionId, state, text, errorMessage));
            }
        };
    }
}
