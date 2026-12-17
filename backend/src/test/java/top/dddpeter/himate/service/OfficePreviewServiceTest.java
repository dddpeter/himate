package top.dddpeter.himate.service;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OfficePreviewService 结构化提取回归：xlsx 行窗口钳制/列截断/损坏人话、
 * pptx 形状 runs、doc 假魔数、LRU 驱逐、soffice 缺席人话。
 */
class OfficePreviewServiceTest {

    @TempDir
    Path dir;

    private final OfficePreviewService service = new OfficePreviewService("");

    // ------------------------------------------------------------------
    // xlsx
    // ------------------------------------------------------------------

    private Path writeXlsx(int rows, int cols) throws Exception {
        Path f = dir.resolve("sheet-" + rows + "x" + cols + "-" + System.nanoTime() + ".xlsx");
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet s = wb.createSheet("数据");
            for (int r = 0; r < rows; r++) {
                Row row = s.createRow(r);
                for (int c = 0; c < cols; c++) {
                    row.createCell(c).setCellValue("r" + r + "c" + c);
                }
            }
            try (OutputStream out = Files.newOutputStream(f)) {
                wb.write(out);
            }
        }
        return f;
    }

    @Test
    void excelRowsWindowClamped2000AndContinues() throws Exception {
        Path f = writeXlsx(2100, 3);
        JSONObject first = firstSheet(service.extractExcel(f, 0));
        assertEquals(2100, first.getIntValue("totalRows"));
        assertTrue(first.getBooleanValue("hasMore"));
        assertEquals(2000, first.getIntValue("nextFrom"));
        assertEquals(2000, first.getJSONArray("rows").size());
        assertEquals("r0c0", first.getJSONArray("rows").getJSONArray(0).getString(0));
        // 续取窗口：from=2000 覆盖 2000..2099，hasMore 关闭
        JSONObject second = firstSheet(service.extractExcel(f, 2000));
        assertEquals(100, second.getJSONArray("rows").size());
        assertFalse(second.getBooleanValue("hasMore"));
        assertEquals("r2000c0", second.getJSONArray("rows").getJSONArray(0).getString(0));
    }

    @Test
    void excelColsTruncatedAt64() throws Exception {
        Path f = writeXlsx(2, 70);
        JSONObject json = firstSheet(service.extractExcel(f, 0));
        assertTrue(json.getBooleanValue("colsTruncated"));
        JSONArray firstRow = json.getJSONArray("rows").getJSONArray(0);
        assertEquals(OfficePreviewService.EXCEL_MAX_COLS, firstRow.size());
        assertEquals("r0c63", firstRow.getString(63));
    }

    /** §1.2 契约：行窗口字段在 sheets[0] 层级。 */
    private static JSONObject firstSheet(String json) {
        return JSONObject.parseObject(json).getJSONArray("sheets").getJSONObject(0);
    }

    @Test
    void excelCorruptFileHumanMessage() throws Exception {
        Path f = dir.resolve("fake.xlsx");
        Files.writeString(f, "not a zip at all", StandardCharsets.UTF_8);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.extractExcel(f, 0));
        assertTrue(e.getMessage().contains("无法读取") || e.getMessage().contains("损坏"), e.getMessage());
    }

    // ------------------------------------------------------------------
    // pptx 结构化
    // ------------------------------------------------------------------

    @Test
    void pptxSlidesStructured() throws Exception {
        Path f = dir.resolve("deck.pptx");
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            ppt.setPageSize(new java.awt.Dimension(960, 540));
            XSLFSlide s1 = ppt.createSlide();
            XSLFTextBox box = s1.createTextBox();
            box.setAnchor(new Rectangle2D.Double(60, 40, 840, 80));
            box.setText("标题文本");
            box.getTextParagraphs().get(0).getTextRuns().get(0).setFontSize(32.0);
            box.getTextParagraphs().get(0).getTextRuns().get(0).setBold(true);
            box.getTextParagraphs().get(0).getTextRuns().get(0).setFontColor(Color.RED);
            XSLFSlide s2 = ppt.createSlide();
            XSLFTextBox body = s2.createTextBox();
            body.setAnchor(new Rectangle2D.Double(60, 140, 840, 300));
            body.setText("第二页内容");
            try (OutputStream out = Files.newOutputStream(f)) {
                ppt.write(out);
            }
        }
        JSONObject json = JSONObject.parseObject(service.extractSlides(f));
        assertEquals(960.0, json.getDoubleValue("width"), 0.1);
        assertEquals(2, json.getJSONArray("slides").size());
        assertFalse(json.getBooleanValue("truncated"));
        JSONObject shape = json.getJSONArray("slides").getJSONObject(0)
                .getJSONArray("shapes").getJSONObject(0);
        assertEquals(60.0, shape.getDoubleValue("x"), 0.1);
        JSONObject run = shape.getJSONArray("runs").getJSONObject(0);
        assertEquals("标题文本", run.getString("text"));
        assertTrue(run.getBooleanValue("bold"));
        assertEquals("FF0000", run.getString("color"));
    }

    // ------------------------------------------------------------------
    // doc / 魔数
    // ------------------------------------------------------------------

    @Test
    void docFakeOle2MagicHumanMessage() throws Exception {
        // OLE2 前缀 + 随机内容：魔数预检放行，HWPF 解析失败 → 人话
        byte[] ole2 = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1};
        Path fake = dir.resolve("fake.doc");
        Files.write(fake, ole2);
        Files.write(fake, "junk-not-a-word-doc".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.extractDocStyled(fake));
        assertTrue(e.getMessage().contains("无法读取") || e.getMessage().contains("损坏"), e.getMessage());
    }

    @Test
    void magicCheckRejectsGarbageBeforeParsing() throws Exception {
        Path xlsx = dir.resolve("garbage.xlsx");
        Files.writeString(xlsx, "plain text pretending");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.verifyOfficeMagic(xlsx, "xlsx"));
        assertTrue(e.getMessage().contains("损坏"), e.getMessage());
    }

    @Test
    void magicCheckPassesRealXlsx() throws Exception {
        Path f = writeXlsx(1, 1);
        service.verifyOfficeMagic(f, "xlsx"); // 不抛即通过
    }

    // ------------------------------------------------------------------
    // LRU 缓存
    // ------------------------------------------------------------------

    @Test
    void cacheEvictsOldestBeyondCapacity() {
        OfficePreviewService.CachedBody body =
                new OfficePreviewService.CachedBody("doc", null, "{}", "application/json", null);
        service.cachePut("k1", body);
        service.cachePut("k2", body);
        service.cachePut("k3", body);
        service.cachePut("k4", body); // 容量 3：k1 被逐出
        assertNull(service.cached("k1"));
        assertEquals(body, service.cached("k4"));
        // 触碰 k2 再插入 k5：k3（最久未用）被逐出
        service.cached("k2");
        service.cachePut("k5", body);
        assertNull(service.cached("k3"));
        assertEquals(body, service.cached("k2"));
    }

    @Test
    void cacheKeyChangesWithMtime() throws Exception {
        Path f = dir.resolve("key.xlsx");
        Files.writeString(f, "x");
        String first = OfficePreviewService.cacheKey(f, "office");
        Thread.sleep(1100); // mtime 粒度秒级：跨秒写入保证键变化
        Files.writeString(f, "y");
        String second = OfficePreviewService.cacheKey(f, "office");
        assertTrue(first.contains("office") && first.contains("key.xlsx"));
        assertNotEquals(first, second);
    }

    private static void assertNotEquals(Object a, Object b) {
        assertTrue(!a.equals(b));
    }

    // ------------------------------------------------------------------
    // soffice
    // ------------------------------------------------------------------

    @Test
    void convertToPdfWithoutSofficeHumanMessage() {
        // 本机未装 soffice 时探测为 null → 人话异常；装了则跳过（真实转换走集成冒烟）
        String soffice = service.detectSoffice();
        if (soffice == null) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> service.convertToPdf(dir.resolve("whatever.pptx"), "pptx"));
            assertTrue(e.getMessage().contains("LibreOffice"), e.getMessage());
        }
        Assumptions.assumeTrue(soffice == null);
    }

    @Test
    void sofficeRealConversionProducesPdfWhenInstalled() throws Exception {
        String soffice = service.detectSoffice();
        Assumptions.assumeTrue(soffice != null);
        Path pptx = dir.resolve("conv.pptx");
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            ppt.createSlide().createTextBox().setText("convert me");
            try (OutputStream out = Files.newOutputStream(pptx)) {
                ppt.write(out);
            }
        }
        byte[] pdf = service.convertToPdf(pptx, "pptx");
        assertEquals('%', pdf[0]);
        assertEquals('P', pdf[1]);
        assertEquals('D', pdf[2]);
        assertEquals('F', pdf[3]);
    }
}
