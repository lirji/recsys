import { exposureEpoch } from '../../exposure/identity';
import { useCatalogList } from '../../components/adv/useCatalogList';
import { showApiError } from '../../api/errors';
import { useAdvertiserPermissions } from '../../hooks/useAdvertiserPermissions';
import PermissionNotice from '../../components/adv/PermissionNotice';
import { lazy, Suspense, useRef, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { App, Button, Card, Form, Input, Modal, Progress, Select, Space, Table } from 'antd';
import { Link } from 'react-router-dom';
import { createAdvertiser, listAdvertisers } from '../../api/advertiser';
import { queryKeys } from '../../api/queryKeys';
import { searchAdvertisers } from '../../api/catalogPages';
import type { AdvertiserUpsert, AdvertiserView } from '../../api/types';
import { StatusTag } from '../../components/adv/statusTags';
import PageHeader from '../../components/PageHeader';
import { ACCENTS } from '../../theme/tokens';
import { formatBudgetEstimate } from '../../utils/adPricing';

// 仅调试栏和开户弹窗需要数字控件，避免登录及只读列表加载其依赖。
const InputNumber = lazy(() => import('antd/es/input-number'));

export default function AdvertiserList() {
  const { message } = App.useApp();
  const access = useAdvertiserPermissions();
  const queryClient = useQueryClient();
  const inFlight = useRef(false);
  const list = useCatalogList(queryKeys.advertisers(), listAdvertisers, searchAdvertisers, access);
  const [open, setOpen] = useState(false);
  const [form] = Form.useForm<AdvertiserUpsert>();
  const createMut = useMutation({
    mutationFn: createAdvertiser,
    onSuccess: async () => {
      message.success('已创建广告主');
      setOpen(false);
      form.resetFields();
      await queryClient.invalidateQueries({ queryKey: queryKeys.advertisers() });
    },
    onError: (e) => {
      showApiError(e, message.error);
      void access.query.refetch();
    },
  });

  const submit = async () => {
    if (!access.can('createAdvertiser') || inFlight.current) return;
    inFlight.current = true;
    try {
      const epoch = exposureEpoch();
      const values = await form.validateFields();
      if (epoch === exposureEpoch()) await createMut.mutateAsync(values);
    } catch {
      /* 字段错误留在表单，接口错误由 mutation.onError 展示。 */
    } finally {
      inFlight.current = false;
    }
  };

  const budget = (r: AdvertiserView) => {
    const known =
      r.spentToday != null &&
      Number.isFinite(r.spentToday) &&
      r.remainingBudget != null &&
      Number.isFinite(r.remainingBudget);
    const pct =
      known && r.dailyBudget > 0 ? Math.min(100, (r.spentToday! / r.dailyBudget) * 100) : 0;
    return (
      <Space direction="vertical" size={0} className="catalog-budget">
        {known ? <Progress percent={Math.round(pct)} size="small" /> : null}
        <span className="mono">
          {formatBudgetEstimate(r.spentToday)} / 剩 {formatBudgetEstimate(r.remainingBudget)}
        </span>
      </Space>
    );
  };
  const actions = (r: AdvertiserView) => (
    <Space>
      <Link {...list.origin(r.advertiserId)} to={`/advertiser/${r.advertiserId}/ads`}>
        广告
      </Link>
      <Link {...list.origin(r.advertiserId)} to={`/advertiser/${r.advertiserId}/report`}>
        报表
      </Link>
    </Space>
  );

  const compactColumns = [
    {
      title: '广告主与今日预算',
      key: 'summary',
      render: (_: unknown, r: AdvertiserView) => (
        <div className="catalog-mobile">
          <div className="catalog-links">
            <Link {...list.origin(r.advertiserId)} to={`/advertiser/${r.advertiserId}`}>
              <strong>{r.name || '查看广告主'}</strong>
            </Link>
            <StatusTag status={r.status} />
          </div>
          <span className="mono">ID {r.advertiserId}</span>
          <div>日预算 {formatBudgetEstimate(r.dailyBudget)} 元</div>
          <div className="action-note">今日消费 / 剩余（计数估计·元）</div>
          {budget(r)}
          {actions(r)}
        </div>
      ),
    },
  ];
  const columns = [
    {
      title: 'ID',
      dataIndex: 'advertiserId',
      width: 90,
      render: (id: string) => (
        <Link {...list.origin(id)} to={`/advertiser/${id}`}>
          {id}
        </Link>
      ),
    },
    {
      title: '名称',
      dataIndex: 'name',
      render: (n: string, r: AdvertiserView) => (
        <Link {...list.origin(r.advertiserId)} to={`/advertiser/${r.advertiserId}`}>
          {n}
        </Link>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (s: string) => <StatusTag status={s} />,
    },
    { title: '日预算', dataIndex: 'dailyBudget', width: 110, render: (v: number) => v?.toFixed(2) },
    {
      title: '今日消费 / 剩余（计数估计·元）',
      key: 'budget',
      width: 220,
      render: (_: unknown, r: AdvertiserView) => budget(r),
    },
    {
      title: '操作',
      key: 'act',
      width: 160,
      render: (_: unknown, r: AdvertiserView) => actions(r),
    },
  ];

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="广告主"
        accent={ACCENTS.ad}
        description="广告主账户、日预算与投放入口。"
        extra={
          <Button
            type="primary"
            disabled={!access.can('createAdvertiser') || createMut.isPending}
            onClick={() => setOpen(true)}
          >
            新建广告主
          </Button>
        }
      />
      <PermissionNotice access={access} />
      <Card>
        <div ref={list.root}>
          {list.toolbar}
          {list.error ?? (
            <>
              <Table
                rowKey="advertiserId"
                size="small"
                loading={list.loading}
                columns={list.compact ? compactColumns : columns}
                dataSource={list.rows}
                pagination={list.pagination}
                scroll={list.compact ? undefined : { x: 800 }}
              />
              {list.footer}
            </>
          )}
        </div>

        <Modal
          title="新建广告主"
          open={open}
          onOk={submit}
          okButtonProps={{ disabled: !access.can('createAdvertiser') }}
          confirmLoading={createMut.isPending}
          cancelButtonProps={{ disabled: createMut.isPending }}
          closable={!createMut.isPending}
          maskClosable={!createMut.isPending}
          onCancel={() => !createMut.isPending && setOpen(false)}
          destroyOnHidden
        >
          <Suspense fallback={null}>
            <Form
              form={form}
              layout="vertical"
              disabled={createMut.isPending || !access.can('createAdvertiser')}
              initialValues={{ status: 'active', dailyBudget: 1000 }}
            >
              <Form.Item
                name="name"
                label="名称"
                rules={[{ required: true, whitespace: true, max: 200, message: '必填' }]}
              >
                <Input placeholder="广告主名称" />
              </Form.Item>
              <Form.Item
                name="dailyBudget"
                label="日预算"
                rules={[{ type: 'number', required: true, min: 0, message: '请输入非负日预算' }]}
              >
                <InputNumber min={0} style={{ width: '100%' }} />
              </Form.Item>
              <Form.Item
                name="status"
                label="状态"
                rules={[{ required: true, message: '请选择启用或暂停' }]}
              >
                <Select
                  options={[
                    { value: 'active', label: '启用' },
                    { value: 'paused', label: '暂停' },
                  ]}
                />
              </Form.Item>
            </Form>
          </Suspense>
        </Modal>
      </Card>
    </Space>
  );
}
