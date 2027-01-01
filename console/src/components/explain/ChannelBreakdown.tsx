import { Space, Table, Tag, Typography } from 'antd';
import { PartitionOutlined } from '@ant-design/icons';
import type { ChannelStat } from './channelStats';
import { channelColor } from './channelColors';
import EBar from '../charts/EBar';
import EmptyState from '../EmptyState';
import { ACCENTS, BRAND, hexOfPreset, rgba } from '../../theme/tokens';

// 召回通道分解:分组柱(原始/贡献/存活)+ 明细表(点行可过滤下方结果)。
export default function ChannelBreakdown({
  stats,
  selectedChannel,
  onSelectChannel,
}: {
  stats: ChannelStat[];
  selectedChannel: string | null;
  onSelectChannel: (ch: string | null) => void;
}) {
  if (stats.length === 0) {
    return (
      <EmptyState
        icon={<PartitionOutlined />}
        accent={ACCENTS.recall}
        title="暂无召回分解"
        description="需要 explain=true 的真实逐路计数,且已灌入召回存储(向量 / CF / 热门等)。"
      />
    );
  }

  const categories = stats.map((s) => s.channel);
  const series = [
    { name: '原始召回', data: stats.map((s) => s.rawCount) },
    { name: '去重贡献', data: stats.map((s) => s.contribution) },
    { name: '最终存活', data: stats.map((s) => s.survived) },
  ];

  // 三级计数统一右对齐 + 等宽,漏损逐级看得清。
  const numCell = (v: number, color: string) => (
    <span className="mono" style={{ color, fontWeight: 600 }}>
      {v ?? '未知'}
    </span>
  );

  const columns = [
    {
      title: '通道',
      dataIndex: 'channel',
      key: 'channel',
      render: (ch: string) => <Tag color={channelColor(ch)}>{ch}</Tag>,
    },
    {
      title: '原始召回',
      dataIndex: 'rawCount',
      key: 'rawCount',
      width: 96,
      align: 'right' as const,
      render: (v: number) => numCell(v, '#1f2a44'),
    },
    {
      title: '去重贡献',
      dataIndex: 'contribution',
      key: 'contribution',
      width: 96,
      align: 'right' as const,
      render: (v: number) => numCell(v, '#4b5563'),
    },
    {
      title: '最终存活',
      dataIndex: 'survived',
      key: 'survived',
      width: 96,
      align: 'right' as const,
      render: (v: number, r: ChannelStat) =>
        numCell(v, v > 0 ? hexOfPreset(channelColor(r.channel)) : '#b0b7c3'),
    },
    {
      title: '存活率',
      key: 'rate',
      width: 148,
      align: 'right' as const,
      render: (_: unknown, r: ChannelStat) => {
        if (r.rawCount === null) return '未知';
        if (r.rawCount <= 0) return <Typography.Text type="secondary">—</Typography.Text>;
        const rate = (r.survived / r.rawCount) * 100;
        const color = rate >= 30 ? ACCENTS.gsp : rate >= 10 ? ACCENTS.ad : '#98a1b2';
        return (
          <div
            style={{ display: 'flex', alignItems: 'center', justifyContent: 'flex-end', gap: 8 }}
          >
            <span
              style={{
                width: 60,
                height: 6,
                borderRadius: 3,
                background: '#eef1f6',
                overflow: 'hidden',
              }}
            >
              <span
                style={{
                  display: 'block',
                  width: `${Math.min(100, rate)}%`,
                  height: '100%',
                  borderRadius: 3,
                  background: color,
                }}
              />
            </span>
            <span className="mono" style={{ color, width: 46, textAlign: 'right' }}>
              {rate.toFixed(1)}%
            </span>
          </div>
        );
      },
    },
  ];

  return (
    <Space direction="vertical" size={14} style={{ width: '100%' }}>
      <EBar categories={categories} series={series} yName="条数" height={300} />
      <div
        style={{
          fontSize: 12,
          color: '#6b7280',
          lineHeight: 1.6,
          padding: '8px 12px',
          borderRadius: 8,
          background: rgba(BRAND, 0.05),
          border: `1px solid ${rgba(BRAND, 0.12)}`,
        }}
      >
        点通道行 → 下方结果按该路过滤;再点一次或点「全部」还原。
        <b> 原始召回 ≥ 去重贡献 ≥ 最终存活 </b>
        逐级漏损,存活率越高表示该路候选越贴合最终结果。
      </div>
      <Table<ChannelStat>
        size="small"
        rowKey="channel"
        columns={columns}
        dataSource={stats}
        pagination={false}
        scroll={{ x: 560 }}
        onRow={(record) => ({
          onClick: () =>
            onSelectChannel(selectedChannel === record.channel ? null : record.channel),
          style: {
            cursor: 'pointer',
            background: selectedChannel === record.channel ? rgba(BRAND, 0.08) : undefined,
          },
        })}
      />
    </Space>
  );
}
