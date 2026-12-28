import { Alert, Button, Typography } from 'antd';
import type { useItemMeta } from '../../hooks/useItemMeta';

export default function ItemMetaNotice({ meta }: { meta: ReturnType<typeof useItemMeta> }) {
  if (meta.loading)
    return (
      <Typography.Text role="status" type="secondary">
        正在补全物料标题…
      </Typography.Text>
    );
  if (!meta.error && !meta.missing) return null;
  return (
    <Alert
      showIcon
      type={meta.error ? 'warning' : 'info'}
      message={
        meta.error
          ? '物料标题读取失败，保留原始编号。'
          : `${meta.missing} 项暂无标题，显示原始编号。`
      }
      action={<Button onClick={() => void meta.retry()}>仅重查标题</Button>}
    />
  );
}
