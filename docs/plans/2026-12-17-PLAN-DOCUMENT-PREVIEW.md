# PLAN-DOCUMENT-PREVIEW · 文档预览扩展（pdf / xlsx / ppt / doc）

> 日期：2026-12-17 · 状态：已评审定案（Q1–Q4 Peter 拍板，见 §7），可进入实现
> 参考项目：/works/workspace/coworker/hqins-coworker-pc、hqins-coworker-business（Peter 指定）
> 技术细节见同日 `2026-12-17-DESIGN-DOCUMENT-PREVIEW.md`

## 1. 背景与目标

预览体系（`/files/preview` 字节 + `X-File-Kind` 头，前端按 kind 分发）目前支持 markdown/html/svg/image/docx/text/directory；**pdf / xlsx / xls / ppt / pptx / doc 六类全落 binary**，只给「暂不支持在线预览」+ 下载卡。

**目标（定案后）**：
- **pdf**：pdf.js canvas 渲染 + 文本层，**文字可选中复制**（Q2 否决纯图片路线）
- **xlsx/xls**：表格预览，每 sheet 2000 行钳制 + 滚动续取（Q4 确认）
- **ppt/pptx、doc**：**本机检测到 LibreOffice 时整档转 PDF 走 pdf.js 高保真**（Q3 否决纯文本）；无 soffice 时降级为**结构化保真**——ppt=形状定位+文字样式，doc=段落样式，仍非纯文本
- docx 维持 docx-preview 路线不动

**非目标**：无 soffice 的降级路线不还原图片/图表元素（只保真文字结构与基础排版）；CSV 维持现有 text 预览。

## 2. 现状与约束

- 复用链路（零改动）：resolveForPreview 白名单 + 32MB 上限 + kindOf 分类；前端 fetchPreview 分发 + FileDock 复用 PreviewBody
- **WebKitGTK 无内置 PDF 查看器** → 一切 PDF 展示（原生 pdf 与 soffice 转换产物）统一走前端 pdf.js
- 后端依赖已有 pdfbox 3.0.3（仅 DocumentTools 解析用）+ poi-ooxml 5.3.0；新增加 poi-scratchpad 5.3.0（HSLF/HWPF）
- 前端新依赖：pdfjs-dist ^4（懒加载 chunk）+ vite-plugin-static-copy（dev，拷 CJK cmaps 与标准字体）
- soffice 是**可选运行时增强**（探测到才启用），不进分发物、不要求用户安装

## 3. 参考项目借鉴（四点）

1. **增量行加载**（hqins `/office/model/rows?from=`）→ 以 path+mtime 锚定服务端缓存 + from 切片
2. **魔数预检**（Zip 关键 entry / OLE2 D0CF11E0）→ 防伪装文件，转换与提取共用
3. **Cache-Control: no-store** → 全部预览响应
4. **LibreOffice headless 转 PDF**（hqins OfficePreviewServiceImpl：独立 UserInstallation profile + 宏禁用 xcu + 120s 超时 + 进程树清理）→ 采纳为可选路径；个人单机去掉信号量限流，保留超时与清理

明确不抄：前端 SheetJS 解析 xlsx（服务端 POI 已够）。

## 4. 改动清单

### 后端
- pom.xml：+ poi-scratchpad 5.3.0（~2MB）
- 新建 `service/OfficePreviewService`：
  - `extractExcel(path, from)`：POI DataFormatter → JSON（公式读缓存值，Q1 接受；2000 行/sheet 钳制）
  - `extractSlides(path)`：pptx/ppt 结构化 JSON——每形状 {x,y,w,h}(pt) + 文字 runs {text,size,bold,italic,color,align}；500 页钳制
  - `extractDocStyled(path)`：HWPF 段落 runs 样式 JSON
  - `detectSoffice()` / `convertToPdf(path)`：PATH+常见路径+配置项探测；headless 转换（profile 隔离/宏禁/120s 超时/进程树清理/临时目录清除）；产物 PDF 字节
  - 进程内 LRU 缓存（path+mtime 键，容量 3 个/100MB，synchronized）：缓存转换 PDF 与结构化 JSON——soffice 单次转换 10–60s，重复预览不能重复转
  - 魔数预检：OOXML 查 zip entry、legacy 查 OLE2 魔数；失败人话报错
