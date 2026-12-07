/**
 * 模型产出的 SVG 不可信：剥 <script>、on* 事件属性与 javascript:/data: 协议 href。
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
    // 带值捕获（评审 S1）：旧正则只匹配引号形式，`href=javascript:alert(1)` 无引号
    // 写法可绕过；data: 一并剥（data:text/html 可内嵌脚本），data:image/ 放行
    .replace(
      /(href|xlink:href)\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi,
      (m, _attr: string, raw: string) => {
        const val = raw.replace(/^["']|["']$/g, '').trim().toLowerCase()
        if (val.startsWith('javascript:') || (val.startsWith('data:') && !val.startsWith('data:image/'))) {
          return ''
        }
        return m
      },
    )
    // <animate attributeName="href" values="javascript:..."> 在动画帧里换 href（评审 S1）
    .replace(
      /<animate[^>]*attributeName\s*=\s*(["']?)href\1[^>]*>/gi,
      (m) => (/\b(values|from|to)\s*=\s*["'][^"']*(javascript:|data:)/i.test(m) ? '' : m),
    )
}
