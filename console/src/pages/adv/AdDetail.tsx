import { exposureEpoch } from '../../exposure/identity';
import { showApiError, toApiError } from '../../api/errors';
import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  App,
  Alert,
  Button,
  Card,
  Descriptions,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Space,
  Tag,
} from 'antd';
import { PictureOutlined, SafetyCertificateOutlined, TagsOutlined } from '@ant-design/icons';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';
import { Link, useNavigate, useParams } from 'react-router-dom';
import {
  deleteAd,
  getAd,
  reviewAd,
  setAdStatus,
  submitReview,
  updateAd,
} from '../../api/advertiser';
import { queryKeys } from '../../api/queryKeys';
import type { AdUpsert, AdvertiserPermissions } from '../../api/types';
import { StatusTag, ReviewStatusTag } from '../../components/adv/statusTags';
import AdBillingFields from '../../components/adv/AdBillingFields';
import CreativePanel from '../../components/adv/CreativePanel';
import BidwordPanel from '../../components/adv/BidwordPanel';
import PermissionNotice from '../../components/adv/PermissionNotice';
import { useAdvertiserPermissions } from '../../hooks/useAdvertiserPermissions';
import CollapsibleCard from '../../components/CollapsibleCard';
import PageHeader from '../../components/PageHeader';
import { ResultRowsSkeleton } from '../../components/Skeletons';
import { ACCENTS } from '../../theme/tokens';

