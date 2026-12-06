/**
 * 模型产出的 SVG 不可信：剥 <script>、on* 事件属性与 javascript: 协议。
 * 本地 WebView2 场景下脚本注入即本机执行，渲染前必须过这层正则兜底
 * （不为此单引 DOMPurify 依赖）。
 *
 * 消费方：DiagramBlock 的 ```svg 代码块、FilePreview 的 .svg 文件预览。
 */
export function sanitizeSvg(code: string): string {
  return code
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<script[^>]*\/?>/gi, '')
    .replace(/\son\w+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/(href|xlink:href)\s*=\s*("|')\s*javascript:[^"']*\2/gi, '')
}
