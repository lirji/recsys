import { Component, type ErrorInfo, type ReactNode } from 'react';
import { Button, Result } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { recordRenderError } from '../api/experience';
import PageLoadFailure from './PageLoadFailure';
import { PageLoadError } from '../utils/lazyPage';
import { formatError } from '../api/errors';

interface Props {
  children: ReactNode;
  /**
   * 变化时自动重置边界(通常传 location.pathname)。
   * 某页崩了 → 用户从侧栏导航到别的页 → resetKey 变化 → 边界自恢复,渲染新页面。
   */
  resetKey?: unknown;
  fallback?: ReactNode;
}

interface State {
  error: Error | null;
}

/**
 * 渲染错误边界:兜住子树抛出的渲染期异常,避免单页 / 单图报错白屏整站。
 * 放在 router.tsx 的 <Routes> 外层(保住侧栏外壳),另在 App.tsx 顶层再包一层兜底。
 */
export default class ErrorBoundary extends Component<Props, State> {
  state: State = { error: null };

  static getDerivedStateFromError(error: Error): State {
    return { error };
  }

  componentDidUpdate(prev: Props) {
    // 处于错误态且 resetKey 变了(一般是路由切换)→ 自动清错,让导航「就地愈合」。
    if (this.state.error && prev.resetKey !== this.props.resetKey) {
      this.setState({ error: null });
    }
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    recordRenderError();
    if (import.meta.env.DEV)
      console.error('[ErrorBoundary] 未捕获的渲染错误:', error, info.componentStack);
  }

  private handleReset = () => this.setState({ error: null });

  render() {
    const { error } = this.state;
    if (!error) return this.props.children;
    if (this.props.fallback !== undefined) return this.props.fallback;

    if (error instanceof PageLoadError) return <PageLoadFailure />;
    return (
      <div role="alert" style={{ padding: 24 }}>
        <Result
          status="error"
          title="页面渲染出错了"
          subTitle={formatError('UI_RENDER_FAILED')}
          extra={
            <Button type="primary" icon={<ReloadOutlined />} onClick={this.handleReset}>
              重试
            </Button>
          }
        />
      </div>
    );
  }
}
