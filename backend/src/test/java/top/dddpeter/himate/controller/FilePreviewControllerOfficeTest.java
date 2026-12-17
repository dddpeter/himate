package top.dddpeter.himate.controller;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.service.OfficePreviewService;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.tools.StoragePathService;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Office 预览编排回归（DESIGN §5）：soffice 缺席→结构化 JSON 降级、转换失败降级、
 * pdf 直出、no-store、缓存命中直出。
 */
class FilePreviewControllerOfficeTest {

    @TempDir
    Path dir;

    private FilePreviewController controller(OfficePreviewService office) {
        FileTools fileTools = mock(FileTools.class);
        when(fileTools.resolveForPreview(any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(0);
            return Path.of(arg instanceof char[] chars ? new String(chars) : String.valueOf(arg));
        });
        FileStorageService storage =
                new FileStorageService(new StoragePathService(mock(SessionMetaStore.class), dir.toString()));
        return new FilePreviewController(fileTools, storage, office);
    }

    private Path writePptx(String text) throws Exception {
        Path f = dir.resolve("deck-" + System.nanoTime() + ".pptx");
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            ppt.createSlide().createTextBox().setText(text);
            try (OutputStream out = Files.newOutputStream(f)) {
                ppt.write(out);
            }
        }
        return f;
    }

    private static String kindOf(ResponseEntity<byte[]> resp) {
        return resp.getHeaders().getFirst("X-File-Kind");
    }

    @Test
    void pptxWithoutSofficeFallsBackToStructuredJson() throws Exception {
        Path pptx = writePptx("降级预览");
        OfficePreviewService office = spy(new OfficePreviewService(""));
        when(office.detectSoffice()).thenReturn(null);
        ResponseEntity<byte[]> resp = controller(office).preview(pptx.toString(), 0);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("ppt", kindOf(resp));
        assertEquals("no-store", resp.getHeaders().getFirst("Cache-Control"));
        String body = new String(resp.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(body.contains("降级预览"));
        assertTrue(body.contains("\"slides\""));
    }

    @Test
    void pptxConversionFailureFallsBackToStructuredJson() throws Exception {
        Path pptx = writePptx("转换失败降级");
        OfficePreviewService office = spy(new OfficePreviewService(""));
        when(office.detectSoffice()).thenReturn("soffice");
        doThrow(new IllegalStateException("文档转换超时，请下载原文件查看"))
                .when(office).convertToPdf(any(Path.class), anyString());
        ResponseEntity<byte[]> resp = controller(office).preview(pptx.toString(), 0);
        assertEquals("ppt", kindOf(resp));
        String body = new String(resp.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(body.contains("转换失败降级"));
    }

    @Test
    void pptxCacheHitReturnsSamePayloadWithoutRecompute() throws Exception {
        Path pptx = writePptx("缓存命中");
        OfficePreviewService office = spy(new OfficePreviewService(""));
        when(office.detectSoffice()).thenReturn(null);
        FilePreviewController controller = controller(office);
        ResponseEntity<byte[]> first = controller.preview(pptx.toString(), 0);
        ResponseEntity<byte[]> second = controller.preview(pptx.toString(), 0);
        assertEquals(kindOf(first), kindOf(second));
        assertNotNull(second.getBody());
        assertEquals(office.cached(OfficePreviewService.cacheKey(pptx, "office")).type(), "ppt");
    }

    @Test
    void pdfServedRawWithKindHeader() throws Exception {
        Path pdf = dir.resolve("doc.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(pdf.toString());
        }
        ResponseEntity<byte[]> resp = controller(spy(new OfficePreviewService("")))
                .preview(pdf.toString(), 0);
        assertEquals("pdf", kindOf(resp));
        assertEquals("no-store", resp.getHeaders().getFirst("Cache-Control"));
        byte[] body = resp.getBody();
        assertNotNull(body);
        assertEquals('%', body[0]);
        assertEquals('P', body[1]);
    }

    @Test
    void fakePptxRejectedByMagicCheck() throws Exception {
        Path fake = dir.resolve("fake.pptx");
        Files.writeString(fake, "plain text pretending to be pptx");
        ResponseEntity<byte[]> resp = controller(spy(new OfficePreviewService("")))
                .preview(fake.toString(), 0);
        assertEquals(400, resp.getStatusCode().value());
        assertTrue(new String(resp.getBody(), java.nio.charset.StandardCharsets.UTF_8).contains("损坏"));
    }

    @Test
    void xlsxFromParamSlicesWindows() throws Exception {
        Path xlsx = dir.resolve("sheet.xlsx");
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            var s = wb.createSheet("S");
            for (int r = 0; r < 2100; r++) {
                s.createRow(r).createCell(0).setCellValue("row" + r);
            }
            try (OutputStream out = Files.newOutputStream(xlsx)) {
                wb.write(out);
            }
        }
        OfficePreviewService office = spy(new OfficePreviewService(""));
        ResponseEntity<byte[]> first = controller(office).preview(xlsx.toString(), 0);
        assertEquals("xlsx", kindOf(first));
        String body = new String(first.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(body.contains("\"hasMore\":true"));
        ResponseEntity<byte[]> more = controller(office).preview(xlsx.toString(), 2000);
        String tail = new String(more.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(tail.contains("row2000"));
        assertTrue(tail.contains("\"hasMore\":false"));
        Mockito.verify(office, Mockito.times(2)).extractExcel(any(Path.class), Mockito.anyInt());
    }
}
