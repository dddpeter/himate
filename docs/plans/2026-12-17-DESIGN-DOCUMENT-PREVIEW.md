# DESIGN-DOCUMENT-PREVIEW · 技术方案（定案版）

> 日期：2026-12-17 · 配套：`2026-12-17-PLAN-DOCUMENT-PREVIEW.md`（Q1–Q4 已拍板）
> 定案要点：pdf.js 文本层可复制；soffice 可选高保真 + 结构化降级；xlsx 2000 行钳制 + LRU 缓存。

## 1. 数据契约

### 1.1 X-File-Kind 分发表

| 扩展名 | kind | /preview 响应体 | 说明 |
|---|---|---|---|
| pdf | `pdf` | 原始 PDF 字节（≤32MB） | 前端 pdf.js 渲染，文字可选中 |
| xlsx/xls | `xlsx` | JSON（§1.2） | from 参数续取 |
| pptx/ppt | `pdf` 或 `ppt` | soffice 成功→PDF 字节 + `X-Preview-Via: soffice`；否则 JSON（§1.3） | 双路 |
| doc | `pdf` 或 `doc` | 同上（降级 JSON 见 §1.4） | 双路 |
| docx | `docx` | 原始字节 | docx-preview 现状不动 |

全部响应 `Cache-Control: no-store`。**无 /pdf-page 端点**（pdf.js 自带分页）。

### 1.2 xlsx JSON（2000 行钳制，Q4 确认）

```json
{ "sheets": [ { "name": "Sheet1", "from": 0,
    "rows": [["A1","B1"]], "totalRows": 3456,
    "hasMore": true, "nextFrom": 2000, "colsTruncated": false } ] }
```

- rows 二维字符串数组（DataFormatter 含公式缓存值，Q1 接受）；行窗口 `from..from+2000` 循环内钳制，非先全读再截；64 列截断打标
- 续取：`/preview?path=&from=2000`（同端点；服务端从 LRU 缓存的全量提取结果切片，不重解析）

### 1.3 ppt 结构化 JSON（降级路线）

```json
{ "width": 960.0, "height": 540.0,
  "slides": [ { "index": 1, "shapes": [
    { "x": 60, "y": 40, "w": 840, "h": 80,
      "runs": [ { "text": "标题", "size": 32, "bold": true, "italic": false,
                  "color": "1F2328", "align": "center" } ] } ] } ],
  "truncated": false }
```

- 坐标单位 pt（POI anchor 直出）；画布尺寸取 `getPageSize()`；500 页钳制
- color 为 RRGGBB 无 #（null=继承前端默认）；align: left/center/right
- 只收 TextShape（含占位符/自选图形上的文字）；图片/图表形状不收（降级口径）

### 1.4 doc 样式 JSON（降级路线）

```json
{ "paragraphs": [ { "align": "left",
    "runs": [ { "text": "...", "bold": false, "italic": true, "size": 12, "color": null } ] } ],
  "truncated": false }
```

- HWPF Range 逐段逐 CharacterRun；size 为 pt；>1MB 字符截断打标

## 2. OfficePreviewService

```java
@Service
public class OfficePreviewService {
    String extractExcel(Path p, int from)          // POI，§1.2
    String extractSlides(Path p)                   // XSLF/HSLF，§1.3
    String extractDocStyled(Path p)                // HWPF，§1.4
    String detectSoffice()                         // null=未装；否则可执行路径
    byte[] convertToPdf(Path p, String ext)        // soffice headless → PDF 字节
}
```

