import { useState } from 'react';
import { Alert, Button, Space, Table } from 'antd';
import { DownloadOutlined } from '@ant-design/icons';
import type { ReportTable } from '../../api/types';
import { downloadText, toCsv } from '../../utils/download';

const BOM = String.fromCharCode(0xfeff); // Excel 打开 UTF-8 CSV 中文不乱码

// 通用 CSV → 表格:直接按表头渲染所有列(全部当文本),带「导出 CSV」。
export default function CsvTable({
  table,
  confirmExport,
}: {
  table: ReportTable;
  confirmExport?: () => Promise<boolean>;
}) {
  const [busy, setBusy] = useState(false);
  const [changed, setChanged] = useState(false);
  const save = async () => {
    if (busy) return;
    setChanged(false);
    setBusy(true);
    try {
      if (confirmExport && !(await confirmExport())) {
        setChanged(true);
        return;
      }
      downloadText(
        table.fileName || 'report.csv',
        BOM + toCsv(table.columns, table.rows),
        'text/csv',
      );
    } finally {
      setBusy(false);
    }
  };
  const columns = table.columns.map((c, i) => ({
    title: c,
    dataIndex: String(i),
    key: String(i),
    render: (v: string) => (
      <span className="mono" style={{ fontSize: 12 }}>
        {v}
      </span>
    ),
  }));
  const dataSource = table.rows.map((r, idx) => {
    const o: Record<string, string> = { key: String(idx) };
    r.forEach((cell, i) => (o[String(i)] = cell));
    return o;
  });
  return (
    <Space direction="vertical" size={8} style={{ width: '100%' }}>
      <div style={{ textAlign: 'right' }}>
        <Button size="small" icon={<DownloadOutlined />} loading={busy} onClick={() => void save()}>
          导出 CSV
        </Button>
      </div>
      {changed && <Alert type="warning" message="无法确认原版本或授权，已停止导出，请重新核对" />}
      <Table
        size="small"
        columns={columns}
        dataSource={dataSource}
        pagination={dataSource.length > 30 ? { pageSize: 30 } : false}
        scroll={{ x: 'max-content' }}
      />
    </Space>
  );
}
