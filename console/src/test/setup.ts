// vitest 全局 setup:挂上 @testing-library/jest-dom 的自定义匹配器(toBeInTheDocument 等),
// 供后续组件测试使用。纯函数测试不依赖它,但预置好底座。
import '@testing-library/jest-dom/vitest';

// jsdom 不渲染滚动条，rc-table 探测该伪元素时只使用空样式。真实滚动由浏览器用例检查。
if (typeof window !== 'undefined') {
  const computedStyle = window.getComputedStyle.bind(window);
  window.getComputedStyle = (element, pseudo) =>
    pseudo === '::-webkit-scrollbar'
      ? document.createElement('div').style
      : computedStyle(element, pseudo);
}
