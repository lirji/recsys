import React from 'react';
import ReactDOM from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { App as AntdApp, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import App from './App';
import { rememberFailedModule } from './utils/lazyPage';
import { antdTheme } from './theme/antdTheme';
import { AuthProvider } from './hooks/AuthProvider';
import { GlobalUserProvider } from './hooks/GlobalUserProvider';
import 'antd/dist/reset.css';
import './index.css';

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: 0, refetchOnWindowFocus: false, staleTime: 5_000 },
  },
});

window.addEventListener('error', rememberFailedModule, true);

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <ConfigProvider locale={zhCN} theme={antdTheme}>
      <AntdApp>
        <QueryClientProvider client={queryClient}>
          <AuthProvider>
            <GlobalUserProvider>
              {/* URL 改变后同步撤下旧表单，避免快速输入写回上个页面并覆盖导航。 */}
              <BrowserRouter useTransitions={false}>
                <App />
              </BrowserRouter>
            </GlobalUserProvider>
          </AuthProvider>
        </QueryClientProvider>
      </AntdApp>
    </ConfigProvider>
  </React.StrictMode>,
);
