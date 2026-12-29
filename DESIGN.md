# Recsys 控制台设计规范

2026-12-29 · 适用 [console](console/README.md)。操作员先核对身份、对象与阶段，再读结果和下一步。运维优先显示异常来源和观测时间，调试结果以实际请求为准。现有 React、Ant Design 浅色主题，来源为 [主题](console/src/theme/antdTheme.ts)、[令牌](console/src/theme/tokens.ts)、[加载入口](console/src/main.tsx) 与 [布局](console/src/index.css)。以下新角色是项目决策，尺寸单位 px。

|角色|值与用途|
|---|---|
|品牌、层级|BRAND #2d6cdf 对应主动作、链接和焦点；标题 #1f2a44，说明 #52647d，页面 #f4f6fb，内容 #fff，分隔 #dfe6f0。选中背景采用品牌 10%，悬停 5%。状态配文字，沿用 AntD success/warning/error/info，漏斗深底 #080d1a 与 ACCENTS、STATUS 只作领域强调|
|间距|space 4 提示、8 控件、12 组、16 分区、20 页边、24 宽屏。组内小于组间。卡片降噪，保留侧栏和漏斗层次|
|文字|caption 13、正文 14、section 16、页面标题 20。中文沿用主题系统字体，ID、耗时等宽，长值可换行。说明对白至少 4.5:1|
|形状与控件|radius 6 标签、8 菜单、10 输入、14 面板。常规 32，移动主入口 40，焦点 2。悬浮层、遮罩、禁用、激活、动效沿用 AntD；减少动效时跳过装饰动画|
|布局|导航 220，折叠 72。992 起固定侧栏，以下抽屉上限 320。768 以下身份和调试参数分行，留边 12，结果按对象、指标、动作顺序重排。主区不以裁剪隐藏溢出，表格和 JSON 可局部滚动|
|验证|console 执行 npm run check:tokens 与浏览器流。核对 390、767/768、991/992、1440，输入法、键盘焦点、长 ID、无数据与故障。首轮覆盖主题、公共页头及新增观测样式；旧图表内联、登录插图和各专业面板固定几何逐次迁移。|

新增共享样式引用下表变量。AntD theme 为组件尺寸来源；断点与 Grid md/lg 同步。

- --gap-hint、--gap-control、--gap-group、--gap-section、--gap-page、--gap-wide 按上表从小到大映射。--font-caption、--font-body、--font-section、--font-title 对应文字四档。--control-touch、--panel-radius 对应触控和面板。
- --heading、--secondary、--divider、--surface 对应标题、次文字、分隔、内容。--brand 和 --card-shadow 同步 BRAND 与 SURFACE.cardShadow，--panel-compact 为选择项和缩略图的 8px 圆角。跨页尺寸走 theme/tokens.ts 的 LAYOUT；媒体查询断点保留字面量供静态检查。
- 单列表单沿用原兴趣编辑器的上限 720，使用 --editor-width。小屏兴趣编辑与自然行为操作按钮沿用 --control-touch。
