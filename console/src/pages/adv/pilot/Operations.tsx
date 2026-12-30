import { Link, useLocation, useParams } from 'react-router-dom';
import { Alert } from 'antd';
import { labels, id, type Area } from '../../../api/pilot';
import PageHeader from '../../../components/PageHeader';
import Access from './Access';
import Finance from './Finance';
import Conversions from './Conversions';
import Simulation from './Simulation';
import Campaigns from './Campaigns';
import Commands from './Commands';

export default function Operations({ area }: { area: Area }) {
  const { id: owner, campaignId, groupId } = useParams(),
    { pathname } = useLocation();
  try {
    id(owner);
    if (campaignId) id(campaignId);
    if (groupId) id(groupId);
  } catch {
    return <Alert type="error" message="对象编号无效" />;
  }
  const Body = area === 'campaigns' ? Campaigns : area === 'simulation' ? Simulation : Finance;
  return (
    <div className="pilot-stack" key={pathname}>
      <PageHeader
        title={labels[area]}
        description={'广告主 #' + owner + ' · 隔离演练 · 上海时间'}
        extra={<Link to={'/advertiser/' + owner}>广告主详情</Link>}
      />
      <Access owner={owner!} area={area}>
        {(s) =>
          area === 'conversions' ? (
            <Conversions s={s} />
          ) : (
            <Commands s={s} area={area}>
              {(open) => <Body s={s} open={open} />}
            </Commands>
          )
        }
      </Access>
    </div>
  );
}