- FilePreviewController：
  - pdf → 原始字节（kind=pdf；前端 pdf.js 渲染，**无 /pdf-page 端点**）
  - ppt/pptx/doc → soffice 优先：转换成功回 PDF 字节（kind=pdf + `X-Preview-Via: soffice`）；无 soffice/转换失败回结构化 JSON（kind=ppt/doc）
  - xlsx → JSON（from 续取，切片自缓存）
  - 全部预览响应 `no-store`；service 异常 → 400 级 JSON 人话错误

### 前端（FilePreview.tsx/.scss + vite.config.ts）
- pdfjs-dist ^4：worker 经 `new URL(..., import.meta.url)`；cmaps/standard_fonts 经 vite-plugin-static-copy 拷入 dist（中文 PDF 必需）
- `PdfView`：pdf.js 逐页 canvas + `renderTextLayer` 文本层（可选中复制）；‹ 1/N › 分页器；组件持有 document 对象逐页渲染；卸载 destroy
- `PptView`（降级路线）：以幻灯画布尺寸（JSON 传入）等比缩放的绝对定位形状容器
- `DocView`（降级路线）：段落 runs → styled HTML
- 双路分发：kind=pdf 一律进 PdfView（含 soffice 产物）；kind=ppt/doc 进降级渲染器 + 顶部「未检测到 LibreOffice，当前为降级预览，下载查看完整版式」提示条
- SCSS：pdf 工具条/文本层必需 CSS（.textLayer 定位块，从 pdf_viewer.css 摘取必需段）/xlsx 表格页签/ppt 画布/doc 提示条；只用全局令牌

## 5. 测试与验证

- 后端 `OfficePreviewServiceTest`：xlsx 双 sheet/from 续取/2000 钳制/DataFormatter 口径；pptx 结构化夹具断言形状坐标与 runs 样式；doc 假魔数拒绝；soffice 转换用例 `Assume.assumeTrue(detect()!=null)`（本机装了 LibreOffice 才跑，CI 无则跳过）；LRU 缓存命中/mtime 失效两例
- Controller 测试：kindOf 六扩展名分发；soffice 缺席桩（detect→null）时 ppt→JSON 降级路径
- 回归：DocumentToolsTest / ImageToolsTest
- 命令：JAVA_HOME=JDK21 `mvn compile` → `mvn test -Dtest='OfficePreviewServiceTest,FilePreviewControllerTest'`（-DargLine tmpdir）；前端 `npx tsc -b --noEmit` → `npm run build`
- 冒烟（FileDock）：**中文 PDF 选中复制**；xlsx 2100 行滚动续取；pptx/doc 在有 soffice（本机 Ubuntu 若装）与无 soffice 两种形态；转换 120s 超时人话报错；docx 回归；伪装文件人话错误；白名单外 403 不变

## 6. 提交拆分（中文 conventional，快拆快提）

1. `feat(preview): 后端 Office 结构化提取与 soffice 转换端点`（pom + Service + Controller + 测试）
2. `feat(preview): 前端 pdf.js 与 PPT/Word 降级渲染器`（package.json/vite.config + FilePreview.tsx/.scss）
3. `docs(plans): 文档预览方案两篇`

## 7. 决议（Peter 拍板 2026-12-17）与风险

| # | 问题 | 决议 |
|---|---|---|
| Q1 | Excel 公式读缓存值不重算 | **接受**——DataFormatter 直接渲染缓存值 |
| Q2 | PDF 渲染为图无法选中复制文字 | **不接受** → 改 pdf.js canvas+文本层路线，文字可选中复制 |
| Q3 | doc/ppt legacy 仅文本保真 | **不接受** → soffice 可用时整档转 PDF 高保真；缺席时结构化降级（形状定位/样式段落），不再纯文本 |
| Q4 | xlsx 每 sheet 2000 行钳制 | **确认**（参考项目首批 100 行，本机无并发故放宽） |

风险：
- pdf.js 体积：懒加载 chunk ~1.4MB gz + 静态 cmaps/字体 ~2.6MB（进 deb，主包零增量）
- soffice 缺席机器：降级路线无图片/图表，提示条引导下载看完整版式
- soffice 转换耗时 10–60s/档：加载态 + 120s 超时人话报错 + LRU 缓存避免重复转换
- CJK PDF 文本层：cmaps 已纳入构建拷贝；个别未嵌入字体 PDF 降级 canvas-only（文字层缺失仍可下载/问 agent）

已定案，进入实现。
