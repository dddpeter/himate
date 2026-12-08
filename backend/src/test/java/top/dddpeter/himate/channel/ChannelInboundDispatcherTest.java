package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** ChannelInboundDispatcher 纯逻辑单测：频道命令解析（PLAN-FEISHU-UPGRADE §二.1）。 */
class ChannelInboundDispatcherTest {

    @Test
    void 停止命令中英文与斜杠前缀() {
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("停止"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("stop"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("STOP"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("/停止"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand(" /Stop "));
    }

    @Test
    void 状态命令中英文与斜杠前缀() {
        assertEquals("status", ChannelInboundDispatcher.parseCommand("状态"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand("status"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand("/状态"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand(" /STATUS "));
    }

    @Test
    void 非命令返回null() {
        assertNull(ChannelInboundDispatcher.parseCommand(null));
        assertNull(ChannelInboundDispatcher.parseCommand(""));
        assertNull(ChannelInboundDispatcher.parseCommand("   "));
        assertNull(ChannelInboundDispatcher.parseCommand("停止一下这个任务"));
        assertNull(ChannelInboundDispatcher.parseCommand("stop the server"));
        assertNull(ChannelInboundDispatcher.parseCommand("帮我看看状态页"));
        assertNull(ChannelInboundDispatcher.parseCommand("/stop extra"));
    }
}
