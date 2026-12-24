/**
 * 模型产出的 SVG 不可信：剥 <script>、on* 事件属性与 javascript:/data: 协议 href。
 * 本地 WebView2 场景下脚本注入即本机执行，渲染前必须过这层正则兜底
 * （不为此单引 DOMPurify 依赖）。
 *
 * 消费方：DiagramBlock 的 ```svg 代码块、FilePreview 的 .svg 文件预览。
 */
/** URL 属性值归一化（复审红2）：渲染走 dangerouslySetInnerHTML，HTML 解析器会先解码
 * 字符引用、URL 解析器会剥 tab/LF/CR——判定前必须先做同样归一化，否则
 * jav&#x61;script: / java&#9;script: / 字面 tab 均可绕过 startsWith 判定。 */
/** 码点越界（评审 P0-2）：HTML 允许写 &#x110000; 这类超界实体，fromCodePoint 会抛
 * RangeError 打炸整个 render——退化为保留原文本，宁可多杀不可崩溃。 */
function safeCodePoint(cp: number): string {
  return cp >= 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : `&#${cp};`
}

function normalizeUrlVal(raw: string): string {
  return raw
    .replace(/^["']|["']$/g, '')
    .replace(/&#x([0-9a-f]+);?/gi, (_, h: string) => safeCodePoint(parseInt(h, 16)))
    .replace(/&#(\d+);?/g, (_, d: string) => safeCodePoint(parseInt(d, 10)))
    .replace(/&colon;/gi, ':')
    // 评审 P0-1：HTML5 命名实体 &Tab;/&NewLine; 解码为 tab/LF，随后被剥即拼出 javascript:
    .replace(/&tab;/gi, '\t').replace(/&newline;/gi, '\n')
    .replace(/[\t\n\r]/g, '')
    .trim()
    .toLowerCase()
}

function isScriptUrl(val: string): boolean {
  return val.startsWith('javascript:') || (val.startsWith('data:') && !val.startsWith('data:image/'))
}

export function sanitizeSvg(code: string): string {
  return code
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<script[^>]*\/?>/gi, '')
    // foreignObject 可内嵌任意 HTML（iframe/javascript: 链接），SVG 预览不需要它，
    // 连同内部内容整体移除——逐属性剥 src 堵不住其内的全部 HTML 面。
    .replace(/<foreignObject[\s\S]*?<\/foreignObject>/gi, '')
    .replace(/<foreignObject[^>]*\/?>/gi, '')
    // iframe/object/embed 在 SVG 命名空间下本不渲染，但残留标签是纵深防御缺口
    // （一旦将来引入 foreignObject 或浏览器放宽解析即成执行面），一并整元素移除。
    .replace(/<(iframe|object|embed)\b[\s\S]*?<\/\1>/gi, '')
    .replace(/<(iframe|object|embed)\b[^>]*\/?>/gi, '')
    // 属性前分隔符：[\\s/] 而非仅 \\s——HTML5 允许 `<svg/onload=...>` 用斜杠作分隔符，
    // 只判空白时该写法原样放行（2026-12-23 实测绕过）。
    .replace(/[\s/]on\w+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    // 带值捕获（评审 S1）：旧正则只匹配引号形式，`href=javascript:alert(1)` 无引号
    // 写法可绕过；data: 一并剥（data:text/html 可内嵌脚本），data:image/ 放行。
    // src 同列（2026-12-23 实测）：`<iframe src="javascript:...">`、`<image src=...>`
    // 都是脚本执行面，只判 href 时放行。
    .replace(
      /(href|xlink:href|src)\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi,
      (m, _attr: string, raw: string) => (isScriptUrl(normalizeUrlVal(raw)) ? '' : m),
    )
    // <animate|set attributeName=href> 在动画/永久赋值里换 href（评审 S1 + 复审黄：
    // 补 <set> 与 xlink:href；引号可选；values/from/to 任一含 javascript:/data: 即整元素移除）。
    // ponytail: 正则兜底天花板——属性值内 > 截断、嵌套实体对抗仍可能逃过，
    // 威胁模型升级时引 DOMPurify 整体替换
    .replace(
      /<(animate|set)\b[^>]*attributeName\s*=\s*["']?(xlink:)?href\b[^>]*>/gi,
      (m) => {
        const val = m.match(/\b(values|from|to)\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/i)
        return val && isScriptUrl(normalizeUrlVal(val[2])) ? '' : m
      },
    )
}
