package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 临时：把生产 refreshCard（含确认按钮）的真实 JSON 落盘，供飞书直连对照实验使用。 */
class DumpConfirmCardJsonTest {

    @Test
    void dump() throws Exception {
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(
                List.of(), List.of(), null, null, "", false,
                "⚠ 等待确认：危险命令（命中：递归/强制删除（del /s /f））：del /s /f x",
                null, List.of(), "sh-probe-1");
        String card = FeishuCardJson.refreshCard("thinking", "?? Agent 过程", st, "", false);
        Path out = Path.of("D:/code/himate/backend/target/confirm-card.json");
        Files.writeString(out, card, StandardCharsets.UTF_8);
        System.out.println("DUMPED " + out + " len=" + card.length());
    }
}
