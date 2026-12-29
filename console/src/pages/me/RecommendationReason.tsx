import { useEffect, useRef, useState } from 'react';
import { Button, Tag } from 'antd';
import { reason, type Pilot } from '../../api/personal';
import { toApiError } from '../../api/errors';

export default function RecommendationReason({
  pilot,
  deliveryId,
  itemId,
  revoke,
}: {
  pilot: Pilot;
  deliveryId: string;
  itemId: string;
  revoke: () => void;
}) {
  const [label, setLabel] = useState<string | null>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(false);
  const task = useRef<AbortController>();
  useEffect(() => () => task.current?.abort(), []);
  const load = async () => {
    task.current?.abort();
    const c = (task.current = new AbortController());
    setBusy(true);
    setError(false);
    try {
      const message = await reason(pilot, deliveryId, itemId, c.signal);
      if (!c.signal.aborted) setLabel(message);
    } catch (e) {
      if (c.signal.aborted) return;
      const code = toApiError(e).status;
      if (code === 403 || code === 401) {
        revoke();
        return;
      }
      if (code === 404 || code === 409) setLabel(null);
      else setError(true);
    } finally {
      if (!c.signal.aborted) setBusy(false);
    }
  };
  if (label === null) return null;
  return label ? (
    <Tag>{label}</Tag>
  ) : (
    <Button type="link" loading={busy} onClick={() => void load()}>
      {error ? '重试查看理由' : '推荐理由'}
    </Button>
  );
}
