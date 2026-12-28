import { Button } from 'antd';
import { Link, useNavigate } from 'react-router-dom';

export default function CatalogParent({ source, owner }: { source?: string; owner: string }) {
  const navigate = useNavigate();
  if (source === '/advertiser') return <Button onClick={() => navigate(-1)}>返回广告主列表</Button>;
  if (source === `/advertiser/${owner}`)
    return <Button onClick={() => navigate(-1)}>返回广告主详情</Button>;
  return <Link to={`/advertiser/${owner}`}>广告主详情</Link>;
}
