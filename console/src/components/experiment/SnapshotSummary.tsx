import { Tag } from 'antd';
import type { Snapshot } from '../../api/experimentVersions';

export default function SnapshotSummary({ snapshot }: { snapshot: Snapshot }) {
  return (
    <div className="command-detail">
      <div className="catalog-links">
        <strong>全局实验{snapshot.enabled ? '已开启' : '已关闭'}</strong>
        <span>
          静态开关{snapshot.staticEnabled ? '开' : '关'} · 覆盖项{' '}
          {Object.keys(snapshot.overrides).length}
        </span>
      </div>
      {Object.entries(snapshot.staticLayers).map(([name, layer]) => (
        <div key={name} className="catalog-links">
          <strong>{name}</strong>
          <Tag>{layer.enabled ? '启用' : '停用'}</Tag>
          {Object.entries(layer.variants).map(([k, v]) => (
            <span key={k}>
              {k} {v} · 预计{' '}
              {snapshot.enabled && layer.enabled && Object.values(layer.variants).some(Boolean)
                ? ((100 * v) / Object.values(layer.variants).reduce((a, b) => a + b, 0)).toFixed(1)
                : Object.keys(layer.variants)[0] === k
                  ? '100'
                  : '0'}
              %
            </span>
          ))}
        </div>
      ))}
    </div>
  );
}