要点：
- **extractSlides**：XSLF `slide.getShapes()` → `XSLFTextShape`：`getAnchor()`（Rectangle2D，pt）+ `getTextParagraphs()` → runs 的 `getFontSize()/isBold()/isItalic()/getFontColor()`（XSLFColor→hex）/ `getAlignment()`。HSLF（.ppt legacy）同构 API。异常统一翻译为人话 IllegalStateException
- **extractDocStyled**：HWPF `document.getRange()` → numParagraphs/numCharacterRuns；CharacterRun 的 `isBold/isItalic/getFontSize/getColor(int→RRGGBB)/getJustification()`
- **detectSoffice**：顺序=配置项 `himate.preview.soffice`（默认空，设置页后续可加）→ PATH `soffice --version`（3s 超时）→ 常见路径探测（`/usr/bin/soffice`、`/opt/libreoffice*/program/soffice`、Windows Program Files）；结果进程内缓存（首探测一次）
- **convertToPdf**（抄 hqins 并裁剪）：临时目录 + 独立 `UserInstallation` profile + 宏禁用 xcu（MacroSecurityLevel=3）→ `soffice --headless --convert-to pdf --outdir` → `waitFor(120s)` 超时/非零退出/产物缺失 → 人话 IllegalStateException → finally 进程树 destroyForcibly + 临时目录递归删除；输入先过魔数预检
- **LRU 缓存**（synchronized LinkedHashMap）：键 `path+mtime+size`；值负载 {type: PDF_BYTES|EXCEL_JSON|SLIDES_JSON|DOC_JSON, body}；容量 3 个/总 100MB（超限逐出最旧）；xlsx 续取与 ppt/doc 双路、pdf 原字节直出均查缓存。soffice 单次 10–60s，缓存是重复预览的刚需，不是优化
- **魔数预检**：`x` 后缀查 zip 关键 entry（docx=word/document.xml、pptx=ppt/presentation.xml、xlsx=xl/workbook.xml）；legacy 查 8 字节 OLE2 `D0 CF 11 E0 A1 B1 1A E1`；失败 → 人话「文件损坏或不是有效的 xx 文件」

## 3. FilePreviewController

- `kindOf` 加：pdf→`pdf`；xlsx/xls→`xlsx`；ppt/pptx→`ppt`；doc→`doc`（docx 现状不动）
- `/preview` 分支：
  - pdf：`Files.readAllBytes`（32MB 上限已有）→ kind=pdf 字节
  - ppt/pptx/doc：`soffice != null → convertToPdf` 成功回 PDF 字节 + kind=**pdf** + `X-Preview-Via: soffice`；detect 为 null 或转换抛错 → 结构化 JSON（kind=ppt/doc）——Controller catch IllegalStateException 后降级，不把转换失败当错误透传
  - xlsx：`from` 参数（缺省 0）→ 缓存切片 → JSON
  - `from` 仅 xlsx 生效；四类全 no-store；service 人话异常 → `jsonError(400, msg)`

## 4. 前端

### 4.1 依赖与构建

- `pdfjs-dist` ^4（dependencies；全动态 import，不进主包）；`vite-plugin-static-copy`（devDependencies）
- vite.config.ts：`staticCopy` 两项——`node_modules/pdfjs-dist/cmaps` → `dist/assets/pdfjs/cmaps`、`.../standard_fonts` → `dist/assets/pdfjs/standard_fonts`（中文 PDF cMap 必需；进 jar 静态资源随桌面分发）

### 4.2 PdfView（原生 pdf 与 soffice 产物共用）

```ts
const pdfjs = await import('pdfjs-dist')
pdfjs.GlobalWorkerOptions.workerSrc =
  new URL('pdfjs-dist/build/pdf.worker.min.mjs', import.meta.url).href
const doc = await pdfjs.getDocument({
  data: bytes,
  cMapUrl: '/assets/pdfjs/cmaps/', cMapPacked: true,
  standardFontDataUrl: '/assets/pdfjs/standard_fonts/',
}).promise
```