export default function AdDetail() {
  const { adId = '' } = useParams();
  const { message } = App.useApp();
  const navigate = useNavigate();
  const { source } = useCatalogOrigin(false);
  const client = useQueryClient();
  const query = useQuery({
    queryKey: queryKeys.ad(adId),
    queryFn: ({ signal }) => getAd(adId, signal),
    retry: false,
    gcTime: 0,
  });
  const ad = query.data;
  const access = useAdvertiserPermissions(ad?.advertiserId, !!ad);
  const [editOpen, setEditOpen] = useState(false);
  const [intent, setIntent] = useState<{
    version: string;
    decision: 'approve' | 'reject';
    id: string;
    owner: string;
  }>();
  const [reason, setReason] = useState('');
  const [form] = Form.useForm<AdUpsert>();
  const [busy, setBusy] = useState(false);
  const inFlight = useRef(false);

  // 只有已确认成功才关闭弹窗；锁也覆盖同一事件循环内的重复点击。
  const act = async (
    permission: keyof AdvertiserPermissions,
    fn: () => Promise<unknown>,
    ok: string,
    deleted = false,
  ) => {
    if (inFlight.current || !access.can(permission)) return false;
    inFlight.current = true;
    setBusy(true);
    try {
      await fn();
      message.success(ok);
      if (deleted) {
        const path = `/advertiser/${ad!.advertiserId}/ads`;
        client.removeQueries({ queryKey: queryKeys.ad(adId), exact: true });
        if (source === path || source === `/advertiser/${ad!.advertiserId}/report`) navigate(-1);
        else navigate(path, { replace: true });
      } else await client.invalidateQueries({ queryKey: queryKeys.ad(adId) });
      await client.invalidateQueries({ queryKey: queryKeys.ads(ad!.advertiserId) });
      if (permission === 'reviewAds' && source === '/ad-reviews') navigate(-1);
      return true;
    } catch (error) {
      if (permission === 'reviewAds' && toApiError(error).status === 409) {
        setIntent(undefined);
        message.warning('广告或创意已变化，已取消确认。请核对最新版本。');
        await query.refetch();
      } else showApiError(error, message.error);
      void access.query.refetch();
      return false;
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  };

  const submitEdit = async () => {
    try {
      const epoch = exposureEpoch();
      const values = await form.validateFields();
      if (epoch !== exposureEpoch()) return;
      if (
        await act(
          'editAds',
          () =>
            updateAd(adId, { ...values, audienceId: values.audienceId || '0' }, ad?.advertiserId),
          '已更新广告',
        )
      ) {
        setEditOpen(false);
      }
    } catch {
      /* AntD 将字段校验错误保留在表单，不触发接口或关闭弹窗。 */
    }
  };

  if (query.isLoading) return <ResultRowsSkeleton rows={5} />;
  if (query.isError)
    return (
      <Alert
        type="error"
        showIcon
        message={toApiError(query.error).message}
        action={<Button onClick={() => query.refetch()}>重试</Button>}
      />
    );
  if (!ad) return null;
  const paused = ad.status === 'paused';
  const canEdit = access.can('editAds');
  const canReview =
    access.can('reviewAds') &&
    ad.reviewStatus === 'pending_review' &&
    !!ad.reviewVersion &&
    !query.isFetching;
  const confirmable =
    canReview &&
    intent?.version === ad.reviewVersion &&
    intent?.id === adId &&
    intent.owner === ad.advertiserId;
  const openReview = (decision: 'approve' | 'reject') => {
    if (!canReview || !ad.reviewVersion) return;
    setReason('');
    setIntent({ decision, version: ad.reviewVersion, id: adId, owner: ad.advertiserId });
  };

  const openEdit = () => {
    // 只在用户打开时取快照，后台刷新不能覆盖尚未保存的输入。
    form.resetFields();
    form.setFieldsValue({
      title: ad.title,
      landingUrl: ad.landingUrl,
      qualityScore: ad.qualityScore,
      optimizationType: ad.optimizationType,
      targetCpa: ad.targetCpa ?? undefined,
      audienceId: ad.audienceId ?? undefined,
    });
    setEditOpen(true);
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title={`广告 #${ad.adId}`}
        accent={ACCENTS.ad}
        extra={
          source === '/ad-reviews' ? (
            <Button onClick={() => navigate(-1)}>返回审核队列</Button>
          ) : source === `/advertiser/${ad.advertiserId}/report` ? (
            <Button onClick={() => navigate(-1)}>返回投放报表</Button>
          ) : source === `/advertiser/${ad.advertiserId}/ads` ? (
            <Button onClick={() => navigate(-1)}>返回广告列表</Button>
          ) : (
            <Link to={`/advertiser/${ad.advertiserId}/ads`}>广告列表</Link>
          )
        }
        description={ad.title || '广告详情 / 审核 / 创意 / 竞价词'}
      />
      <PermissionNotice access={access} />
      <Card
        title={`广告 #${ad.adId}`}
        style={{ borderLeft: `3px solid ${ACCENTS.recall}` }}
        extra={
          <Space wrap>
            <Button disabled={!canEdit || busy} onClick={openEdit}>
              编辑
            </Button>
            <Popconfirm
              title={`删除广告「${ad.title}」 #${ad.adId}？`}
              description={`广告主 #${ad.advertiserId} · 删除后将无法从列表继续管理。`}
              disabled={!canEdit || busy}
              onConfirm={() =>
                act('editAds', () => deleteAd(adId, ad.advertiserId), '已删除', true)
              }
            >
              <Button danger disabled={!canEdit || busy}>
                删除
              </Button>
            </Popconfirm>
          </Space>
        }
      >
        <Descriptions bordered column={{ xs: 1, sm: 2 }} size="small">
          <Descriptions.Item label="标题">{ad.title}</Descriptions.Item>
          <Descriptions.Item label="启停状态">
            <StatusTag status={ad.status} />
          </Descriptions.Item>
          <Descriptions.Item label="广告主">
            <Link to={`/advertiser/${ad.advertiserId}`}>{ad.advertiserId}</Link>
          </Descriptions.Item>
          <Descriptions.Item label="itemId">{ad.itemId}</Descriptions.Item>
          <Descriptions.Item label="计费类型">
            <Tag>{ad.optimizationType}</Tag>
          </Descriptions.Item>
          <Descriptions.Item label="目标 CPA">{ad.targetCpa ?? '—'}</Descriptions.Item>
          <Descriptions.Item label="定向人群">{ad.audienceId ?? '不定向'}</Descriptions.Item>
          <Descriptions.Item label="质量度">{ad.qualityScore?.toFixed(3)}</Descriptions.Item>
          <Descriptions.Item label="向量">
            {ad.hasEmbedding ? <Tag color="green">有</Tag> : <Tag>无</Tag>}
          </Descriptions.Item>
          <Descriptions.Item label="落地页" span={2}>
            {ad.landingUrl || '—'}
          </Descriptions.Item>
        </Descriptions>
      </Card>
      <CollapsibleCard
        title="生命周期 / 审核"
        icon={<SafetyCertificateOutlined />}
        accent={ACCENTS.rank}
      >
        <Descriptions column={1} size="small" style={{ marginBottom: 16 }}>
          <Descriptions.Item label="审核状态">
            <ReviewStatusTag status={ad.reviewStatus} />
          </Descriptions.Item>
          {ad.reviewVersion && (
            <Descriptions.Item label="目录版本">{ad.reviewVersion}</Descriptions.Item>
          )}
          {ad.history?.length ? (
            <Descriptions.Item label="最近审核">
              {ad.history.map((h) => (
                <div key={h.version}>
                  版本 {h.version} · {new Date(h.at).toLocaleString()} ·{' '}
                  {['approve', 'approved', 'pass'].includes(h.decision)
                    ? '通过'
                    : ['reject', 'rejected', 'deny'].includes(h.decision)
                      ? '驳回'
                      : '其他'}{' '}
                  {h.reason}
                </div>
              ))}
            </Descriptions.Item>
          ) : null}
          <Descriptions.Item label="审核说明">
            {ad.reviewReason || '暂无审核说明'}
          </Descriptions.Item>
        </Descriptions>
        <Space wrap>
          <Button
            disabled={!canEdit || busy}
            onClick={() => act('editAds', () => submitReview(adId, ad.advertiserId), '已重新送审')}
          >
            重新送审
          </Button>
          <Button
            type="primary"
            disabled={!canReview || busy}
            onClick={() => openReview('approve')}
          >
            审核通过
          </Button>
          <Button danger disabled={!canReview || busy} onClick={() => openReview('reject')}>
            驳回
          </Button>
          <Button
            disabled={!canEdit || busy || (!paused && ad.status !== 'active')}
            onClick={() =>
              act(
                'editAds',
                () => setAdStatus(adId, paused ? 'active' : 'paused', ad.advertiserId),
                paused ? '广告已启用' : '广告已暂停',
              )
            }
          >
            {paused ? '启用' : '暂停'}
          </Button>
        </Space>
        <Alert
          style={{ marginTop: 12 }}
          type="info"
          showIcon
          message="启用与审核分别生效。只有审核通过的广告才可能参与投放，实际展示还受广告主状态、预算和竞价条件影响。"
        />
      </CollapsibleCard>
      <CollapsibleCard title="创意" icon={<PictureOutlined />} accent={ACCENTS.rerank}>
        <CreativePanel adId={adId} advertiserId={ad.advertiserId} canEdit={canEdit && !busy} />
      </CollapsibleCard>
      <CollapsibleCard title="竞价词" icon={<TagsOutlined />} accent={ACCENTS.ad}>
        <BidwordPanel adId={adId} advertiserId={ad.advertiserId} canEdit={canEdit && !busy} />
      </CollapsibleCard>
      <Modal
        title="编辑广告"
        open={editOpen}
        onOk={submitEdit}
        confirmLoading={busy}
        okButtonProps={{ disabled: !canEdit }}
        cancelButtonProps={{ disabled: busy }}
        closable={!busy}
        maskClosable={!busy}
        onCancel={() => !busy && setEditOpen(false)}
      >
        <Form form={form} layout="vertical" disabled={busy || !canEdit}>
          <Form.Item
            name="title"
            label="标题"
            rules={[{ whitespace: true, max: 300, required: true }]}
          >
            <Input />
          </Form.Item>
          <Form.Item name="landingUrl" label="落地页 URL" rules={[{ max: 1000 }]}>
            <Input />
          </Form.Item>
          <Space size={12} style={{ display: 'flex' }} wrap>
            <AdBillingFields />
            <Form.Item name="qualityScore" label="质量度" style={{ flex: 1 }}>
              <InputNumber min={0} step={0.1} style={{ width: '100%' }} />
            </Form.Item>
          </Space>
        </Form>
      </Modal>
      <Modal
        title={intent?.decision === 'reject' ? '驳回广告' : '确认审核通过'}
        open={!!intent}
        confirmLoading={busy}
        okButtonProps={{ disabled: !confirmable }}
        cancelButtonProps={{ disabled: busy }}
        closable={!busy}
        maskClosable={!busy}
        onOk={async () => {
          if (!intent || !confirmable) return;
          const reject = intent.decision === 'reject';
          if (
            await act(
              'reviewAds',
              () =>
                reviewAd(
                  adId,
                  intent.decision,
                  reject ? reason : undefined,
                  ad.advertiserId,
                  intent.version,
                ),
              reject ? '已驳回' : '审核已通过',
            )
          )
            setIntent(undefined);
        }}
        onCancel={() => !busy && setIntent(undefined)}
      >
        <p>
          账户 #{ad.advertiserId} · 广告 #{adId} · 版本 {intent?.version}
        </p>
        <p>
          {ad.title} · {ad.landingUrl}
        </p>
        {ad.creatives.map((c) => (
          <p key={c.creativeId}>
            创意 #{c.creativeId} · {c.title} · {c.landingUrl}
          </p>
        ))}
        {intent && intent.version !== ad.reviewVersion && (
          <Alert type="warning" message="版本已更新，请关闭后重新核对" />
        )}
        {intent?.decision === 'reject' && (
          <Input.TextArea
            maxLength={500}
            aria-label="驳回原因"
            rows={3}
            placeholder="驳回原因(可选)"
            value={reason}
            disabled={busy || !canReview}
            onChange={(e) => setReason(e.target.value)}
          />
        )}
      </Modal>
    </Space>
  );
}
