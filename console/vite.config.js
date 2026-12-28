var _a;
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { fileURLToPath, URL } from 'node:url';
// 前后端分离:独立 Vite 工程,构建产物输出到本目录 dist/,由 nginx 同源托管(见 Dockerfile/nginx.conf)。
// dev 阶段所有 /api 请求 proxy 到网关 :8080(RECSYS_GATEWAY 可覆盖),网关分发到 rec-engine/behavior/advertiser/console
// —— 浏览器只与 :5173 通信,零 CORS。
export default defineConfig({
    plugins: [react()],
    base: '/',
    resolve: {
        alias: {
            '@': fileURLToPath(new URL('./src', import.meta.url)),
        },
    },
    build: {
        // 与原 Vite 5 的 modules 输出目标保持一致，构建工具升级不提高浏览器语法要求。
        target: ['es2020', 'edge88', 'firefox78', 'chrome87', 'safari14'],
        outDir: 'dist',
        emptyOutDir: true,
        chunkSizeWarningLimit: 1500,
        rollupOptions: {
            output: {
                // 仅把布局共用的组件单独缓存。整库入口会将表格等按页使用的依赖也拉入首屏。
                manualChunks: {
                    'react-vendor': ['react', 'react-dom', 'react-router-dom'],
                    antd: ['antd/es/app', 'antd/es/menu', 'antd/es/select', 'antd/es/drawer'],
                },
            },
        },
    },
    // 浏览器验收即使在页面卸载时出现 keepalive 请求，也绝不透传到本机运行中的网关。
    preview: process.env.CONSOLE_ISOLATED === 'true' ? { proxy: {} } : undefined,
    server: {
        port: 5173,
        proxy: {
            '/api': {
                target: (_a = process.env.RECSYS_GATEWAY) !== null && _a !== void 0 ? _a : 'http://localhost:8080',
                changeOrigin: true,
            },
        },
    },
});