- 分页：‹ n/N › 按钮 + 当前页 canvas；组件 state 持 `doc`（page 切换不重建 document）
- 每页：`getPage(n)` → viewport（scale=容器宽/页宽，ResizeObserver 跟随）→ canvas 渲染 → `page.getTextContent()` → `pdfjs.renderTextLayer({ textContentSource, container, viewport })`（span 绝对定位覆盖 canvas，**浏览器原生选中/复制即生效**）
- 文本层 CSS：从 `pdfjs-dist/web/pdf_viewer.css` 摘 `.textLayer` 必需块（absolute/transform-origin/line-height/::selection 高亮）入 FilePreview.scss——不整文件引入（viewer chrome 样式污染）
- 卸载 `doc.destroy()`；页级错误重试按钮，二轮失败落下载卡

### 4.3 双路与降级渲染器

- fetchPreview：kind=pdf → blob+pageCount 无关（pdf.js 自取页数）→ `{kind:'pdf', bytes}`；kind=ppt/doc → JSON.parse → 结构化数据；xlsx 同前
- `kind==='pdf'` 一律 PdfView；`ppt/doc` 进降级渲染器，顶部提示条：「未检测到 LibreOffice，当前为降级预览，下载查看完整版式」
- **PptView**：外层容器按 JSON width/height 等比缩放（transform scale 适配面板宽）；每 slide 一块画布 div（overflow hidden），shape 绝对定位 (x,y,w,h)，runs 依序 span：fontSize=size、bold/italic、color（#RRGGBB）、textAlign
- **DocView**：paragraphs → `<p style="text-align">` → runs span 样式映射；truncated 提示条

### 4.4 SCSS

新增类：`file-preview__pdf{pager,page-canvas,page-error}`、`.textLayer` 摘录、`file-preview__ppt{canvas,slide,shape}`、`file-preview__doc{notice,para}`、xlsx 系（tabs/tab/table-wrap/table）沿用前案。只用全局令牌。

## 5. 测试设计

| 用例 | 方式 | 断言 |
|---|---|---|
| xlsx 全套 | POI XSSF 夹具 | §1.2 字段/续取切片/2000 钳制/64 列截断 |
| pptx 结构化 | XMLSlideShow 夹具（两页带占位标题+正文，含 bold/色） | shape 坐标数值、runs 样式字段、truncated=false |
| doc 假魔数 | 8 字节 OLE2 前缀+随机 | 人话「损坏」 |
| soffice 转换 | `Assume.assumeTrue(detectSoffice()!=null)` | 产物 PDF 魔数 %PDF、进程清理（目录不存在） |
| LRU 缓存 | 同 path 两请求 + 改 mtime | 命中同负载 / 失效重算 |
| Controller 降级 | service 桩 detect→null | pptx 返回 kind=ppt JSON |
| kindOf 六分支 | 纯函数用例 | pdf/xlsx/xls/ppt/pptx/doc 正确 kind |

pdf.js / PptView / DocView 无单测（组合渲染逻辑），冒烟覆盖。

## 6. 验证与冒烟

- 后端：JAVA_HOME=JDK21 `mvn compile` → `mvn test -Dtest='OfficePreviewServiceTest,FilePreviewControllerTest'`（-DargLine tmpdir）；回归 DocumentToolsTest/ImageToolsTest
- 前端：`npx tsc -b --noEmit` → `npm run build`（确认 pdf worker/cmaps 产物进 dist）
- 冒烟：**中文 PDF 划选复制**（记事本粘贴验证）；pptx/doc 有 soffice（转 PDF 走 PdfView）与无 soffice（降级画布/样式段落）双态；soffice 转换期间加载态与超时人话；xlsx 2100 行滚动续取；docx 回归；伪装文件人话错误；白名单外 403 不变

## 7. 后续可选增强（不进本次）

- 设置页暴露 soffice 路径配置项与探测状态展示
- PdfView 连续滚动双页、页码直达输入框
- 降级路线还原图片形状（XSLF PictureShape → 内嵌图提取）
- soffice 转换进度反馈（--convert-to 无进度输出，需轮询产物；低优先）
