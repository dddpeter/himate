package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Agent 轮次追踪：按 memoryId 键控计数并逐轮发射，未注册会话静默放行。 */
class AgentRoundTrackerTest {

    @Test
    void bumpIncrementsAndEmitsEachRound() {
        AgentRoundTracker tracker = new AgentRoundTracker();
        List<Integer> emitted = new ArrayList<>();
        tracker.register("s1", emitted::add);

        assertEquals(1, tracker.bump("s1"));
        assertEquals(2, tracker.bump("s1"));
        assertEquals(3, tracker.bump("s1"));
        assertEquals(List.of(1, 2, 3), emitted);
        assertEquals(3, tracker.current("s1"));
    }

    @Test
    void unregisteredMemoryIdIsSilentlySkipped() {
        AgentRoundTracker tracker = new AgentRoundTracker();
        assertEquals(0, tracker.bump("ghost"));
        assertEquals(0, tracker.current("ghost"));
        // null memoryId（理论上不会出现，防御性）也不炸
        assertEquals(0, tracker.bump(null));
    }

    @Test
    void removeIsIdempotentAndStopsTracking() {
        AgentRoundTracker tracker = new AgentRoundTracker();
        List<Integer> emitted = new ArrayList<>();
        tracker.register("s1", emitted::add);
        tracker.bump("s1");
        tracker.remove("s1");
        tracker.remove("s1");

        assertEquals(0, tracker.bump("s1"));
        assertEquals(0, tracker.current("s1"));
        assertEquals(List.of(1), emitted);
    }

    @Test
    void sessionsAreIsolated() {
        AgentRoundTracker tracker = new AgentRoundTracker();
        List<Integer> a = new ArrayList<>();
        List<Integer> b = new ArrayList<>();
        tracker.register("s-a", a::add);
        tracker.register("s-b", b::add);

        tracker.bump("s-a");
        tracker.bump("s-a");
        tracker.bump("s-b");

        assertEquals(List.of(1, 2), a);
        assertEquals(List.of(1), b);
    }

    @Test
    void sinkFailureDoesNotBreakCounting() {
        AgentRoundTracker tracker = new AgentRoundTracker();
        tracker.register("s1", n -> { throw new IllegalStateException("流已断开"); });

        assertEquals(1, tracker.bump("s1"));
        assertEquals(2, tracker.bump("s1"));
        assertEquals(2, tracker.current("s1"));
    }
}
